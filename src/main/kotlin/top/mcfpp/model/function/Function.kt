@file:Suppress("LeakingThis")

package top.mcfpp.model.function

import top.mcfpp.library.syntax.canonicalName
import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.analysis.SpecializationKey
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.annotations.InsertCommand
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.antlr.mcfppParser.CurlBlockContext
import top.mcfpp.command.*
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.doc.Document
import top.mcfpp.io.MCFPPFile
import top.mcfpp.io.info.DeclarationEnvironmentInfo
import top.mcfpp.model.scope.FileScope
import top.mcfpp.lib.NamespaceID
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.*
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.ObjectCompoundData
import top.mcfpp.model.scope.FunctionScope
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor

/**
 * 函数声明及其编译结果：参数、作用域、词法环境、调用关系、IR 和生成命令。
 *
 * 分析先建立声明和效果信息，实际函数体按编译阶段生成。pendingBackend 保留延迟生成边界，
 * 使整个模块完成验证后再发布命令。调用约定由优化器决定：标量函数使用记分板寄存器，
 * 可静态定位的函数使用独立存储帧，其余调用使用 NBT stack_frame 保存激活状态。
 *
 * 当前函数上下文通过 runInFunction 管理；参数、返回值和存储读写沿用 StorageAccess。
 * 声明和命令属于可回滚的编译模型，修改时必须保留对应 journal 的身份与恢复约定。
 *
 * @see top.mcfpp.analysis.PrimitiveCompiler
 * @see top.mcfpp.optimization.OptimizationPipeline
 */
open class Function : Member, FieldContainer, WithDocument {

    @Transient
    var declarationFile: MCFPPFile? = MCFPPFile.currFile

    @Transient
    var declarationEnvironment: DeclarationEnvironmentInfo? = null

    /** Author-session signature facts also exist for native heads with no executable B. */
    @Transient
    internal var structuredSignatureBindings: StructuredFunctionSignatures? = null

    /** Original declaration header, including declarations without an executable body. */
    @Transient
    internal var sourceDeclarationContext: ParserRuleContext? = null

    internal var contextParametersPrepared = false
    internal val declaredContextParameters = arrayListOf<FunctionParam>()
    val contextParams: List<FunctionParam> get() {
        top.mcfpp.core.lang.context.ContextParameters.prepare(this)
        return declaredContextParameters
    }
    @Transient internal var boundContextArguments: Map<String, Var<*>> = emptyMap()
    @Transient internal var callbackContextArguments: List<top.mcfpp.core.lang.context.ExecutionContextVar> = emptyList()
    @Transient internal var callbackFrameType: top.mcfpp.core.lang.context.MCFPPExecutionContextType? = null
    @Transient internal var contextRegion: top.mcfpp.optimization.mir.ContextRegionInfo? = null
    @Transient internal var contextGenerated: Boolean = false
    @Transient internal var scoreReadCallback: top.mcfpp.optimization.mir.ScoreReadCallback? = null
    @Transient internal var nbtReadCallback: top.mcfpp.optimization.mir.NbtReadCallback? = null
    @Transient internal var nativeResultSlots: Set<String> = emptySet()

    /** The synthetic collection body only reads the elements it binds for traversal. */
    @Transient internal var isCollectionHelper: Boolean = false

    /** Compiler-generated callable implementation; not an independent source declaration. */
    @Transient
    internal var isDerivedImplementation: Boolean = false

    internal fun restoreDeclarationEnvironment(): MCFPPFile? {
        val file = declarationFile ?: declarationEnvironment?.restore()?.also { declarationFile = it }
        if (file != null) {
            scope.parent.removeAll { it is FileScope }
            scope.parent.add(file.field)
        }
        return file
    }

    /** 函数的返回类型 */
    @Transient private var restoringJournal = false

    internal var typePredicate: FunctionTypePredicate? = null
    var returnType : MCFPPType = MCFPPPrivateType.Void
        set(value) {
            field = value
            if (!restoringJournal) returnVar = buildReturnVar(field)
        }
    /** 函数的返回变量 */
    var returnVar: Var<*> = buildReturnVar(returnType)

