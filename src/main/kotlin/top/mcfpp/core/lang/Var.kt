package top.mcfpp.core.lang

import top.mcfpp.model.MemberLookup
import top.mcfpp.model.withAccess

import top.mcfpp.analysis.StorageBinding
import top.mcfpp.analysis.Symbol
import top.mcfpp.command.Command
import top.mcfpp.core.lang.bool.BaseBool
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.core.lang.nbt.NBTList
import top.mcfpp.core.lang.nbt.NBTDictionary
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.lib.NBTPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.model.CanSelectMember
import top.mcfpp.model.Member
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.NBTUtil
import top.mcfpp.util.TempPool
import java.util.*

/**
 * mcfpp所有类型的基类。在mcfpp中，一个变量可以是固定的，也就是mcfpp编译
 * 能知道确切值的变量。例如`int i = 0;`中，编译器可以明确i的值就是
 * 0。另外，还可能有编译器并不知道确切值的变量。例如`int i = e.pos[0]`，
 * 获取了一个实体的x坐标。编译器并不能知道这个实体的坐标会是什么。
 *
 * 对于固定的值，编译器会尽可能计算出他们的值。例如`int i = 6 + 7 + p`，
 * 编译器会提前计算为`int i = 13 + p`，从而减少命令的使用量。
 *
 *
 * 除此之外，变量还有临时变量的区别，对于匿名的变量，编译器一般会默认它为临时
 * 的变量，从而在各种处理上进行优化。当然，匿名变量的声明往往在编译过程中声明。
 * mcfpp本身的语法并不支持匿名变量。
 */
abstract class Var<Self: Var<Self>> : Member, Cloneable, CanSelectMember{

    /**
     * 在mcfpp中的标识符，在域中的键名
     */
    lateinit var identifier: String

    /** Declaration identity survives tracking loss and backend adapter replacement. */
    @Transient
    var symbol: Symbol? = null

    @Transient
    var storageBinding: StorageBinding? = null

    @Transient
    var storageReadVersion: Pair<Function, Long>? = null

    fun bindDeclaration(name: String = identifier, previous: Var<*>? = null, forceRuntime: Boolean = symbol?.forceRuntime ?: false) {
        if (previous == null && symbol?.isLiteral == true) {
            top.mcfpp.analysis.StorageAccess.declare(this, Symbol(
                top.mcfpp.analysis.SymbolId.fresh(), name, type.typeId, !isConst, forceRuntime)
            )
            return
        }
        val existingDeclaration = symbol?.takeUnless { it.isLiteral }
        symbol = existingDeclaration?.copy(forceRuntime = forceRuntime) ?: previous?.symbol ?: symbol ?: Symbol(
            top.mcfpp.analysis.SymbolId.fresh(), name, type.typeId, !isConst,
            forceRuntime
        )
        storageBinding?.let { binding ->
            if (symbol?.id == binding.place.root) binding.data.declarations[binding.place] = symbol!!
        }
    }

    fun valueRef(): top.mcfpp.analysis.ValueRef {
        storageBinding?.view?.let { return it }
        top.mcfpp.analysis.StorageAccess.snapshot(this)?.let { return top.mcfpp.analysis.ValueRef.Constant(type.typeId, it) }
        bindDeclaration()
        return top.mcfpp.analysis.ValueRef.Read(type.typeId, top.mcfpp.analysis.Place(symbol!!.id))
    }

    /**
     * 变量在栈里面的位置
     */
    var stackIndex: Int = 0

    /**
     * 是否是对象的成员
     */
    final override var isStatic = false

    /**
     * 这个变量是否是常量。对应const关键字
     */
    open var isConst = false

    /** Fixed template/specialization value; instance storage remains independent. */
    var declarationConstant: top.mcfpp.analysis.CompilerValue? = null

    var isEntityMember = false

    /**
     * 是否是临时变量
     */
    var isTemp = false

    open var parent : CanSelectMember? = null

