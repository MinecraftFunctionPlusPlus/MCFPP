package top.mcfpp.library.api

import top.mcfpp.antlr.fieldName
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.io.MCFPPFile
import top.mcfpp.library.compiler.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.Member
import top.mcfpp.model.Generic
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.property.*
import top.mcfpp.type.*

/** Generic prototype scopes describe headers, so build an isolated declaration view from its existing tree.
 * No specialization, visitor execution, default evaluation or source parsing occurs here. */
internal fun SourceCompoundIndex.genericView(original: GenericDataTemplate, source: MCFPPFile,
                                             selectedFunctions: Collection<Function>): GenericDataTemplate {
    val view = (if (original is GenericObjectDataTemplate) GenericObjectDataTemplate(original.ctx, original.identifier, original.namespace)
        else GenericDataTemplate(original.ctx, original.identifier, original.namespace)).apply {
        declarationFile = source; isAbstract = original.isAbstract; isFinal = original.isFinal
        readOnlyParams.addAll(original.readOnlyParams.map { DataTemplateParam(it.typeIdentifier, it.identifier, it.type, it.variance) })
        parent.addAll(original.parent); parentID.addAll(original.parentID)
        companionObject = original.companionObject
        annotations.addAll(original.annotations); pendingDeclarationAnnotations.addAll(original.pendingDeclarationAnnotations)
        scope.parent.add(source.field)
        scope.parent.addAll(original.scope.parent.filter { it !== source.field })
    }
    original.readOnlyParams.forEach { parameter ->
        view.scope.putType(parameter.identifier, MCFPPGenericParamType(parameter.identifier, arrayListOf()))
    }
    val readonlyNames = (original.readOnlyParams.map { it.identifier } + entries.filter { it.value is GenericDataTemplate && (it.value as GenericDataTemplate).scope in original.scope.parent }
        .flatMap { (it.value as GenericDataTemplate).readOnlyParams.map { parameter -> parameter.identifier } } +
        (selectedFunctions + source.namespace.scope.functions.values.flatten() + entries.mapNotNull { it.value as? Function }).filter { it.scope in original.scope.parent }.flatMap { (it as? Generic<*>)?.readOnlyParams.orEmpty().map { parameter -> parameter.identifier } }).toSet()
    fun depends(tree: ParseTree, extra: Set<String>): Boolean = if (tree.childCount == 0) tree.text in readonlyNames + extra
        else (0 until tree.childCount).any { depends(tree.getChild(it), extra) }
    fun declared(site: P.TypeContext, function: Function? = null): MCFPPType {
        val extra = (function as? Generic<*>)?.readOnlyParams?.map { it.identifier }?.toSet().orEmpty()
        return if (depends(site, extra)) UnresolvedType(site.text).also { declaredTypes[it] = site } else source.withDeclarationContext {
            MCFPPType.parseFromContext(site, function?.scope ?: view.scope, function) ?: fail("Generic member type has no author binding")
        }
    }
    fun parameter(function: Function, name: String, type: MCFPPType, default: org.antlr.v4.runtime.ParserRuleContext?, readonly: Boolean): FunctionParam =
        FunctionParam(type, name, function, default != null, readonly).apply { defaultContext = default }
    val header = when (val context = original.ctx.parent) {
        is P.TemplateDeclarationContext -> (context.compoundDeclaration()?.declarationName() ?: context.declarationName())?.readOnlyParams()
        is P.ObjectTemplateDeclarationContext -> context.compoundDeclaration().declarationName().readOnlyParams()
        else -> null
    }
    view.readOnlyParams.forEachIndexed { index, parameter ->
        val site = header?.readOnlyParameterList()?.readOnlyParameter()?.getOrNull(index)?.type()
        if (parameter.type == null) parameter.type = site?.let { declared(it) } ?: MCFPPConcreteType.Type
        if (parameter.type is UnresolvedType && site != null) declaredTypes[requireNotNull(parameter.type)] = site
    }
    original.ctx.templateMemberDeclaration().forEachIndexed { ordinal, declaration ->
        val member = declaration.templateMember()
        member.annotation()?.let { site ->
            annotationConstructions[site] = sourceAnnotationProvider(site, source)
            return@forEachIndexed
        }
        val access = when {
            declaration.accessModifier()?.PRIVATE() != null -> Member.AccessModifier.PRIVATE
            declaration.accessModifier()?.PROTECTED() != null -> Member.AccessModifier.PROTECTED
            else -> Member.AccessModifier.PUBLIC
        }
        member.templateFieldDeclaration()?.let { field ->
            val sourceTypes = field.templateType()?.singleTemplateFieldType()?.type()?.let(::listOf)
                ?: field.templateType()?.unionTemplateFieldType()?.type().orEmpty()
            val type = if (sourceTypes.isEmpty()) object : MCFPPType() {}.also {
                inferredTypes[it] = field.expression() ?: fail("An inferred field requires its source initializer")
            } else if (sourceTypes.size == 1) declared(sourceTypes.single()) else MCFPPUnionType(*sourceTypes.map { declared(it) }.toTypedArray())
            val value = UnknownVar(field.fieldName).apply {
                this.type = type; declaredParentTemplate = view; accessModifier = access; isConst = field.CONST() != null
                isStatic = view is ObjectCompoundData
                nullable = field.templateType()?.singleTemplateFieldType()?.QUEST() != null || field.templateType()?.unionTemplateFieldType()?.QUEST() != null
            }
            view.scope.putVar(value.identifier, value, true)
            field.expression()?.let { view.preInit[value.identifier] = it }
            val property = field.accessor()?.let { accessor ->
                fun languageReference(reference: P.JavaReferContext): Boolean {
                    val root = reference.Identifier().first().canonicalName
                    return root in setOf("field", "value", "this", "super", value.identifier) || view.scope.getVar(root) != null ||
                        view.scope.getProperty(root) != null || source.field.getType(root) != null
                }
                val getter = accessor.getter()?.let { syntax ->
                    if (syntax.javaRefer() != null && !languageReference(syntax.javaRefer())) NativeAccessor(syntax.javaRefer().text, view, value).also {
                        it.function.declarationFile = source; accessorSignature(it.function, field, true)
                    } else if (syntax.curlBlock() == null && syntax.expression() == null && syntax.javaRefer() == null) SimpleAccessor() else {
                        val function = Function("get-${value.identifier}", view, syntax.curlBlock()).apply {
                            declarationFile = source; accessorField = value.identifier; returnType = type
                            accessModifier = Member.AccessModifier.PRIVATE
                        }
                        accessorSignature(function, field, true)
                        (syntax.expression() ?: syntax.javaRefer())?.let { accessorExpressions[function] = SourceCompoundIndex.AccessorExpression(value.identifier, true, it) }
                        FunctionAccessor(function)
                    }
                }
                val setter = accessor.setter()?.let { syntax ->
                    if (syntax.javaRefer() != null && !languageReference(syntax.javaRefer())) NativeMutator(
                        syntax.javaRefer().text, view, value, syntax.type()?.let { declared(it) } ?: type,
                        syntax.Identifier()?.canonicalName ?: "value").also {
                        it.function.declarationFile = source; accessorSignature(it.function, field, false)
                    } else if (syntax.curlBlock() == null && syntax.expression() == null && syntax.javaRefer() == null) SimpleMutator() else {
                        val function = Function("set-${value.identifier}", view, syntax.curlBlock()).apply {
                            declarationFile = source; accessorField = value.identifier; accessModifier = Member.AccessModifier.PRIVATE
                            normalParams.add(parameter(this, "value", type, null, false))
                        }
                        accessorSignature(function, field, false)
                        (syntax.expression() ?: syntax.javaRefer())?.let { accessorExpressions[function] = SourceCompoundIndex.AccessorExpression(value.identifier, false, it) }
                        FunctionMutator(function)
                    }
                }
                Property(value.identifier, getter, setter)
            } ?: Property.buildSimpleProperty(value)
            view.scope.putProperty(value.identifier, property.apply { declaredParentTemplate = view; accessModifier = access; isStatic = value.isStatic }, true)
        }
        member.templateFunctionDeclaration()?.let { site ->
            val part = site.functionDeclarationPart()
            val function = if (part.functionParams().readOnlyParams() != null)
                GenericFunction(part.Identifier().canonicalName, view, site.curlBlock() ?: fail("Generic abstract member requires a source body adapter"))
            else Function(part.Identifier().canonicalName, view, site.curlBlock())
            function.declarationFile = source; function.scope.parent.add(source.field); function.accessModifier = access
            function.sourceDeclarationContext = part
            signatures[function] = FunctionSourceSignature(part.functionParams(), part.functionReturnType())
            function.isAbstract = site.ABSTRACT() != null; function.isOverride = site.OVERRIDE() != null
            part.functionParams().readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter().orEmpty().forEach { syntax ->
                val type = syntax.type()?.let { declared(it, function) } ?: MCFPPConcreteType.Type
                val formal = parameter(function, syntax.Identifier().canonicalName, type, syntax.expression(), true)
                (function as Generic<*>).readOnlyParams.add(formal)
                if (type == MCFPPConcreteType.Type) function.scope.putType(formal.identifier, MCFPPGenericParamType(formal.identifier, arrayListOf()))
            }
            part.functionParams().normalParams().parameterList()?.parameter().orEmpty().forEach { syntax ->
                function.normalParams.add(parameter(function, syntax.Identifier().canonicalName, declared(syntax.type(), function), syntax.expression(), false).bindResourceKind(syntax))
            }
            val predicate = part.typePredicate()
            if (predicate == null)
                function.returnType = part.functionReturnType()?.type()?.let { declared(it, function) } ?: MCFPPPrivateType.Void
            else {
                val name = predicate.Identifier().canonicalName
                val index = function.normalParams.indexOfFirst { it.identifier == name }
                if (index < 0) fail("Type predicate subject '$name' must name an ordinary parameter")
                function.returnType = MCFPPBaseType.Bool
                function.typePredicate = FunctionTypePredicate(index, declared(predicate.type(), function))
            }
            view.scope.addFunction(function, true)
        }
        member.templateConstructorDeclaration()?.let { site ->
            val function = DataTemplateConstructor(view, site.curlBlock()).apply { declarationFile = source; accessModifier = access; scope.parent.add(source.field); sourceDeclarationContext = site }
            site.normalParams()?.parameterList()?.parameter().orEmpty().forEach { syntax ->
                function.normalParams.add(parameter(function, syntax.Identifier().canonicalName, declared(syntax.type(), function), syntax.expression(), false).bindResourceKind(syntax))
            }
            view.constructors.add(function)
        }
        member.templateFactoryDeclaration()?.let { site ->
            val function = TemplateFactory(view, site.curlBlock()).apply {
                declarationFile = source
                accessModifier = access
                scope.parent.add(source.field)
                sourceDeclarationContext = site
            }
            signatures[function] = FunctionSourceSignature(object : P.FunctionParamsContext(null, -1) {
                override fun normalParams() = site.normalParams()
            }, null)
            site.normalParams().parameterList()?.parameter().orEmpty().forEach { syntax ->
                function.normalParams.add(parameter(function, syntax.Identifier().canonicalName, declared(syntax.type(), function), syntax.expression(), false).bindResourceKind(syntax))
            }
            view.scope.addFunction(function, true)
        }
        member.operationOverrideDeclaration()?.let { site ->
            val function = if (site.functionParams().readOnlyParams() != null) GenericFunction("__operator_$ordinal", view, site.curlBlock())
                else Function("__operator_$ordinal", view, site.curlBlock())
            function.declarationFile = source; function.accessModifier = access; function.scope.parent.add(source.field)
            function.sourceDeclarationContext = site
            signatures[function] = FunctionSourceSignature(site.functionParams(), site.functionReturnType())
            site.functionParams().readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter().orEmpty().forEach { syntax ->
                val type = syntax.type()?.let { declared(it, function) } ?: MCFPPConcreteType.Type
                val formal = parameter(function, syntax.Identifier().canonicalName, type, syntax.expression(), true)
                (function as Generic<*>).readOnlyParams.add(formal)
                if (type == MCFPPConcreteType.Type) function.scope.putType(formal.identifier, MCFPPGenericParamType(formal.identifier, arrayListOf()))
            }
            site.functionParams().normalParams().parameterList()?.parameter().orEmpty().forEach { syntax ->
                function.normalParams.add(parameter(function, syntax.Identifier().canonicalName, declared(syntax.type(), function), syntax.expression(), false).bindResourceKind(syntax))
            }
            if (function.normalParams.size > 1) fail("An operator has more than one explicit operand")
            function.returnType = site.functionReturnType()?.type()?.let { declared(it, function) } ?: MCFPPPrivateType.Void
            require(view.scope.addOperator(site.supportOperator().text, function.normalParams.singleOrNull()?.type, function, false))
        }
        if (member.nativeOperationOverrideDeclaration() != null) fail("Native generic operations require portable native bindings")
    }
    return view
}