    /** 包含所有命令的列表 */
    @Transient
    var commands = CommandList()
    /** 函数的名字 */
    var identifier: String
    /** 函数的标签 */
    val tags: ArrayList<FunctionTag> = ArrayList()
    /** 函数的命名空间。默认为工程文件的明明空间 */
    var namespace: String
    /** 参数列表 */
    var normalParams: ArrayList<FunctionParam>
    /** 函数编译时的缓存 */
    var scope: FunctionScope
    /** 这个函数调用的函数 */
    val child: ArrayList<Function> = ArrayList()
    /** 调用这个函数的函数 */
    val parent: ArrayList<Function> = ArrayList()

    internal fun recordCall(target: Function) {
        if (child.none { it === target }) child.add(target)
        if (target.parent.none { it === this }) target.parent.add(this)
    }
    /** 函数是否被返回。用于break和continue语句。 */
    var isReturned = false
    /** 函数是否因为if语句修改分支而中止。if语句会修改语法树，将if之后的语句移动到if语句的分支内，因此if语句之后的语句都不需要编译了。 */
    var isEnded = false
    /** 是否是抽象函数 */
    var isAbstract = false

    var isEntityMember = false

    /** Associated factories retain template ownership without an implicit receiver. */
    internal var receiverless = false

    override val isStatic: Boolean get() = receiverless || owner is ObjectCompoundData
    /** 函数是否有返回语句 */
    var hasReturnStatement : Boolean = false

    /** 访问修饰符。默认为public */
    override var accessModifier: Member.AccessModifier = Member.AccessModifier.PUBLIC
    /** 所在的复合类型（类/结构体/基本类型）。如果不是成员，则为null */
    var owner : CompoundData? = null
    /** 函数的内部函数 */
    val innerFunction: ArrayList<Function> = ArrayList()

    var excludedArgIndex: HashSet<Byte> = hashSetOf()

    /** 含有缺省参数 */
    protected var hasDefaultValue = false
    internal fun declarationHasDefaultValue(): Boolean = hasDefaultValue
    /** 函数的语法树。当语法树为空的时候，函数会被直接编译而不做编译期常量优化 */
    var ast: CurlBlockContext? = null

    /** Imported bodies keep their author-library/session identity through copies and actual bindings. */
    @Transient var bodyHandle: BodyHandle? = null
    val hasBody: Boolean get() = bodyHandle != null || ast != null
    fun bodyContext(): CurlBlockContext? = bodyHandle?.project()?.context ?: ast

    @Transient var bodyCompiled = false
    @Transient var bodyBeingCompiled = false
    @Transient var runtimeEffect: top.mcfpp.analysis.Effect = top.mcfpp.analysis.Effect.Unknown

    var context: FunctionContext = FunctionContext()

    @Transient var typedIR: top.mcfpp.analysis.TypedIR? = null
    @Transient internal var typedCallTargets: Map<top.mcfpp.analysis.SymbolId, Function> = emptyMap()
    @Transient var optimizedIR: top.mcfpp.analysis.TypedIR? = null
    @Transient internal var backendValid: Boolean? = null
    @Transient var optimizedScalar: Boolean = false
    @Transient var optimizedRegisters: Boolean = false
    @Transient var optimizedStaticFrame: String? = null
    @Transient var optimizationTrace: String = ""
    @Transient internal var mirBody: List<top.mcfpp.optimization.mir.MirStatement>? = null
    @Transient internal var pendingBackend: (() -> Unit)? = null

    @Transient
    val frameExits: MutableList<FrameExit> = ArrayList()

    @Transient
    private val returnExits = arrayListOf<Map<top.mcfpp.analysis.StoredData, top.mcfpp.analysis.FlowFacts>>()

    /** Only compiler-owned fields are saved here; declaration/type/AST graphs have separate owners. */
    internal fun checkpointFunctionState(): () -> Unit = captureFunctionState(
        this::hasDefaultValue, this::rawOwnerType, this::boundReceiver,
        this::declarationAccessOwner, this::declarationAccessActive, returnExits
    ) { restore ->
        restoringJournal = true
        try { restore() } finally { restoringJournal = false }
    }

