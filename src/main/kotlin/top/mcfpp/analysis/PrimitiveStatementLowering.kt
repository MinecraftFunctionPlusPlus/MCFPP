package top.mcfpp.analysis

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.Project
import top.mcfpp.analysis.PrimitiveFallbackReason as Fallback
import top.mcfpp.analysis.PrimitiveTypes.any
import top.mcfpp.analysis.PrimitiveTypes.float
import top.mcfpp.analysis.PrimitiveTypes.types
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.antlr.singleExpression
import top.mcfpp.command.SourceStatement
import top.mcfpp.debug.PrimitiveDebugSite
import top.mcfpp.type.*

private fun PrimitiveLowering.writeFieldPath(target: Parser.VarWithSelectorContext, assignment: Parser.StatementExpressionContext): Boolean {
    val path = fieldPath(target, writing = true) ?: return false
    val field = path.field
    if (field.optional && assignment.assignmentOperator().text != "=") unsupported(Fallback.OPTIONAL_OPERATOR, assignment)
    val destination = readFieldParents(path)
    val type = register(field.type).typeId
    val source = assignment.expression()
    val value = if (field.optional && singleExpression<Parser.ValueContext>(source)?.NULL() != null)
        ValueRef.Constant(type, CompilerValue.NullValue)
    else assignmentValue(assignment, destination, type, field.name) ?: return true
    invalidateNarrowing(destination.place.root)
    instructions += Instruction.Write(destination, value,
        declaration = path.base, mode = if (field.optional) WriteMode.OPTIONAL_FIELD else WriteMode.CONTENTS)
    return true
}

internal fun PrimitiveLowering.statement(context: Parser.StatementContext) {
    val debugSite = if (Project.config.debugInfo) PrimitiveDebugSite(function, context, visible.values.toList()) else null
    val source = SourceStatement.capture(context)
    val mark = if (debugSite != null || source != null) SourceMark(debugSite, source) else null
    val starts = if (mark != null) blocks.associate { it.id to it.instructions.size } else emptyMap()
    val terminators = if (mark != null) blocks.associate { it.id to it.terminator } else emptyMap()
    // An error in a nested statement must not erase the loop's remaining body or backedge.
    try { lowerStatement(context) } catch (invalid: PrimitiveInvalid) {
        diagnostics += invalid.diagnostic
        // A later binding pass may resolve this initializer. Keep its name visible meanwhile.
        context.fieldDeclaration()?.takeIf { invalid.recoverDeclaration }?.let { declaration ->
            val name = declaration.Identifier().canonicalName
            if (name !in declaredHere) declare(declaration, declaration.type()?.let(::type)?.typeId ?: any)
        }
    } finally {
        if (mark != null) for (block in blocks) {
            (starts.getOrDefault(block.id, 0) until block.instructions.size).forEach { sourceSites.putIfAbsent(block.id to it, mark) }
            if (block.terminator != null && terminators[block.id] !== block.terminator) sourceExits.putIfAbsent(block.id, mark)
        }
    }
}

private fun PrimitiveLowering.writeTextStyle(target: Parser.VarWithSelectorContext,
                                             assignment: Parser.StatementExpressionContext): Boolean {
    if (assignment.assignmentOperator().text != "=") return false
    val selector = target.selector().singleOrNull()?.takeIf { it.SAFE_DOT() == null && it.EXCL().isEmpty() }
        ?.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() } ?: return false
    val style = TextStyle.named(selector.Identifier().canonicalName) ?: return false
    val root = target.jvmAccessExpression().propertyOperator().takeIf { it.propertyOperatorExpression().isEmpty() }
        ?.primary()?.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() } ?: return false
    val text = MCFPPBaseType.JsonText
    val symbol = visible[root.Identifier().canonicalName]?.takeIf { it.declaredType == text.typeId } ?: return false
    val builder = text.instanceData.scope.getFunctionCandidates(style.key)
        .filterIsInstance<top.mcfpp.model.function.NativeFunction>().singleOrNull {
            it.javaMethod.declaringClass == top.mcfpp.mni.JsonTextData::class.java &&
                it.normalParams.singleOrNull()?.type == style.type
        } ?: unsupported(Fallback.MEMBER_ACCESS, selector)
    val receiver = read(symbol, root)
    val value = requireNotNull(assignmentValue(assignment, location(symbol), style.type.typeId, style.key))
    val result = emitCall(selector, builder, listOf(value), text, Effect.ReadsRuntime, receiver = receiver)
    write(symbol, result)
    return true
}

