package top.mcfpp.core.lang

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.model.FieldContainer
import top.mcfpp.model.property.Property
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPVectorType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** Fixed-dimensional typed access; components belong to its parent's Place. */
class VectorVar : Var<VectorVar>, Indexable {
    val dimension: Int
    constructor(vector: MCFPPVectorType, identifier: String = TempPool.getVarIdentify()) : super(identifier) {
        dimension = vector.dimension
        type = vector
    }
    constructor(dimension: Int, identifier: String = TempPool.getVarIdentify()) : this(MCFPPVectorType(dimension), identifier)
    constructor(dimension: Int, container: FieldContainer, identifier: String = TempPool.getVarIdentify()) : this(dimension, identifier)
    constructor(values: Array<Int>, identifier: String = TempPool.getVarIdentify()) : this(values.size, identifier) {
        StorageAccess.initializeLiteral(this, CompilerValue.Sequence(values.map {
            CompilerValue.Typed(MCFPPBaseType.Int.typeId, CompilerValue.Integral(it.toLong()))
        }))
    }
    constructor(values: Array<Int>, container: FieldContainer, identifier: String = TempPool.getVarIdentify()) : this(values, identifier)
    constructor(source: VectorVar) : super(source) { dimension = source.dimension }
    override fun doAssignedBy(source: Var<*>): VectorVar = StorageAccess.write(this, source) as VectorVar
    override fun clone(): VectorVar = VectorVar(this)
    override fun getTempVar(): VectorVar = StorageAccess.capture(this) as VectorVar
    override fun storeToStack() = StorageAccess.materialize(this)
    override fun getFromStack() { StorageAccess.read(this) }
    override fun getByIndex(index: Var<*>): PropertyVar {
        val vector = type as MCFPPVectorType
        val error = top.mcfpp.analysis.validateVectorIndex(vector, index is MCInt, StorageAccess.snapshot(index))
        val element = if (error == null) {
            StorageAccess.element(this, index, vector.componentType)
        } else {
            LogProcessor.error(error)
            UnknownVar("${identifier}_index")
        }
        return PropertyVar(Property.buildSimpleProperty(element), element, this)
    }
    override fun toNBTVar(): NBTBasedData = StorageAccess.view(this, MCFPPNBTType.NBT) as NBTBasedData
}