    internal fun journalPrivateValues(): List<Var<*>> = listOfNotNull(constructedReceiver, boundReceiver) + boundContextArguments.values + callbackContextArguments
    internal fun journalExitStores(): List<top.mcfpp.analysis.StoredData> = returnExits.flatMap { it.keys }

    internal fun finishRuntimeReturns(): Boolean =
        top.mcfpp.analysis.StorageAccess.finishReturns(returnVar, returnExits)

    fun recordFallthroughExit() {
        if (returnType != MCFPPPrivateType.Void) returnExits.add(top.mcfpp.analysis.StorageAccess.flowSnapshot(
            top.mcfpp.analysis.StorageAccess.visibleValues(currFunction.scope) + returnVar))
    }

    data class FrameExit @JvmOverloads constructor(val function: Function, val commandIndex: Int, val fallthrough: Boolean = false)

    @JvmOverloads
    fun registerFrameExit(fallthrough: Boolean = false) = recordFunctionFrameExit(fallthrough)

    val declarationId = top.mcfpp.analysis.SymbolId.fresh()

    open val compiledFunctions: HashMap<top.mcfpp.analysis.SpecializationKey, Function> = HashMap()

    val staticRefValue: HashMap<String, Var<*>> = HashMap()

    override var isFinal: Boolean = false

    @Transient
    override var document: Document = Document()

    val annotations: ArrayList<Annotation> = ArrayList()
    /** 是否是父函数的重写函数 */
    var isOverride : Boolean = false
    /** 重写了哪个父函数 */
    var superFunction: Function? = null

    /** 在什么东西里面 */
    // The legacy setter records a declaration slot independently of the derived getter.
    // A savepoint must preserve that slot even when owner was assigned afterwards.
    private var rawOwnerType: OwnerType = OwnerType.NONE

    internal fun declarationOwnerTypeState(): OwnerType = rawOwnerType

    var ownerType : OwnerType
        get() {
            return when(owner){
                is DataTemplate -> OwnerType.TEMPLATE
                null -> OwnerType.NONE
                else -> OwnerType.BASIC
            }
        }
        set(value) { rawOwnerType = value }

    val identifierWithParamType : String
        get() = signatureIdentifier()

    /**
     * 获取这个函数的命名空间id，即xxx:xxx形式。可以用于命令
     * @return 函数的命名空间id
     */
    open val namespaceID: NamespaceID
        get() = runtimeResourceId()
    /** 函数含有的所有的命令。一个命令一行 */
    val cmdStr: String
        get() = renderFunctionCommands()

    /** 函数会给它的域中的变量的minecraft标识符加上的前缀。 */
    @get:Override
    override val prefix: String
        get() = namespace + "_func_" + identifier + "_"
    /** 这个函数的形参类型 */
    val normalParamTypeList: ArrayList<MCFPPType>
        get() = parameterTypes()

    /**
     * 创建一个全局函数，它有指定的命名空间
     * @param identifier 函数的标识符
     * @param namespace 函数的命名空间
     */
    constructor(identifier: String, namespace: String = Project.currNamespace, context: CurlBlockContext?){
        this.identifier = identifier
        commands = CommandList()
        normalParams = ArrayList()
        scope = FunctionScope(MCFPPFile.currFile?.field)
        ownerType = OwnerType.NONE
        this.namespace = namespace
        this.ast = context
    }

    /**
     * 创建一个函数，并指定它所属的结构体。
     * @param name 函数的标识符
     */
    constructor(name: String, template: DataTemplate, context: CurlBlockContext?) {
        this.identifier = name
        normalParams = ArrayList()
        namespace = template.namespace
        ownerType = OwnerType.TEMPLATE
        owner = template
        scope = FunctionScope(template.scope)
        this.returnType = returnType
        this.returnVar = buildReturnVar(returnType)
        this.ast = context
    }

    @Suppress("UNCHECKED_CAST")
    constructor(function: Function){
        this.identifier = function.identifier
        this.commands = function.commands.clone() as CommandList
        this.normalParams = function.normalParams.clone() as ArrayList<FunctionParam>
        this.namespace = function.namespace
        this.owner = function.owner
        this.ownerType = function.ownerType
        this.scope = function.scope.clone()
        this.returnType = function.returnType
        this.returnVar = function.returnVar.clone()
        this.isAbstract = function.isAbstract
        this.isEntityMember = function.isEntityMember
        copyDeclarationMetadata(function)
    }

