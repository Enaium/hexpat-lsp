import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.extensions.IntelliJPlatformExtension

plugins {
    kotlin("jvm")
    id("org.jetbrains.changelog") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.13.1"
}

group = "cn.enaium.hexpat"
version = rootProject.version

repositories {
    mavenCentral()
    intellijPlatform {
        releases()
        marketplace()
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        create(project.property("platformType").toString(), project.property("platformVersion").toString())
        plugin("com.redhat.devtools.lsp4ij:0.17.0")
    }
}

val copyServer = tasks.register<Copy>("copyServer") {
    group = "build"
    description = "Copies native language server binaries into plugin resources."
    dependsOn(":dist")
    doFirst {
        project.delete(layout.projectDirectory.dir("src/main/resources/server"))
    }
    from(rootProject.layout.buildDirectory.dir("distributions/hexpat-lsp-${rootProject.version}"))
    into(layout.projectDirectory.dir("src/main/resources/server"))
}

tasks {
    processResources {
        dependsOn(copyServer)
    }
    patchPluginXml {
        sinceBuild.set(project.property("sinceBuild").toString())
        untilBuild.set(project.property("untilBuild").toString())
    }
}

configure<IntelliJPlatformExtension> {
    configure<IntelliJPlatformExtension.PluginConfiguration> {
        description = markdownToHTML(project.file("description.md").readText())
        changeNotes = markdownToHTML(project.file("changelog.md").readText())
    }
}

kotlin {
    jvmToolchain(17)
}
