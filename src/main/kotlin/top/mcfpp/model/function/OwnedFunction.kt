package top.mcfpp.model.function

import top.mcfpp.antlr.mcfppParser.CurlBlockContext
import top.mcfpp.lib.NamespaceID

internal val Function.usesStandardCallBody: Boolean
    get() = javaClass == Function::class.java || this is OwnedFunction

/** A generated runtime body that has one lexical declaration as its owner. */
internal class OwnedFunction : Function {
    private val directory: NamespaceID

    constructor(identifier: String, owner: Function, context: CurlBlockContext?) :
        super(identifier, owner.namespace, context) {
        directory = owner.namespaceID
    }

    constructor(prototype: Function) : super(prototype) {
        directory = if (prototype.javaClass == Function::class.java)
            prototype.runtimeResourceId(prototype.identifier) else prototype.namespaceID
    }

    override val namespaceID: NamespaceID
        get() = directory.child(identifier)
}