    /**
     * 获取这个函数的id，它包含了这个函数的路径和函数的标识符。每一个函数的id都是唯一的
     * @return 函数id
     */
    fun getID(): String {
        return identifier
    }

    fun addTag(namespace: String, identifier: String): Function = addNamedFunctionTag(namespace, identifier)

    /**
     * 向这个函数对象添加一个函数标签。如果已经存在这个标签，则不会添加。
     *
     * @param tag 要添加的标签
     * @return 返回添加了标签以后的函数对象
     */
    fun addTag(tag : FunctionTag): Function {
        if (tag !in tags && acceptsTag(tag)) {
            tags.add(tag)
        }
        return this
    }

    /** 向参数列表中添加一个参数 */
    fun appendNormalParam(param: FunctionParam): Function {
        normalParams.add(param)
        return this
    }

    /** 向参数列表中添加一个参数 */
    open fun appendNormalParam(type: MCFPPType, identifier: String): Function {
        normalParams.add(FunctionParam(type, identifier, this))
        return this
    }

    /** 根据参数列表构造形参缓存 */
    open fun buildParamVar(){
        for (p in normalParams) {
            scope.putVar(p.identifier, p.buildVar())
        }
    }

    internal fun refreshTemplateSignature() = refreshParameterTypes()

    fun bindIncomingParameters() = bindFrameParameters()

    protected open fun prepareBody(target: Function) = prepareFunctionReceiver(target, target.boundReceiver)

    internal fun bindPreparedReceiver(symbol: top.mcfpp.analysis.Symbol) {
        val template = owner as DataTemplate
        scope.putVar("this", incomingReceiver(this, template, symbol), true)
    }

    internal open fun compileBody(target: Function = this, context: CurlBlockContext? = ast) =
        compileBodyWithPreparation(target, context, null)

    private fun compileBodyWithPreparation(target: Function, context: CurlBlockContext?,
                                           preparation: ((Function) -> Unit)?) =
        compileFunctionBody(target, context, preparation, this::prepareBody, { it.returnExits })

    /**
     * 从语法树写入这个函数的形参信息，同时为这个函数准备好包含形参的缓存
     *
     */
    open fun addParamsFromContext(ctx: mcfppParser.FunctionParamsContext) =
        readFunctionParameters(ctx, this::parseParam)

    open fun paramCount(): Int {
        return normalParams.size
    }

    internal fun parseDeclaredType(context: mcfppParser.TypeContext): MCFPPType = resolveFunctionParameterType(context)

    internal fun parseDeclaredReturnType(context: mcfppParser.TypeContext): MCFPPType =
        resolveFunctionReturnType(context)

    protected open fun parseParam(param: mcfppParser.ParameterContext): Pair<FunctionParam, Var<*>> =
        buildParam(param.Identifier().canonicalName, parseDeclaredType(param.type()), param.value(), false, param.QUEST() != null).also { it.first.bindResourceKind(param) }

    protected open fun parseParam(param: mcfppParser.ReadOnlyParameterContext): Pair<FunctionParam, Var<*>> {
        if (param.OUT() != null || param.IN() != null)
            LogProcessor.error("Declaration variance is only allowed on template type parameters")
        val declaredType = param.type()?.let(::parseDeclaredType) ?: top.mcfpp.type.MCFPPConcreteType.Type
        return buildParam(param.Identifier().canonicalName, declaredType, param.value(), isReadOnly = true)
    }

    private fun buildParam(name: String, declaredType: MCFPPType, defaultSyntax: mcfppParser.ValueContext?,
                           isReadOnly: Boolean, nullable: Boolean = false): Pair<FunctionParam, Var<*>> =
        buildDeclaredParameter(name, declaredType, defaultSyntax, isReadOnly, this::hasDefaultValue, nullable)

