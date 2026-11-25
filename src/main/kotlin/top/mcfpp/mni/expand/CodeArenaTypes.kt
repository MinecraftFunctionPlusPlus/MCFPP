package top.mcfpp.mni.expand

import top.mcfpp.mni.api.ConstantValue
import top.mcfpp.mni.api.CodeModelException
import top.mcfpp.mni.api.ImmutableTypeRef
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.mni.api.TypeRef

internal fun useType(type: TypeRef<*>, source: SourceSpan) {
    val ref = type as ImmutableTypeRef<*>
    if (ref.graph?.owns(ref) == false) throw CodeModelException(source, "Type is not a canonical frozen handle")
}

internal fun useConstant(value: ConstantValue, source: SourceSpan) {
    when (value) {
        is ConstantValue.TypeValue -> useType(value.type, source)
        is ConstantValue.Sequence -> value.elements.forEach { useConstant(it, source) }
        is ConstantValue.Record -> value.fields.values.forEach { useConstant(it, source) }
        else -> Unit
    }
}
