import org.gradle.kotlin.dsl.get
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.publish.PublishingExtension

plugins {
    kotlin("jvm") version "2.4.10"
    groovy
    application
    id("org.jetbrains.dokka") version "2.1.0"
    `java-library`
    id("maven-publish")
    id("com.gradleup.shadow") version "9.2.2"
}

val GROUP = "top.mcfpp"
val VERSION = "0.2.0"

group = GROUP
version = VERSION

val releaseCompression by configurations.creating
val legacyEditorModules by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
}
// Documentation extraction uses Kotlin PSI independently of the MCFPP runtime and its dependencies.
val apiDocumentation by sourceSets.creating

repositories {
    if (gradle.startParameter.isOffline) {
        mavenLocal { content { includeModule("org.tomlj", "tomlj") } }
    }
    mavenCentral()
    maven("https://jitpack.io")
    maven("https://maven.aliyun.com/nexus/content/groups/public/")
    maven("https://libraries.minecraft.net")
    maven("https://nexus.mcfpp.top/repository/maven-releases/")
}

val log4jVersion = "2.25.3"

dependencies {
    api(project(":mcfpp-syntax"))
    api(project(":mcfpp-library-model"))
    legacyEditorModules("top.mcfpp:nbt:1.0")
    add(apiDocumentation.implementationConfigurationName, kotlin("compiler-embeddable"))
    add(apiDocumentation.implementationConfigurationName, "com.alibaba.fastjson2:fastjson2:2.0.28")
    releaseCompression("com.github.luccappellaro:jzopfli:0.0.4") { isTransitive = false }
    releaseCompression("org.apache.commons:commons-compress:1.28.0")
    releaseCompression("org.tukaani:xz:1.10")
    // The package-manager SDK is loaded through its Java facade at runtime.
    val mcfpmVersion = providers.gradleProperty("mcfpm.version").orElse("0.1.0").get()
    runtimeOnly("moe.afox.mcfpm:core:$mcfpmVersion")
    runtimeOnly("moe.afox.mcfpm:mcfpp-adapter:$mcfpmVersion")
    runtimeOnly("moe.afox.mcfpm:repository-maven:$mcfpmVersion")
    // The all JAR isolates TomlJ's ANTLR 4.11.1 from the MCFPP parser's runtime.
    implementation("org.tomlj:tomlj:1.1.1:all") { isTransitive = false }
    // Kotlin
    implementation(kotlin("reflect"))
    implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.2")
    testImplementation(kotlin("test"))
    testImplementation(kotlin("script-runtime"))
    testImplementation("com.esotericsoftware:kryo:5.6.2")

    // Apache
    implementation("org.apache.logging.log4j:log4j-api:$log4jVersion")
    implementation("org.apache.logging.log4j:log4j-core:$log4jVersion")
    implementation("org.apache.logging.log4j:log4j-slf4j-impl:$log4jVersion")
    implementation("org.apache.commons:commons-lang3:3.18.0")

    // Required at runtime by top.mcfpp:nbt:1.0 (whose published POM omits transitive deps);
    // Shadow minimize trims unused classes from the distribution JAR.
    implementation("com.google.guava:guava:33.4.5-jre")
    implementation("it.unimi.dsi:fastutil:8.5.12")

    // Mojang
    implementation("com.mojang:brigadier:1.3.10")

    // CommonMark
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.commonmark:commonmark-ext-heading-anchor:0.21.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.20.0")
    implementation("org.commonmark:commonmark-ext-task-list-items:0.21.0")
    implementation("fr.brouillard.oss:commonmark-ext-notifications:1.1.0")

    // Others
    implementation("info.debatty:java-string-similarity:2.0.0")
    implementation("com.alibaba.fastjson2:fastjson2:2.0.28")
    implementation("info.picocli:picocli:4.7.7")
    implementation("org.jline:jline:3.30.6")
    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j.debug:0.22.0")
}

