tasks.register<Exec>("build") {
    group = "build"
    description = "Builds the Zed extension WASM module."
    workingDir = projectDir
    commandLine("cargo", "build", "--target", "wasm32-wasip2", "--release")
}
