package top.mcfpp.library.api

import top.mcfpp.doc.DocumentationModel
import top.mcfpp.doc.EditorAnnotations
import top.mcfpp.library.compiler.LibraryIdentity
import top.mcfpp.util.LogLevel
import top.mcfpp.util.LogProcessor
import java.nio.file.Path
import java.util.Collections

internal enum class DiagnosticSeverity(val wireName: String) { ERROR("error"), WARNING("warning"), INFO("info") }

internal data class CompilerDiagnostic(
    val code: String,
    val severity: DiagnosticSeverity,
    val message: String,
    val entry: String? = null,
    val library: LibraryIdentity? = null,
    val byteOffset: Long? = null,
    val section: Int? = null,
    val record: Long? = null,
    val line: Int? = null,
    val column: Int? = null,
    val detail: String = message,
) {
    val isError: Boolean get() = severity == DiagnosticSeverity.ERROR

    fun toMap(): Map<String, Any> = Collections.unmodifiableMap(buildMap {
        put("code", code); put("severity", severity.wireName); put("message", message)
        library?.let { put("coordinate", it.library.coordinate); put("version", it.library.version); put("classifier", it.classifier) }
        entry?.let { put("entry", it) }
        byteOffset?.let { put("byteOffset", it) }
        section?.let { put("section", it) }
        record?.let { put("record", it) }
        line?.let { put("line", it) }
        column?.let { put("column", it) }
    })

    companion object {
        fun captured(event: LogProcessor.CapturedDiagnostic, includePosition: Boolean = false) = CompilerDiagnostic("MCFPP_COMPILER", when (event.level) {
            LogLevel.ERROR -> DiagnosticSeverity.ERROR
            LogLevel.WARN -> DiagnosticSeverity.WARNING
            else -> DiagnosticSeverity.INFO
        }, event.message, event.source?.file, line = event.source?.line.takeIf { includePosition },
            column = event.source?.column.takeIf { includePosition }, detail = event.detail)
    }
}

internal data class KernelGeneratedFile(val path: String, val content: String) {
    fun toMap(): Map<String, String> = Collections.unmodifiableMap(mapOf("path" to path, "content" to content))
}

internal data class KernelTimings(val preparationNanos: Long, val compilationNanos: Long,
                                  val restorationNanos: Long, val totalNanos: Long) {
    fun toMap(): Map<String, Long> = mapOf("preparationNanos" to preparationNanos, "compilationNanos" to compilationNanos,
        "restorationNanos" to restorationNanos, "totalNanos" to totalNanos)
}

internal data class KernelCompilationResult(
    val compilerErrors: Int,
    val kernelUsable: Boolean,
    val loadedLibraries: Int,
    val diagnostics: List<CompilerDiagnostic>,
    val files: List<KernelGeneratedFile>,
    val timings: KernelTimings,
) {
    val success: Boolean get() = compilerErrors == 0 && diagnostics.none { it.isError }

    fun toMap(): Map<String, Any> = Collections.unmodifiableMap(mapOf(
        "success" to success, "kernelUsable" to kernelUsable,
        "compilerErrors" to compilerErrors, "loadedLibraries" to loadedLibraries,
        "diagnostics" to Collections.unmodifiableList(diagnostics.map(CompilerDiagnostic::toMap)),
        "files" to Collections.unmodifiableList(if (success) files.map(KernelGeneratedFile::toMap) else emptyList()),
        "timings" to timings.toMap(),
    ))
}

internal data class CompilerOutput(val kind: String, val path: Path) {
    fun toMap(): Map<String, Any> = Collections.unmodifiableMap(mapOf("kind" to kind, "path" to path))
}

internal data class CompilerResult(
    val errors: Int,
    val loadedLibraries: Int,
    val loadedModules: Int,
    val diagnostics: List<CompilerDiagnostic>,
    val outputs: List<CompilerOutput>,
    val documentation: DocumentationModel?,
    val annotations: List<EditorAnnotations.Entry>?,
) {
    val success: Boolean get() = errors == 0 && diagnostics.none { it.isError }

    fun toMap(): Map<String, Any> = Collections.unmodifiableMap(buildMap {
        put("success", success)
        put("loadedLibraries", loadedLibraries)
        put("loadedModules", loadedModules)
        put("compilerErrors", errors)
        put("diagnostics", Collections.unmodifiableList(diagnostics.map(CompilerDiagnostic::toMap)))
        put("outputs", Collections.unmodifiableList(outputs.map(CompilerOutput::toMap)))
        documentation?.let { put("documentation", it) }
        annotations?.let { put("annotations", it) }
    })
}