    /**
     * 构造函数的返回值
     *
     */
    fun buildReturnVar(returnType: MCFPPType): Var<*> = createFunctionReturnVar(returnType)
    fun invoke(normalArgs: List<Var<*>>, caller: CanSelectMember?): Var<*> {
        // A failed overload lookup has no formal parameters to map. Preserve the
        // diagnostic and recovery result instead of indexing an empty signature.
        if (this is UnknownFunction) return invoke(linkedMapOf(), caller)
        return invoke(mapNormalArgs(normalArgs), caller)
    }

    /**
     * DO NOT CALL THIS FUNCTION DIRECTLY.
     *
     * @param normalArgs 函数的参数列表，包含了参数名和参数值
     * @param caller 函数的调用者
     */
    open fun invoke(normalArgs: LinkedHashMap<String, Var<*>>, caller: CanSelectMember?): Var<*>{
        val completed = if (hasBody) completeDefaultValue(normalArgs,caller) else normalArgs
        return invokeReady(completed, caller)
    }

    /**
     * Invoke this target with every declared argument already present.
     *
     * This is the only entry used by detached-plan callers. It intentionally cannot
     * complete defaults: a missing argument is a contract violation, not a request to
     * re-evaluate a default expression. Generic targets are specialized from the same
     * complete readonly+normal map and the compiled body is entered through this entry.
     */
    internal fun invokeComplete(completed: LinkedHashMap<String, Var<*>>, caller: CanSelectMember?): Var<*> =
        invokeCompleteArguments(completed, caller, { arguments, receiver -> invokeReady(arguments, receiver) })

    /** Deliver a boolean to fixed storage while the callee's return location is live. */
    internal fun tryInvokeBooleanInto(arguments: List<Var<*>>, destination: NBTPath): Boolean =
        invokeBooleanInto(arguments, destination, this::invokeReady)

    private fun invokeReady(
        completed: LinkedHashMap<String, Var<*>>,
        incomingCaller: CanSelectMember?,
        returnDestination: NBTPath? = null,
    ): Var<*> = invokeBoundArguments(completed, incomingCaller, this::bindActualCall) { arguments, receiver ->
        when (receiver) {
            is DataTemplateObject -> invoke(arguments, receiver)
            is Var<*> -> invoke(arguments, receiver)
            else -> if (returnDestination == null) invoke(arguments) else invokeRuntime(arguments, returnDestination)
        }
    }

    protected open fun invoke(normalArgs: List<Var<*>>): Var<*> = invokeRuntime(normalArgs)

    /**
     * 调用一个变量的某个成员函数
     *
     */
    protected open fun invoke(normalArgs: List<Var<*>>, caller: Var<*>): Var<*> =
        invokeVariableMember(normalArgs, caller)

    /** The receiver actually initialized by this constructor body; never a prototype method receiver. */
    internal var constructedReceiver: DataTemplateObject? = null

    /** Declaration metadata is shared; compiler-only payloads belong to this one emitted call. */
    @Transient internal var actualCallBody = false
    @Transient internal var initializesReceiver = false
    @Transient private var boundReceiver: DataTemplateObject? = null
    @Transient internal var accessorField: String? = null
    @Transient internal var boundReadonlyNames: Set<String> = emptySet()
    @Transient internal var macroSpecialization: top.mcfpp.analysis.SpecializationKey? = null
    @Transient private var declarationAccessOwner: CompoundData? = null
    @Transient private var declarationAccessActive = false

    /** Defaults and initializers install a lexical scope that owns their bound declaration reads. */
    internal val hasDeclarationBindingScope: Boolean get() = declarationAccessActive

    internal fun needsActualBinding(): Boolean = needsCallSiteBindings()

    internal fun validateDefaultDeclarations() = validateFunctionDefaults()

    internal fun <T> withFieldInitializerOwner(template: DataTemplate, block: () -> T): T =
        inFieldInitializerScope(template, block, this::declarationAccessOwner, this::declarationAccessActive)

    internal fun prepareInitializerBody(): Function? =
        if (needsActualBinding()) bindActualCall(completeDefaultValue(linkedMapOf()), null) else apply { compileBody() }

