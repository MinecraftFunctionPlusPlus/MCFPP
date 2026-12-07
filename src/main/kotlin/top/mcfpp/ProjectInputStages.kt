package top.mcfpp

import java.io.IOException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Paths
import java.util.ServiceLoader
import kotlin.io.path.absolutePathString
import org.apache.logging.log4j.Logger
import top.mcfpp.Project.CompileStage
import top.mcfpp.io.LibBinReader
import top.mcfpp.io.MCFPPFile
import top.mcfpp.library.api.LibraryImportSession
import top.mcfpp.library.compiler.LibraryInputs
import top.mcfpp.library.compiler.ManagedNativeBindings
import top.mcfpp.library.compiler.PortableAnnotationCodec
import top.mcfpp.library.compiler.PortableAnnotationCodecs
import top.mcfpp.library.model.LibraryCompatibility
import top.mcfpp.library.syntax.PackageKey
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.pairCompanion
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionTag
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.util.LogProcessor

internal fun Project.loadProjectInputs(
    installedLibraries: List<LibBinReader.Payload>,
    readSources: Boolean,
    state: Project.State,
) {
    check(libraryImportSession == null) {
        "Library inputs are already open; call Project.init() or Project.closeCompilation() before reading another project"
    }
    compileStage = CompileStage.READ_LIB
    if (config.packs.isNotEmpty()) top.mcfpp.io.VanillaPackInputs.current
    //生成默认命名空间
    GlobalScope.localNamespaces[config.rootNamespace] = Namespace(config.rootNamespace)

    //生成tick/load/init函数
    // Keep the generated game entrypoint distinct from the public tick(callback) API.
    projectTick = Function("__tick", config.rootNamespace, null)
    projectLoad = Function("load", config.rootNamespace, null)
    projectInit = Function("init", config.rootNamespace, null)
    GlobalScope.localNamespaces[config.rootNamespace]!!.scope.addFunction(projectTick, true)
    GlobalScope.localNamespaces[config.rootNamespace]!!.scope.addFunction(projectLoad, true)
    GlobalScope.localNamespaces[config.rootNamespace]!!.scope.addFunction(projectInit, true)
    FunctionTag.TICK.functions.add(projectTick)
    FunctionTag.LOAD.functions.add(projectLoad)
    FunctionTag.LOAD.functions.add(projectInit)

    try {
        for (jar in config.jars) {
            val path = Paths.get(jar)
            require(Files.isRegularFile(path)) { "Cannot find jar at: $jar" }
            URLClassLoader(arrayOf(path.toUri().toURL()), classLoader).also {
                state.libraryClassLoaders += it
                classLoader = it
            }
        }
        val managed = libraryNativeBindings ?: object : ManagedNativeBindings {
            override fun loader(provider: PackageKey?): ClassLoader {
                require(provider == null) { "No trusted plugin registered for $provider" }
                return classLoader
            }
            override fun provider(owner: java.lang.Class<*>): PackageKey? = null
        }
        val codecs = PortableAnnotationCodecs.builtins()
        try {
            ServiceLoader.load(PortableAnnotationCodec::class.java, classLoader).forEach { provider ->
                codecs.register(provider, managed.provider(provider.annotationClass), managed)
            }
            val session = LibraryImportSession(LibraryCompatibility(minecraftVersion = config.version))
            libraryImportSession = session
            session.configureNative(managed, codecs, librarySourceProviders)
            if (!readSources) session.enablePreparedBuiltin()
        } catch (failure: Throwable) {
            codecs.close()
            throw failure
        }
        val sources = LibraryInputs.collect(
            config, CompileSettings.ignoreStdLib, Project::class.java.classLoader, installedLibraries,
        )
        modules.addAll(LibraryInputs.bind(requireNotNull(libraryImportSession), sources))
        state.loadedLibraryCount = sources.size
        refreshLibraryResources()
    } catch (failure: Throwable) {
        runCatching { closeLibraryImports() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
    LibraryInputs.restoreDeclarationEnvironments(GlobalScope.libNamespaces.values + GlobalScope.stdNamespaces.values)
    //函数参数解析
    GlobalScope.importedLibNamespaces.clear()
    //读取所有文件
    if (readSources && config.sourcePath != null) {
        MCFPPFile.findFiles(config.sourcePath!!.absolutePathString()).forEach {
            state.files.add(MCFPPFile(it.toFile()))
        }
    }
    if(readSources && state.files.isEmpty() && config.sourcePath != null){
        LogProcessor.error("Cannot find any mcfpp file in path: ${config.sourcePath}")
    }
    stageProcessor[compileStage.ordinal].forEach { it() }
}

/**
 * 编制类型索引
 */
internal fun Project.indexProjectTypes(files: List<MCFPPFile>, logger: Logger) {
    compileStage = CompileStage.INDEX_TYPE
    if (LogProcessor.level == top.mcfpp.util.LogLevel.DEBUG) LogProcessor.rawDebug(logger, "Generate Type Index...")
    resolveImportedTemplateParents()
    //解析文件
    for (file in files) {
        try {
            file.indexType()
        } catch (e: Exception) {
            LogProcessor.rawError(logger, "Error while generate type index in file \"$file\"")
            LogProcessor.recordProjectError()
            LogProcessor.captureStackTrace(e)
        } finally {
            GlobalScope.importedLibNamespaces.clear()
        }
    }
    pairTemplateCompanions()
    //运行命令
    for (file in files) {
        try {
            file.runCommand()
        } catch (e: Exception) {
            LogProcessor.rawError(logger, "Error while generate run command in file \"$file\"")
            LogProcessor.recordProjectError()
            LogProcessor.captureStackTrace(e)
        } finally {
            GlobalScope.importedLibNamespaces.clear()
        }
    }
    //解析所有泛型类的泛型参数类型
    stageProcessor[compileStage.ordinal].forEach { it() }
}

/** Pair declarations after every include and source type header is available. */
internal fun Project.pairProjectCompanions() {
    (GlobalScope.localNamespaces.values + GlobalScope.libNamespaces.values + GlobalScope.stdNamespaces.values).forEach { namespace ->
        namespace.scope.template.values.forEach { template ->
            pairCompanion(template, namespace.scope.getObject(template.identifier) as? DataTemplate)
        }
    }
}

/**
 * 编制函数索引，解析类/模板成员
 */
internal fun Project.resolveProjectFields(files: List<MCFPPFile>, logger: Logger) {
    compileStage = CompileStage.RESOLVE_FIELD
    if (LogProcessor.level == top.mcfpp.util.LogLevel.DEBUG) LogProcessor.rawDebug(logger, "Generate Function Index...")
    //解析文件
    for (file in files) {
        try {
            file.resolveField()
        } catch (e: IOException) {
            LogProcessor.rawError(logger, "Error while generate function index in file \"$file\"")
            LogProcessor.recordProjectError()
            LogProcessor.captureStackTrace(e)
        } finally {
            GlobalScope.importedLibNamespaces.clear()
        }
    }
    for (file in files) file.withDeclarationContext { file.completeFunctionImports() }
    //继承解析
    GlobalScope.localNamespaces.values.flatMap { it.scope.template.values }.forEach {
        if(it.parent.isEmpty()) it.extends(DataTemplate.baseDataTemplate)
    }
    stageProcessor[compileStage.ordinal].forEach { it() }
}

internal fun Project.runProjectAnnotations(files: List<MCFPPFile>, logger: Logger) {
    compileStage = CompileStage.RUN_ANNOTATION
    if (LogProcessor.level == top.mcfpp.util.LogLevel.DEBUG) LogProcessor.rawDebug(logger, "Run Annotation...")
    //解析文件
    for (file in files) {
        try {
            file.runAnnotation()
        } catch (e: IOException) {
            LogProcessor.rawError(logger, "Error while run annotation in file \"$file\"")
            LogProcessor.recordProjectError()
            LogProcessor.captureStackTrace(e)
        } finally {
            GlobalScope.importedLibNamespaces.clear()
        }
    }
    stageProcessor[compileStage.ordinal].forEach { it() }
}

// 保留工程入口，所有声明算法与状态统一交给同一协调器，供旧调用方和 MNI 保存点使用。
