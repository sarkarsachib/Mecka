package ai.mecka.devtools

import ai.mecka.BuildConfig
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit

/** Result of an ADB command (spec §4.5). */
data class ADBResult(
    val success: Boolean,
    val output: String,
    val error: String? = null,
    val exitCode: Int = -1
)

/** Connection settings for the ADB bridge (spec §4.5). */
data class ADBConfig(
    val host: String = "localhost",
    val port: Int = 5037,
    val timeoutMs: Long = MeckaADBBridge.DEFAULT_TIMEOUT_MS,
    val retries: Int = 1
)

/**
 * Debug/admin bridge to the Android Debug Bridge (spec §4.5).
 *
 * This is a developer tool: on a stock device the app cannot fork `adb`
 * against the local transport, so every call is gated behind
 * [BuildConfig.DEV_MODE] / [BuildConfig.ROOT_ACCESS] and reports failure
 * instead of pretending to succeed. On an emulator, a debuggable build with
 * `run-as`, or a rooted device the binary resolves through `su`.
 */
class MeckaADBBridge(
    private val config: ADBConfig = ADBConfig()
) {

    /** True when a usable `adb` binary can be located. */
    fun isAvailable(): Boolean = resolveBinary() != null

    /** True when this build allows the bridge and a binary is present. */
    fun isEnabled(): Boolean =
        (BuildConfig.DEV_MODE || BuildConfig.ROOT_ACCESS) && isAvailable()

    /** Executes a raw ADB command, e.g. `shell getprop`. */
    fun executeADBCommand(command: String): ADBResult {
        if (!BuildConfig.DEV_MODE && !BuildConfig.ROOT_ACCESS) {
            return ADBResult(false, "", "ADB bridge disabled: DEV_MODE/ROOT_ACCESS is off")
        }
        val binary = resolveBinary()
            ?: return ADBResult(false, "", "adb binary not found on this device")

        val args = buildList {
            add(binary)
            if (binary == SU) {
                add(ADB)
                add("-s")
                add("${config.host}:${config.port}")
            } else {
                add("-s")
                add("${config.host}:${config.port}")
            }
            addAll(command.split(Regex("\\s+")).filter { it.isNotEmpty() })
        }

        var lastError: String? = null
        repeat(config.retries.coerceAtLeast(1)) {
            val result = run(args)
            if (result.success) return result
            lastError = result.error
        }
        return ADBResult(false, "", lastError ?: "adb command failed")
    }

    /** Installs an APK from [packagePath]. */
    fun installApp(packagePath: String, flags: String = "-r"): Boolean {
        if (!File(packagePath).exists()) {
            Timber.w("APK not found: $packagePath")
            return false
        }
        return executeADBCommand("install $flags $packagePath").success
    }

    /** Uninstalls [packageName]. */
    fun uninstallApp(packageName: String): Boolean =
        executeADBCommand("uninstall $packageName").success

    /** Reads the device property table (`getprop`). */
    fun getSystemProperties(): Map<String, String> =
        parseProperties(executeADBCommand("shell getprop").output)

    /** Kills the process with [processName] using `am force-stop`. */
    fun killProcess(processName: String): Boolean =
        executeADBCommand("shell am force-stop $processName").success

    /** Parses `[key]: [value]` lines emitted by `getprop`. */
    fun parseProperties(output: String): Map<String, String> = output.lineSequence()
        .mapNotNull { line ->
            val match = PROPERTY_REGEX.find(line.trim()) ?: return@mapNotNull null
            val key = match.groupValues[1]
            val value = match.groupValues[2]
            key to value
        }
        .toMap()

    private fun run(args: List<String>): ADBResult = try {
        val process = ProcessBuilder(args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val finished = process.waitFor(config.timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            ADBResult(false, output, "adb command timed out after ${config.timeoutMs}ms")
        } else {
            val exitCode = process.exitValue()
            ADBResult(exitCode == 0, output, if (exitCode == 0) null else output.trim(), exitCode)
        }
    } catch (e: Exception) {
        Timber.e(e, "ADB command failed: ${args.joinToString(" ")}")
        ADBResult(false, "", e.message ?: e.javaClass.simpleName)
    }

    private fun resolveBinary(): String? {
        if (ROOT_CANDIDATES.any { File(it).canExecute() }) return SU
        if (ADB_CANDIDATES.any { File(it).canExecute() }) return ADB
        return null
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
        private const val ADB = "adb"
        private const val SU = "su"
        private val PROPERTY_REGEX = Regex("^\\[(.+?)]:\\s*\\[(.*)]$")
        private val ADB_CANDIDATES = listOf(
            "/system/bin/adb",
            "/system/xbin/adb",
            "/data/local/tmp/adb"
        )
        private val ROOT_CANDIDATES = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su")
    }
}
