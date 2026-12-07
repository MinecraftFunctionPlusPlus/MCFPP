package top.mcfpp.model.compound

import top.mcfpp.model.scope.FieldCandidate
import top.mcfpp.model.scope.InheritedFields
import top.mcfpp.model.scope.FieldOrigin
import top.mcfpp.Project
import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.function.ParameterMatcher
import top.mcfpp.model.property.FunctionAccessor
import top.mcfpp.model.property.FunctionMutator
import top.mcfpp.model.property.NativeAccessor
import top.mcfpp.model.property.NativeMutator
import top.mcfpp.model.property.Property
import top.mcfpp.model.property.SimpleAccessor
import top.mcfpp.model.property.SimpleMutator
import top.mcfpp.model.scope.CompoundDataScope
import top.mcfpp.type.TypeId
import top.mcfpp.type.MCFPPNeverType
import top.mcfpp.type.TypeCompositions
import top.mcfpp.util.LogProcessor
import top.mcfpp.model.compound.DataTemplate.CompletedInheritedField

internal class InheritedFieldRestoreFailure(message: String) : RuntimeException(message)

internal fun copyInheritedProperty(property: Property, resolve: (Function) -> Function): Property {
    val accessor = when (val original = property.accessor) {
        null -> null
        is SimpleAccessor -> SimpleAccessor()
        is FunctionAccessor -> FunctionAccessor(resolve(original.function))
        is NativeAccessor -> NativeAccessor(
            resolve(original.function) as? NativeFunction
                ?: throw InheritedFieldRestoreFailure("native getter resolved to an ordinary function")
        )
        else -> throw InheritedFieldRestoreFailure("unsupported getter ${original.javaClass.name}")
    }
    val mutator = when (val original = property.mutator) {
        null -> null
        is SimpleMutator -> SimpleMutator()
        is FunctionMutator -> FunctionMutator(resolve(original.function))
        is NativeMutator -> NativeMutator(
            resolve(original.function) as? NativeFunction
                ?: throw InheritedFieldRestoreFailure("native setter resolved to an ordinary function")
        )
        else -> throw InheritedFieldRestoreFailure("unsupported setter ${original.javaClass.name}")
    }
    return Property(property.identifier, accessor, mutator).also {
        it.parent = property.parent
        it.declaredParentTemplate = property.declaredParentTemplate
        it.accessModifier = property.accessModifier
        it.isStatic = property.isStatic
        it.isFinal = property.isFinal
        it.isInherited = property.isInherited
    }
}

