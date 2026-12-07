package top.mcfpp.analysis

/** Query results own their SSA identity and the place where their value is materialized. */
data class CollectionOutput(val result: Int, val place: Place)

sealed interface MapAction {
    val operation: MapOperation
    val key: ValueRef? get() = null
    val argument: ValueRef? get() = null
    val output: CollectionOutput? get() = null

    sealed interface Count : MapAction { override val output: CollectionOutput }
    sealed interface Overlay : MapAction { override val key: ValueRef }

    data object Clear : MapAction { override val operation = MapOperation.CLEAR }
    data class Put(override val key: ValueRef, override val argument: ValueRef) : Overlay { override val operation = MapOperation.PUT }
    data class Remove(override val key: ValueRef) : Overlay { override val operation = MapOperation.REMOVE }
    data class Merge(override val argument: ValueRef) : MapAction { override val operation = MapOperation.MERGE }
    data class ContainsKey(override val key: ValueRef, override val output: CollectionOutput) : MapAction { override val operation = MapOperation.CONTAINS_KEY }
    data class Size(override val output: CollectionOutput) : Count { override val operation = MapOperation.SIZE }
    data class IsEmpty(override val output: CollectionOutput) : Count { override val operation = MapOperation.IS_EMPTY }
}

data class ListOperand(val value: ValueRef, val origin: Place? = null)
data class ListIndex(val value: ValueRef, val known: Int? = null)

sealed interface ListAction {
    val operation: ListOperation
    val operand: ListOperand? get() = null
    val index: ListIndex? get() = null
    val output: CollectionOutput? get() = null

    sealed interface Mutation : ListAction
    sealed interface Search : ListAction { override val operand: ListOperand }

    data object Clear : Mutation { override val operation = ListOperation.CLEAR }
    data class Append(override val operand: ListOperand) : Mutation { override val operation = ListOperation.APPEND }
    data class Prepend(override val operand: ListOperand) : Mutation { override val operation = ListOperation.PREPEND }
    data class AppendAll(override val operand: ListOperand) : Mutation { override val operation = ListOperation.APPEND_ALL }
    data class PrependAll(override val operand: ListOperand) : Mutation { override val operation = ListOperation.PREPEND_ALL }
    data class Insert(override val index: ListIndex, override val operand: ListOperand) : Mutation { override val operation = ListOperation.INSERT }
    data class RemoveAt(override val index: ListIndex) : Mutation { override val operation = ListOperation.REMOVE_AT }
    data class IndexOf(override val operand: ListOperand, override val output: CollectionOutput) : Search { override val operation = ListOperation.INDEX_OF }
    data class LastIndexOf(override val operand: ListOperand, override val output: CollectionOutput) : Search { override val operation = ListOperation.LAST_INDEX_OF }
    data class Contains(override val operand: ListOperand, override val output: CollectionOutput) : Search { override val operation = ListOperation.CONTAINS }
    data class Remove(override val operand: ListOperand) : Search { override val operation = ListOperation.REMOVE }
    data class Size(override val output: CollectionOutput) : ListAction { override val operation = ListOperation.SIZE }
}

data class DictionaryKey(val value: ValueRef, val known: String?)

sealed interface DictionaryAction {
    val operation: DictionaryOperation
    val key: DictionaryKey? get() = null
    val argument: ValueRef? get() = key?.value
    val output: CollectionOutput? get() = null

    data object Clear : DictionaryAction { override val operation = DictionaryOperation.CLEAR }
    data class Remove(override val key: DictionaryKey) : DictionaryAction { override val operation = DictionaryOperation.REMOVE }
    data class Merge(override val argument: ValueRef) : DictionaryAction { override val operation = DictionaryOperation.MERGE }
    data class ContainsKey(override val key: DictionaryKey, override val output: CollectionOutput) : DictionaryAction {
        override val operation = DictionaryOperation.CONTAINS_KEY
    }
}

internal fun MapAction.rewrite(value: (ValueRef) -> ValueRef, output: (CollectionOutput) -> CollectionOutput): MapAction = when (this) {
    MapAction.Clear -> this
    is MapAction.Put -> copy(key = value(key), argument = value(argument))
    is MapAction.Remove -> copy(key = value(key))
    is MapAction.Merge -> copy(argument = value(argument))
    is MapAction.ContainsKey -> copy(key = value(key), output = output(this.output))
    is MapAction.Size -> copy(output = output(this.output))
    is MapAction.IsEmpty -> copy(output = output(this.output))
}

internal fun ListAction.rewrite(operand: (ListOperand) -> ListOperand, index: (ListIndex) -> ListIndex = { it },
                                output: (CollectionOutput) -> CollectionOutput = { it }): ListAction = when (this) {
    ListAction.Clear -> this
    is ListAction.Append -> copy(operand = operand(this.operand))
    is ListAction.Prepend -> copy(operand = operand(this.operand))
    is ListAction.AppendAll -> copy(operand = operand(this.operand))
    is ListAction.PrependAll -> copy(operand = operand(this.operand))
    is ListAction.Insert -> copy(index = index(this.index), operand = operand(this.operand))
    is ListAction.RemoveAt -> copy(index = index(this.index))
    is ListAction.IndexOf -> copy(operand = operand(this.operand), output = output(this.output))
    is ListAction.LastIndexOf -> copy(operand = operand(this.operand), output = output(this.output))
    is ListAction.Contains -> copy(operand = operand(this.operand), output = output(this.output))
    is ListAction.Remove -> copy(operand = operand(this.operand))
    is ListAction.Size -> copy(output = output(this.output))
}

internal fun DictionaryAction.rewrite(value: (ValueRef) -> ValueRef, output: (CollectionOutput) -> CollectionOutput): DictionaryAction = when (this) {
    DictionaryAction.Clear -> this
    is DictionaryAction.Remove -> copy(key = key.copy(value = value(key.value)))
    is DictionaryAction.Merge -> copy(argument = value(argument))
    is DictionaryAction.ContainsKey -> copy(key = key.copy(value = value(key.value)), output = output(this.output))
}
