package com.jarvis.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.concurrent.Executors

object BtHidController {
    private const val ID_KB = 1
    private const val ID_MOUSE = 2
    private const val ID_MEDIA = 3

    private val DESCRIPTOR = intArrayOf(
        // Keyboard (ID 1)
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01,
        0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
        0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
        0xC0,
        // Mouse (ID 2)
        0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x02,
        0x09, 0x01, 0xA1, 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
        0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x05, 0x81, 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
        0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06,
        0xC0, 0xC0,
        // Consumer Media (ID 3)
        0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01, 0x85, 0x03,
        0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x07,
        0x09, 0xE9, 0x09, 0xEA, 0x09, 0xE2, 0x09, 0xCD,
        0x09, 0xB5, 0x09, 0xB6, 0x09, 0xB7, 0x81, 0x02,
        0x75, 0x01, 0x95, 0x01, 0x81, 0x01,
        0xC0
    ).map { it.toByte() }.toByteArray()

    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var hidProxy: BluetoothHidDevice? = null
    @Volatile private var connectedDev: BluetoothDevice? = null
    @Volatile private var registered = false
    @Volatile var statusText: String = "Kapalı"
        private set

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    fun hasPerm(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun adapter(ctx: Context): BluetoothAdapter? = try {
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    } catch (_: Exception) { null }

    fun isConnected(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && hidProxy != null && connectedDev != null

    fun connectedName(): String = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) connectedDev?.name.orEmpty() else ""
    } catch (_: SecurityException) { "" }

    @SuppressLint("MissingPermission")
    fun pairedDevices(ctx: Context): List<BluetoothDevice> {
        if (!hasPerm(ctx)) return emptyList()
        return try { adapter(ctx)?.bondedDevices?.toList().orEmpty() } catch (_: Exception) { emptyList() }
    }