tasks.register<JavaExec>("exportKotlinApiDocs") {
    group = "documentation"
    description = "Export public Kotlin MNI declarations and KDoc for website hover cards."
    dependsOn(apiDocumentation.classesTaskName)
    classpath = apiDocumentation.runtimeClasspath
    mainClass.set("top.mcfpp.tools.KotlinApiDocsKt")
    val sourceRoot = layout.projectDirectory.dir("src/main/kotlin")
    val destination = layout.buildDirectory.file("docs/kotlin-api.json")
    inputs.dir(sourceRoot.dir("top/mcfpp/mni/api"))
    inputs.dir(sourceRoot.dir("top/mcfpp/annotations"))
    inputs.file(sourceRoot.file("top/mcfpp/command/Command.kt"))
    outputs.file(destination)
    args(sourceRoot.asFile.absolutePath, destination.get().asFile.absolutePath, "$GROUP:mni-api@$VERSION")
}

tasks.register<JavaExec>("exportStdlibProviderDocs") {
    group = "documentation"
    description = "Index KDoc on Kotlin providers used by the standard library."
    dependsOn(apiDocumentation.classesTaskName)
    classpath = apiDocumentation.runtimeClasspath
    mainClass.set("top.mcfpp.tools.KotlinApiDocsKt")
    val sourceRoot = layout.projectDirectory.dir("src/main/kotlin")
    val destination = layout.buildDirectory.file("docs/stdlib-providers.json")
    inputs.dir(sourceRoot.dir("top/mcfpp/mni"))
    outputs.file(destination)
    args(sourceRoot.asFile.absolutePath, destination.get().asFile.absolutePath, "$GROUP:stdlib@$VERSION", "--providers")
}

tasks.register<JavaExec>("analyzeKotlinApiSnippets") {
    group = "documentation"
    description = "Parse website Kotlin snippets into reference and call facts."
    dependsOn(apiDocumentation.classesTaskName)
    classpath = apiDocumentation.runtimeClasspath
    mainClass.set("top.mcfpp.tools.KotlinSnippetFactsKt")
    val request = layout.buildDirectory.file("docs/kotlin-snippets-input.json")
    val result = layout.buildDirectory.file("docs/kotlin-snippets-analysis.json")
    inputs.file(request)
    outputs.file(result)
    args(request.get().asFile.absolutePath, result.get().asFile.absolutePath)
}

tasks.register<JavaExec>("exportMcfppApiDocs") {
    group = "documentation"
    description = "Export explicit core MCFPP declarations and doc comments for website hover cards."
    dependsOn(tasks.compileKotlin, tasks.compileJava)
    classpath = sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    mainClass.set("top.mcfpp.doc.McfppApiDocsKt")
    val sourceRoot = layout.projectDirectory.dir("src/main/mcfpp/lang")
    val destination = layout.buildDirectory.file("docs/mcfpp-api.json")
    inputs.dir(sourceRoot)
    outputs.file(destination)
    args(sourceRoot.asFile.absolutePath, destination.get().asFile.absolutePath, "$GROUP:stdlib@$VERSION")
}

tasks.register<JavaExec>("exportStdlibApiDocs") {
    group = "documentation"
    description = "Compile the standard library from source and export its API inventory."
    dependsOn(tasks.compileKotlin, tasks.compileJava)
    classpath = files(sourceSets.main.get().output.classesDirs, "src/main/resources") + configurations.runtimeClasspath.get()
    mainClass.set("top.mcfpp.doc.StdlibApiDocs")
    val destination = layout.buildDirectory.file("docs/stdlib-api.json")
    args(projectDir.absolutePath, destination.get().asFile.absolutePath, VERSION,
        providers.gradleProperty("stdlibDocTarget").getOrElse("26.3"))
    maxHeapSize = "3g"
}

