package top.mcfpp.core.lang.ref

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.Var
import top.mcfpp.lib.EntityFacts
import top.mcfpp.lib.EntitySelector
import top.mcfpp.type.TypeId
import java.util.Collections

/** Minecraft 目标地址的类别。key 用于引用值和库的序列化格式。 */
enum class ReferenceKind(val key: String) {
    SCORE_HOLDER("score_holder"), SCORE_ENTITY("score_entity"),
    NBT_STORAGE("nbt_storage"), NBT_ENTITY("nbt_entity"), NBT_BLOCK("nbt_block")
}

/** 描述实体目标的命令形状。目标内容由引用值持有，形状可以独立用于生成 helper。 */
sealed interface ReferenceTargetShape {
    data class Filter(val name: String, val reverse: Boolean, val type: TypeId)
    class Selector(val kind: EntitySelector.Companion.SelectorType, filters: List<Filter>) : ReferenceTargetShape {
        val filters: List<Filter> = Collections.unmodifiableList(ArrayList(filters))
        override fun equals(other: Any?) = other is Selector && kind == other.kind && filters == other.filters
        override fun hashCode() = 31 * kind.hashCode() + filters.hashCode()
    }
    data object PlayerName : ReferenceTargetShape
    data object UUIDText : ReferenceTargetShape
    data object UUIDValue : ReferenceTargetShape
    data object BoundExecutor : ReferenceTargetShape
    data object BoundPosition : ReferenceTargetShape
}

internal fun ReferenceTargetShape?.isScoped() =
    this == ReferenceTargetShape.BoundExecutor || this == ReferenceTargetShape.BoundPosition

/** 创建引用时提供的 NBT 路径片段，索引可以是待捕获的运行时值。 */
sealed interface ReferencePathPart {
    data class Field(val name: String) : ReferencePathPart
    data class Index(val value: Var<*>) : ReferencePathPart
}

/** 生成命令所需的路径形状。实际索引值从引用记录读取。 */
sealed interface ReferencePathShape {
    data class Field(val name: String) : ReferencePathShape
    data object Index : ReferencePathShape
}

/**
 * 编译器目前掌握的地址信息。fields 保存已知字段，形状指明如何从引用记录取得其余参数。
 * complete 为 true 时，地址操作数已经齐全，可从描述重建整份引用记录。
 */
data class ReferenceDescriptor(
    val kind: ReferenceKind,
    val fields: CompilerValue.Record,
    val targetShape: ReferenceTargetShape? = null,
    val pathShape: List<ReferencePathShape> = emptyList(),
    val complete: Boolean = false,
)

/** 随值复制和控制流传播的地址事实，同时记录借用生命周期和实体选择范围。 */
class ReferenceMetadata(
    descriptors: Set<ReferenceDescriptor> = emptySet(),
    borrows: Set<ContextBorrowPayload> = emptySet(),
    val targetFacts: EntityFacts = EntityFacts.UNKNOWN
) {
    val descriptors: Set<ReferenceDescriptor> = Collections.unmodifiableSet(LinkedHashSet(descriptors))
    val borrows: Set<ContextBorrowPayload> = Collections.unmodifiableSet(LinkedHashSet(borrows))
    /** 所有可能分支只剩一种描述时，调用处可以按它生成命令。 */
    val staticDescriptor: ReferenceDescriptor? get() = descriptors.singleOrNull()
    /** 合并分支。任何分支缺少地址事实时放弃直接派发，借用来源仍需全部保留。 */
    fun join(other: ReferenceMetadata) = ReferenceMetadata(
        if (descriptors.isEmpty() || other.descriptors.isEmpty()) emptySet() else descriptors + other.descriptors,
        borrows + other.borrows,
        EntityFacts(if (targetFacts.upperBound != null && other.targetFacts.upperBound != null)
            maxOf(targetFacts.upperBound, other.targetFacts.upperBound) else null,
            targetFacts.playersOnly && other.targetFacts.playersOnly,
            if (targetFacts.knownKinds != null && other.targetFacts.knownKinds != null)
                targetFacts.knownKinds + other.targetFacts.knownKinds else null))
    /** 外部写入后丢弃地址及目标事实，仍检查已知的借用生命周期。 */
    fun invalidated() = ReferenceMetadata(borrows = borrows)
    override fun equals(other: Any?) = other is ReferenceMetadata && descriptors == other.descriptors &&
        borrows == other.borrows && targetFacts == other.targetFacts
    override fun hashCode() = listOf(descriptors, borrows, targetFacts).hashCode()
}