    /** Emit one owner body on an alias of an already allocated, possibly incomplete receiver.
     * The stage owns a parameter/local frame; its receiver still denotes the caller's exact store.
     * Neither this function nor the declaration constructor's complete invoke is used to build it.
     */
    internal fun emitConstructorStage(owner: DataTemplate, declaration: DataTemplateConstructor?,
                                      receiver: DataTemplateObject,
                                      initialize: (Function, DataTemplateObject) -> Unit): Boolean =
        emitParentConstructorStage(owner, declaration, receiver, initialize,
            setReceiver = { body, shared -> body.boundReceiver = shared },
            compileStage = { body, context, initializeStage ->
                body.compileBodyWithPreparation(body, context) { target ->
                    body.prepareBody(target)
                    target.bindIncomingParameters()
                    val shared = requireNotNull(body.boundReceiver)
                    target.constructedReceiver = shared
                    initializeStage(target, shared)
                }
            },
            invokeStage = { body, arguments -> body.invoke(arguments) }
        )

    private fun bindActualCall(arguments: Map<String, Var<*>>, receiver: DataTemplateObject?): Function? =
        bindCallSiteBody(arguments, receiver, { body, value -> body.boundReceiver = value })

    protected open fun invoke(normalArgs: List<Var<*>>, data: DataTemplateObject): Var<*> =
        invokeTemplateMember(normalArgs, data, boundReceiver)

    /** 补全缺省参数 */
    open fun completeDefaultValue(args: LinkedHashMap<String, Var<*>>, receiver: CanSelectMember? = null,
                                  readonlyBindings: Map<String, Var<*>> = emptyMap()): LinkedHashMap<String, Var<*>> =
        completeFunctionDefaults(args, receiver, readonlyBindings, Function::declarationAccessOwner, Function::declarationAccessActive)

    internal fun readonlyDefault(parameter: FunctionParam, bindings: Map<String, Var<*>>): Var<*>? =
        resolveReadonlyDefault(parameter, bindings)

    open fun compile(args: LinkedHashMap<String, Var<*>>): Pair<Function, LinkedHashMap<String, Var<*>>>{
        return (if (normalParams.any { !it.type.hasRuntimeRepresentation })
            bindActualCall(args, null) ?: UnknownFunction(identifier) else this) to args
    }

    /**
     * 在创建函数栈，调用函数之前，将参数传递到函数栈中
     *
     */
    @InsertCommand
    open fun argPass(normalArgs: List<Var<*>>) = passFrameArguments(normalArgs)

    fun fieldStore() = storeCallerFields()

    /**
     * 在函数执行完毕，销毁函数栈之后，将调用栈中的变量值还原到变量中
     *
     */
    @InsertCommand
    open fun fieldRestore() = restoreCallerFields()

    /**
     * 让函数返回一个值。如果函数的返回值类型是void，则会抛出异常。
     *
     */
    @InsertCommand
    open fun assignReturnVar(v: Var<*>) = writeFunctionReturn(v, returnExits)

    fun mapNormalArgs(normalArgs: List<Var<*>>): LinkedHashMap<String, Var<*>> = positionalArguments(normalArgs)

    /**
     * 判断两个函数是否相同.判据包括:命名空间ID,是否是类成员,父类和参数列表
     * @param other 要比较的对象
     * @return 若相同,则返回true
     */
    @Override
    override fun equals(other: Any?): Boolean = sameFunctionDeclaration(other)

    /**
     * 获取函数所在的结构体。可能不存在
     *
     * @return 返回这个函数所在的类，如果不存在则返回null
     */
    @Override
    override fun parentTemplate(): DataTemplate? {
        return if (ownerType == OwnerType.TEMPLATE) {
            owner as DataTemplate
        } else null
    }

    fun accessTo(template: DataTemplate): Member.AccessModifier =
        accessFromFunction(template, Function::declarationAccessOwner, Function::declarationAccessActive)

    /** Super changes declaration lookup, never the actual receiver or its stored producer. */
    internal fun superDeclarationOwner(): DataTemplate =
        resolveSuperDeclarationOwner(Function::declarationAccessOwner, Function::declarationAccessActive)

