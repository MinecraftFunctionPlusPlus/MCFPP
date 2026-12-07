package top.mcfpp.antlr

/** A type keyword can also be a field name when the field grammar admits it. */
internal val mcfppParser.TemplateFieldDeclarationContext.fieldName: String
    get() = top.mcfpp.syntax.IdentifierSyntax.canonicalName((Identifier() ?: JTEXT()).text)

internal fun mcfppParser.TemplateFieldDeclarationContext.declaredFieldType(): mcfppParser.TypeContext? =
    templateType()?.singleTemplateFieldType()?.type() ?: templateType()?.unionTemplateFieldType()?.let { union ->
        object : mcfppParser.TypeContext(null, -1) {
            override fun typeBody() = object : mcfppParser.TypeBodyContext(null, -1) {
                override fun unionType() = object : mcfppParser.UnionTypeContext(null, -1) {
                    override fun type(): MutableList<mcfppParser.TypeContext> = union.type()
                }
            }
        }
    }
