package top.mcfpp.model.function

import top.mcfpp.Project
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.antlr.MCFPPImVisitor
import top.mcfpp.antlr.mcfppParser.StatementExpressionContext
import top.mcfpp.antlr.mcfppParser.CurlBlockContext
import top.mcfpp.command.*
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.*
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.ObjectCompoundData
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

internal fun Function.prepareFunctionReceiver(target: Function, boundReceiver: DataTemplateObject?) {
    val template = owner as? DataTemplate ?: return
    if (isEntityMember) {
        val changesReceiver = top.mcfpp.backend.UUIDOrigin.enabled && reassignsThis(target.bodyContext() ?: bodyContext())
        val receiver = top.mcfpp.core.lang.entity.EntityRefVar.receiver(MCFPPEntityRefType(template.getType()), changesReceiver)
        target.scope.putVar("this", receiver, true)
        return
    }
    if (isStatic || template is ObjectCompoundData) {
        if (template is ObjectCompoundData) template.scope.allVars.forEach { field ->
            val fieldOwner = field.declaredParentTemplate as? ObjectCompoundData
            if (fieldOwner != null && field.isStatic) {
                field.nbtPath = fieldOwner.nbtPath.fieldIndex(field.identifier)
                top.mcfpp.analysis.StorageAccess.bindStaticField(field)
            }
        }
        target.accessorField?.let { name ->
            template.scope.getVar(name)?.let { field ->
                top.mcfpp.analysis.StorageAccess.bindStaticField(field)
                target.scope.putVar("field", field, true)
            }
        }
        return
    }
    val receiver = boundReceiver ?: incomingReceiver(target, template)
    target.scope.putVar("this", receiver, true)
    if (receiver is DataTemplateObject && (boundReceiver != null || this is DataTemplateConstructor ||
            !StorageAccess.hasRuntimeRepresentation(receiver)))
        target.constructedReceiver = receiver
    target.accessorField?.let { name ->
        receiver.getMemberVar(name, Member.AccessModifier.PRIVATE).candidate?.let { selected ->
            val field = if (selected is top.mcfpp.core.lang.PropertyVar) selected.field else selected
            target.scope.putVar("field", field, true)
        }
    }
}

private fun reassignsThis(node: org.antlr.v4.runtime.tree.ParseTree?): Boolean {
    if (node == null) return false
    if (node is StatementExpressionContext && node.varWithSelector()?.text == "this") return true
    return (0 until node.childCount).any { reassignsThis(node.getChild(it)) }
}

internal fun Function.incomingReceiver(target: Function, template: DataTemplate,
                             declaration: top.mcfpp.analysis.Symbol? = null): Var<*> =
    FunctionParam(template.getType(), "this", target).buildVar().apply {
        nbtPath = NBTPath.stack.intIndex(0).memberIndex("this")
        storageBinding = null
        if (declaration != null) symbol = declaration
        if (this@incomingReceiver is DataTemplateConstructor)
            top.mcfpp.analysis.StorageAccess.initializeTemplateReceiver(this as DataTemplateObject)
        else top.mcfpp.analysis.StorageAccess.bindIncomingParameter(this)
    }

internal fun Function.compileFunctionBody(
    target: Function,
    context: CurlBlockContext?,
    preparation: ((Function) -> Unit)?,
    prepare: (Function) -> Unit,
    exits: (Function) -> MutableList<Map<top.mcfpp.analysis.StoredData, top.mcfpp.analysis.FlowFacts>>,
) {
    if (target.bodyCompiled || target.bodyBeingCompiled) return
    if (target === this && this is Generic<*>) return
    if (target.needsActualBinding() || !target.actualCallBody && SpecializationPolicy.needsStaticErasedBindings(target)) return
    val bodyContext = if (target.bodyHandle != null) target.bodyContext()
        else if (bodyHandle != null) this.bodyContext() else context
    val compile = {
        val globals = if (this is DataTemplateConstructor || target.initializesReceiver) emptyList()
            // Compiler-only globals are tracked at compilation; there is no runtime
            // producer whose value could change between emitted function invocations.
            else top.mcfpp.analysis.StorageAccess.callGlobals().filter {
                top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(it)
            }
        val savedGlobals = top.mcfpp.analysis.StorageAccess.flowSnapshot(globals)
        top.mcfpp.analysis.StorageAccess.invalidateMutableGlobals(globals)
        try {
        target.runInFunction {
            if (target.returnType != MCFPPPrivateType.Void) {
                target.returnVar.nbtPath = NBTPath.stack.intIndex(0).memberIndex("return")
                top.mcfpp.analysis.StorageAccess.declareReturnSlot(target.returnVar)
            }
            top.mcfpp.analysis.EffectAnalysis.withActualEffects(target, this@compileFunctionBody is DataTemplateConstructor) {
                top.mcfpp.core.lang.context.ContextParameters.inFunction(target) {
                top.mcfpp.core.lang.context.ContextParameters.withoutExplicit {
                MCFPPImVisitor().compileFunctionBody(bodyContext, afterParameters = {
                    (this@compileFunctionBody.scope as? top.mcfpp.analysis.lambda.LambdaCaptureScope)?.takeIf { target !== this@compileFunctionBody }?.bindAliases(target)
                }) {
                    if (preparation == null) prepare(target) else preparation(target)
                }
                }
                }
                if (target.returnType != MCFPPPrivateType.Void && target.typedIR == null) {
                    if (!target.hasReturnStatement && !target.isEnded) exits(target).add(
                        top.mcfpp.analysis.StorageAccess.flowSnapshot(
                            top.mcfpp.analysis.StorageAccess.visibleValues(target.scope) + target.returnVar))
                    if (!top.mcfpp.analysis.StorageAccess.finishReturns(target.returnVar, exits(target)))
                        LogProcessor.error("Function '$identifier' does not produce a value on every reachable exit")
                    else target.hasReturnStatement = true
                }
            }
        }
        } finally { top.mcfpp.analysis.StorageAccess.restoreFlow(savedGlobals) }
    }
    val file = restoreDeclarationEnvironment()
    if (file == null) compile() else file.withDeclarationContext(compile)
}