    @Transient
    var declaredParentTemplate: DataTemplate? = null

    /**
     * 访问修饰符
     */
    final override var accessModifier: Member.AccessModifier = Member.AccessModifier.PUBLIC

    /**
     * 变量的类型
     */
    open var type: MCFPPType = MCFPPBaseType.Any

    /**
     * 这个变量是否是编译器编译错误的时候生成的用于保证编译器正常运行的变量
     */
    var isError = false

    /**
     * 在mc中的路径
     */
    open lateinit var nbtPath: NBTPath

    internal fun existingNbtPath(): NBTPath? = if (this::nbtPath.isInitialized) nbtPath else null

    /**
     * 此变量是否可以为空值。仅用于数据模板的成员变量
     */
    var nullable = false

    override var isFinal: Boolean = false

    var annotations: ArrayList<Annotation> = ArrayList()

    /** Compiler journal only: retain this adapter and its binding, never clone a REF target. */
    internal fun checkpointStorageState(): () -> Unit {
        val savedIdentifier = identifier
        val savedSymbol = symbol
        val savedBinding = storageBinding
        val savedReadVersion = storageReadVersion
        val savedStackIndex = stackIndex
        val savedStatic = isStatic
        val savedConst = isConst
        val savedDeclarationConstant = declarationConstant
        val savedEntityMember = isEntityMember
        val savedTemp = isTemp
        val savedParent = parent
        val savedDeclaredParent = declaredParentTemplate
        val savedAccess = accessModifier
        val savedType = type
        val savedError = isError
        val savedPath = nbtPath
        val savedNullable = nullable
        val savedFinal = isFinal
        val savedAnnotations = annotations
        val savedAnnotationContents = annotations.toList()
        val number = this as? MCNumber<*>
        val numberName = number?.name
        val numberObjective = number?.sbObject
        val numberHolder = number?.holder
        val numberDataOnly = number?.isDataOnly
        val bool = this as? ScoreBool
        val boolName = bool?.name
        val boolObjective = bool?.boolObject
        val boolDataOnly = bool?.isDataOnly
        val float = this as? MCFloat
        val floatComponents = float?.let { listOf(it.sign, it.int0, it.int1, it.exp) }
        val property = this as? PropertyVar
        val propertyField = property?.field
        return {
            identifier = savedIdentifier
            symbol = savedSymbol
            storageBinding = savedBinding
            storageReadVersion = savedReadVersion
            stackIndex = savedStackIndex
            isStatic = savedStatic
            isConst = savedConst
            declarationConstant = savedDeclarationConstant
            isEntityMember = savedEntityMember
            isTemp = savedTemp
            parent = savedParent
            declaredParentTemplate = savedDeclaredParent
            accessModifier = savedAccess
            type = savedType
            isError = savedError
            nbtPath = savedPath
            nullable = savedNullable
            isFinal = savedFinal
            annotations = savedAnnotations
            savedAnnotations.clear()
            savedAnnotations.addAll(savedAnnotationContents)
            if (number != null) {
                number.name = numberName!!
                number.sbObject = numberObjective!!
                number.holder = numberHolder
                number.isDataOnly = numberDataOnly!!
            }
            if (bool != null) {
                bool.name = boolName!!
                bool.boolObject = boolObjective!!
                bool.isDataOnly = boolDataOnly!!
            }
            if (float != null && floatComponents != null) {
                float.sign = floatComponents[0]
                float.int0 = floatComponents[1]
                float.int1 = floatComponents[2]
                float.exp = floatComponents[3]
            }
            if (property != null) {
                property.field = propertyField!!
            }
        }
    }

    /**
     * 复制一个变量
     */
    constructor(`var` : Var<*>)  {
        setAs(`var`)
    }

    /**
     * 创建一个变量。它的标识符和mc名一致
     *
     * @param identifier 变量的标识符。默认为随机的uuid
     */
    @Suppress("LeakingThis")
    constructor(identifier: String = TempPool.getVarIdentify()){
        this.identifier = identifier
        this.nbtPath = NBTPath(StorageSource("mcfpp:system"))
    }

