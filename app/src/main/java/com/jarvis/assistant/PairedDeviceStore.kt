package com.jarvis.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object PairedDeviceStore {
    private const val PREF = "jarvis_paired_v42"
    private const val KEY_LIST = "devices"

    data class Device(
        val id: String,
        val name: String,
        val os: String,
        val host: String,
        val ip: String,
        val port: Int,
        val user: String,
        val authType: String,
        val token: String = "",
        val lastSeenMs: Long = 0L
    ) {
        fun address(): String = ip.ifBlank { host }
        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("name", name).put("os", os)
            .put("host", host).put("ip", ip).put("port", port)
            .put("user", user).put("authType", authType)
            .put("token", token).put("lastSeenMs", lastSeenMs)
    }

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun list(ctx: Context): MutableList<Device> {
        val raw = sp(ctx).getString(KEY_LIST, "[]").orEmpty()
        val out = ArrayList<Device>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Device(
                        id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                        name = o.optString("name", "Cihaz"),
                        os = o.optString("os", "linux"),
                        host = o.optString("host"),
                        ip = o.optString("ip"),
                        port = o.optInt("port", 22),
                        user = o.optString("user"),
                        authType = o.optString("authType", "ssh"),
                        token = o.optString("token"),
                        lastSeenMs = o.optLong("lastSeenMs", 0L)
                    )
                )
            }
        } catch (_: Exception) {}
        return out
    }

    private fun save(ctx: Context, items: List<Device>) {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        sp(ctx).edit().putString(KEY_LIST, arr.toString()).apply()
    }

    fun upsert(ctx: Context, dev: Device) {
        val items = list(ctx)
        val idx = items.indexOfFirst { it.id == dev.id || (it.host.isNotBlank() && it.host.equals(dev.host, true) && it.os == dev.os) }
        if (idx >= 0) items[idx] = dev else items.add(dev)
        save(ctx, items)
    }

    fun remove(ctx: Context, id: String) {
        val items = list(ctx)
        items.removeAll { it.id == id }
        save(ctx, items)
    }

    fun updateIp(ctx: Context, host: String, newIp: String) {
        if (host.isBlank() || newIp.isBlank()) return
        val items = list(ctx)
        var changed = false
        for (i in items.indices) {
            if (items[i].host.equals(host, true) && items[i].ip != newIp) {
                items[i] = items[i].copy(ip = newIp, lastSeenMs = System.currentTimeMillis())
                changed = true
            }
        }
        if (changed) save(ctx, items)
    }

    fun resolve(ctx: Context, query: String): Device? {
        val items = list(ctx)
        if (items.isEmpty()) return null
        val q = BrainFts.foldTr(query)
        if (q.isBlank()) return items.firstOrNull()
        return items.firstOrNull { BrainFts.foldTr(it.name).contains(q) || BrainFts.foldTr(it.host).contains(q) }
            ?: items.firstOrNull {
                val osF = BrainFts.foldTr(it.os)
                (q.contains("pardus") || q.contains("linux") || q.contains("pc") || q.contains("bilgisayar")) && osF == "linux" ||
                (q.contains("windows") || q.contains("pc") || q.contains("bilgisayar")) && osF == "windows" ||
                (q.contains("telefon") || q.contains("android") || q.contains("tablet")) && osF == "android"
            } ?: items.firstOrNull()
    }

    fun summary(ctx: Context): String {
        val items = list(ctx)
        return if (items.isEmpty()) "" else items.joinToString(",") { "${it.name}(${it.os})" }
    }
}
