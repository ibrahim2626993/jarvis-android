package com.jarvis.assistant

import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

object JarvisEmbeddedEngine {
    const val PORT = 8080
    private const val BIN_NAME = "libllama_server.so"
    private const val BUNDLED_ASSET = "model.gguf"
    private const val BUNDLED_FILE = "jarvis_bundled.gguf"

    enum class State { STOPPED, COPYING_MODEL, STARTING, READY, NO_MODEL, NO_BINARY, ERROR }

    @Volatile var state: State = State.STOPPED
        private set
    @Volatile var statusDetail: String = "Henüz başlatılmadı."
        private set

    private val starting = AtomicBoolean(false)
    private val procLock = Any()
    private val logLock = Any()
    private val logTail = ArrayDeque<String>()
    private var proc: Process? = null

    fun binaryFile(ctx: Context): File = File(ctx.applicationInfo.nativeLibraryDir, BIN_NAME)

    fun hasBinary(ctx: Context): Boolean = binaryFile(ctx).exists()

    fun hasBundledAsset(ctx: Context): Boolean = try {
        ctx.assets.list("")?.contains(BUNDLED_ASSET) == true
    } catch (_: Exception) {
        false
    }

    private fun pushLog(line: String) {
        val clean = line.trim()
        if (clean.isEmpty()) return
        synchronized(logLock) {
            if (logTail.size >= 25) logTail.removeFirst()
            logTail.addLast(clean.take(220))
        }
    }

    private fun lastLog(): String = synchronized(logLock) {
        logTail.lastOrNull().orEmpty()
    }