    fun setAs(v: Var<*>): Var<*>{
        this.symbol = v.symbol
        this.storageBinding = v.storageBinding
        this.storageReadVersion = v.storageReadVersion
        this.identifier = v.identifier
        this.isStatic = v.isStatic
        this.accessModifier = v.accessModifier
        this.isTemp = v.isTemp
        this.nbtPath = v.nbtPath.clone()
        this.stackIndex = v.stackIndex
        this.isConst = v.isConst
        this.declarationConstant = v.declarationConstant
        this.isEntityMember = v.isEntityMember
        this.isError = v.isError
        this.nullable = v.nullable
        this.isFinal = v.isFinal
        this.declaredParentTemplate = v.declaredParentTemplate
        return this
    }

    /**
     * 获取这个成员的父结构体，可能不存在
     *
     * @return
     */
    override fun parentTemplate(): DataTemplate? {
        return when (val parent = parent) {
            is DataTemplateObject -> parent.templateType
            is MCFPPDataTemplateType -> parent.template
            else -> null
        }
    }

    /**
     * 将b中的值赋值给此变量。赋值的实际执行过程在[doAssignedBy]中完成
     *
     * 此方法不会修改此变量的值。需要在其后调用[replacedBy]将原来的值覆盖
     *
     * @param b 变量的对象
     * 
     */
    @Suppress("UNCHECKED_CAST")
    fun assignedBy(b: Var<*>): Self {
        if (this is PropertyVar) return doAssignedBy(b)
        val written = top.mcfpp.analysis.StorageAccess.write(this, b)
        if (written.isError && storageBinding?.let {
                it.data.facts.read(it.place)?.state == top.mcfpp.analysis.ValueState.INITIALIZED
            } != true) isError = true
        return this as Self
    }

    /**
     * 将b中的值赋值给此变量。类型转换应在[implicitCast]中完成，原则上传入此函数的赋值用变量应该和被赋值变量的类型一致
     * @param b 变量的对象
     */
    protected abstract fun doAssignedBy(b: Var<*>) : Self

    /**
     * 将这个变量强制转换为一个类型
     * @param type 要转换到的目标类型
     */
    open fun explicitCast(type: MCFPPType): Var<*> {
        return top.mcfpp.analysis.StorageAccess.view(this, type)
    }

    open fun canExplicitCast(type: MCFPPType): Boolean{
        return this.type.isSubOf(type)
                || type == MCFPPNBTType.NBT
                || type == MCFPPBaseType.Any
                || type is MCFPPUnionType && type.types.contains(this.type)
                || type is MCFPPTypeWithGeneric && canGenericCast(type)
    }

    /**
     * 将这个变量隐式转换为一个类型
     */
    open fun implicitCast(type: MCFPPType): Var<*> =
        when (TypeRelations.resolveImplicitConversion(this.type, type)) {
            TypeRelations.Conversion.EXACT -> this
            TypeRelations.Conversion.INT_TO_FLOAT -> top.mcfpp.backend.NumericConversions.convert(this, type)
            TypeRelations.Conversion.NBT_ENCODING -> top.mcfpp.analysis.StorageAccess.constantEncoding(this)
                ?.takeIf { it.value is Number && top.mcfpp.core.lang.context.ContextBorrowing.provenance(this).isEmpty() }?.let { encoded ->
                    top.mcfpp.analysis.StorageAccess.literal(type,
                        top.mcfpp.analysis.CompilerValue.Nbt(top.mcfpp.backend.NbtEncoding.snbt(encoded)))
                } ?: top.mcfpp.analysis.StorageAccess.view(this, type, diagnose = false)
            TypeRelations.Conversion.NOMINAL, TypeRelations.Conversion.OBJECT, TypeRelations.Conversion.ANY ->
                top.mcfpp.analysis.StorageAccess.view(this, type, diagnose = false)
            null -> TypeCompositions.matchingLiteral(this.type, type) { top.mcfpp.analysis.ConstantBinding.literalSnapshot(this) }
                ?.let { literal ->
                    val known = top.mcfpp.analysis.StorageAccess.literal(literal, literal.value, identifier)
                    if (literal == type) known else top.mcfpp.analysis.StorageAccess.view(known, type, diagnose = false)
                } ?: buildCastErrorVar(type)
        }
    open fun canImplicitCast(type: MCFPPType): Boolean = TypeRelations.resolveImplicitConversion(this.type, type) != null ||
        TypeCompositions.matchingLiteral(this.type, type) { top.mcfpp.analysis.ConstantBinding.literalSnapshot(this) } != null

