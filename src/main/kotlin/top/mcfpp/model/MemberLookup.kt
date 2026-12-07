package top.mcfpp.model

import top.mcfpp.core.lang.Var
import top.mcfpp.model.function.UnknownFunction

/** The outcome of selecting a member from a receiver. */
sealed class MemberLookup<out T : Any> {
    abstract val candidate: T?
    val accessible: Boolean get() = this is Found

    data class Found<T : Any>(override val candidate: T) : MemberLookup<T>()
    data class Inaccessible<T : Any>(override val candidate: T) : MemberLookup<T>()
    data class Rejected<T : Any>(override val candidate: T) : MemberLookup<T>()
    /** The lookup already diagnosed a failure without a recoverable declaration. */
    data object Failed : MemberLookup<Nothing>() {
        override val candidate: Nothing? = null
    }
    data class Ambiguous<T : Any>(val candidates: List<T>) : MemberLookup<T>() {
        override val candidate: T? = null
    }
    data object Missing : MemberLookup<Nothing>() {
        override val candidate: Nothing? = null
    }

    companion object {
        fun <T : Any> of(candidate: T?, accessible: Boolean): MemberLookup<T> = when {
            candidate == null || candidate is UnknownFunction -> Missing
            candidate is Var<*> && candidate.isError -> Rejected(candidate)
            accessible -> Found(candidate)
            else -> Inaccessible(candidate)
        }
    }
}

internal infix fun <T : Any> T?.withAccess(accessible: Boolean): MemberLookup<T> = MemberLookup.of(this, accessible)
