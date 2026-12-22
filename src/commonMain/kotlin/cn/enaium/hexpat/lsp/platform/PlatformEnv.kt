package cn.enaium.hexpat.lsp.platform

/**
 * Snapshot of the platform environment used for ImHex library discovery.
 * Injectable so discovery rules are deterministic in tests.
 */
class PlatformEnv(
    val osName: String,
    val userHome: String,
    val env: (String) -> String?,
) {
    fun get(name: String): String? = env(name)

    val pathSeparator: String
        get() = if (osName.lowercase().contains("win")) ";" else ":"

    companion object {
        fun system(): PlatformEnv = PlatformEnv(
            osName = platformOsName(),
            userHome = platformUserHome(),
            env = ::platformGetEnv,
        )
    }
}
