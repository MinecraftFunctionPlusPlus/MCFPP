package top.mcfpp.io

import top.mcfpp.library.syntax.canonicalName

import top.mcfpp.language.VersionPreprocessor
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType.getString
import com.mojang.brigadier.arguments.StringArgumentType.string
import com.mojang.brigadier.builder.LiteralArgumentBuilder.literal
import com.mojang.brigadier.builder.RequiredArgumentBuilder.argument
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.Project
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.antlr.*
import top.mcfpp.mni.expand.PreparedNativeDirectory
import top.mcfpp.library.compiler.FunctionDeclarations
import top.mcfpp.library.model.ImportRecord
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.ObjectCompoundData
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionTag
import top.mcfpp.model.scope.FileScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.scope.NamespaceScope
import top.mcfpp.util.LogProcessor
import top.mcfpp.syntax.SourceParser
import top.mcfpp.util.StringHelper.pathToNamespace
import top.mcfpp.util.StringHelper.toSnakeCase
import java.io.File
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes

/**
 * 表示一个MCFPP文件
 */
class MCFPPFile : File {

    val field: FileScope = FileScope { sourceImports }

    val unsolvedImports = hashMapOf<String, String>()

    private val sourceImports get() = if (this in Project.trees) parsedSourceImports else emptyList()
    private val parsedSourceImports by lazy {
        FunctionDeclarations.environment(
            namespace.identifier, (Project.trees.getValue(this) as mcfppParser.CompilationUnitContext).importDeclaration()
        ) { emptyList() }.imports
    }

    private fun declaredImports(): List<ImportRecord> =
        sourceImports + unsolvedImports.mapNotNull { (namespace, name) ->
            val member = name.takeUnless { it == "*" }
            if (sourceImports.any { it.targetNamespace == namespace && it.member == member }) null
            else ImportRecord(namespace, member, null, null, emptyList())
        }

    /**
     * 此文件对应的命名空间，默认为文件的父目录和源代码目录的相对路径
     */
    var namespace: Namespace

    val topFunction: Function = Function(this.name.toSnakeCase() + "__top__", context = null).apply {
        tags.add(FunctionTag.LOAD)
    }

    var syntaxError = false
    private var sourceSnapshot: String? = null

    internal val documentation by lazy {
        top.mcfpp.doc.SourceDocumentation(this, tree() as mcfppParser.CompilationUnitContext)
    }

    constructor(path: String) : super(path) {
        val relativePath = Project.config.sourcePath!!.toAbsolutePath()
            .relativize(toPath().toAbsolutePath().parent).toString()
        val namespaceName = if (relativePath.isEmpty()) {
            Project.config.rootNamespace
        } else {
            Project.config.rootNamespace + "." + relativePath.pathToNamespace().toSnakeCase()
        }
        namespace = GlobalScope.getOrCreateNamespace(namespaceName)
    }

    constructor(file: File) : this(file.absolutePath)

    internal constructor(path: Path, source: String) : this(path.toFile()) {
        sourceSnapshot = source
    }

    /** A loaded declaration has a namespace and imports, but no source file to reopen. */
    internal constructor(namespace: Namespace): super(".") {
        this.namespace = namespace
        field.namespaceField = namespace.scope
    }

    internal fun <T> withDeclarationContext(action: () -> T): T {
        val callerFile = currFile
        val callerNamespace = Project.currNamespace
        try {
            currFile = this
            Project.currNamespace = namespace.identifier
            return action()
        } finally {
            currFile = callerFile
            Project.currNamespace = callerNamespace
        }
    }

    internal constructor(): super("."){
        val str = Project.config.rootNamespace + ".test"
        namespace = GlobalScope.getOrCreateNamespace(str)
    }

    fun token(): CommonTokenStream = Project.tokens.getOrPut(this) {
        val source = try {
            VersionPreprocessor.process(sourceSnapshot ?: readText(Charsets.UTF_8), Project.config.version)
        } catch (e: VersionPreprocessor.Error) {
            syntaxError = true
            LogProcessor.error("Preprocessor error in $absolutePath:${e.line}: ${e.message}")
            ""
        }
        CommonTokenStream(mcfppLexer(CharStreams.fromString(source, absolutePath)))
    }

    fun tree(): ParseTree = Project.trees.getOrPut(this) {
        val tokens = token()
        val parsed = SourceParser.parse(tokens, SourceParser.Mode.STRICT)
        parsed.problems().forEach { problem ->
            val position = parsed.positions().point(problem.span().start())
            LogProcessor.syntaxError(tokens, problem.message(), position.line() + 1, position.column())
        }
        parsed.root()
    }

    /**
     * 编制类型索引
     */
    fun indexType(){
        currFile = this
        Project.currNamespace = namespace.identifier
        val parsedTree = tree()
        if (syntaxError) {
            Project.currNamespace = Project.config.rootNamespace
            currFile = null
            return
        }
        MCFPPTypeVisitor().visit(parsedTree)
        field.namespaceField = namespace.scope
        Project.currNamespace = Project.config.rootNamespace
        currFile = null
    }

    fun runCommand() = withDeclarationContext {
        if (nameWithoutExtension.isNotEmpty()) return@withDeclarationContext
        useLines { lines ->
            for (line in lines) {
                if (!line.startsWith("//>")) return@useLines
                val command = line.substring(3).trim()
                val parse = dispatcher.parse(command, this)
                try {
                    dispatcher.execute(parse)
                } catch (e: Exception) {
                    LogProcessor.error("Failed to execute command: $command", e)
                }
            }
        }
    }

