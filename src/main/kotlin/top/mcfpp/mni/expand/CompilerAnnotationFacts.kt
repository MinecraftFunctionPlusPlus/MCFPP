package top.mcfpp.mni.expand

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.mni.api.ConstantValue
import java.util.Collections

/** Projects closed annotation arguments into their canonical MNI type catalog. */
internal object CompilerAnnotationFacts {
    /** Processor-facing positional argument map; the canonical catalog re-anchors type values. */
    fun constants(arguments: List<CompilerValue>, catalog: SourceTypeCatalog): Map<String, ConstantValue> {
        if (arguments.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, ConstantValue>()
        arguments.forEachIndexed { index, argument -> result[index.toString()] = constant(argument, catalog) }
        return Collections.unmodifiableMap(result)
    }

    private fun constant(argument: CompilerValue, catalog: SourceTypeCatalog): ConstantValue = when (argument) {
        is CompilerValue.Typed -> constant(argument.payload, catalog)
        CompilerValue.NullValue -> ConstantValue.NullValue
        is CompilerValue.Integral -> ConstantValue.Integral(argument.value)
        is CompilerValue.FloatBits -> ConstantValue.FloatBits(argument.bits)
        is CompilerValue.DoubleBits -> ConstantValue.DoubleBits(argument.bits)
        is CompilerValue.Bool -> ConstantValue.Bool(argument.value)
        is CompilerValue.Text -> ConstantValue.Text(argument.value)
        is CompilerValue.Nbt -> ConstantValue.Nbt(argument.snbt)
        is CompilerValue.TypeValue -> ConstantValue.TypeValue(catalog.ref(argument.id))
        is CompilerValue.Sequence -> ConstantValue.Sequence(argument.elements.map { constant(it, catalog) })
        is CompilerValue.Record -> ConstantValue.Record(
            argument.fields.mapValues { (_, child) ->
                constant(child, catalog)
            }
        )
    }
}
