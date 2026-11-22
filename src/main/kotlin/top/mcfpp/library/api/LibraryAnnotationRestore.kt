package top.mcfpp.library.api

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.core.lang.Var
import top.mcfpp.library.compiler.*
import top.mcfpp.library.format.*
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import top.mcfpp.model.compound.*
import top.mcfpp.model.function.*
import top.mcfpp.model.function.Function
import top.mcfpp.type.*
import java.util.IdentityHashMap

internal fun ImportedUnit.phase(value: Annotation): AnnotationPhase? {
    val phase = annotationPhases[value] ?: return null
    if (phase == AnnotationPhase.PENDING && compounds.boundValues().values.filterIsInstance<DataTemplate>().any { template ->
        template !is GenericDataTemplate && template.hasCompletedDeclaration && template.annotations.any { it === value } &&
            template.pendingDeclarationAnnotations.none { it === value }
    }) return AnnotationPhase.COMPLETED
    return phase
}

internal fun ImportedUnit.completeAnnotation(annotation: Annotation) {
    val visited = java.util.Collections.newSetFromMap(IdentityHashMap<Annotation, Boolean>())
    fun visit(value: Annotation) {
        if (visited.add(value)) { annotationPhases[value] = AnnotationPhase.COMPLETED; value.parents.forEach(::visit) }
    }
    visit(annotation)
}

internal fun ImportedUnit.restoreAnnotations() {
    val bindings = object : AnnotationRestoreBindings {
        override fun provider(reference: DeclarationReference): AnnotationProviderBinding {
            val (unit, id) = session.resolve(this@restoreAnnotations, reference)
            return (unit.model.declarations.declaration(id) as AnnotationProviderDeclaration).binding
        }
        override fun constant(reference: ConstantRef) = types.constant(reference)
        override fun type(reference: TypeRef) = types.type(reference)
        override fun declaration(reference: DeclarationReference): Any {
            val (unit, id) = session.resolve(this@restoreAnnotations, reference)
            return unit.boundValue(id)
        }
    }
    restoredAnnotations = lazyPlan?.let { plan ->
        requireNotNull(session.nativeDirectory).restoreAnnotationsLazily(model.annotations, model.stateCells, bindings, plan.cellHints)
    } ?: (session.nativeDirectory?.restoreAnnotations(model.annotations, model.stateCells, bindings)
        ?: session.codecs.restore(model.annotations, model.stateCells, bindings))
    restoredAnnotations.onLoaded = { id, value ->
        annotationIds[value] = id; annotationPhases[value] = model.annotations[(id.value - 1).toInt()].phase
    }
    if (lazyPlan == null) model.annotations.forEachIndexed { index, record ->
        val value = restoredAnnotations.annotation(AnnotationId(index + 1L))
        annotationIds[value] = AnnotationId(index + 1L); annotationPhases[value] = record.phase
    }
    annotationCloner = SessionAnnotationCloner(session.codecs) { value -> phase(value) ?: restoredAnnotations.phase(value) }
    annotationsReady = true
    compounds.boundValues().forEach { (id, value) ->
        if ((value as? DataTemplate)?.hasDeferredLibraryMembers != true) attachAnnotations(id, value)
    }
    materialized.values.toList().forEach { it.attachAnnotations() }
}

internal fun ImportedUnit.attachAnnotations(id: DeclarationId, value: Any) {
        val record = model.declarations.declaration(id)
        val annotations = record.common.annotations.map(restoredAnnotations::annotation)
        when (value) {
            is GenericDataTemplate -> {
                value.annotations.clear()
                value.pendingDeclarationAnnotations.clear()
                value.pendingDeclarationAnnotations.addAll(annotations.filter { annotationPhases[it] == AnnotationPhase.PENDING })
                value.recordDeclarationAnnotations(annotations)
            }
            is DataTemplate -> {
                value.annotations.clear(); value.annotations.addAll(annotations)
                value.pendingDeclarationAnnotations.addAll(annotations.filter { annotationPhases[it] == AnnotationPhase.PENDING })
            }
            is Function -> { value.annotations.clear(); value.annotations.addAll(annotations) }
            is Var<*> -> { value.annotations.clear(); value.annotations.addAll(annotations) }
            is FunctionParam -> value.function.scope.getVar(value.identifier)?.let { it.annotations.clear(); it.annotations.addAll(annotations) }
        }
        if (value !is DataTemplate) annotations.filter { annotationPhases[it] == AnnotationPhase.PENDING }.forEach { annotation ->
            pendingAnnotations += {
                when (value) {
                    is Function -> annotation.on(value)
                    is Var<*> -> annotation.on(value)
                    is FunctionParam -> value.function.scope.getVar(value.identifier)?.let(annotation::on)
                }
                completeAnnotation(annotation)
            }
        }
        // Restoring a closed value already seeds its callable-target evidence. Ordinary
        // field declarations have no payload to bind: ensure() would eagerly allocate
        // storage for thousands of unused standard-library fields during import.
        if (value is Var<*> && value.storageBinding?.data?.callableTargets?.isNotEmpty() == true)
            StorageAccess.bindFunctionTargets(value, session.functionTargets)
}

internal fun ImportedUnit.applyPendingAnnotations() {
    while (pendingAnnotations.isNotEmpty()) {
        val batch = pendingAnnotations.toList(); pendingAnnotations.clear()
        batch.forEach { it() }
    }
    compounds.boundValues().values.filterIsInstance<DataTemplate>().forEach { template ->
        if (!template.hasDeferredLibraryMembers) top.mcfpp.Project.registerTemplateContract(template)
    }
}