private fun PrimitiveLowering.lowerStatement(context: Parser.StatementContext) {
    if (current.terminator != null) current = newBlock() // Check unreachable source too.
    context.ifStatement()?.let { conditional(it); return }
    context.whileStatement()?.let { loop(it); return }
    context.doWhileStatement()?.let { loop(it); return }
    context.foreachStatement()?.let { loop(it); return }
    context.commandBlock()?.let {
        it.statement().forEach(::statement)
        return
    }
    context.orgCommand()?.let {
        val text = mutableListOf<String>()
        val arguments = mutableListOf<ValueRef>()
        val borrowed = linkedMapOf<Int, Int>()
        val part = StringBuilder()
        for (content in it.orgCommandContent()) {
            val interpolation = content.orgCommandExpression()
            if (interpolation == null) {
                part.append(content.OrgCommandText().text)
            } else {
                text.add(part.toString())
                part.clear()
                val operand = borrowedOperand(interpolation.expression())
                if (operand != null) {
                    val payload = contextBorrows[operand.slot]
                    if (payload !is top.mcfpp.core.lang.context.ContextBorrowPayload.Executor &&
                        payload !is top.mcfpp.core.lang.context.ContextBorrowPayload.Position)
                        unsupported(Fallback.RAW_COMMAND_INTERPOLATION, interpolation)
                    borrowed[text.lastIndex] = operand.slot
                    continue
                }
                val value = closedCommandLiteral(interpolation.expression())
                    ?: runtimeOperand(boundValue(expression(interpolation.expression())))
                if (!PrimitiveTypes.commandArgument(value.type) && !(exploratory && value.type == any) &&
                    !(value is ValueRef.Constant && PrimitiveTypes.closedCommandOperand(types[value.type])))
                    unsupported(Fallback.RAW_COMMAND_INTERPOLATION, interpolation)
                arguments.add(value)
            }
        }
        text.add(part.toString().trimEnd())
        text[0] = text[0].trimStart()
        if (arguments.isNotEmpty() && !text[0].startsWith("say ") &&
            !EffectAnalysis.fixedExternalScoreArgument(text, arguments) && arguments.any { it !is ValueRef.Constant })
            unsupported(Fallback.RAW_COMMAND_INTERPOLATION, it)
        if (loops.isNotEmpty()) {
            if (borrowed.isNotEmpty()) unsupported(Fallback.RAW_COMMAND_INTERPOLATION, it)
            if (rawLoopControl(text, arguments, it)) return
        }
        val instruction = Instruction.RawCommand(text, arguments, borrowed)
        instructions += instruction
        if (instruction.effect == Effect.Unknown) knowledge.replaceAll { _, _ -> TypeKnowledge.Unknown }
        return
    }
    context.returnStatement()?.let {
        returnValue(it.expression())
        return
    }
    context.controlStatement()?.let {
        val targets = loops.lastOrNull() ?: invalid("Loop control outside a loop")
        terminate(Terminator.Jump(if (it.BREAK() != null) targets.second else targets.first)); return
    }
    val declaration = context.fieldDeclaration()
    if (declaration != null) {
        val modifier = declaration.fieldModifier()?.start?.text
        if (modifier == "import") unsupported(Fallback.IMPORTED_LOCAL, declaration)
        val initializer = declaration.expression()
        if (initializer == null) {
            if (modifier == "const") invalid("Constant '${declaration.Identifier().canonicalName}' requires a complete compile-time initializer")
            val declared = declaration.type()?.let(::type)?.typeId ?: unsupported(Fallback.UNSUPPORTED_TYPE, declaration)
            declare(declaration, declared)
            return
        }
        val declared = declaration.type()?.let(::type)?.typeId
        val value = contextualExpression(initializer, declared?.let { types.getValue(it) })
        if (value is ValueRef.Constant && types[value.type] is MCFPPEntityType) {
            if (declared != null || modifier == "external" || Project.config.debugInfo)
                unsupported(Fallback.UNSUPPORTED_TYPE, declaration)
            val symbol = declare(declaration, value.type, compilerOnly = true)
            closedEntityLocals[symbol.id] = value
            return
        }
        if (modifier == "const" && types[value.type] is MCFPPObjectType) unsupported(Fallback.TEMPLATE_LITERAL, declaration)
        checkOrdinary(boundValue(value))
        val view = value is ValueRef.Result && value.instruction in views
        if (view && value.type !in setOf(float, MCFPPBaseType.Range.typeId) &&
            types[value.type] !is MCFPPTypeWithGeneric && TypeRelations.arrayElementType(value.type) == null &&
            types[value.type]?.let(::nominalShape) == null
        ) unsupported(Fallback.UNSUPPORTED_CAST, declaration)
        val descriptor = types[value.type] ?: invalid("A void expression cannot initialize a value")
        val inferred = if (modifier == "const")
            literalEvidence(value)?.let { ConstantBinding.literalType(descriptor, it) } ?: descriptor
        else if (descriptor is MCFPPLiteralType) descriptor.primitive else descriptor
        val type = declared ?: register(inferred).typeId
        if (type !in types) invalid("A void expression cannot initialize a value")
        val assigned = promote(boundValue(value), type)
        if (modifier == "const" && types[type] is MCFPPReferenceType && runtime(assigned))
            unsupported(Fallback.UNSUPPORTED_CONSTRUCT, declaration)
        if (!assignable(assigned, type)) invalid("Cannot assign ${assigned.type} to $type")
        val symbol = declare(declaration, type)
        if (modifier == "const" && assigned is ValueRef.Constant) macroConstants[symbol.id] = assigned.value
        write(symbol, assigned)
        return
    }
    val assignment = context.statementExpression()
    if (assignment != null) {
        val target = assignment.varWithSelector()
        if (target == null) {
            val discarded = expression(assignment.expression())
            val call = instructions.lastOrNull() as? Instruction.Call
            if (discarded is ValueRef.Result && call?.result == discarded.instruction && call.borrowedArguments.isNotEmpty())
                instructions[instructions.lastIndex] = call.copy(output = CallOutput.Discarded(call.returnType))
            return
        }
        if (writeFieldPath(target, assignment)) return
        if (writeTextStyle(target, assignment)) return
        if (receiver != null) {
            val selected = receiverSelection(target)
            if (selected != null) {
                if (target.selector().any { it.SAFE_DOT() != null || it.EXCL().isNotEmpty() })
                    unsupported(Fallback.MEMBER_ACCESS, selected)
                val name = selected.Identifier().canonicalName
                val type = types.getValue(receiver.declaredType) as MCFPPDataTemplateType
                val field = storedTemplateField(type, name, selected, writing = true)
                val destination = location(receiver).child(PathSegment.Field(name))
                val fieldType = register(field.type).typeId
                if (selected.identifierSuffix().isEmpty()) {
                    val value = assignmentValue(assignment, destination, fieldType, name) ?: return
                    instructions += Instruction.Write(destination, value,
                        declaration = receiver, mode = WriteMode.CONTENTS)
                } else {
                    val base = read(destination, fieldType, selected)
                    writeIndexed(assignment, selected, receiver, base)
                }
                return
            }
        }
        if (writeStaticField(target, assignment)) return
        val suffix = target.jvmAccessExpression().propertyOperator().primary().`var`()?.varWithSuffix()
            ?: unsupported(Fallback.MEMBER_ACCESS, target)
        if (target.selector().isNotEmpty()) unsupported(Fallback.MEMBER_ACCESS, target)
        val backing = backingField(suffix)
        if (backing != null) {
            if (backing.isConst || suffix.identifierSuffix().isNotEmpty()) unsupported(Fallback.MEMBER_ACCESS, suffix)
            val destination = backingLocation()
            val value = assignmentValue(assignment, destination, register(backing.type).typeId, "field") ?: return
            instructions += Instruction.Write(destination, value,
                declaration = requireNotNull(receiver), mode = WriteMode.CONTENTS)
            return
        }
        val symbol = lookup(suffix.Identifier().canonicalName, suffix)
        if (suffix.identifierSuffix().isEmpty()) {
            assignmentValue(assignment, location(symbol), symbol.declaredType, symbol.name,
                narrowedTypes[symbol.id]?.typeId)?.let { write(symbol, it) }
        } else {
            writeIndexed(assignment, suffix, symbol)
        }
        return
    }
    if (context.SEMICOLON() == null) unsupported(Fallback.UNSUPPORTED_CONSTRUCT, context)
}