    open fun genericCast(type: MCFPPType): Var<*> =
        if (TypeRelations.isSubtype(this.type, type)) top.mcfpp.analysis.StorageAccess.view(this, type) else buildCastErrorVar(type)

    open fun canGenericCast(type: MCFPPTypeWithGeneric): Boolean =
        type is MCFPPType && TypeRelations.isSubtype(this.type, type)

    @Override
    public abstract override fun clone(): Self

    fun clone(obj: DataTemplateObject): Self{
        val `var` = this.clone()
        if(obj.identifier != "this"){
            `var`.parent = obj
        }
        `var`.nbtPath = obj.nbtPath
        return `var`
    }

    fun binaryComputation(a: Var<*>, operation: String): Var<*>{
        val loaded = top.mcfpp.analysis.StorageAccess.read(this)
        if (loaded !== this) return loaded.binaryComputation(a, operation)
        val operand = top.mcfpp.analysis.StorageAccess.read(a)
        if (operand !== a) return binaryComputation(operand, operation)
        if (this is MCAny && this !is MCObject) {
            val receiver = top.mcfpp.analysis.StorageAccess.actualView(this)
            return if (receiver.isError) receiver else receiver.binaryComputation(a, operation)
        }
        if (a is MCAny && a !is MCObject) {
            val operand = top.mcfpp.analysis.StorageAccess.actualView(a)
            return if (operand.isError) operand else binaryComputation(operand, operation)
        }
        if (rejectNbtArithmetic(a, operation)) return UnknownVar(identifier)
        var qwq = a.implicitCast(this.type)
        if(qwq.isError){
            val pwp = this.implicitCast(a.type)
            if(!pwp.isError){
                return pwp.binaryComputation(a, operation)
            }else{
                qwq = a
            }
        }
        val lookup = type.instanceData.getOperator(operation, qwq.type)
        if (lookup is MemberLookup.Found) {
            val native = lookup.candidate as? top.mcfpp.model.function.NativeFunction
            // Both operands have already been evaluated. Builtin arithmetic consumes them immediately.
            if (type == qwq.type && !top.mcfpp.Project.config.debugInfo &&
                top.mcfpp.Project.config.optimization.enabled(top.mcfpp.optimization.PassIds.COPIES) &&
                (native?.javaMethod?.declaringClass == top.mcfpp.mni.MCIntData::class.java ||
                    native?.javaMethod?.declaringClass == top.mcfpp.mni.MCFloatData::class.java)) {
                return top.mcfpp.backend.NativeOperatorOperations.arithmetic(this, qwq, operation)
            }
            return lookup.candidate.invoke(arrayListOf(qwq), this)
        }
        if (lookup == MemberLookup.Missing) LogProcessor.error("Unsupported operation '$operation' between ${type.typeName} and ${a.type.typeName}")
        return UnknownVar("${type.typeName}_${operation}_${a.type.typeName}_" + TempPool.getVarIdentify())
    }

