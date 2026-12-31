package com.jarvis.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

object PairingServer {
    const val PORT = 8768
    private val running = AtomicBoolean(false)
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var server: ServerSocket? = null
    @Volatile var onOffer: ((JSONObject) -> Unit)? = null
    private val autoStop = Runnable { stop() }

    fun isRunning(): Boolean = running.get()

    fun localIp(): String = try {
        val en = NetworkInterface.getNetworkInterfaces()
        var hit = ""
        while (en.hasMoreElements() && hit.isEmpty()) {
            val ni = en.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            val addrs = ni.inetAddresses
            while (addrs.hasMoreElements()) {
                val a = addrs.nextElement()
                if (a is Inet4Address && !a.isLoopbackAddress) { hit = a.hostAddress.orEmpty(); break }
            }
        }
        hit.ifBlank { "127.0.0.1" }
    } catch (_: Exception) { "127.0.0.1" }

    fun start(ctx: Context, offerCb: (JSONObject) -> Unit): String {
        onOffer = offerCb
        val app = ctx.applicationContext
        val ip = localIp()
        val url = "http://$ip:$PORT"
        if (running.get()) {
            ui.removeCallbacks(autoStop); ui.postDelayed(autoStop, 300_000L)
            return url
        }
        running.set(true)
        ui.removeCallbacks(autoStop); ui.postDelayed(autoStop, 300_000L)
        Thread {
            try {
                val ss = ServerSocket(PORT)
                server = ss
                while (running.get()) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    Thread { handle(app, sock, url) }.start()
                }
            } catch (_: Exception) {
            } finally {
                running.set(false)
                try { server?.close() } catch (_: Exception) {}
                server = null
            }
        }.start()
        return url
    }

    fun stop() {
        running.set(false)
        ui.removeCallbacks(autoStop)
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    private fun readAsset(ctx: Context, name: String): String =
        ctx.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun handle(ctx: Context, sock: Socket, baseUrl: String) {
        try {
            sock.soTimeout = 6000
            val inp = BufferedInputStream(sock.getInputStream())
            val hdrBuf = ByteArrayOutputStream()
            var state = 0
            while (hdrBuf.size() < 8192) {
                val b = inp.read()
                if (b < 0) break
                hdrBuf.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
                if (state == 4) break
            }
            val hdrs = hdrBuf.toString("ISO-8859-1").split("\r\n")
            val req = hdrs.firstOrNull().orEmpty().split(" ")
            val method = req.getOrNull(0).orEmpty()
            val path = req.getOrNull(1).orEmpty().substringBefore("?")
            val ua = hdrs.firstOrNull { it.startsWith("User-Agent:", true) }?.substringAfter(":")?.lowercase().orEmpty()
            val len = hdrs.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
            val bodyBytes = if (len in 1..65536) {
                val out = ByteArray(len); var got = 0
                while (got < len) {
                    val n = inp.read(out, got, len - got)
                    if (n <= 0) break
                    got += n
                }
                out.copyOf(got)
            } else ByteArray(0)

            val out = sock.getOutputStream()
            when {
                method == "POST" && path == "/announce" -> {
                    val obj = try { JSONObject(String(bodyBytes, Charsets.UTF_8)) } catch (_: Exception) { null }
                    if (obj != null) {
                        ui.post { onOffer?.invoke(obj) }
                        send(out, 200, "application/json", "{\"ok\":true}".toByteArray(), null)
                    } else send(out, 400, "application/json", "{\"ok\":false}".toByteArray(), null)
                }
                path == "/dl/linux" || path == "/jarvis_kurulum.sh" -> {
                    val s = readAsset(ctx, "jarvis_kurulum.sh").replace("__JARVIS_CALLBACK__", "$baseUrl/announce")
                    send(out, 200, "text/x-shellscript; charset=utf-8", s.toByteArray(Charsets.UTF_8), "jarvis_kurulum.sh")
                }
                path == "/dl/windows" || path == "/jarvis_kurulum.bat" -> {
                    val s = readAsset(ctx, "jarvis_kurulum.bat").replace("__JARVIS_PS1_URL__", "$baseUrl/dl/windows_ps1")
                    send(out, 200, "application/octet-stream", s.toByteArray(Charsets.UTF_8), "jarvis_kurulum.bat")
                }
                path == "/dl/windows_ps1" || path == "/jarvis_kurulum.ps1" -> {
                    val s = readAsset(ctx, "jarvis_kurulum.ps1").replace("__JARVIS_CALLBACK__", "$baseUrl/announce")
                    send(out, 200, "text/plain; charset=utf-8", s.toByteArray(Charsets.UTF_8), "jarvis_kurulum.ps1")
                }
                path == "/info" -> {
                    val info = JSONObject().put("app", "JARVIS").put("v", "4.2").put("ip", localIp()).put("port", PORT)
                    send(out, 200, "application/json", info.toString().toByteArray(), null)
                }
                else -> {
                    val html = buildIndexHtml(ua, baseUrl)
                    send(out, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8), null)
                }
            }
        } catch (_: Exception) {
        } finally { try { sock.close() } catch (_: Exception) {} }
    }

    private fun send(out: java.io.OutputStream, code: Int, ctype: String, body: ByteArray, fileName: String?) {
        val status = if (code == 200) "OK" else "ERR"
        val disp = if (fileName != null) "Content-Disposition: attachment; filename=\"$fileName\"\r\n" else ""
        val hdr = "HTTP/1.1 $code $status\r\nContent-Type: $ctype\r\nContent-Length: ${body.size}\r\n${disp}Connection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun buildIndexHtml(ua: String, base: String): String {
        val rec = when {
            ua.contains("windows") -> "Windows"
            ua.contains("android") -> "Android"
            else -> "Pardus / Linux"
        }
        return "<!doctype html><html lang='tr'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>" +
            "<title>J.A.R.V.I.S. V4.2 Cihaz Bagla</title><style>body{background:#07131e;color:#e6f7ff;font-family:sans-serif;text-align:center;padding:24px}" +
            ".btn{display:block;max-width:340px;margin:12px auto;padding:14px;border-radius:10px;background:#00bcd4;color:#021019;font-weight:bold;text-decoration:none}" +
            ".sub{background:#123047;color:#b2ebf2}</style></head><body><h2>J.A.R.V.I.S. V4.2 Cihaz Bagla</h2>" +
            "<p>Algilanan sistem: <b>$rec</b></p>" +
            "<a class='btn' href='$base/dl/linux'>Pardus / Linux (jarvis_kurulum.sh)</a>" +
            "<a class='btn sub' href='$base/dl/windows'>Windows (jarvis_kurulum.bat)</a>" +
            "<p style='font-size:13px;opacity:.8'>Pardus'ta indirip terminalde: <code>bash jarvis_kurulum.sh</code><br>" +
            "Windows'ta <code>jarvis_kurulum.bat</code> dosyasina cift tiklayin.<br>" +
            "Diger Android telefonda J.A.R.V.I.S. &rarr; Hedef Modu'nu acin.</p></body></html>"
    }
}
