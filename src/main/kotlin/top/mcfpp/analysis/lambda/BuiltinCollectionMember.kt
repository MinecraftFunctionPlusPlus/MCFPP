package top.mcfpp.analysis.lambda

/** Source-level contracts for the compiler's list traversal operations. */
internal enum class BuiltinCollectionMember(
    val memberName: String,
    val resultType: String,
    val parameters: List<Pair<String, String>>,
    val documentation: String,
    val inferTypesFromArguments: Map<String, Int> = emptyMap(),
) {
    MAP("map", "list<R>", listOf("transform" to "(T) -> R"),
        "按列表顺序转换每个元素，返回一个新列表。"),
    FILTER("filter", "list<T>", listOf("predicate" to "(T) -> bool"),
        "按原顺序保留满足条件的元素，返回一个新列表。"),
    FOLD("fold", "A", listOf("initial" to "A", "operation" to "(A, T) -> A"),
        "从初始值开始按列表顺序累积。累积值的类型由初始值决定。空列表返回初始值。", mapOf("A" to 0)),
}
