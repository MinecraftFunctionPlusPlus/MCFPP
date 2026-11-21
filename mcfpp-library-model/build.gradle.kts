plugins {
    kotlin("jvm")
    `java-library`
    `maven-publish`
}

group = rootProject.group
version = rootProject.version

repositories {
    mavenCentral()
    maven("https://jitpack.io")
    maven("https://maven.aliyun.com/nexus/content/groups/public/")
    maven("https://libraries.minecraft.net")
    maven("https://nexus.mcfpp.top/repository/maven-releases/")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    api(project(":mcfpp-syntax"))
    api("top.mcfpp:nbt:1.0")
    // The published NBT POM omits these runtime dependencies.
    runtimeOnly("com.google.guava:guava:33.4.5-jre")
    runtimeOnly("it.unimi.dsi:fastutil:8.5.12")
    runtimeOnly("org.apache.commons:commons-lang3:3.18.0")
    runtimeOnly("com.mojang:brigadier:1.3.10")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

publishing.publications {
    register<MavenPublication>("mavenJava") { from(components["java"]) }
}