tasks.shadowJar {
    archiveClassifier.set("") // 生成的jar不带classifier，方便运行
    manifest {
        attributes("Main-Class" to "top.mcfpp.MCFPPKt", "Implementation-Version" to VERSION, "Enable-Native-Access" to "ALL-UNNAMED")
    }
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
    minimize{
        exclude(dependency("org.apache.logging.log4j:.*"))
        // Kotlin loads the reflection implementation dynamically from the runtime.
        exclude(dependency("org.jetbrains.kotlin:kotlin-reflect:.*"))
        // The reflected package-manager facade also needs the complete Kotlin runtime.
        exclude(dependency("org.jetbrains.kotlin:kotlin-stdlib.*:.*"))
        // The Java facade is reflected; its SDK and transitive runtime classes are roots.
        exclude(dependency("moe.afox.mcfpm:.*:.*"))
        exclude(dependency("org.jline:jline:.*"))
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("junit.jupiter.extensions.autodetection.enabled", "true")
    systemProperty("mcfpp.irFallbackReport", providers.gradleProperty("mcfpp.irFallbackReport").orElse("false").get())
    forkEvery = 0
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(2)
    maxHeapSize = "1g"
    doFirst { systemProperty("mcfpp.compiler.classpath", sourceSets.main.get().runtimeClasspath.asPath) }
}

tasks.jar{
    // Keep the ordinary JAR from overwriting the standalone runtime.
    archiveClassifier.set("plain")
    manifest{
        attributes("Main-Class" to "top.mcfpp.MCFPPKt", "Implementation-Version" to VERSION)
    }
    duplicatesStrategy = DuplicatesStrategy.INCLUDE

    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")

    isZip64 = true
}

tasks.withType<JavaCompile> {
    // 关键点：通过 forkOptions 设置 JVM 参数
    options.forkOptions.jvmArgs = listOf(
        "-Duser.language=en",
        "-Duser.country=US"
    )
    // 确保启用 fork 模式
    options.isFork = true
}

kotlin {
    jvmToolchain(25)
    sourceSets.named("test") {
        // Compile the actual Kotlin examples used by the source-integration checks.
        kotlin.srcDirs("examples/mni/damage/provider/kotlin", "examples/mni/repeat/provider/kotlin",
            "examples/mni/raycast/provider/kotlin", "examples/mni/score-mapping/provider/kotlin",
            "examples/mni/comparison/provider/kotlin")
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_25)
}

// Generate closed, immutable import directories on the desktop JVM. The browser keeps the
// complete stdlib bundle; only its currently supported Playground target needs a prepared plan.
val builtinPlanResources = layout.buildDirectory.dir("generated/builtin-plans")
val prepareBuiltinImportPlan by tasks.registering(JavaExec::class) {
    group = "build"
    description = "Prepare Playground symbol/signature/layout/native-binding indexes."
    dependsOn(tasks.compileKotlin, tasks.compileJava)
    classpath = files(sourceSets.main.get().output.classesDirs) + configurations.runtimeClasspath.get()
    mainClass.set("top.mcfpp.library.compiler.BuiltinImportPlanGenerator")
    inputs.file("src/main/resources/datapack/targets/1.21.8/bin.mclib")
    inputs.files(sourceSets.main.get().output.classesDirs).withPropertyName("compilerClasses")
    outputs.dir(builtinPlanResources)
    args(file("src/main/resources").absolutePath, builtinPlanResources.get().asFile.absolutePath, "1.21.8")
}

tasks.processResources {
    dependsOn(prepareBuiltinImportPlan)
    from(builtinPlanResources)
}

tasks.register<JavaExec>("rebuildStdlib") {
    group = "build"
    description = "Rebuild bundled standard libraries and scalar math resources from source."
    dependsOn(tasks.compileKotlin, tasks.compileJava)
    classpath = files(sourceSets.main.get().output.classesDirs, "src/main/resources") + configurations.runtimeClasspath.get()
    mainClass.set("top.mcfpp.library.compiler.BuiltinLibraryGenerator")
    args(projectDir.absolutePath)
    providers.gradleProperty("stdlibTargets").orNull?.split(",")?.let { args(it) }
    maxHeapSize = "3g"
}

tasks.withType<JavaCompile>{
    options.encoding = "UTF-8"
}

application {
    applicationName = "mcfpp"
    mainClass.set("top.mcfpp.MCFPPKt")
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        // Fastjson2 still uses Unsafe memory access on JDK 25.
        "--sun-misc-unsafe-memory-access=allow"
    )
    applicationDistribution.from("LICENSE", "INSTALL.md", "RELEASE-NOTES.md")
}