internal fun Function.emitParentConstructorStage(
    owner: DataTemplate,
    declaration: DataTemplateConstructor?,
    receiver: DataTemplateObject,
    initialize: (Function, DataTemplateObject) -> Unit,
    setReceiver: (Function, DataTemplateObject) -> Unit,
    compileStage: (Function, CurlBlockContext?, (Function, DataTemplateObject) -> Unit) -> Unit,
    invokeStage: (Function, List<Var<*>>) -> Unit,
): Boolean {
    val errors = Project.errorCount
    val arguments = declaration?.completeDefaultValue(linkedMapOf(), receiver) ?: linkedMapOf()
    if (Project.errorCount != errors || arguments.values.any { it.isError }) return false
    var name: String
    do { name = TempPool.getFunctionIdentify("_constructor_stage_") }
    while (owner.scope.getFunctionCandidates(name).isNotEmpty())
    val body = Function(name, owner, declaration?.ast)
    body.bodyHandle = declaration?.bodyHandle
    body.actualCallBody = true
    body.initializesReceiver = true
    body.declarationFile = declaration?.declarationFile ?: owner.declarationFile
    body.declarationEnvironment = declaration?.declarationEnvironment ?: owner.declarationEnvironment
    val shared = top.mcfpp.analysis.StorageAccess.callerValue(receiver) as DataTemplateObject
    setReceiver(body, shared)
    body.normalParams = ArrayList(declaration?.normalParams.orEmpty().map { original ->
        FunctionParam(original.type, original.identifier, body, original.hasDefault, original.isReadOnly, original.nullable).apply {
            resourceKind = original.resourceKind
            defaultValue = original.defaultValue
            defaultTypes = original.defaultTypes
            defaultContext = original.defaultContext
            defaultBodyHandle = original.defaultBodyHandle
            typeName = original.typeName
        }
    })
    for (parameter in body.normalParams) {
        val incoming = arguments.getValue(parameter.identifier)
        val value = if (parameter.type.hasRuntimeRepresentation &&
            top.mcfpp.analysis.StorageAccess.hasRuntimeRepresentation(incoming)) parameter.buildVar()
        else body.runInFunction {
            top.mcfpp.analysis.StorageAccess.capturePayload(parameter.type, incoming, parameter.identifier,
                sourceFrameOffset = 1, targetFrame = 0)
        } ?: run {
            LogProcessor.error("Cannot bind parent constructor parameter '${parameter.identifier}' in ${owner.namespaceID}")
            return false
        }
        body.scope.putVar(parameter.identifier, value, true)
    }
    recordCall(body)
    owner.scope.addFunction(body, false)
    compileStage(body, declaration?.ast, initialize)
    if (Project.errorCount != errors) return false
    top.mcfpp.analysis.EffectAnalysis.recordCall(body, receiver)
    // Ordinary argument/frame handling only: there is no receiver copy, initialization,
    // constructor guard, or traversal of the ancestor plan in this call.
    invokeStage(body, arguments.values.toList())
    return Project.errorCount == errors
}

internal fun <T> Function.inFieldInitializerScope(
    template: DataTemplate,
    block: () -> T,
    accessOwner: kotlin.reflect.KMutableProperty0<CompoundData?>,
    accessActive: kotlin.reflect.KMutableProperty0<Boolean>,
): T {
    val previousScope = scope
    val previousOwner = accessOwner.get()
    val previousActive = accessActive.get()
    scope = top.mcfpp.model.scope.FunctionScope(template.scope).apply {
        for (parameter in normalParams) previousScope.getVar(parameter.identifier)?.let {
            putVar(parameter.identifier, it, true)
        }
        previousScope.getVar("this")?.let { putVar("this", it, true) }
    }
    accessOwner.set(template)
    accessActive.set(true)
    try {
        val file = template.restoreDeclarationEnvironment()
        return if (file == null) block() else file.withDeclarationContext(block)
    } finally {
        scope = previousScope
        accessOwner.set(previousOwner)
        accessActive.set(previousActive)
    }
}
