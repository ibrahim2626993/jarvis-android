package com.jarvis.assistant

import android.content.Context
import android.util.Base64
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey

object RemoteSshAndKeys {
    private const val PREF = "jarvis_ssh_v42"
    private const val KEY_PRIV = "priv_pem"
    private const val KEY_PUB = "pub_openssh"
    private val keyLock = Any()

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun ensureKeys(ctx: Context): Pair<String, String> = synchronized(keyLock) {
        val p = sp(ctx)
        val priv = p.getString(KEY_PRIV, "").orEmpty()
        val pub = p.getString(KEY_PUB, "").orEmpty()
        if (priv.contains("BEGIN RSA PRIVATE KEY") && pub.startsWith("ssh-rsa ")) {
            return priv to pub
        }
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val kp = kpg.generateKeyPair()
        val privPem = toPkcs1Pem(kp.private as RSAPrivateCrtKey)
        val pubLine = toOpenSshPub(kp.public as RSAPublicKey)
        p.edit().putString(KEY_PRIV, privPem).putString(KEY_PUB, pubLine).apply()
        privPem to pubLine
    }

    private fun derLen(out: ByteArrayOutputStream, len: Int) {
        when {
            len < 0x80 -> out.write(len)
            len < 0x100 -> { out.write(0x81); out.write(len) }
            else -> { out.write(0x82); out.write((len shr 8) and 0xFF); out.write(len and 0xFF) }
        }
    }

    private fun derInt(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return ByteArrayOutputStream().apply { write(0x02); derLen(this, b.size); write(b) }.toByteArray()
    }

    private fun toPkcs1Pem(k: RSAPrivateCrtKey): String {
        val seq = ByteArrayOutputStream()
        listOf(
            BigInteger.ZERO, k.modulus, k.publicExponent, k.privateExponent,
            k.primeP, k.primeQ, k.primeExponentP, k.primeExponentQ, k.crtCoefficient
        ).forEach { seq.write(derInt(it)) }
        val body = seq.toByteArray()
        val full = ByteArrayOutputStream().apply { write(0x30); derLen(this, body.size); write(body) }
        val b64 = Base64.encodeToString(full.toByteArray(), Base64.NO_WRAP).chunked(64).joinToString("\n")
        return "-----BEGIN RSA PRIVATE KEY-----\n$b64\n-----END RSA PRIVATE KEY-----\n"
    }

    private fun writeSshBytes(out: DataOutputStream, bytes: ByteArray) {
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun toOpenSshPub(pub: RSAPublicKey): String {
        val buf = ByteArrayOutputStream()
        val dos = DataOutputStream(buf)
        writeSshBytes(dos, "ssh-rsa".toByteArray(Charsets.US_ASCII))
        writeSshBytes(dos, pub.publicExponent.toByteArray())
        writeSshBytes(dos, pub.modulus.toByteArray())
        dos.flush()
        return "ssh-rsa ${Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP)} jarvis@android"
    }

    fun sendPairRequest(ctx: Context, ip: String, pairPort: Int, token: String): Pair<Boolean, String> {
        return try {
            val (_, pub) = ensureKeys(ctx)
            val body = JSONObject().put("token", token).put("pubkey", pub).toString()
            val conn = (URL("http://$ip:$pairPort/pair").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 8000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) true to "Anahtar kaydedildi." else false to "Eşleştirme reddedildi (HTTP $code)."
        } catch (e: Exception) {
            false to "Eşleştirme bağlantı hatası: ${e.message?.take(80)}"
        }
    }

    fun exec(ctx: Context, dev: PairedDeviceStore.Device, command: String, timeoutMs: Long = 10_000L): Pair<Boolean, String> {
        val targets = listOf(dev.ip, dev.host).filter { it.isNotBlank() }.distinct()
        if (targets.isEmpty()) return false to "Cihaz adresi boş."
        var lastErr = "Bağlanılamadı."
        for (addr in targets) {
            val res = execHost(ctx, addr, dev.port.coerceIn(1, 65535), dev.user.ifBlank { "root" }, command, timeoutMs)
            if (res.first) return res
            lastErr = res.second
        }
        return false to lastErr
    }

    private fun execHost(
        ctx: Context, host: String, port: Int, user: String, command: String, timeoutMs: Long
    ): Pair<Boolean, String> {
        var session: Session? = null
        var channel: ChannelExec? = null
        return try {
            val (privPem, pubLine) = ensureKeys(ctx)
            val jsch = JSch()
            val kh = File(ctx.filesDir, "jarvis_known_hosts")
            if (!kh.exists()) kh.createNewFile()
            jsch.setKnownHosts(kh.absolutePath)
            jsch.addIdentity("jarvis", privPem.toByteArray(Charsets.UTF_8), pubLine.toByteArray(Charsets.UTF_8), null)

            session = jsch.getSession(user, host, port).apply {
                setConfig("PreferredAuthentications", "publickey")
                setConfig("StrictHostKeyChecking", "ask")
                userInfo = object : UserInfo {
                    override fun getPassphrase(): String? = null
                    override fun getPassword(): String? = null
                    override fun promptPassword(message: String?): Boolean = false
                    override fun promptPassphrase(message: String?): Boolean = false
                    override fun showMessage(message: String?) {}
                    override fun promptYesNo(message: String?): Boolean {
                        val m = message.orEmpty()
                        return m.contains("authenticity", true) && !m.contains("CHANGED", true)
                    }
                }
                connect(5000)
            }
            channel = (session.openChannel("exec") as ChannelExec).apply {
                setCommand(command)
                inputStream = null
            }
            val inp = channel.inputStream
            val err = channel.errStream
            channel.connect(5000)

            val outBuf = ByteArrayOutputStream()
            val errBuf = ByteArrayOutputStream()
            val tmp = ByteArray(1024)
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                while (inp.available() > 0) {
                    val n = inp.read(tmp)
                    if (n <= 0) break
                    if (outBuf.size() < 4096) outBuf.write(tmp, 0, n)
                }
                while (err.available() > 0) {
                    val n = err.read(tmp)
                    if (n <= 0) break
                    if (errBuf.size() < 2048) errBuf.write(tmp, 0, n)
                }
                if (channel.isClosed && inp.available() == 0 && err.available() == 0) break
                Thread.sleep(60L)
            }
            val exitCode = channel.exitStatus
            val txt = (outBuf.toString("UTF-8") + "\n" + errBuf.toString("UTF-8")).trim().take(600)
            (exitCode == 0) to txt.ifBlank { if (exitCode == 0) "Komut tamamlandı." else "Çıkış kodu: $exitCode" }
        } catch (e: Exception) {
            false to "SSH hatası ($host): ${e.message?.take(100)}"
        } finally {
            try { channel?.disconnect() } catch (_: Exception) {}
            try { session?.disconnect() } catch (_: Exception) {}
        }
    }
}
