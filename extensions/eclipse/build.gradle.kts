import org.gradle.api.tasks.compile.JavaCompile

plugins {
    id("java")
}

group = "cn.enaium.hexpat.lsp"
version = rootProject.version

repositories {
    mavenCentral()
    eclipse("https://download.eclipse.org/lsp4e/releases/0.30.5")
    eclipse("https://download.eclipse.org/releases/2026-06/202606101000")
}

dependencies {
    compileOnly("eclipse:org.eclipse.lsp4e:0.19.12.202605060644@jar")
    compileOnly("eclipse:org.eclipse.equinox.common:3.20.400.v20260512-1534@jar")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

tasks.jar {
    manifest {
        attributes(
            mapOf(
                "Bundle-ManifestVersion" to "2",
                "Bundle-Name" to "ImHex Pattern Language for Eclipse",
                "Bundle-Version" to project.version.toString(),
                "Bundle-SymbolicName" to "cn.enaium.hexpat.lsp.eclipse;singleton:=true",
                "Bundle-Vendor" to "Enaium",
                "Bundle-RequiredExecutionEnvironment" to "JavaSE-21",
                "Require-Bundle" to listOf(
                    "org.eclipse.ui",
                    "org.eclipse.ui.editors",
                    "org.eclipse.ui.genericeditor",
                    "org.eclipse.lsp4e",
                    "org.eclipse.core.contenttype",
                ).joinToString(","),
            )
        )
    }
}

val copyServer = tasks.register<Copy>("copyServer") {
    group = "build"
    description = "Copies native language server binaries into Eclipse plugin resources."
    dependsOn(":dist")
    doFirst {
        project.delete(layout.projectDirectory.dir("src/main/resources/server"))
    }
    from(rootProject.layout.buildDirectory.dir("distributions/hexpat-lsp-${rootProject.version}"))
    into(layout.projectDirectory.dir("src/main/resources/server"))
}

tasks.processResources {
    dependsOn(copyServer)
}

fun RepositoryHandler.eclipse(url: String) {
    ivy {
        setUrl(url)
        patternLayout {
            artifact("plugins/[module]_[revision].[ext]")
        }
        metadataSources {
            artifact()
        }
    }
}