    /**
     * 编制函数索引
     */
    fun resolveField() {
        if(syntaxError) return
        currFile = this
        Project.currNamespace = namespace.identifier
        resolveImports()
        //检查索引
        field.checkIndex()
        //编译
        MCFPPFieldVisitor().visit(tree())
        Project.currNamespace = Project.config.rootNamespace
        currFile = null
    }

    internal fun resolveImports() {
        for (entry in declaredImports()) {
            val importedNamespace = GlobalScope.getUnsolvedImportNamespace(entry.targetNamespace)
            if (importedNamespace == null) {
                LogProcessor.error("Namespace '${entry.targetNamespace}' not found")
                continue
            }
            val member = entry.member
            if (member == null) {
                if (entry.alias == null) field.importedNamespaceField[importedNamespace.identifier] = importedNamespace.scope
                continue
            }
            val scope = field.importField.getOrPut(importedNamespace.identifier) { NamespaceScope(importedNamespace.identifier) }
            val exposed = entry.alias ?: member
            val declaredType = importedNamespace.scope.getDeclaredType(member) ?: importedNamespace.scope.getObject(member)
            if (declaredType != null) {
                if (entry.alias == null) scope.addDeclaredType(declaredType)
                else {
                    if (declaredType is DataTemplate && declaredType !is ObjectCompoundData) scope.addTemplate(exposed, declaredType, true)
                    scope.putResolvedAlias(exposed, declaredType.getType(), true)
                }
                if (declaredType is DataTemplate && entry.alias == null) {
                    declaredType.companionObject?.let { scope.addObject(it.identifier, it) }
                }
            } else if (importedNamespace.scope.containType(member)) {
                importedNamespace.scope.getType(member)?.let { scope.putResolvedAlias(exposed, it, true) }
            }
        }
    }

    /** Functions in other source files become available once their signatures have been indexed. */
    internal fun completeFunctionImports() {
        if (syntaxError) return
        for (entry in declaredImports()) {
            val name = entry.member ?: continue
            val namespace = GlobalScope.getUnsolvedImportNamespace(entry.targetNamespace) ?: continue
            val candidates = namespace.scope.getFunctionCandidates(name)
            if (candidates.isNotEmpty()) {
                field.importField.getValue(namespace.identifier).functions[entry.alias ?: name] = ArrayList(candidates)
            } else if (!namespace.scope.containType(name) && namespace.scope.getDeclaredType(name) == null &&
                namespace.macroDeclarations().none { it.identifier == name } &&
                PreparedNativeDirectory.current()?.hasMacro(namespace.identifier, name, includeMembers = true) != true &&
                !hasPendingMemberMacro(namespace, name)) {
                LogProcessor.error("Imported symbol '${entry.targetNamespace}:$name' not found")
            }
        }
    }

    private fun hasPendingMemberMacro(imported: Namespace, name: String): Boolean =
        Project.trees.any { (file, tree) ->
            file.namespace === imported && !file.syntaxError &&
                (tree as? mcfppParser.CompilationUnitContext)?.typeDeclaration().orEmpty().any { declaration ->
                    val header = declaration.declarations()?.nativeFuncDeclaration()?.receiverNativeFunctionDeclarationPart()
                    (header?.Identifier()?.canonicalName ?: header?.MAP()?.text) == name
                }
        }

    fun runAnnotation(){
        if(syntaxError) return
        currFile = this
        Project.currNamespace = namespace.identifier
        MCFPPAnnotationVisitor().visit(tree())
        Project.currNamespace = Project.config.rootNamespace
        currFile = null
    }

    /**
     * 编译这个文件
     */
    fun compile() {
        if(syntaxError) return
        currFile = this
        Project.currNamespace = namespace.identifier
        //创建默认函数
        val func = Function(
            (nameWithoutExtension + "_default").toSnakeCase(), Project.currNamespace,
            context = null
        )
        Function.currFunction = func
        MCFPPImVisitor().visit(tree())
        Project.currNamespace = Project.config.rootNamespace
        currFile = null
    }

    companion object{

        var currFile: MCFPPFile?
            get() = CompilationSession.currentState.currentFile
            set(value) { CompilationSession.currentState.currentFile = value }

        private val dispatcher = CommandDispatcher<MCFPPFile>().apply {
            register(
                literal<MCFPPFile>("injectedBy")
                    .then(
                        argument<MCFPPFile, String>("className", string())
                            .executes {
                                try {
                                    val clazz = Class.forName(getString(it, "className"), false, Project.classLoader)
                                    LogProcessor.debug("Injecting class $clazz to namespace ${it.source.namespace.identifier}")
                                    it.source.namespace.injectedBy(clazz)
                                    return@executes 1
                                }catch (_: ClassNotFoundException){
                                    LogProcessor.error("Class not found: ${getString(it, "className")}")
                                    return@executes 0
                                }
                            }
                    )
            )
        }

        fun findFiles(inputPath: String): List<Path> {
            val fileList = ArrayList<Path>()
            val matcher = FileSystems.getDefault().getPathMatcher("glob:*.mcfpp")

            val startPath: Path = Paths.get(inputPath.takeWhile { it != '*' && it != '?' })

            try {
                Files.walkFileTree(startPath, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (matcher.matches(file.fileName)) {
                            fileList.add(file)
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch (e: IOException) {
                LogProcessor.error("Error while searching for files: $e")
            }

            // Stable multi-file order: declaration headers, processors and body checks must not
            // depend on the host directory iteration order.
            fileList.sortBy { it.toString() }
            return fileList
        }

    }

}
