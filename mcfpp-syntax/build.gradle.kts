plugins {
    antlr
    `maven-publish`
}

group = rootProject.group
version = rootProject.version

repositories {
    mavenCentral()
}

dependencies {
    antlr("org.antlr:antlr4:4.13.1")
    api("org.antlr:antlr4-runtime:4.13.1")
}

configurations.api {
    setExtendsFrom(extendsFrom.filterNot { it.name == "antlr" })
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

sourceSets.main {
    antlr.setSrcDirs(listOf(rootProject.layout.projectDirectory.dir("src/main/antlr")))
}

tasks.generateGrammarSource {
    arguments = listOf("-visitor", "-long-messages", "-package", "top.mcfpp.antlr")
    outputDirectory = layout.buildDirectory.dir("generated-src/antlr/main/top/mcfpp/antlr").get().asFile
}

tasks.compileJava {
    options.release.set(21)
    options.encoding = "UTF-8"
}

publishing.publications {
    register<MavenPublication>("mavenJava") { from(components["java"]) }
}