private fun PrimitiveLowering.rawLoopControl(text: List<String>, arguments: List<ValueRef>, site: Parser.OrgCommandContext): Boolean {
    val tokens = top.mcfpp.optimization.mir.MirCodec.tokenize(text.joinToString(""))
    if (!top.mcfpp.optimization.LoopReturns.hasReturn(tokens)) return false
    if (arguments.isNotEmpty() ||
        top.mcfpp.command.TargetCapabilities.forVersion(Project.config.version)?.functionReturnRun != true)
        unsupported(Fallback.UNSUPPORTED_CONSTRUCT, site)
    val (advance, exit) = loops.last()
    val destination = when (tokens.lastOrNull()) {
        "0" -> exit
        "1" -> advance
        else -> unsupported(Fallback.UNSUPPORTED_CONSTRUCT, site)
    }
    if (tokens.size == 2 && tokens[0] == "return") {
        terminate(Terminator.Jump(destination))
        return true
    }
    if (tokens.size != 10 || tokens[0] != "execute" || tokens[1] !in setOf("if", "unless") ||
        tokens[2] != "score" || tokens[5] != "matches" || tokens[7] != "run" || tokens[8] != "return" ||
        !Terminator.ScoreBranch.validRange(tokens[6])) unsupported(Fallback.UNSUPPORTED_CONSTRUCT, site)
    val next = newBlock()
    terminate(Terminator.ScoreBranch(StorageLayout.Scoreboard(tokens[3], tokens[4]), tokens[6],
        tokens[1] == "unless", destination, next.id))
    current = next
    return true
}

