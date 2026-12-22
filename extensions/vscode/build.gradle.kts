val copyServer = tasks.register<Copy>("copyServer") {
    group = "build"
    description = "Copies native language server binaries into the VS Code extension."
    dependsOn(":dist")
    doFirst {
        project.delete(layout.projectDirectory.dir("server"))
    }
    from(rootProject.layout.buildDirectory.dir("distributions/hexpat-lsp-${rootProject.version}"))
    into(layout.projectDirectory.dir("server"))
}

tasks.register<Exec>("build") {
    group = "build"
    description = "Compiles TypeScript and packages the VS Code extension."
    dependsOn(copyServer)
    workingDir = projectDir
    commandLine("bun", "run", "package")
}
