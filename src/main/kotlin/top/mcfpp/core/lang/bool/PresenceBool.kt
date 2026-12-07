package top.mcfpp.core.lang.bool

import top.mcfpp.analysis.*
import top.mcfpp.command.Command

/** A field-position predicate materializes a score only when consumed as a value. */
internal class PresenceBool(val source: StorageBinding, val present: Boolean) : RuntimePredicate() {
    override fun prefix(): Command = Command("execute ${if (present) "if" else "unless"}").build(toCommandPart())
    override fun toCommandPart(): Command {
        source.data.materialize(source.place)
        return Command.buildAll("data", source.path)
    }
    override fun negation() = PresenceBool(source, !present)
    override fun clone() = PresenceBool(source, present)
    fun assume(result: Boolean) {
        val fact = source.data.facts.read(source.place)
            ?: source.data.facts.readAccess(source.place, source.data.declarations, source.data.types)
            ?: source.data.declarations[source.place]?.let {
            ValueFacts(TypeKnowledge.Exact(it.declaredType), ValueKnowledge.Unknown)
        } ?: return
        val presentNow = present == result
        val identity = (fact.type as? TypeKnowledge.Exact)?.type
        val descriptor = identity?.let(source.data.types::get)
        val layout = if (presentNow && descriptor != null) RuntimeObjectLayouts.identity(descriptor) ?: fact.readableLayout
            else fact.readableLayout
        source.data.facts.refine(source.place, fact.copy(
            state = if (presentNow) ValueState.INITIALIZED else fact.state,
            readableLayout = layout,
            presence = if (presentNow) Presence.Present else Presence.Absent))
    }
}
