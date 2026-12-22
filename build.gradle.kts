import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    kotlin("multiplatform") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
}

group = "cn.enaium"
version = "1.0.0"

repositories {
    mavenCentral()
    google()
}

kotlin {
    val nativeTargets = listOf(
        linuxX64(),
        linuxArm64(),
        mingwX64(),
        macosArm64(),
    )

    nativeTargets.forEach { target: KotlinNativeTarget ->
        target.binaries.executable {
            entryPoint = "cn.enaium.hexpat.lsp.main"
            baseName = "hexpat-lsp"
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("cn.enaium:lsp-kmp:1.0.1")
            implementation("io.github.tree-sitter:ktreesitter:0.27.0")
            implementation("cn.enaium.treesitter:treesitter-languages-hexpat-kmp:1.0.0-fixed.0.1.0")
            implementation("io.github.vinceglb:filekit-core:0.17.1")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-io-core:0.9.3")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

val dist by tasks.registering(Copy::class) {
    group = "distribution"
    description = "Collects release executables for all supported native targets."
    dependsOn(
        "linkReleaseExecutableLinuxX64",
        "linkReleaseExecutableLinuxArm64",
        "linkReleaseExecutableMingwX64",
        "linkReleaseExecutableMacosArm64",
    )
    into(layout.buildDirectory.dir("distributions/hexpat-lsp-$version"))
    from(layout.buildDirectory.file("bin/linuxX64/releaseExecutable/hexpat-lsp.kexe")) {
        rename { "hexpat-lsp-linux-x64" }
    }
    from(layout.buildDirectory.file("bin/linuxArm64/releaseExecutable/hexpat-lsp.kexe")) {
        rename { "hexpat-lsp-linux-arm64" }
    }
    from(layout.buildDirectory.file("bin/mingwX64/releaseExecutable/hexpat-lsp.exe")) {
        rename { "hexpat-lsp-windows-x64.exe" }
    }
    from(layout.buildDirectory.file("bin/macosArm64/releaseExecutable/hexpat-lsp.kexe")) {
        rename { "hexpat-lsp-macos-arm64" }
    }
}