tasks.named<org.gradle.api.tasks.application.CreateStartScripts>("startScripts") {
    outputDir = layout.buildDirectory.dir("launchers/mcfpp-dev").get().asFile
}

tasks.named<org.gradle.api.tasks.application.CreateStartScripts>("startShadowScripts") {
    outputDir = layout.buildDirectory.dir("launchers/mcfpp").get().asFile
}

tasks.register<Jar>("mniExamplesJar") {
    group = "build"
    description = "Package the Kotlin MNI example providers, including the comparison bootstrap."
    dependsOn(tasks.compileTestKotlin)
    archiveFileName.set("mni-example-providers.jar")
    from(layout.buildDirectory.dir("classes/kotlin/test")) { include("example/**") }
}

val editorMetadataDir = layout.buildDirectory.dir("generated/editor-metadata")
val exportEditorValueMembers by tasks.registering(JavaExec::class) {
    group = "build"
    description = "Export registered builtin value members and their Kotlin sources for editor tooling."
    dependsOn(tasks.compileKotlin, tasks.compileJava)
    classpath = files(sourceSets.main.get().output.classesDirs, sourceSets.main.get().resources.srcDirs) +
        configurations.runtimeClasspath.get()
    mainClass.set("top.mcfpp.doc.EditorValueMembersExporter")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    val kotlinSources = layout.projectDirectory.dir("src/main/kotlin")
    val destination = editorMetadataDir.map { it.file("editor/value-members.json") }
    inputs.dir(kotlinSources)
    inputs.dir(layout.projectDirectory.dir("src/main/mcfpp"))
    inputs.dir(layout.projectDirectory.dir("src/main/resources/datapack"))
    outputs.dir(editorMetadataDir)
    doFirst {
        args = listOf(destination.get().asFile.absolutePath, kotlinSources.asFile.absolutePath)
    }
}

tasks.shadowJar {
    dependsOn(exportEditorValueMembers)
    from(editorMetadataDir)
}

tasks.jar {
    dependsOn(exportEditorValueMembers)
    from(editorMetadataDir)
}

