package top.mcfpp.mni.annotation

/** Marks native operations that preserve MCFPP variables and tracked storage, including operations with effects such as chat output. */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
annotation class NoExternalWrites