    fun unaryComputation(operation: String): Var<*>{
        val loaded = top.mcfpp.analysis.StorageAccess.read(this)
        if (loaded !== this) return loaded.unaryComputation(operation)
        if (this is MCAny && this !is MCObject) {
            val receiver = top.mcfpp.analysis.StorageAccess.actualView(this)
            return if (receiver.isError) receiver else receiver.unaryComputation(operation)
        }
        if (rejectNbtArithmetic(null, operation)) return UnknownVar(identifier)
        val lookup = type.instanceData.getOperator(operation, null)
        if (lookup is MemberLookup.Found) return lookup.candidate.invoke(arrayListOf(), this)
        if (lookup == MemberLookup.Missing) LogProcessor.error("Unsupported operation '$operation' for ${type.typeName}")
        return UnknownVar("${type.typeName}_${operation}_" + TempPool.getVarIdentify())
    }

    private fun rejectNbtArithmetic(other: Var<*>?, operation: String): Boolean {
        val mappings = setOf(MCFPPNBTType.Byte, MCFPPNBTType.Short, MCFPPNBTType.Long, MCFPPNBTType.Double)
        if (operation !in setOf("+", "-", "*", "/", "%", "<", ">", "<=", ">=", "==", "!=", "++", "--", "negation")) return false
        if (type !in mappings && other?.type !in mappings) return false
        LogProcessor.error("NBT numeric types do not support ordinary arithmetic; use toInt(value) or toFloat(value) before '$operation'")
        return true
    }

    protected fun errorOp(): Nothing = throw IllegalArgumentException()

    /**
     * 加法
     * @param a 加数
     * @return 计算的结果
     */
    open fun plus(a: Var<*>): Var<*> = errorOp()

    /**
     * 减法
     * @param a 减数
     * @return 计算的结果
     */
    open fun minus(a: Var<*>): Var<*> = errorOp()

    /**
     * 乘法
     * @param a 乘数
     * @return 计算的结果
     */
    open fun times(a: Var<*>): Var<*> = errorOp()

    /**
     * 除法
     * @param a 除数
     * @return 计算的结果
     */
    open fun div(a: Var<*>): Var<*> = errorOp()

    /**
     * 取余
     * @param a 除数
     * @return 计算的结果
     */
    open fun rem(a: Var<*>): Var<*> = errorOp()

    /**
     * 这个数是否大于a
     * @param a 右侧值
     * @return 计算结果
     */
    open fun isBigger(a: Var<*>): Var<*> = errorOp()
    /**
     * 这个数是否小于a
     * @param a 右侧值
     * @return 计算结果
     */
    open fun isSmaller(a: Var<*>): Var<*> = errorOp()

    /**
     * 这个数是否小于等于a
     * @param a 右侧值
     * @return 计算结果
     */
    open fun isSmallerOrEqual(a: Var<*>): Var<*> = errorOp()

    /**
     * 这个数是否大于等于a
     * @param a 右侧值
     * @return 计算结果
     */
    open fun isBiggerOrEqual(a: Var<*>): Var<*> = errorOp()

    /**
     * 这个数是否等于a
     * @param a 右侧值
     * @return 计算结果
     */
    open fun isEqual(a: Var<*>): Var<*> = errorOp()

    /**
     * 这个数是否不等于a
     * @param a 右侧值
     * @return 计算结果
     */
    open fun isNotEqual(a: Var<*>): Var<*> = errorOp()

    open fun or(a: Var<*>): Var<*> = errorOp()

    open fun and(a: Var<*>): Var<*> = errorOp()

    open fun inRange(a: Var<*>): Var<*> = errorOp()

    open fun pipe(a: Var<*>): Var<*> = errorOp()

    open fun negation(): Var<*>? = null

    open fun ref(): Var<*>? = null

    open fun toNBTVar(): NBTBasedData {
        val view = top.mcfpp.analysis.StorageAccess.view(this, MCFPPNBTType.NBT, diagnose = false)
        return view as? NBTBasedData ?: NBTBasedData(identifier).apply { isError = true }
    }