val editorRuntimeJar by tasks.registering(Jar::class) {
    group = "build"
    description = "Lightweight compiler syntax, library-model, and editor metadata JAR for LSP and IDE plugins."
    dependsOn(legacyEditorModules, exportEditorValueMembers)
    archiveClassifier.set("editor")
    from(sourceSets.main.get().output.classesDirs) {
        include("top/mcfpp/antlr/**")
    }
    from(editorMetadataDir)
    from("src/main/resources") {
        include("testing/assertions.mcfpp")
    }
    from({ legacyEditorModules.map(::zipTree) }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val stdlibIndexJar by tasks.registering(Jar::class) {
    group = "build"
    description = "Standalone standard-library bin.mclib archive for language server distributions."
    archiveClassifier.set("stdlib-index")
    from("src/main/resources") {
        include("datapack/bin.mclib", "datapack/targets/*/bin.mclib")
    }
}

val editorMetadataJar by tasks.registering(Jar::class) {
    archiveClassifier.set("editor-metadata")
    from(exportEditorValueMembers.map { editorMetadataDir.get() })
    from("src/main/resources") { include("testing/assertions.mcfpp", "minecraft-registries/*.tsv") }
}

val stdlibSourcesJar by tasks.registering(Jar::class) {
    archiveClassifier.set("stdlib-sources")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    into("stdlib") {
        from("mcfpp.json")
        from("src/main/mcfpp") { into("src/main/mcfpp") }
        from("src/main/resources/testing/assertions.mcfpp") { into("src/main/mcfpp/test") }
    }
}

val sourcesJar by tasks.registering(Jar::class) {
    archiveClassifier.set("sources")
    from("src/main/java")
    from("src/main/kotlin")
    from("mcfpp-syntax/src/main/java")
    from("mcfpp-library-model/src/main/kotlin")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

fun exposeCompilerArtifact(name: String, purpose: String, jar: TaskProvider<out Jar>) {
    configurations.consumable(name) {
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(purpose))
        outgoing.artifact(jar)
    }
}

exposeCompilerArtifact("compilerCliElements", "mcfpp-cli", tasks.shadowJar)
exposeCompilerArtifact("compilerSourcesElements", "mcfpp-sources", sourcesJar)
exposeCompilerArtifact("editorMetadataElements", "mcfpp-editor-metadata", editorMetadataJar)
exposeCompilerArtifact("stdlibIndexElements", "mcfpp-stdlib-index", stdlibIndexJar)
exposeCompilerArtifact("stdlibSourcesElements", "mcfpp-stdlib-sources", stdlibSourcesJar)

application.applicationDistribution.from(sourcesJar) { into("lib") }

distributions {
    main { distributionBaseName.set("mcfpp-dev") }
    named("shadow") { distributionBaseName.set("mcfpp") }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val releaseSources by tasks.registering(Zip::class) {
    group = "distribution"
    description = "Freeze the current release sources, including files not yet committed to Git."
    archiveBaseName.set("mcfpp")
    archiveClassifier.set("source")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    into("mcfpp-$VERSION-source") {
        from(projectDir) {
            include("src/**", "gradle/**", "gradlew", "gradlew.bat", "build.gradle.kts", "settings.gradle.kts",
                "README.md", "README_CN.md", "LICENSE", "INSTALL.md", "RELEASE-NOTES.md", "docs/**", "examples/**",
                "mcfpp.json", "mcfpp.toml", "mcfpp-packages.json", ".gitignore", ".editorconfig", "build-support/**",
                "mcfpp-syntax/**", "mcfpp-library-model/**")
            exclude("**/build/**", "**/.gradle/**", "**/.idea/**", "**/.kotlin/**", "**/.mcfpp/**",
                "examples/**/mcfpp.lock")
        }
        from("examples/unit-testing/mcfpp.lock") { into("examples/unit-testing") }
    }
}

val releaseShadowJar by tasks.registering(ShadowJar::class) {
    description = "Shrink runtime dependencies using production classes only."
    archiveFileName.set("MCFPP-$VERSION.jar")
    destinationDirectory.set(layout.buildDirectory.dir("release-intermediates/runtime"))
    from(sourceSets.main.get().output)
    dependsOn(exportEditorValueMembers)
    from(editorMetadataDir)
    configurations.set(setOf(project.configurations.runtimeClasspath.get()))
    sourceSetsClassesDirs.setFrom(sourceSets.main.get().output.classesDirs.filter { it.isDirectory })
    manifest { attributes("Main-Class" to "top.mcfpp.MCFPPKt", "Implementation-Version" to VERSION, "Enable-Native-Access" to "ALL-UNNAMED") }
    exclude("META-INF/INDEX.LIST", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA",
        "META-INF/versions/**/module-info.class", "module-info.class")
    filesMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
    mergeServiceFiles()
    minimize()
    // Retain reflection/service entry points as roots. Shadow's minimize.exclude also
    // excludes their entire dependency subtrees, including most unused fastutil classes.
    apiJars.setFrom(provider {
        project.configurations.runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts.filter {
            val module = it.moduleVersion.id
            module.group in setOf("org.apache.logging.log4j", "moe.afox.mcfpm", "org.jline") ||
                module.group == "org.jetbrains.kotlin" &&
                    (module.name == "kotlin-reflect" || module.name.startsWith("kotlin-stdlib")) ||
                module.group == "top.mcfpp" && module.name == "nbt"
        }.map { it.file }
    })
    toMinimize.setFrom(project.configurations.runtimeClasspath.get() - apiJars)
}

val compileReleaseTools by tasks.registering(JavaCompile::class) {
    source(fileTree("build-support") { include("*.java") })
    classpath = releaseCompression
    destinationDirectory.set(layout.buildDirectory.dir("release-tools/classes"))
    javaCompiler.set(javaToolchains.compilerFor { languageVersion.set(JavaLanguageVersion.of(25)) })
}

val releaseJava = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
val releaseCache = layout.buildDirectory.dir("release-compression-cache")

fun registerReleaseCompression(name: String, mode: String, input: Provider<RegularFile>, output: Provider<RegularFile>) =
    tasks.register<JavaExec>(name) {
        group = "distribution"
        description = "Compress $name for minimum distribution size."
        dependsOn(compileReleaseTools)
        classpath = files(compileReleaseTools.flatMap { it.destinationDirectory }) + releaseCompression
        mainClass.set("ReleasePackager")
        javaLauncher.set(releaseJava)
        maxHeapSize = "2g"
        inputs.file(input)
        inputs.property("mode", mode)
        outputs.file(output)
        doFirst { args = listOf(mode, input.get().asFile.absolutePath, output.get().asFile.absolutePath,
            releaseCache.get().asFile.absolutePath) }
    }

val releaseRuntime = layout.buildDirectory.file("release-objects/MCFPP-$VERSION.jar")
val playgroundRuntime = layout.buildDirectory.file("playground/MCFPP-$VERSION.jar")
// Preserve the source shadow JAR and every stdlib target; verify the derived runtime losslessly.
val playgroundJar = registerReleaseCompression("playgroundJar", "browser-jar", tasks.shadowJar.flatMap { it.archiveFile }, playgroundRuntime)
playgroundJar.configure {
    val provenance = layout.buildDirectory.file("playground/MCFPP-$VERSION.jar.source.json")
    outputs.file(provenance)
    doLast {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                DigestOutputStream(OutputStream.nullOutputStream(), digest).use { input.copyTo(it) }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        provenance.get().asFile.writeText(groovy.json.JsonOutput.toJson(mapOf(
            "schema" to 1, "packaging" to "stdlib-chunks/1",
            "sourceSha256" to sha256(tasks.shadowJar.get().archiveFile.get().asFile),
            "sha256" to sha256(playgroundRuntime.get().asFile)
        )) + "\n")
    }
}
val releaseJar = registerReleaseCompression("releaseJar", "jar", releaseShadowJar.flatMap { it.archiveFile }, releaseRuntime)

val releaseStartScripts by tasks.registering(org.gradle.api.tasks.application.CreateStartScripts::class) {
    dependsOn(releaseJar)
    applicationName = "mcfpp"
    mainClass.set(application.mainClass)
    defaultJvmOpts = application.applicationDefaultJvmArgs
    classpath = files(releaseRuntime)
    outputDir = layout.buildDirectory.dir("launchers/mcfpp-release").get().asFile
}

distributions.create("release") {
    distributionBaseName.set("mcfpp")
    contents {
        from("LICENSE", "INSTALL.md", "RELEASE-NOTES.md")
        into("lib") { from(files(releaseRuntime).builtBy(releaseJar)) }
        into("bin") {
            from(releaseStartScripts)
            filePermissions { unix("rwxr-xr-x") }
        }
    }
}

val releaseDistZip = tasks.named<Zip>("releaseDistZip") {
    destinationDirectory.set(layout.buildDirectory.dir("release-intermediates/distributions"))
}
val releaseDistTar = tasks.named<Tar>("releaseDistTar") {
    destinationDirectory.set(layout.buildDirectory.dir("release-intermediates/distributions"))
}
val compactReleaseZip = layout.buildDirectory.file("release-objects/mcfpp-$VERSION.zip")
val compactReleaseTar = layout.buildDirectory.file("release-objects/mcfpp-$VERSION.tar.xz")
val releaseSourceTar by tasks.registering(Tar::class) {
    dependsOn(releaseSources)
    archiveFileName.set("mcfpp-$VERSION-source.tar")
    destinationDirectory.set(layout.buildDirectory.dir("release-intermediates/distributions"))
    from(provider { zipTree(releaseSources.get().archiveFile.get().asFile) })
}
val compactSourceArchive = layout.buildDirectory.file("release-objects/mcfpp-$VERSION-source.tar.xz")
val compactSourcesJar = layout.buildDirectory.file("release-objects/MCFPP-$VERSION-sources.jar")
val releaseZip = registerReleaseCompression("releaseZip", "zip", releaseDistZip.flatMap { it.archiveFile }, compactReleaseZip)
val releaseTar = registerReleaseCompression("releaseTar", "xz", releaseDistTar.flatMap { it.archiveFile }, compactReleaseTar)
val releaseSourceArchive = registerReleaseCompression("releaseSourceArchive", "xz", releaseSourceTar.flatMap { it.archiveFile }, compactSourceArchive)
val releaseApiSources = registerReleaseCompression("releaseApiSources", "zip", sourcesJar.flatMap { it.archiveFile }, compactSourcesJar)

tasks.register<Sync>("release") {
    group = "distribution"
    description = "Stage the $VERSION CLI, archives, frozen sources and SHA-256 checksums."
    dependsOn(releaseJar, releaseZip, releaseTar, releaseSourceArchive, releaseApiSources)
    from(releaseRuntime, compactReleaseZip, compactReleaseTar, compactSourceArchive, compactSourcesJar)
    into(layout.buildDirectory.dir("releases/$VERSION"))
    doLast {
        val artifacts = destinationDir.listFiles()!!.filter {
            it.extension in setOf("jar", "zip", "xz")
        }.sortedBy { it.name }
        val hashes = artifacts.associate { artifact ->
            val digest = MessageDigest.getInstance("SHA-256")
            artifact.inputStream().use { input ->
                DigestOutputStream(OutputStream.nullOutputStream(), digest).use { output -> input.copyTo(output) }
            }
            artifact.name to digest.digest().joinToString("") { "%02x".format(it) }
        }
        destinationDir.resolve("SHA256SUMS").writeText(hashes.entries.joinToString("") { (name, hash) -> "$hash  $name\n" })
        destinationDir.resolve("release-manifest.json").writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(
            mapOf("schema" to 1, "version" to VERSION, "java" to 25, "gradle" to gradle.gradleVersion,
                "sourceArchive" to compactSourceArchive.get().asFile.name, "sha256" to hashes)
        )) + "\n")
    }
}

tasks.register<Exec>("verifyDistribution") {
    group = "verification"
    description = "Compile a generic NBT reference with the standalone distribution JAR."
    dependsOn(tasks.shadowJar)
    val smokeRoot = layout.buildDirectory.dir("distribution-smoke")
    val launcher = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
    doFirst {
        val root = smokeRoot.get().asFile.apply { mkdirs() }
        root.resolve("mcfpp.toml").writeText("""
            schema = 1
            name = "distribution-smoke"
            namespace = "distribution_smoke"
            version = "1.21.8"
        """.trimIndent() + "\n")
        root.resolve("src/main/mcfpp").mkdirs()
        file("src/test/resources/distribution/nbt-reference.mcfpp")
            .copyTo(root.resolve("src/main/mcfpp/main.mcfpp"), overwrite = true)
        workingDir(root)
        commandLine(listOf(launcher.get().executablePath.asFile) + application.applicationDefaultJvmArgs +
            listOf("-jar", tasks.shadowJar.get().archiveFile.get().asFile, "build", "--offline"))
    }
}

val isSnapshotVersion = provider { project.version.toString().endsWith("-SNAPSHOT") }
val nexusBaseUrl = providers.gradleProperty("nexusBaseUrl").orElse("https://nexus.mcfpp.top")
val nexusReleasesRepository = providers.gradleProperty("nexusReleasesRepository").orElse("maven-releases")
val nexusSnapshotsRepository = providers.gradleProperty("nexusSnapshotsRepository").orElse("maven-snapshots")
// Keep secrets out of the repository: provide nexusUsername/nexusPassword in ~/.gradle/gradle.properties
// or via ORG_GRADLE_PROJECT_nexusUsername / ORG_GRADLE_PROJECT_nexusPassword.
val nexusRepositoryUrl = provider {
    val repositoryName = if(isSnapshotVersion.get()) nexusSnapshotsRepository.get() else nexusReleasesRepository.get()
    // remove trailing slashes from base URL and append repository path
    "${nexusBaseUrl.get().trimEnd('/')}/repository/${repositoryName}/"
}

fun PublishingExtension.configurePublicationRepositories() {
    repositories {
        mavenLocal()
        maven {
            name = "privateNexus"
            url = uri(nexusRepositoryUrl.get())
            isAllowInsecureProtocol = false
            credentials {
                username = providers.gradleProperty("nexusUsername")
                    .orElse(providers.environmentVariable("NEXUS_USERNAME"))
                    .orNull
                password = providers.gradleProperty("nexusPassword")
                    .orElse(providers.environmentVariable("NEXUS_PASSWORD"))
                    .orNull
            }
        }
    }
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            artifact(sourcesJar)
            groupId = GROUP
            artifactId = "mcfpp"
            version = VERSION
            pom {
                name.set("mcfpp")
                description.set("MCFPP is a minecraft function programming language.")
            }
        }
    }
    configurePublicationRepositories()
}

