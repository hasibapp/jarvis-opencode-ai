package com.jarvis.assistant.opencode

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

enum class RuntimeStatus {
    STOPPED,
    STARTING,
    RUNNING,
    MISSING_BINARY,
    ERROR
}

/**
 * Manages the embedded Linux/CLI OpenCode runtime process (`opencode serve`) inside the app.
 *
 * Binary lookup order (Android arm64-v8a SELinux friendly):
 * 1. `applicationInfo.nativeLibraryDir/libopencode.so` (bundled in jniLibs/arm64-v8a/)
 * 2. `filesDir/opencode-runtime/bin/opencode` (downloaded/extracted userland bootstrap)
 * 3. `opencode` on PATH (e.g. when running with an external Termux-style environment)
 */
class OpenCodeRuntimeManager(
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
    private val host: String = DEFAULT_HOST
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null
    private var logJob: Job? = null

    private val healthClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    val bootstrap = TermuxBootstrapManager(context)
    val runtimeDir: File = File(context.filesDir, "opencode-runtime").apply { mkdirs() }
    val workspaceDir: File = File(context.filesDir, "projects").apply { mkdirs() }
    val tmpDir: File = File(context.cacheDir, "opencode-tmp").apply { mkdirs() }

    private val _status = MutableStateFlow(RuntimeStatus.STOPPED)
    val status: StateFlow<RuntimeStatus> = _status.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    val baseUrl: String
        get() = "http://$host:$port"

    fun findOpenCodeBinary(): File? {
        val nativeBin = File(context.applicationInfo.nativeLibraryDir, "libopencode.so")
        if (nativeBin.exists() && nativeBin.canExecute()) return nativeBin

        val localBin = File(runtimeDir, "bin/opencode")
        if (localBin.exists() && localBin.canExecute()) return localBin

        val usrBin = File(runtimeDir, "usr/bin/opencode")
        if (usrBin.exists() && usrBin.canExecute()) return usrBin

        return null
    }

    fun startServer() {
        if (process?.isAlive == true) {
            appendLog("Server process is already running.")
            return
        }

        val binary = findOpenCodeBinary()
        if (binary == null) {
            _status.value = RuntimeStatus.MISSING_BINARY
            appendLog("OpenCode binary not found.")
            appendLog("Expected: ${context.applicationInfo.nativeLibraryDir}/libopencode.so")
            appendLog("Or: ${File(runtimeDir, "bin/opencode").absolutePath}")
            appendLog("Tip: Bundle arm64-v8a opencode binary as libopencode.so or extract Termux bootstrap into opencode-runtime/.")
            return
        }

        _status.value = RuntimeStatus.STARTING
        appendLog("Starting: ${binary.absolutePath} serve --hostname $host --port $port")

        scope.launch {
            try {
                val pb = ProcessBuilder(
                    binary.absolutePath,
                    "serve",
                    "--hostname", host,
                    "--port", port.toString()
                ).apply {
                    directory(workspaceDir)
                    redirectErrorStream(true)
                    environment().apply {
                        if (bootstrap.isInstalled()) {
                            put("PREFIX", bootstrap.usrDir.absolutePath)
                            put("HOME", bootstrap.homeDir.absolutePath)
                            put("TMPDIR", bootstrap.tmpDir.absolutePath)
                            put("LD_LIBRARY_PATH", File(bootstrap.usrDir, "lib").absolutePath)
                            put("PATH", "${File(bootstrap.usrDir, "bin").absolutePath}:${File(bootstrap.usrDir, "bin/applets").absolutePath}:${File(runtimeDir, "bin").absolutePath}:/system/bin")
                        } else {
                            put("HOME", runtimeDir.absolutePath)
                            put("TMPDIR", tmpDir.absolutePath)
                            val existingPath = this["PATH"].orEmpty()
                            val extraPath = "${File(runtimeDir, "bin").absolutePath}:${File(runtimeDir, "usr/bin").absolutePath}"
                            put("PATH", if (existingPath.isNotEmpty()) "$extraPath:$existingPath" else extraPath)
                        }
                        put("OPENCODE_SERVER_PORT", port.toString())
                        put("OPENCODE_SERVER_HOSTNAME", host)
                    }
                }

                val proc = pb.start()
                process = proc

                logJob = scope.launch {
                    runCatching {
                        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                line?.let { appendLog(it) }
                            }
                        }
                    }
                    if (_status.value == RuntimeStatus.RUNNING || _status.value == RuntimeStatus.STARTING) {
                        _status.value = RuntimeStatus.STOPPED
                        appendLog("Server process exited (code=${runCatching { proc.exitValue() }.getOrNull()}).")
                    }
                }

                // Poll localhost health until ready (up to 20s)
                var ready = false
                repeat(20) {
                    if (isServerHealthy(baseUrl)) {
                        ready = true
                        return@repeat
                    }
                    delay(1000)
                }

                if (ready) {
                    _status.value = RuntimeStatus.RUNNING
                    appendLog("OpenCode server ready at $baseUrl")
                } else if (proc.isAlive) {
                    _status.value = RuntimeStatus.STARTING
                    appendLog("Process alive, still waiting for HTTP readiness at $baseUrl")
                } else {
                    _status.value = RuntimeStatus.ERROR
                }
            } catch (e: Exception) {
                _status.value = RuntimeStatus.ERROR
                appendLog("Failed to start OpenCode: ${e.message}")
            }
        }
    }

    fun stopServer() {
        logJob?.cancel()
        logJob = null
        process?.destroy()
        process = null
        _status.value = RuntimeStatus.STOPPED
        appendLog("Server stopped.")
    }

    fun isServerHealthy(url: String = baseUrl): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url("${url.trimEnd('/')}/global/health")
                .get()
                .build()
            healthClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    fun installLinuxEnv() {
        scope.launch {
            bootstrap.installBootstrap { line -> appendLog(line) }
        }
    }

    fun appendLog(line: String) {
        val current = _logs.value
        val next = (current + line).takeLast(200)
        _logs.value = next
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 4096
    }
}
