package top.mcfpp.annotations

/** Documentation and receiver requirements exported with an MNI member's signature. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class EditorMemberDocumentation(val text: String, val requiresConstantReceiver: Boolean = false)