    /**
     * 返回一个临时变量。这个变量将用于右值的计算过程中，用于避免计算时对原来的变量进行修改
     *
     * @return
     */
    abstract fun getTempVar(): Var<*>

    open fun storeToStack() = top.mcfpp.analysis.StorageAccess.materialize(this)

    open fun getFromStack() { top.mcfpp.analysis.StorageAccess.read(this) }

    override fun getMemberVar(key: String, accessModifier: Member.AccessModifier): MemberLookup<Var<*>> {
        return null withAccess true
    }

    override fun getMemberFunction(
        key: String,
        readOnlyArgs: List<Var<*>>,
        normalArgs: List<Var<*>>,
        accessModifier: Member.AccessModifier
    ): MemberLookup<Function> {
        //获取函数
        return top.mcfpp.model.function.ParameterMatcher.selectMember(
            type.instanceData.scope.getFunctionCandidates(key, Function.currFunction), key, readOnlyArgs, normalArgs, type, accessModifier)
    }

    override fun getAccess(function: Function): Member.AccessModifier {
        return Member.AccessModifier.PUBLIC
    }

    override fun toString(): String {
        return "Var([$type]$identifier)"
    }

    override fun replaceMemberVar(v: Var<*>){}

    open fun replacedBy(v : Var<*>){
        if (storageBinding != null && (parent is DataTemplateObject || parent is NBTList || parent is NBTDictionary)) return
        if(v is MCInt && this is MCInt && holder != null){
            holder!!.replaceScore(v)
            holder!!.onScoreChange(v)
        }else if(parent == null){
            Function.getFieldWithVar(this)!!.scope.putVar(identifier, v , true)
        }else{
            v.parent = this.parent
            parent!!.replaceMemberVar(v)
            parent!!.onMemberVarChanged(v)
        }
    }

    open fun toCommandPart(): Command{
        if (type == MCFPPBaseType.Float) {
            var known = top.mcfpp.analysis.StorageAccess.snapshot(this)
            while (known is top.mcfpp.analysis.CompilerValue.Typed) known = known.payload
            if (known is top.mcfpp.analysis.CompilerValue.FloatBits)
                return Command(Float.fromBits(known.bits).toString())
        }
        return top.mcfpp.analysis.StorageAccess.constantEncoding(this)?.let {
            val token = when (it) {
                is top.mcfpp.nbt.tags.primitive.ByteTag -> it.value.toString()
                is top.mcfpp.nbt.tags.primitive.ShortTag -> it.value.toString()
                is top.mcfpp.nbt.tags.primitive.IntTag -> it.value.toString()
                is top.mcfpp.nbt.tags.primitive.LongTag -> it.value.toString()
                is top.mcfpp.nbt.tags.primitive.FloatTag -> it.value.toString()
                is top.mcfpp.nbt.tags.primitive.DoubleTag -> it.value.toString()
                else -> top.mcfpp.backend.NbtEncoding.snbt(it)
            }
            Command(token)
        } ?: Command().buildMacro(this)
    }

    companion object {

        fun buildCastErrorVar(type: MCFPPType): Var<*>{
            return UnknownVar("error_cast_" + UUID.randomUUID().toString(), type)
        }

        fun checkMember(member: MemberLookup<Var<*>>, identifier: String): Var<*> = when (member) {
            is MemberLookup.Found -> member.candidate
            is MemberLookup.Rejected -> member.candidate
            is MemberLookup.Ambiguous -> UnknownVar(identifier)
            MemberLookup.Failed -> UnknownVar(identifier)
            MemberLookup.Missing -> {
                LogProcessor.error("Cannot get member $identifier")
                UnknownVar(identifier)
            }
            is MemberLookup.Inaccessible -> {
                LogProcessor.error("Cannot access member $identifier")
                UnknownVar(identifier)
            }
        }

        val binaryOp = arrayOf("+", "-", "*", "/", "==", "!=", "<", ">", "<=", ">=", "||", "&&", "|")
        val unaryOp = arrayOf("!", "&")

    }
}
