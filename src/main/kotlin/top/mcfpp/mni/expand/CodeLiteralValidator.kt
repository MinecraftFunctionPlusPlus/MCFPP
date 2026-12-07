package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*

internal fun knownCodeBoolean(expr: Expr<*>): Boolean? = when (val node = (expr as ImmutableExpr<*>).node) {
    is ExprNode.Literal -> (node.value as? ConstantValue.Bool)?.value
    is ExprNode.ExprBlock -> {
        val values = arrayListOf<Boolean?>()
        fun collect(block: Block) {
            block.statements().forEach { stmt ->
                when (val exit = (stmt as ImmutableStmt).node) {
                    is StmtNode.Yield -> if (exit.region == node.region) values += knownCodeBoolean(exit.value)
                    is StmtNode.If -> {
                        collect(exit.thenBlock)
                        exit.elseBlock?.let(::collect)
                    }
                    is StmtNode.While -> collect(exit.body)
                    is StmtNode.ForEachList -> collect(exit.body)
                    is StmtNode.ScopeBlock -> collect(exit.block)
                    is StmtNode.ExecuteAs -> collect(exit.body)
                    is StmtNode.At -> collect(exit.body)
                    is StmtNode.Rotated -> collect(exit.body)
                    is StmtNode.LocalDecl, is StmtNode.Assign, is StmtNode.Eval,
                    is StmtNode.CallbackReturn, is StmtNode.Break, is StmtNode.Continue, is StmtNode.CaptureAddress -> Unit
                }
            }
        }
        collect(node.block)
        values.firstOrNull()?.takeIf { candidate -> values.all { it == candidate } }
    }
    else -> null
}


internal class CodeLiteralValidator(
    private val type: (TypeRef<*>, Code) -> ImmutableTypeRef<*>,
    private val fail: (Code, String) -> Nothing
) {
    fun validate(value: ConstantValue, result: TypeRef<*>, code: Code) {
        val descriptor = type(result, code)
        val owner = descriptor.graph
        if (owner != null) {
            when (
                val schema = owner.constantSchema(descriptor.key)
                    ?: fail(code, "This literal payload has no supported actual type schema")
            ) {
                is ConstantSchema.Sequence -> {
                    val sequence = value as? ConstantValue.Sequence ?: fail(code, "Literal payload does not match its sequence schema")
                    sequence.elements.forEach { validate(it, owner.type(schema.element), code) }
                }
                is ConstantSchema.Record -> {
                    val record = value as? ConstantValue.Record ?: fail(code, "Literal payload does not match its record schema")
                    if (record.fields.keys != schema.fields.keys) fail(code, "Literal record fields do not match its actual type schema")
                    schema.fields.forEach { (name, key) -> validate(record.fields.getValue(name), owner.type(key), code) }
                }
                is ConstantSchema.Literal -> if (value != schema.value)
                    fail(code, "Literal payload does not satisfy its singleton type")
                is ConstantSchema.Scalar -> {
                    val matches = when (schema.shape) {
                        ConstantShape.INT32 -> value is ConstantValue.Integral && value.value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
                        ConstantShape.BOOL -> value is ConstantValue.Bool
                        ConstantShape.FLOAT32 -> value is ConstantValue.FloatBits
                        ConstantShape.FLOAT64 -> value is ConstantValue.DoubleBits
                        ConstantShape.STRING -> value is ConstantValue.Text
                        ConstantShape.NULL -> value === ConstantValue.NullValue
                        ConstantShape.TYPE ->
                            value is ConstantValue.TypeValue &&
                                run {
                                    type(value.type, code)
                                    true
                                }
                        ConstantShape.NBT ->
                            value is ConstantValue.Nbt &&
                                run {
                                    try {
                                        top.mcfpp.nbt.tags.Tag.toNBT(value.snbt)
                                        true
                                    } catch (_: Exception) {
                                        fail(code, "Literal NBT payload is malformed")
                                    }
                                }
                    }
                    if (!matches) fail(code, "Literal payload does not match its actual type schema")
                }
            }
            return
        }
        val expected = when (value) {
            is ConstantValue.Integral -> {
                if (value.value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) fail(code, "Integer literal is outside int range")
                TypeKind.INT
            }
            is ConstantValue.Bool -> TypeKind.BOOL
            is ConstantValue.FloatBits, is ConstantValue.DoubleBits -> TypeKind.FLOAT
            is ConstantValue.Text -> TypeKind.STRING
            else -> fail(code, "This literal payload has no supported actual type schema")
        }
        if (descriptor.kind != expected) fail(code, "Literal payload does not match its actual type")
    }

}