private fun PrimitiveLowering.writeIndexed(assignment: Parser.StatementExpressionContext, suffix: Parser.VarWithSuffixContext,
                         declaration: Symbol, base: ValueRef? = null) {
    val target = indexed(suffix, writing = true, readFinal = assignment.assignmentOperator().text != "=",
        initialValue = base) as ValueRef.Result
    val location = locations.getValue(target.instruction)
    if (target.type == MCFPPScoreRefType.typeId && assignment.assignmentOperator().text != "=") {
        updateScore(target, assignment)
        return
    }
    val value = assignmentValue(assignment, location, sourceTypes.getValue(target.instruction), suffix.Identifier().canonicalName) ?: return
    invalidateNarrowing(location.place.root)
    val map = mapDestinations[target.instruction]
    if (map != null)
        instructions += Instruction.MapMember(MapAction.Put(map.key, value), map.receiver, map.type, declaration)
    else instructions += Instruction.Write(location, value, parentTypes[target.instruction],
        declaration = declaration, mode = WriteMode.CONTENTS)
}

private fun PrimitiveLowering.assignmentValue(
    assignment: Parser.StatementExpressionContext, destination: Location, type: TypeId, name: String,
    narrowedType: TypeId? = null,
): ValueRef? {
    val operation = assignment.assignmentOperator().text
    val source = assignment.expression()
    if (operation != "=" && type == MCFPPScoreRefType.typeId) {
        updateScore(read(destination, type, assignment.varWithSelector()), assignment)
        return null
    }
    val value = promote(if (operation == "=") boundValue(contextualExpression(source, types[type]))
        else binary(operation.dropLast(1), read(destination, type, assignment.varWithSelector(), narrowedType = narrowedType), expression(source)), type)
    checkOrdinary(value)
    if (!assignable(value, type))
        invalid("Assignment type mismatch for $name")
    return value
}