    @SuppressLint("MissingPermission")
    fun start(ctx: Context, onReady: ((Boolean, String) -> Unit)? = null) {
        if (!isSupported()) {
            statusText = "Android 9+ gerekli"; onReady?.invoke(false, statusText); return
        }
        if (!hasPerm(ctx)) {
            statusText = "Bluetooth izni kapalı"; onReady?.invoke(false, statusText); return
        }
        val ad = adapter(ctx)
        if (ad == null || !ad.isEnabled) {
            statusText = "Bluetooth kapalı"; onReady?.invoke(false, statusText); return
        }
        if (hidProxy != null && registered) {
            onReady?.invoke(true, statusText); return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val app = ctx.applicationContext
        statusText = "Başlatılıyor..."
        ad.getProfileProxy(app, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                val hid = proxy as? BluetoothHidDevice ?: run {
                    statusText = "HID desteklenmiyor"; onReady?.invoke(false, statusText); return
                }
                hidProxy = hid
                val sdp = BluetoothHidDeviceAppSdpSettings(
                    "J.A.R.V.I.S. HID", "Kablosuz Klavye ve Fare", "JARVIS",
                    BluetoothHidDevice.SUBCLASS1_COMBO, DESCRIPTOR
                )
                val ok = try {
                    hid.registerApp(sdp, null, null, exec, object : BluetoothHidDevice.Callback() {
                        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registeredNow: Boolean) {
                            registered = registeredNow
                            if (registeredNow && pluggedDevice != null) connectedDev = pluggedDevice
                            statusText = if (registeredNow) {
                                if (connectedDev != null) "Bağlı: ${safeName(connectedDev)}" else "Hazır (Cihaz seçin)"
                            } else "Kayıt kapalı"
                        }
                        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
                            if (state == BluetoothProfile.STATE_CONNECTED) {
                                connectedDev = device
                                statusText = "Bağlı: ${safeName(device)}"
                            } else if (state == BluetoothProfile.STATE_DISCONNECTED && device?.address == connectedDev?.address) {
                                connectedDev = null
                                statusText = "Bağlantı kesildi"
                            }
                        }
                    })
                } catch (_: Exception) { false }
                onReady?.invoke(ok, if (ok) "HID hazır" else "HID kaydedilemedi")
            }
            override fun onServiceDisconnected(profile: Int) {
                hidProxy = null; connectedDev = null; registered = false; statusText = "Kapatıldı"
            }
        }, BluetoothProfile.HID_DEVICE)
    }

    @SuppressLint("MissingPermission")
    private fun safeName(dev: BluetoothDevice?): String = try { dev?.name ?: dev?.address ?: "Cihaz" } catch (_: Exception) { "Cihaz" }

    @SuppressLint("MissingPermission")
    fun connect(ctx: Context, device: BluetoothDevice): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !hasPerm(ctx)) return false
        val hid = hidProxy ?: return false
        return try { hid.connect(device) } catch (_: Exception) { false }
    }

    @SuppressLint("MissingPermission")
    fun stop(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            hidProxy?.let {
                if (hasPerm(ctx)) {
                    connectedDev?.let { d -> it.disconnect(d) }
                    it.unregisterApp()
                }
                adapter(ctx)?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it)
            }
        } catch (_: Exception) {}
        hidProxy = null; connectedDev = null; registered = false; statusText = "Kapalı"
    }

    @SuppressLint("MissingPermission")
    fun sendKey(mod: Int, key: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val hid = hidProxy ?: return false
        val dev = connectedDev ?: return false
        return try {
            val down = byteArrayOf(mod.toByte(), 0, key.toByte(), 0, 0, 0, 0, 0)
            val up = ByteArray(8)
            val ok = hid.sendReport(dev, ID_KB, down)
            Thread.sleep(18L)
            hid.sendReport(dev, ID_KB, up)
            ok
        } catch (_: Exception) { false }
    }

    @SuppressLint("MissingPermission")
    fun sendMedia(bitMask: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val hid = hidProxy ?: return false
        val dev = connectedDev ?: return false
        return try {
            val ok = hid.sendReport(dev, ID_MEDIA, byteArrayOf(bitMask.toByte()))
            Thread.sleep(20L)
            hid.sendReport(dev, ID_MEDIA, byteArrayOf(0))
            ok
        } catch (_: Exception) { false }
    }

    @SuppressLint("MissingPermission")
    fun sendMouse(dx: Int, dy: Int, wheel: Int = 0, buttons: Int = 0): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val hid = hidProxy ?: return false
        val dev = connectedDev ?: return false
        return try {
            hid.sendReport(
                dev, ID_MOUSE,
                byteArrayOf(
                    buttons.toByte(),
                    dx.coerceIn(-127, 127).toByte(),
                    dy.coerceIn(-127, 127).toByte(),
                    wheel.coerceIn(-127, 127).toByte()
                )
            )
        } catch (_: Exception) { false }
    }

    fun click(button: Int = 1): Boolean {
        val ok = sendMouse(0, 0, 0, button)
        try { Thread.sleep(25L) } catch (_: Exception) {}
        sendMouse(0, 0, 0, 0)
        return ok
    }

    fun runMacro(action: String, value: String = ""): Pair<Boolean, String> {
        if (!isConnected()) return false to "Bluetooth HID bağlı değil."
        val ok = when (action.lowercase()) {
            "next_slide", "right" -> sendKey(0, 0x4F)
            "prev_slide", "left" -> sendKey(0, 0x50)
            "up" -> sendKey(0, 0x52)
            "down" -> sendKey(0, 0x51)
            "enter" -> sendKey(0, 0x28)
            "esc" -> sendKey(0, 0x29)
            "backspace" -> sendKey(0, 0x2A)
            "tab" -> sendKey(0, 0x2B)
            "space" -> sendKey(0, 0x2C)
            "f5" -> sendKey(0, 0x3E)
            "f11" -> sendKey(0, 0x44)
            "alt_tab" -> sendKey(0x04, 0x2B)
            "terminal" -> sendKey(0x05, 0x17) // Ctrl+Alt+T
            "lock" -> sendKey(0x08, 0x0F)     // Win/Super+L
            "copy" -> sendKey(0x01, 0x06)     // Ctrl+C
            "paste" -> sendKey(0x01, 0x19)    // Ctrl+V
            "vol_up" -> sendMedia(1 shl 0)
            "vol_down" -> sendMedia(1 shl 1)
            "mute" -> sendMedia(1 shl 2)
            "play_pause" -> sendMedia(1 shl 3)
            "next" -> sendMedia(1 shl 4)
            "prev" -> sendMedia(1 shl 5)
            "type" -> typeText(value)
            else -> return false to "Bilinmeyen HID makrosu: $action"
        }
        return ok to if (ok) "HID komutu gönderildi: $action" else "HID gönderilemedi."
    }

    private fun typeText(raw: String): Boolean {
        val clean = raw.take(120)
            .replace('ı', 'i').replace('İ', 'I').replace('ğ', 'g').replace('Ğ', 'G')
            .replace('ş', 's').replace('Ş', 'S').replace('ç', 'c').replace('Ç', 'C')
            .replace('ö', 'o').replace('Ö', 'O').replace('ü', 'u').replace('Ü', 'U')
        var sent = false
        for (ch in clean) {
            val (mod, key) = charToHid(ch) ?: continue
            if (sendKey(mod, key)) sent = true
            try { Thread.sleep(10L) } catch (_: Exception) {}
        }
        return sent
    }

    private fun charToHid(c: Char): Pair<Int, Int>? = when (c) {
        in 'a'..'z' -> 0 to (0x04 + (c - 'a'))
        in 'A'..'Z' -> 0x02 to (0x04 + (c - 'A'))
        in '1'..'9' -> 0 to (0x1E + (c - '1'))
        '0' -> 0 to 0x27
        ' ' -> 0 to 0x2C
        '\n' -> 0 to 0x28
        '-' -> 0 to 0x2D
        '_' -> 0x02 to 0x2D
        '=' -> 0 to 0x2E
        '.' -> 0 to 0x37
        ',' -> 0 to 0x36
        '/' -> 0 to 0x38
        '?' -> 0x02 to 0x38
        ';' -> 0 to 0x33
        ':' -> 0x02 to 0x33
        '!' -> 0x02 to 0x1E
        '@' -> 0x02 to 0x1F
        else -> null
    }
}
