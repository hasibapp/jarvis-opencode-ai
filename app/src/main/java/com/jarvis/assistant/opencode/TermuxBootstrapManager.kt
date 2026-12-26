package com.jarvis.assistant.opencode

import android.content.Context
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

enum class BootstrapState {
    NOT_INSTALLED,
    DOWNLOADING,
    EXTRACTING,
    READY,
    ERROR
}

/**
 * Downloads and extracts a Termux-style aarch64 Linux bootstrap (bash, pkg, apt, coreutils)
 * into `filesDir/usr` with `HOME = filesDir/home`.
 */
class TermuxBootstrapManager(private val context: Context) {
    val usrDir: File = File(context.filesDir, "usr")
    val homeDir: File = File(context.filesDir, "home").apply { mkdirs() }
    val tmpDir: File = File(context.filesDir, "usr/tmp")
    val bashBin: File = File(usrDir, "bin/bash")

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _state = MutableStateFlow(
        if (bashBin.exists()) BootstrapState.READY else BootstrapState.NOT_INSTALLED
    )
    val state: StateFlow<BootstrapState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(if (bashBin.exists()) 1f else 0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()

    fun isInstalled(): Boolean = bashBin.exists()

    suspend fun installBootstrap(onLog: (String) -> Unit) = withContext(Dispatchers.IO) {
        if (isInstalled()) {
            _state.value = BootstrapState.READY
            _progress.value = 1f
            onLog("Termux Linux environment is already installed at ${usrDir.absolutePath}")
            return@withContext
        }

        val zipFile = File(context.cacheDir, "bootstrap-aarch64.zip")
        try {
            _state.value = BootstrapState.DOWNLOADING
            _progress.value = 0f
            onLog("Downloading Termux bootstrap (aarch64, ~36 MB)...")

            val req = Request.Builder().url(BOOTSTRAP_URL).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("Download failed: HTTP ${resp.code}")
                }
                val body = resp.body ?: error("Empty download response")
                val total = body.contentLength()
                var downloaded = 0L

                body.byteStream().use { input ->
                    FileOutputStream(zipFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (total > 0) {
                                _progress.value = (downloaded.toFloat() / total.toFloat()) * 0.7f
                            }
                        }
                    }
                }
            }

            _state.value = BootstrapState.EXTRACTING
            onLog("Extracting bootstrap into ${usrDir.absolutePath}...")
            usrDir.mkdirs()

            val symlinks = mutableListOf<Pair<String, String>>()
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                val buffer = ByteArray(16 * 1024)
                var entry = zis.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (name == "SYMLINKS.txt") {
                        val content = zis.readBytes().toString(Charsets.UTF_8)
                        content.lineSequence().forEach { line ->
                            val parts = line.split("←")
                            if (parts.size == 2) {
                                symlinks.add(parts[0].trim() to parts[1].trim())
                            }
                        }
                    } else if (!entry.isDirectory) {
                        val outFile = File(usrDir, name)
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val read = zis.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                            }
                        }
                        if (name.startsWith("bin/") ||
                            name.startsWith("libexec/") ||
                            name.startsWith("lib/apt/") ||
                            name.startsWith("lib/dpkg/")
                        ) {
                            outFile.setExecutable(true, false)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            _progress.value = 0.85f
            onLog("Creating ${symlinks.size} symlinks...")
            for ((target, linkPath) in symlinks) {
                val linkFile = File(usrDir, linkPath)
                linkFile.parentFile?.mkdirs()
                if (linkFile.exists()) linkFile.delete()
                runCatching {
                    Os.symlink(target, linkFile.absolutePath)
                }
            }

            tmpDir.mkdirs()
            zipFile.delete()

            _progress.value = 1f
            _state.value = BootstrapState.READY
            onLog("Termux Linux environment installed! PREFIX=${usrDir.absolutePath}")
            onLog("You can now run pkg, bash, etc. inside the app environment.")
        } catch (e: Exception) {
            _state.value = BootstrapState.ERROR
            onLog("Bootstrap install failed: ${e.message}")
            runCatching { zipFile.delete() }
        }
    }

    suspend fun runShellCommand(command: String, onOutput: (String) -> Unit): Int =
        withContext(Dispatchers.IO) {
            val shell = if (bashBin.exists() && bashBin.canExecute()) {
                bashBin.absolutePath
            } else {
                "/system/bin/sh"
            }

            val pb = ProcessBuilder(shell, "-c", command).apply {
                directory(homeDir)
                redirectErrorStream(true)
                environment().apply {
                    put("PREFIX", usrDir.absolutePath)
                    put("HOME", homeDir.absolutePath)
                    put("TMPDIR", tmpDir.absolutePath)
                    put("PATH", "${File(usrDir, "bin").absolutePath}:${File(usrDir, "bin/applets").absolutePath}:/system/bin")
                    put("LD_LIBRARY_PATH", File(usrDir, "lib").absolutePath)
                    put("TERM", "xterm-256color")
                }
            }

            val proc = pb.start()
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    line?.let(onOutput)
                }
            }
            proc.waitFor()
        }

    companion object {
        const val BOOTSTRAP_URL =
            "https://github.com/termux/termux-packages/releases/download/bootstrap-2026.12.20-r1%2Bapt.android-7/bootstrap-aarch64.zip"
    }
}