    private fun isAlive(p: Process): Boolean = try {
        p.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    fun isHealthy(): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:$PORT/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 800
                readTimeout = 800
            }
            conn.responseCode == 200
        } catch (_: Exception) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) { }
        }
    }

    private fun resolveModelFile(ctx: Context): File? {
        val dir = JarvisLocalLLM.modelsDir(ctx)
        val active = JarvisLocalLLM.getActiveModel(ctx)
        if (active.isNotBlank()) {
            val f = File(dir, active)
            if (f.isFile && f.length() > 10L * 1024L * 1024L) return f
        }
        val first = JarvisLocalLLM.listDownloaded(ctx).firstOrNull { it.length() > 10L * 1024L * 1024L }
        if (first != null) {
            JarvisLocalLLM.setActiveModel(ctx, first.name)
            return first
        }
        return null
    }

    private fun assetLength(ctx: Context): Long = try {
        val afd = ctx.assets.openFd(BUNDLED_ASSET)
        try { afd.declaredLength } finally { afd.close() }
    } catch (_: Exception) {
        -1L
    }

    private fun copyBundledIfNeeded(ctx: Context, onStatus: ((String) -> Unit)?): File? {
        resolveModelFile(ctx)?.let { return it }
        if (!hasBundledAsset(ctx)) return null

        val dir = JarvisLocalLLM.modelsDir(ctx)
        val target = File(dir, BUNDLED_FILE)
        val part = File(dir, "$BUNDLED_FILE.part")
        val needed = assetLength(ctx)
        val free = try { StatFs(dir.absolutePath).availableBytes } catch (_: Exception) { Long.MAX_VALUE }
        if (needed > 0 && free < needed + 150L * 1024L * 1024L) {
            state = State.ERROR
            statusDetail = "Gömülü model için yetersiz boş alan (${needed / (1024L * 1024L)} MB gerekli)."
            onStatus?.invoke(statusDetail)
            return null
        }

        state = State.COPYING_MODEL
        statusDetail = "Gömülü AI modeli ilk açılışta hazırlanıyor..."
        onStatus?.invoke(statusDetail)

        return try {
            ctx.assets.open(BUNDLED_ASSET).use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.delete()
                state = State.ERROR
                statusDetail = "Gömülü model dosyası kaydedilemedi."
                onStatus?.invoke(statusDetail)
                return null
            }
            JarvisLocalLLM.setActiveModel(ctx, BUNDLED_FILE)
            target
        } catch (_: Exception) {
            part.delete()
            state = State.ERROR
            statusDetail = "Gömülü model çıkarılırken hata oluştu."
            onStatus?.invoke(statusDetail)
            null
        }
    }

    fun startAsync(ctx: Context, forceRestart: Boolean = false, onStatus: ((String) -> Unit)? = null) {
        val app = ctx.applicationContext
        Thread({
            if (forceRestart) stop()
            if (!forceRestart && state == State.READY && isHealthy()) return@Thread
            if (!starting.compareAndSet(false, true)) return@Thread
            try {
                if (!hasBinary(app)) {
                    state = State.NO_BINARY
                    statusDetail = "Gömülü motor (libllama_server.so) bu APK sürümünde yok."
                    return@Thread
                }
                val model = copyBundledIfNeeded(app, onStatus)
                if (model == null) {
                    if (state != State.ERROR) {
                        state = State.NO_MODEL
                        statusDetail = "Yerel .gguf model bulunamadı. V4 Panel -> AI & Model Yöneticisi'nden indirin."
                    }
                    return@Thread
                }
                if (isHealthy()) {
                    state = State.READY
                    statusDetail = "Gömülü AI hazır: ${model.name}"
                    return@Thread
                }

                val ramGb = JarvisLocalLLM.getDeviceRamGb(app)
                val defCtx = if (ramGb >= 6) 768 else 512
            val ctxSize = JarvisStore.getInt(app, "llm_ctx", defCtx).coerceIn(512, 2048)
                val savedT = JarvisStore.getInt(app, "llm_threads", 0)
            val threads = if (savedT in 1..6) savedT else (Runtime.getRuntime().availableProcessors() - 2).coerceIn(3, 4)
                val bin = binaryFile(app)
                if (!bin.canExecute()) try { bin.setExecutable(true) } catch (_: Exception) { }

                val pb = ProcessBuilder(
                    bin.absolutePath,
                    "-m", model.absolutePath,
                    "--host", "127.0.0.1",
                    "--port", PORT.toString(),
                    "-c", ctxSize.toString(),
                    "-t", threads.toString(),
                    "-ngl", "0",
                "-np", "1"
                ).redirectErrorStream(true)

                val libDir = app.applicationInfo.nativeLibraryDir
                val env = pb.environment()
                val oldLd = env["LD_LIBRARY_PATH"].orEmpty()
                env["LD_LIBRARY_PATH"] = if (oldLd.isNotBlank()) "$libDir:$oldLd" else libDir

                synchronized(logLock) { logTail.clear() }
                state = State.STARTING
                statusDetail = "Gömülü AI belleğe yükleniyor (${model.name})..."
                val started = pb.start()
                synchronized(procLock) { proc = started }

                Thread({
                    try {
                        started.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { pushLog(it) }
                        }
                    } catch (_: Exception) { }
                }, "jarvis-llm-log").apply { isDaemon = true; start() }

                val deadline = System.currentTimeMillis() + 90_000L
                while (System.currentTimeMillis() < deadline) {
                    if (!isAlive(started)) {
                        state = State.ERROR
                        statusDetail = "Gömülü AI kapandı: ${lastLog().ifBlank { "bilinmeyen hata" }}"
                        onStatus?.invoke(statusDetail)
                        return@Thread
                    }
                    if (isHealthy()) {
                        state = State.READY
                        statusDetail = "Gömülü AI hazır: ${model.name} (ctx=$ctxSize, t=$threads)"
                        onStatus?.invoke(statusDetail)
                        return@Thread
                    }
                    try { Thread.sleep(600L) } catch (_: InterruptedException) { break }
                }
                state = State.ERROR
                statusDetail = "Gömülü AI zaman aşımına uğradı: ${lastLog().ifBlank { "yanıt yok" }}"
                onStatus?.invoke(statusDetail)
            } catch (e: Exception) {
                state = State.ERROR
                statusDetail = "Gömülü AI başlatma hatası: ${e.message ?: "bilinmeyen"}"
                onStatus?.invoke(statusDetail)
            } finally {
                starting.set(false)
            }
        }, "jarvis-embedded-llm").apply { isDaemon = true; start() }
    }

    fun waitUntilReady(timeoutMs: Long = 25_000L): Boolean {
        if (state == State.READY) return true
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (state) {
                State.READY -> return true
                State.STARTING, State.COPYING_MODEL -> try { Thread.sleep(400L) } catch (_: InterruptedException) { return false }
                else -> return false
            }
        }
        return state == State.READY
    }

    fun stop() {
        val p: Process?
        synchronized(procLock) {
            p = proc
            proc = null
        }
        if (p != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) p.destroyForcibly()
                else p.destroy()
            } catch (_: Exception) { }
        }
        state = State.STOPPED
        statusDetail = "Durduruldu."
    }

    fun shortStatus(): String = "${state.name} — $statusDetail"
}
