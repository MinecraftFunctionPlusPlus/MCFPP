package top.mcfpp.mni

import top.mcfpp.annotations.MNIMacro
import top.mcfpp.mni.api.*

/** Traversals over a value snapshot of the receiver, in index order. */
object CollectionMacros {
    /** Transforms each element in order and returns a new list of the results. */
    @JvmStatic @MNIMacro(normalParams = ["(E) -> R"], returnType = "list<R>")
    fun mapList(context: MacroContext, source: Value<Any>, transform: InlineFn<*>): Expr<*> =
        map(context, source, transform)

    /** Transforms each immutable list element in order and returns a new mutable list. */
    @JvmStatic @MNIMacro(normalParams = ["(E) -> R"], returnType = "list<R>")
    fun mapImmutableList(context: MacroContext, source: Value<Any>, transform: InlineFn<*>): Expr<*> =
        map(context, source, transform)

    /** Keeps the elements for which the predicate returns true, in their original order. */
    @JvmStatic @MNIMacro(normalParams = ["(E) -> bool"], returnType = "list<E>")
    fun filterList(context: MacroContext, source: Value<Any>, predicate: InlineFn<*>): Expr<*> =
        filter(context, source, predicate)

    /** Keeps matching elements of the immutable list and returns a new mutable list. */
    @JvmStatic @MNIMacro(normalParams = ["(E) -> bool"], returnType = "list<E>")
    fun filterImmutableList(context: MacroContext, source: Value<Any>, predicate: InlineFn<*>): Expr<*> =
        filter(context, source, predicate)

    /** Combines the initial value with each element in order. An empty list returns the initial value. */
    @JvmStatic @MNIMacro(normalParams = ["A", "(A, E) -> A"], returnType = "A")
    fun foldList(context: MacroContext, source: Value<Any>, initial: Value<Any>, operation: InlineFn<*>): Expr<*> =
        fold(context, source, initial, operation)

    /** Combines the initial value with each immutable list element in order. */
    @JvmStatic @MNIMacro(normalParams = ["A", "(A, E) -> A"], returnType = "A")
    fun foldImmutableList(context: MacroContext, source: Value<Any>, initial: Value<Any>, operation: InlineFn<*>): Expr<*> =
        fold(context, source, initial, operation)

    private fun map(context: MacroContext, source: Value<Any>, transform: InlineFn<*>): Expr<*> =
        collect(context, source, transform.signature().parameters().single().type(), transform.signature().returnType()) { output, add, entry ->
            val mapped = inline<Any>(transform, listOf(InlineArgument.value(entry)))
            callVoid(output, add, listOf(CallArgument.value(mapped)))
        }

    private fun filter(context: MacroContext, source: Value<Any>, predicate: InlineFn<*>): Expr<*> {
        val element = predicate.signature().parameters().single().type()
        return collect(context, source, element, element) { output, add, entry ->
            ifThen(inline<BoolT>(predicate, listOf(InlineArgument.value(entry)))) {
                it.callVoid(output, add, listOf(CallArgument.value(entry)))
            }
        }
    }

    private fun collect(context: MacroContext, source: Value<Any>, element: TypeRef<*>, result: TypeRef<*>,
                        append: CodeBuilder.(Ref<*>, FunctionRef<VoidT>, Expr<*>) -> Unit): Expr<*> {
        val list = context.types().listType(result)
        @Suppress("UNCHECKED_CAST")
        val add = context.types().memberFunction(list, "add", listOf(result)) as FunctionRef<VoidT>
        return context.quote().expression(list) { builder ->
            val output = builder.localValue("output", builder.emptyList(list))
            builder.traverse(context.types(), source, element) { entry -> append(output, add, entry) }
            builder.yield(output.load())
        }
    }

    private fun fold(context: MacroContext, source: Value<Any>, initial: Value<Any>, operation: InlineFn<*>): Expr<*> =
        context.quote().expression(initial.type()) { builder ->
            val accumulator = builder.local("accumulator", initial.type(), initial.expr())
            val element = operation.signature().parameters()[1].type()
            builder.traverse(context.types(), source, element) { entry ->
                val next = inline<Any>(operation, listOf(InlineArgument.value(accumulator.load()), InlineArgument.value(entry)))
                assign(accumulator, next)
            }
            builder.yield(accumulator.load())
        }

    private fun CodeBuilder.traverse(types: TypeService, input: Value<Any>, element: TypeRef<*>,
                                     visit: CodeBuilder.(Expr<*>) -> Unit) {
        @Suppress("UNCHECKED_CAST")
        val size = types.memberFunction(input.type(), "size", emptyList()) as FunctionRef<IntT>
        val source = local("source", input.type(), input.expr())
        val length = local("length", types.intType(), call(source, size, emptyList()))
        val offset = local("index", types.intType(), intLiteral(0))
        whileLoop({ it.lt(offset.load(), length.load()) }) { loop ->
            val value = loop.index(source.load(), offset.load(), element)
            loop.visit(loop.localValue("entry", value).load())
            loop.assign(offset, loop.add(offset.load(), loop.intLiteral(1)))
        }
    }

    private fun <T> CodeBuilder.localValue(name: String, value: Expr<T>): Local<T> = local(name, value.type(), value)
}
