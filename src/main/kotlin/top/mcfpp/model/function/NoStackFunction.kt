package top.mcfpp.model.function

import top.mcfpp.model.scope.NoStackFunctionScope

class NoStackFunction(
    identifier: String,
    private val lexicalOwner: Function,
    private val nestResource: Boolean = true,
) : Function(identifier, context = null) {

    override val namespaceID: top.mcfpp.lib.NamespaceID
        get() = if (nestResource && lexicalOwner !== nullFunction)
            lexicalOwner.namespaceID.child(identifierWithParamType) else super.namespaceID

    init {
        this.parent.add(lexicalOwner)
        scope = NoStackFunctionScope(lexicalOwner.scope)
        this.returnType = lexicalOwner.returnType
        this.returnVar = lexicalOwner.returnVar
    }

}