subprojects {
    pluginManager.withPlugin("maven-publish") {
        extensions.configure<PublishingExtension> { configurePublicationRepositories() }
    }
}

// Regenerate serialized language signatures after type, parser, or MNI metadata changes.
// Run before check; processResources then copies the updated index into the runtime output.
tasks.register<JavaExec>("regenerateStdlib") {
    group = "build"
    description = "Recompile the bundled MCFPP standard library index without rewriting datapacks."
    dependsOn(tasks.classes)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("top.mcfpp.MCFPPKt")
    val indexDirectory = layout.buildDirectory.dir("stdlib-index")
    val indexConfig = layout.buildDirectory.file("stdlib-index.toml")
    doFirst {
        val configFile = indexConfig.get().asFile
        configFile.parentFile.mkdirs()
        configFile.writeText("schema = 1\n" + mapOf(
            "sourcePath" to file("src/main/mcfpp").absolutePath,
            "targetPath" to indexDirectory.get().asFile.absolutePath,
            "description" to "MCFPP Standard Library",
            "namespace" to "mcfpp",
            "noDatapack" to true,
            "copyImport" to false,
            "args" to listOf("-ignoreStdLib", "-isLib", "-level=info")
        ).entries.joinToString("\n") { (key, value) -> "$key = ${groovy.json.JsonOutput.toJson(value)}" } + "\n")
        setArgs(listOf("build", "--project", configFile.absolutePath))
    }
    doLast {
        copy {
            from(indexDirectory.get().file("bin.mclib"))
            into("src/main/resources/datapack")
        }
    }
}