    internal class SuperFailure(message: String) : RuntimeException(message)

    internal fun superCandidates(owner: DataTemplate, name: String): List<Function> = findSuperCandidates(owner, name)

    internal fun selectSuper(owner: DataTemplate, name: String,
                             readonly: List<top.mcfpp.analysis.DeclarationBinding.Bound>,
                             normal: List<MCFPPType>, constants: List<top.mcfpp.analysis.CompilerValue?>): Function =
        selectSuperFunction(owner, name, readonly, normal, constants)

    internal data class SuperField(val owner: DataTemplate, val field: Var<*>, val property: top.mcfpp.model.property.Property?)

    internal fun superField(owner: DataTemplate, name: String): SuperField = resolveSuperField(owner, name)

    internal fun superMember(receiver: DataTemplateObject, owner: DataTemplate, name: String): Var<*> =
        resolveSuperMember(receiver, owner, name)

    override fun toString(): String = renderFunctionSignature()

    override fun hashCode(): Int {
        return namespaceID.hashCode()
    }

    fun isSelf(key: String, normalArgs: List<Var<*>>): Boolean =
        ParameterMatcher.accepts(this, key, emptyList(), normalArgs, false)

    fun isSelfWithDefaultValue(key: String, normalArgs: List<Var<*>>): Boolean =
        ParameterMatcher.accepts(this, key, emptyList(), normalArgs, true)

    fun <T> runInFunction(block: () -> T): T = withCurrentFunction(block)

    internal class State {
        var extraFunction = Function("extraFunction", context = null)
        var nullFunction = Function("null", context = null)
        var currFunction = nullFunction
        var forcedField: FunctionScope? = null
        val activeActualCalls = java.util.IdentityHashMap<Function, MutableMap<SpecializationKey, Function>>()
    }

    companion object {
        private val state get() = CompilationSession.currentState.functions
        /** 用于处理多余的命令的函数 */
        var extraFunction: Function
            get() = state.extraFunction
            set(value) { state.extraFunction = value }

        /** 一个空的函数，通常用于作为占位符 */
        var nullFunction: Function
            get() = state.nullFunction
            set(value) { state.nullFunction = value }

        /** 目前编译器处在的函数。允许编译器在全局获取并访问当前正在编译的函数对象。默认为全局初始化函数 */
        var currFunction: Function
            get() = state.currFunction
            set(value) { state.currFunction = value }

        var forcedField: FunctionScope?
            get() = state.forcedField
            set(value) { state.forcedField = value }
        val currField: FunctionScope
            get() = forcedField ?: currFunction.scope

        /** 编译器目前所处的非匿名函数 */
        val currBaseFunction: Function
            get() = enclosingBaseFunction()

        val currStackFunction: Function
            get() = enclosingStackFunction()

        @JvmStatic
        @Suppress("unused")
        fun replaceCommand(command: String, index: Int){
            replaceCommand(Command(command),index)
        }

        @JvmStatic
        @Suppress("MemberVisibilityCanBePrivate")
        fun replaceCommand(command: Command, index: Int) =
            replaceEmittedCommand(command, index, if (CompileSettings.isDebug) Thread.currentThread().stackTrace[2] else null)

        @JvmStatic
        fun addCommands(command: Array<Command>){
            command.forEach { addCommand(it) }
        }

        @JvmStatic
        fun addCommand(command: String): Int{
            return addCommand(Command.build(command))
        }

        /**
         * 向此函数的末尾添加一条命令。
         * @param command 要添加的命令。
         */
        @JvmStatic
        fun addCommand(command: Command): Int = emitFunctionCommand(command)

        /**
         * 向此函数的末尾添加一行注释。
         */
        @JvmStatic
        fun addComment(str: String, type: CommentLevel = CommentLevel.DEBUG) = emitFunctionComment(str, type)

        fun getFieldWithVar(v: Var<*>): Function? = findFrameWithVariable(v)

        enum class OwnerType{
            /** 所有类型为基本类型 */
            BASIC,

            /** 所有类型为类 */
            CLASS,

            /** 所有类型为模板 */
            TEMPLATE,

            /** 不是成员函数 */
            NONE
        }
    }
}