internal class TemplateFieldLayout(
    private val template: DataTemplate,
    private val fieldLayoutDiagnostics: MutableSet<String>,
    private val inheritedAccessorBindings: Map<String, (Function) -> Function>,
) {
    private val flattenedParents = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CompoundData, Boolean>())
    private val inheritedFieldRequirements = linkedMapOf<String, List<FieldOrigin>>()
    private val inheritedLayoutFields = hashSetOf<String>()
    private val restoredInheritedFieldEffects = linkedMapOf<String, CompletedInheritedField>()
    private val appliedInheritedFieldEffects = hashSetOf<String>()

    /** Capture effective inherited metadata without turning its field into a local declaration. */
    fun completedInheritedFields(): List<CompletedInheritedField> = with(template) {
        inheritedLayoutFields.sorted().mapNotNull { name ->
            val origin = scope.fieldOrigins[name]?.minByOrNull { it.owner.inheritanceIdentity.toString() } ?: return@mapNotNull null
            val field = scope.getVar(name) ?: return@mapNotNull null
            try {
                CompletedInheritedField(origin.owner.inheritanceIdentity, field, scope.getProperty(name))
            } catch (failure: InheritedFieldRestoreFailure) {
                fieldLayoutError("Cannot capture inherited field '$name' in $namespaceID: ${failure.message}")
                null
            }
        }
    }

    /** Register detached, already-completed effects; layout will validate their canonical slots. */
    fun restoreInheritedFields(fields: List<CompletedInheritedField>): Unit = with(template) {
        for (effect in fields) {
            val name = effect.field.identifier
            try {
                restoredInheritedFieldEffects[name] = effect.detached()
                appliedInheritedFieldEffects.remove(name)
            } catch (failure: InheritedFieldRestoreFailure) {
                fieldLayoutError("Cannot restore inherited field '$name' in $namespaceID: ${failure.message}")
            }
        }
    }

    private fun restoredPropertyFunction(name: String, source: Function): Function = with(template) {
        val bound = inheritedAccessorBindings[name]?.invoke(source) ?: source
        val ownerId = bound.owner?.inheritanceIdentity
            ?: throw InheritedFieldRestoreFailure("accessor '${source.identifier}' has no declaration owner")
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CompoundData, Boolean>())
        val pending = ArrayDeque<CompoundData>()
        val owners = arrayListOf<CompoundData>()
        pending.add(this)
        while (pending.isNotEmpty()) {
            val owner = pending.removeFirst()
            if (!visited.add(owner)) continue
            if (owner.inheritanceIdentity == ownerId) owners.add(owner)
            pending.addAll(owner.parent)
        }
        // Normal layout has already canonicalized a same-origin diamond. Use its actual
        // declaration owner rather than treating equivalent bound model copies as a conflict.
        val slotOwner = scope.fieldOrigins[name]?.firstOrNull { it.owner.inheritanceIdentity == ownerId }?.owner?.takeIf {
            it.inheritanceIdentity == ownerId && it in owners
        }
        val owner = slotOwner ?: owners.singleOrNull() ?: throw InheritedFieldRestoreFailure(
            "accessor '${source.identifier}' has no unique receiving declaration owner $ownerId"
        )
        val propertyDeclarations = buildList {
            owner.scope.getProperty(name)?.let { property ->
                when (val accessor = property.accessor) {
                    is FunctionAccessor -> add(accessor.function)
                    is NativeAccessor -> add(accessor.function)
                    else -> Unit
                }
                when (val mutator = property.mutator) {
                    is FunctionMutator -> add(mutator.function)
                    is NativeMutator -> add(mutator.function)
                    else -> Unit
                }
            }
        }
        val declarations = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Function, Boolean>())
        declarations.addAll(owner.scope.functions.values.flatten())
        declarations.addAll(propertyDeclarations)
        return declarations.filter { candidate ->
            candidate.owner === owner &&
                candidate.returnType.typeId == bound.returnType.typeId &&
                candidate.isStatic == bound.isStatic &&
                if (bound is NativeFunction) {
                    candidate is NativeFunction &&
                        candidate.javaMethod == bound.javaMethod &&
                        candidate.caller.typeId == bound.caller.typeId &&
                        (ParameterMatcher.sameSignature(bound, candidate) ||
                            candidate in propertyDeclarations && ParameterMatcher.sameParameterTypes(bound, candidate))
                } else candidate !is NativeFunction && ParameterMatcher.sameSignature(bound, candidate)
        }.singleOrNull() ?: throw InheritedFieldRestoreFailure(
            "accessor '${source.identifier}' has no unique receiving declaration in $ownerId"
        )
    }

    private fun applyRestoredInheritedFields(): Unit = with(template) {
        for ((name, effect) in restoredInheritedFieldEffects) {
            if (name in appliedInheritedFieldEffects) continue
            // A genuine local declaration, including one still awaiting inference, always wins.
            if (name in deferredFields || scope.getVar(name)?.declaredParentTemplate === this) continue
            val origins = scope.fieldOrigins[name].orEmpty()
            val origin = origins.minByOrNull { it.owner.inheritanceIdentity.toString() }
            val field = scope.getVar(name)
            // The saved slot is final; source-style parent merging can still carry a
            // provisional composition until the outer declaration barrier normalizes it.
            if (field != null && (TypeCompositions.hasDeferredComposition(field.type) ||
                TypeCompositions.hasDeferredComposition(effect.field.type))) continue
            appliedInheritedFieldEffects.add(name)
            if (name !in inheritedLayoutFields || origin == null || field == null) {
                fieldLayoutError("Cannot restore inherited field '$name' in $namespaceID: no unique inherited slot")
                continue
            }
            if (origin.owner.inheritanceIdentity != effect.origin) {
                fieldLayoutError("Cannot restore inherited field '$name' in $namespaceID: origin ${effect.origin} differs from ${origin.owner.inheritanceIdentity}")
                continue
            }
            val saved = FieldOrigin(origin.owner, effect.field, effect.property)
            val differences = FieldOrigin(origin.owner, field, scope.getProperty(name)).differences(saved)
            if (differences.isNotEmpty()) {
                fieldLayoutError("Cannot restore inherited field '$name' in $namespaceID from ${effect.origin}: incompatible ${differences.joinToString()}")
                continue
            }
            val property = try {
                effect.property?.let { saved ->
                    CompletedInheritedField.copyProperty(saved) { restoredPropertyFunction(name, it) }
                }
            } catch (failure: InheritedFieldRestoreFailure) {
                fieldLayoutError("Cannot restore inherited field '$name' in $namespaceID: ${failure.message}")
                continue
            }
            Property.copyFieldMetadata(effect.field, field)
            field.declaredParentTemplate = origin.owner as? DataTemplate
            property?.also {
                it.parent = null
                it.declaredParentTemplate = origin.owner as? DataTemplate
                it.isInherited = true
            }
            if (property == null) scope.removeProperty(name) else scope.putProperty(name, property, true)
            if (origins.size == 1) scope.fieldOrigins[name] = listOf(FieldOrigin(origin.owner, field, property))
        }
    }

    private fun fieldLayoutError(message: String) {
        if (fieldLayoutDiagnostics.add(message)) LogProcessor.error(message)
    }

    private fun fieldOwnerLabel(owner: CompoundData): String = owner.inheritanceIdentity.let { identity ->
        val source = (owner as? CompiledGenericDataTemplate)?.originTemplate ?: owner
        if (identity is TypeId.Opaque || identity is TypeId.Specialized && identity.constructor is TypeId.Opaque)
            "$identity (namespace=${source.namespace}, name=${source.identifier})"
        else identity.toString()
    }

    private fun validateLocalField(local: Var<*>, origins: List<FieldOrigin>): Unit = with(template) {
        val declaration = FieldOrigin(this, local, scope.getProperty(local.identifier))
        for (origin in origins) {
            val differences = buildList {
                if (origin.isStatic != declaration.isStatic) add("static")
                if (origin.isConst != declaration.isConst) add("var/const")
                if (declaration.access > origin.access) add("access")
                if (origin.isFinal) add("final")
            }
            if (differences.isNotEmpty()) fieldLayoutError(
                "Incompatible inherited field '${local.identifier}' in $namespaceID: " +
                    "${fieldOwnerLabel(origin.owner)} -> ${fieldOwnerLabel(this)} (${differences.joinToString()})"
            )
        }
        val fieldTypes = origins.map { it.type } + declaration.type
        val type = if (fieldTypes.any(TypeCompositions::hasDeferredComposition) ||
            Project.shouldDeferTypeCompositions && fieldTypes.any(TypeCompositions::hasUncompletedNominal))
            TypeCompositions.deferIntersection(fieldTypes)
        else TypeCompositions.intersection(fieldTypes)
        val optional = local.nullable && origins.all { it.nullable }
        if (type.typeId == MCFPPNeverType.typeId && !optional) fieldLayoutError(
            "Incompatible inherited field '${local.identifier}' in $namespaceID: required field type is never " +
                "(${(origins.map { it.type.typeName } + declaration.type.typeName).sorted().joinToString(" & ")})"
        )
        local.type = type
        local.nullable = optional
    }

    /** Publish field adapters only after every nominal operand has its completed declaration view. */
    fun normalizeDeclarationFieldTypes(): Unit = with(template) {
        val deferredFields = scope.allVars.filter { TypeCompositions.hasDeferredComposition(it.type) }
            .mapTo(hashSetOf()) { it.identifier }
        val normalized = java.util.IdentityHashMap<Var<*>, Var<*>>()
        fun normalize(field: Var<*>): Var<*> = normalized.getOrPut(field) {
            val type = TypeCompositions.normalizeResolved(field.type)
            if (type === field.type) field else type.buildUnConcrete(field.identifier).also { replacement ->
                Property.copyFieldMetadata(field, replacement)
                replacement.type = type
                replacement.symbol = field.symbol?.copy(declaredType = type.typeId)
                replacement.storageBinding = field.storageBinding
                replacement.storageReadVersion = field.storageReadVersion
                val constant = field.declarationConstant
                if (constant != null) {
                    val closed = if (constant is top.mcfpp.analysis.CompilerValue.Typed)
                        top.mcfpp.analysis.CompilerValue.Typed(type.typeId, constant.payload) else constant
                    top.mcfpp.analysis.ConstantBinding.bindDeclaration(replacement, closed, mapOf(type.typeId to type))
                }
            }
        }
        scope.allVars.toList().forEach { field ->
            val replacement = normalize(field)
            if (replacement !== field) scope.putVar(field.identifier, replacement, true)
        }
        scope.fieldOrigins.replaceAll { _, origins ->
            origins.map { origin -> origin.copy(field = normalize(origin.field)) }
        }
        inheritedFieldRequirements.replaceAll { _, origins ->
            origins.map { origin -> origin.copy(field = normalize(origin.field)) }
        }
        restoredInheritedFieldEffects.replaceAll { _, effect ->
            val field = normalize(effect.field)
            if (field === effect.field) effect else CompletedInheritedField(effect.origin, field, effect.property)
        }
        applyRestoredInheritedFields()
        for (name in inheritedFieldRequirements.keys.intersect(deferredFields)) {
            val field = scope.getVar(name) ?: continue
            if (field.type === MCFPPNeverType && !field.nullable) fieldLayoutError(
                "Incompatible inherited field '$name' in $namespaceID: required field type is never"
            )
        }
    }

    /** An unresolved ancestor cannot supply a canonical inherited slot or its saved effects. */
    private fun hasPendingLayoutParents(): Boolean = with(template) {
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CompoundData, Boolean>())
        val pending = ArrayDeque<CompoundData>()
        pending.add(this)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!visited.add(current)) continue
            if (current is DataTemplate && current.hasPendingParentTypes) return true
            pending.addAll(current.parent)
        }
        return false
    }

    fun flatExtends(): CompoundData = with(template) {
        scope.ensureMembers()
        // Namespace resolution may visit restored declarations before all includes are bound.
        // Keep both layout bookkeeping and the once-only effect markers untouched until then.
        if (hasPendingLayoutParents()) return@with this
        if (parent.all { it in flattenedParents }) {
            applyRestoredInheritedFields()
            return@with this
        }
        flattenedParents.addAll(parent)
        if (restoredFlattenedFields) {
            applyRestoredInheritedFields()
            return@with this
        }
        // Rebuild when a declaration header gained parents after an earlier completion pass.
        for (name in inheritedLayoutFields) {
            scope.removeVar(name)
            scope.removeProperty(name)
        }
        inheritedLayoutFields.clear()
        appliedInheritedFieldEffects.clear()
        inheritedFieldRequirements.clear()
        scope.fieldOrigins.clear()
        val candidates = linkedMapOf<String, MutableList<FieldOrigin>>()
        for (compoundData in parent.sortedBy { it.inheritanceIdentity.toString() }) {
            val readonlyNames = (compoundData as? CompiledGenericDataTemplate)?.originTemplate
                ?.readOnlyParams?.map { it.identifier }.orEmpty()
            val names = compoundData.scope.allVars.map { it.identifier } + compoundData.scope.fieldOrigins.keys
            for (name in names.distinct().sorted()) {
                if (name in readonlyNames) continue
                val field = compoundData.scope.getVar(name)
                val savedOrigins = compoundData.scope.fieldOrigins[name]
                // Carry declaration identity through a diamond, but copy the direct parent's
                // effective declaration so effects already applied in that parent survive.
                val origins = savedOrigins?.map { origin ->
                    if (savedOrigins.size == 1 && field != null)
                        FieldOrigin(origin.owner, field, compoundData.scope.getProperty(name))
                    else origin
                } ?: field?.let {
                    listOf(
                        FieldOrigin(
                            it.declaredParentTemplate ?: compoundData,
                            it,
                            compoundData.scope.getProperty(name)
                        )
                    )
                }.orEmpty()
                candidates.getOrPut(name) { arrayListOf() }.addAll(origins)
            }
        }
        for ((name, paths) in candidates.toSortedMap()) {
            val merge = InheritedFields.merge(
                paths.map { origin ->
                    FieldCandidate(
                        origin.owner.inheritanceIdentity,
                        InheritedFields.ancestors(origin.owner),
                        origin.contract,
                        origin
                    )
                },
                { it.type }
            )
            val origins = merge.origins.map { it.value }
            inheritedFieldRequirements[name] = origins
            val conflicts = merge.conflicts
            val labels = origins.joinToString { fieldOwnerLabel(it.owner) }
            if (conflicts.isNotEmpty()) fieldLayoutError(
                "Incompatible inherited field '$name' in $namespaceID from $labels (${conflicts.joinToString()})"
            )
            val local = scope.getVar(name)
            if (local != null || name in deferredFields) {
                if (local != null) {
                    validateLocalField(local, origins)
                    scope.fieldOrigins[name] = listOf(FieldOrigin(this, local, scope.getProperty(name)))
                }
                continue
            }
            val effective = merge.effective.map { it.value }
            scope.fieldOrigins[name] = effective
            if (conflicts.isNotEmpty()) continue
            // Choosing an adapter never chooses a contract: its logical type and presence
            // come from the shared intersection above. Prefer an exact adapter when possible.
            val selected = effective.firstOrNull { it.field.type.typeId == merge.type.typeId } ?: effective.first()
            val inheritedProperty = try {
                selected.property?.let { CompletedInheritedField.copyProperty(it) }
            } catch (failure: InheritedFieldRestoreFailure) {
                fieldLayoutError("Cannot inherit field '$name' in $namespaceID: ${failure.message}")
                continue
            }
            val inherited = selected.field.clone()
            // Some adapters' copy constructors retain their shape but default their type
            // to Any. The validated declaration supplies the exact inherited slot type.
            inherited.type = merge.type
            inherited.nullable = merge.nullable
            inherited.accessModifier = origins.minOf { it.access }
            inherited.isFinal = origins.any { it.isFinal }
            inherited.annotations.clear()
            inherited.annotations.addAll(selected.field.annotations)
            scope.putVar(name, inherited)
            inheritedProperty?.let { property ->
                scope.putProperty(
                    name,
                    property.also {
                        it.parent = null
                        it.isInherited = true
                    }
                )
            }
            inheritedLayoutFields.add(name)
        }
        applyRestoredInheritedFields()
        return@with this
    }

    fun validateAddedField(member: Var<*>) {
        val requirements = inheritedFieldRequirements[member.identifier] ?: return
        validateLocalField(member, requirements)
        template.scope.fieldOrigins[member.identifier] = listOf(FieldOrigin(template, member, null))
    }

    fun capture(graph: TemplatePrivateCapture, inheritanceContractDiagnostics: Set<String>) {
        graph.set(flattenedParents, TemplatePrivateCapture.SetRole.PARENTS) { g, value -> g.element(value as CompoundData) }
        graph.stringMap(inheritedFieldRequirements, TemplatePrivateCapture.MapRole.FIELD_REQUIREMENTS) { g, value ->
            g.list(value as List<*>, TemplatePrivateCapture.ListRole.ORIGINS) { nested, item -> nested.origin(item as FieldOrigin) }
        }
        graph.set(inheritedLayoutFields, TemplatePrivateCapture.SetRole.STRINGS) { _, value -> check(value is String) }
        graph.set(fieldLayoutDiagnostics, TemplatePrivateCapture.SetRole.STRINGS) { _, value -> check(value is String) }
        graph.set(inheritanceContractDiagnostics, TemplatePrivateCapture.SetRole.STRINGS) { _, value -> check(value is String) }
        graph.stringMap(restoredInheritedFieldEffects, TemplatePrivateCapture.MapRole.RESTORED_EFFECTS) { g, value ->
            val effect = value as CompletedInheritedField
            g.element(effect)
            g.element(effect.origin)
            g.variable(effect.field)
            effect.property?.let(g::property)
        }
        graph.set(appliedInheritedFieldEffects, TemplatePrivateCapture.SetRole.STRINGS) { _, value -> check(value is String) }
    }
}
