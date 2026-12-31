package com.jarvis.assistant

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

object JarvisMesh {
    private const val PREFS = "jarvis_v4_mesh"
    const val DEFAULT_PORT = 8765
    const val DISCOVERY_PORT = 8766
    private const val MAX_FILE_BYTES = 15 * 1024 * 1024
    private const val INVITE_FORMAT = "jarvis_master_invite_v4"

    enum class Role(val id: String, val label: String) {
        MASTER("master", "Ana Cihaz (Master)"),
        AGENT("agent", "Bağlı Cihaz (Agent)")
    }

    data class PairedDevice(
        val id: String,
        val name: String,
        val type: String,
        val host: String,
        val port: Int,
        val secret: String,
        val rssi: Int = -999,
        val rttMs: Long = 9999L,
        val lastSeenMs: Long = 0L,
        val lastRssiMs: Long = 0L
    )

    private val rng = SecureRandom()
    private val seenNonces = LinkedHashMap<String, Long>()

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun bytesToHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    fun sha256Hex(bytes: ByteArray): String =
        bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hmacSha256Hex(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return bytesToHex(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
    }

    private fun constantEq(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    fun generateSecret(): String {
        val b = ByteArray(32)
        rng.nextBytes(b)
        return bytesToHex(b)
    }

    fun getDeviceId(ctx: Context): String {
        val cur = sp(ctx).getString("device_id", "").orEmpty()
        if (cur.isNotBlank()) return cur
        val created = "dev-" + UUID.randomUUID().toString().take(12)
        sp(ctx).edit().putString("device_id", created).apply()
        return created
    }

    fun getDeviceName(ctx: Context): String =
        sp(ctx).getString("device_name", Build.MODEL ?: "Android").orEmpty().ifBlank { "Android" }

    fun setDeviceName(ctx: Context, name: String) {
        val clean = name.trim().ifBlank { Build.MODEL ?: "Android" }
        sp(ctx).edit().putString("device_name", clean).apply()
    }

    fun getRole(ctx: Context): Role {
        val id = sp(ctx).getString("role", Role.MASTER.id)
        return Role.values().firstOrNull { it.id == id } ?: Role.MASTER
    }

    fun setRole(ctx: Context, role: Role) {
        sp(ctx).edit().putString("role", role.id).apply()
    }

    fun getPairSecret(ctx: Context): String {
        val cur = sp(ctx).getString("master_pair_secret", "").orEmpty()
        if (cur.isNotBlank()) return cur
        val s = generateSecret()
        sp(ctx).edit().putString("master_pair_secret", s).apply()
        return s
    }

    fun rotatePairSecret(ctx: Context): String {
        val s = generateSecret()
        sp(ctx).edit().putString("master_pair_secret", s).apply()
        return s
    }

    fun getLockedMasterId(ctx: Context): String = sp(ctx).getString("locked_master_id", "").orEmpty()
    fun getLockedMasterName(ctx: Context): String = sp(ctx).getString("locked_master_name", "").orEmpty()
    fun getLockedMasterSecret(ctx: Context): String = sp(ctx).getString("locked_master_secret", "").orEmpty()

    fun isLockedAgent(ctx: Context): Boolean =
        getRole(ctx) == Role.AGENT && getLockedMasterId(ctx).isNotBlank() && getLockedMasterSecret(ctx).isNotBlank()

    fun clearMasterLock(ctx: Context) {
        sp(ctx).edit()
            .remove("locked_master_id")
            .remove("locked_master_name")
            .remove("locked_master_secret")
            .putString("role", Role.MASTER.id)
            .apply()
    }

    /** Master tarafında tek seferlik QR/metin/dosya eşleştirme daveti üretir. */
    fun createMasterInviteJson(ctx: Context, validMinutes: Int = 15): String {
        val nowSec = System.currentTimeMillis() / 1000L
        return JSONObject()
            .put("format", INVITE_FORMAT)
            .put("masterId", getDeviceId(ctx))
            .put("masterName", getDeviceName(ctx))
            .put("secret", getPairSecret(ctx))
            .put("expiresAt", nowSec + validMinutes.coerceIn(1, 1440) * 60L)
            .toString()
    }

    /** Bağlı cihazda (Agent) daveti kabul edip sadece bu Master'a kilitler. */
    fun acceptMasterInvite(ctx: Context, rawJson: String): Pair<Boolean, String> {
        return try {
            val o = JSONObject(rawJson.trim())
            if (o.optString("format") != INVITE_FORMAT) return false to "Geçersiz eşleştirme daveti."
            val masterId = o.optString("masterId").trim()
            val masterName = o.optString("masterName", "Ana Cihaz").trim()
            val secret = o.optString("secret").trim()
            val exp = o.optLong("expiresAt", 0L)
            if (masterId.isEmpty() || secret.length < 16) return false to "Davet bilgileri eksik."
            if (exp > 0 && (System.currentTimeMillis() / 1000L) > exp) return false to "Davet süresi dolmuş."
            sp(ctx).edit()
                .putString("role", Role.AGENT.id)
                .putString("locked_master_id", masterId)
                .putString("locked_master_name", masterName)
                .putString("locked_master_secret", secret)
                .apply()
            true to "Cihaz \"$masterName\" ana cihazına kilitlendi (Agent modu aktif)."
        } catch (_: Exception) {
            false to "Eşleştirme verisi okunamadı."
        }
    }

    fun listDevices(ctx: Context): MutableList<PairedDevice> {
        val raw = sp(ctx).getString("paired_devices", "[]") ?: "[]"
        val out = mutableListOf<PairedDevice>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    PairedDevice(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        type = o.optString("type", "android"),
                        host = o.optString("host"),
                        port = o.optInt("port", DEFAULT_PORT),
                        secret = o.optString("secret"),
                        rssi = o.optInt("rssi", -999),
                        rttMs = o.optLong("rttMs", 9999L),
                        lastSeenMs = o.optLong("lastSeenMs", 0L),
                        lastRssiMs = o.optLong("lastRssiMs", 0L)
                    )
                )
            }
        } catch (_: Exception) { }
        return out
    }

    private fun saveDevices(ctx: Context, list: List<PairedDevice>) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(
                JSONObject()
                    .put("id", d.id).put("name", d.name).put("type", d.type)
                    .put("host", d.host).put("port", d.port).put("secret", d.secret)
                    .put("rssi", d.rssi).put("rttMs", d.rttMs)
                    .put("lastSeenMs", d.lastSeenMs).put("lastRssiMs", d.lastRssiMs)
            )
        }
        sp(ctx).edit().putString("paired_devices", arr.toString()).apply()
    }

    fun upsertDevice(ctx: Context, dev: PairedDevice) {
        val list = listDevices(ctx)
        list.removeAll { it.id == dev.id }
        list.add(dev)
        saveDevices(ctx, list)
    }

    fun removeDevice(ctx: Context, idOrName: String): Boolean {
        val q = JarvisLocalAI.trNorm(idOrName)
        if (q.isBlank()) return false
        val list = listDevices(ctx)
        val before = list.size
        list.removeAll { it.id == idOrName || JarvisLocalAI.trNorm(it.name).contains(q) }
        if (list.size == before) return false
        saveDevices(ctx, list)
        return true
    }

    fun updateDeviceRssi(ctx: Context, deviceId: String, rssi: Int) {
        val list = listDevices(ctx)
        val idx = list.indexOfFirst { it.id == deviceId }
        if (idx >= 0) {
            list[idx] = list[idx].copy(rssi = rssi, lastRssiMs = System.currentTimeMillis(), lastSeenMs = System.currentTimeMillis())
            saveDevices(ctx, list)
        }
    }

    fun signHeaders(masterId: String, secret: String, bodyBytes: ByteArray): Map<String, String> {
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val nonce = UUID.randomUUID().toString()
        val sig = hmacSha256Hex(secret, "$ts\n$nonce\n${sha256Hex(bodyBytes)}")
        return mapOf(
            "X-Jarvis-Master" to masterId,
            "X-Jarvis-Ts" to ts,
            "X-Jarvis-Nonce" to nonce,
            "X-Jarvis-Sig" to sig
        )
    }

    fun verifySignedRequest(
        ctx: Context,
        masterHeader: String,
        tsHeader: String,
        nonceHeader: String,
        sigHeader: String,
        bodyBytes: ByteArray
    ): Pair<Boolean, String> {
        val lockedId = getLockedMasterId(ctx)
        val lockedSecret = getLockedMasterSecret(ctx)
        if (lockedId.isBlank() || lockedSecret.isBlank()) return false to "Master kilidi tanımlı değil"
        if (!constantEq(masterHeader.trim(), lockedId)) return false to "Yetkisiz cihaz"
        val ts = tsHeader.trim().toLongOrNull() ?: return false to "Geçersiz zaman damgası"
        val nowSec = System.currentTimeMillis() / 1000L
        if (abs(nowSec - ts) > 120L) return false to "İstek zaman aşımı"
        val nonce = nonceHeader.trim()
        if (nonce.length < 8) return false to "Geçersiz nonce"
        synchronized(seenNonces) {
            val cutoff = nowSec - 180L
            val it = seenNonces.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value < cutoff) it.remove()
            }
            if (seenNonces.containsKey(nonce)) return false to "Tekrarlanan istek engellendi"
            seenNonces[nonce] = nowSec
        }
        val expected = hmacSha256Hex(lockedSecret, "$ts\n$nonce\n${sha256Hex(bodyBytes)}")
        return if (constantEq(sigHeader.trim().lowercase(), expected)) true to "OK"
        else false to "İmza doğrulanamadı"
    }

    fun getLocalIpAddress(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress.orEmpty()
                }
            }
        } catch (_: Exception) { }
        return ""
    }

    private fun broadcastTargets(): List<InetAddress> {
        val out = linkedSetOf<InetAddress>()
        try { out.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) { }
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                nif.interfaceAddresses.forEach { ia -> ia.broadcast?.let { out.add(it) } }
            }
        } catch (_: Exception) { }
        return out.toList()
    }

    /** Ağdaki sadece eşleşmiş (aynı Master anahtarlı) cihazları bulur ve IP/RTT günceller. */
    fun discoverPaired(ctx: Context, timeoutMs: Int = 1400): List<PairedDevice> {
        val masterId = getDeviceId(ctx)
        val pairSecret = getPairSecret(ctx)
        val nonce = UUID.randomUUID().toString().take(12)
        val probeTs = System.currentTimeMillis() / 1000L
        val payload = JSONObject()
            .put("op", "probe")
            .put("masterId", masterId)
            .put("ts", probeTs)
            .put("nonce", nonce)
            .toString().toByteArray(Charsets.UTF_8)

        val known = listDevices(ctx).associateBy { it.id }.toMutableMap()
        val foundIds = mutableSetOf<String>()
        val startMs = System.currentTimeMillis()
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket().apply { broadcast = true; soTimeout = 350 }
            for (addr in broadcastTargets()) {
                try { sock.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT)) } catch (_: Exception) { }
            }
            val buf = ByteArray(2048)
            val deadline = startMs + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val pkt = DatagramPacket(buf, buf.size)
                try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                val raw = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                val o = try { JSONObject(raw) } catch (_: Exception) { continue }
                if (o.optString("op") != "here") continue
                val id = o.optString("id").trim()
                val name = o.optString("name", id).trim()
                val type = o.optString("type", "android").trim()
                val port = o.optInt("port", DEFAULT_PORT)
                val ts = o.optLong("ts", 0L)
                val rn = o.optString("nonce")
                val sig = o.optString("sig").lowercase()
                if (id.isEmpty() || rn != nonce) continue
                val secret = known[id]?.secret?.ifBlank { pairSecret } ?: pairSecret
                val expected = hmacSha256Hex(secret, "$id|$type|$port|$ts|$nonce")
                if (!constantEq(sig, expected)) continue
                val rtt = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val prev = known[id]
                val updated = PairedDevice(
                    id = id,
                    name = name,
                    type = type,
                    host = pkt.address.hostAddress.orEmpty(),
                    port = port,
                    secret = secret,
                    rssi = prev?.rssi ?: -999,
                    rttMs = rtt,
                    lastSeenMs = System.currentTimeMillis(),
                    lastRssiMs = prev?.lastRssiMs ?: 0L
                )
                known[id] = updated
                foundIds.add(id)
            }
            if (foundIds.isNotEmpty()) saveDevices(ctx, known.values.toList())
        } catch (_: Exception) {
        } finally {
            try { sock?.close() } catch (_: Exception) { }
        }
        return known.values.filter { it.id in foundIds }
    }

    fun getNearestDevice(ctx: Context): PairedDevice? {
        val list = listDevices(ctx)
        if (list.isEmpty()) return null
        val now = System.currentTimeMillis()
        val withBle = list.filter { it.rssi > -150 && (now - it.lastRssiMs) < 60_000L }
        if (withBle.isNotEmpty()) return withBle.maxByOrNull { it.rssi }
        return list.sortedWith(
            compareByDescending<PairedDevice> { (now - it.lastSeenMs) < 300_000L }
                .thenBy { it.rttMs }
                .thenByDescending { it.lastSeenMs }
        ).firstOrNull()
    }

    fun resolveTarget(ctx: Context, query: String): PairedDevice? {
        val list = listDevices(ctx)
        if (list.isEmpty()) return null
        val q = JarvisLocalAI.trNorm(query)
        if (q.isBlank() || q.contains("en yakin") || q.contains("yakindaki")) return getNearestDevice(ctx)
        list.firstOrNull { JarvisLocalAI.trNorm(it.name).contains(q) || q.contains(JarvisLocalAI.trNorm(it.name)) }?.let { return it }
        if (q.contains("pc") || q.contains("pardus") || q.contains("bilgisayar")) {
            return list.firstOrNull { it.type == "pardus" }
        }
        if (q.contains("telefon") || q.contains("tablet") || q.contains("android")) {
            return list.firstOrNull { it.type == "android" }
        }
        return null
    }

    fun sendCommand(ctx: Context, dev: PairedDevice, action: String, text: String = "", extra: JSONObject? = null): Pair<Boolean, String> {
        val body = JSONObject().put("action", action).put("text", text)
        if (extra != null) {
            val keys = extra.keys()
            while (keys.hasNext()) { val k = keys.next(); body.put(k, extra.get(k)) }
        }
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val headers = signHeaders(getDeviceId(ctx), dev.secret, bytes)
        val conn = (URL("http://${dev.host}:${dev.port}/cmd").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4000
            readTimeout = 8000
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            doOutput = true
            setFixedLengthStreamingMode(bytes.size)
        }
        return try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } }.orEmpty()
            val reply = try { JSONObject(raw).optString("reply", raw) } catch (_: Exception) { raw }
            (code in 200..299) to (if (reply.isNotBlank()) reply else "HTTP $code")
        } catch (_: Exception) {
            false to "${dev.name} cihazına ulaşılamadı (${dev.host})."
        } finally {
            conn.disconnect()
        }
    }

    /** Sadece kullanıcı istediğinde çağrılır (otomatik pano eşitleme yoktur). */
    fun sendManualText(ctx: Context, targetQuery: String, text: String, asClipboard: Boolean): String {
        val dev = resolveTarget(ctx, targetQuery) ?: discoverPaired(ctx).firstOrNull()
            ?: return "Eşleşmiş cihaz bulunamadı."
        val (_, reply) = sendCommand(ctx, dev, if (asClipboard) "clipboard" else "notify", text)
        return "${dev.name}: $reply"
    }

    /** Kullanıcının seçtiği dosyayı hedef cihaza elle gönderir (maks. 15 MB). */
    fun sendManualFileUri(ctx: Context, targetQuery: String, uri: Uri): String {
        val dev = resolveTarget(ctx, targetQuery) ?: discoverPaired(ctx).firstOrNull()
            ?: return "Eşleşmiş cihaz bulunamadı."
        val name = try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim().orEmpty().ifEmpty { "dosya.bin" } else "dosya.bin"
            } ?: "dosya.bin"
        } catch (_: Exception) { "dosya.bin" }

        val bytes = try {
            ctx.contentResolver.openInputStream(uri)?.use { ins ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_FILE_BYTES) return "Dosya 15 MB sınırını aşıyor."
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: return "Dosya okunamadı."
        } catch (_: Exception) { return "Dosya okunamadı." }

        val headers = signHeaders(getDeviceId(ctx), dev.secret, bytes)
        val conn = (URL("http://${dev.host}:${dev.port}/file").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = 20000
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("X-Jarvis-Filename", URLEncoder.encode(name, "UTF-8"))
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            doOutput = true
            setFixedLengthStreamingMode(bytes.size)
        }
        return try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } }.orEmpty()
            val reply = try { JSONObject(raw).optString("reply", raw) } catch (_: Exception) { raw }
            "${dev.name}: ${reply.ifBlank { "HTTP $code" }}"
        } catch (_: Exception) {
            "${dev.name} cihazına dosya gönderilemedi."
        } finally {
            conn.disconnect()
        }
    }

    fun broadcastAll(ctx: Context, action: String, text: String = ""): String {
        val devices = listDevices(ctx)
        if (devices.isEmpty()) return "Kayıtlı cihaz yok."
        return devices.joinToString("\n") { dev ->
            val (ok, msg) = sendCommand(ctx, dev, action, text)
            "${if (ok) "✓" else "✗"} ${dev.name}: $msg"
        }
    }

    fun statusSummary(ctx: Context): String {
        val role = getRole(ctx)
        if (role == Role.AGENT) {
            val m = getLockedMasterName(ctx).ifBlank { "Henüz kilitlenmedi" }
            return "Rol: Bağlı Cihaz (Agent). Ana cihaz: $m. IP: ${getLocalIpAddress().ifBlank { "?" }}"
        }
        val list = listDevices(ctx)
        val nearest = getNearestDevice(ctx)?.name ?: "Yok"
        return "Rol: Ana Cihaz (Master). Kayıtlı cihaz: ${list.size}. En yakın: $nearest."
    }
}
