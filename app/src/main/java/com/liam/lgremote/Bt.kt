package com.liam.lgremote

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context

/** A Bluetooth keyboard with just the keys that need to be held down. */
@SuppressLint("MissingPermission")
object Bt {
    private val DESC = intArrayOf(
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x19, 0x00, 0x2A, 0xFF, 0x00, 0x81, 0x00,
        0xC0
    ).let { a -> ByteArray(a.size) { a[it].toByte() } }
    private val CODES = mapOf("RIGHT" to 0x4F, "LEFT" to 0x50, "DOWN" to 0x51, "UP" to 0x52, "ENTER" to 0x28)

    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var asked = false

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        try {
            val a = app.getSystemService(BluetoothManager::class.java)?.adapter ?: return
            if (!a.isEnabled) return
            if (hid != null) {
                reconnect(app, a)
                return
            }
            if (asked) return
            asked = a.getProfileProxy(app, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    val d = proxy as BluetoothHidDevice
                    hid = d
                    val sdp = BluetoothHidDeviceAppSdpSettings("LGC TV", "Remote keys", "LGC TV", BluetoothHidDevice.SUBCLASS1_KEYBOARD, DESC)
                    d.registerApp(sdp, null, null, app.mainExecutor, object : BluetoothHidDevice.Callback() {
                        override fun onAppStatusChanged(plugged: BluetoothDevice?, registered: Boolean) {
                            if (registered) reconnect(app, a)
                        }

                        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
                            if (state == BluetoothProfile.STATE_CONNECTED) {
                                host = device
                                Prefs.setStr(app, "bt", device.address)
                            } else if (state == BluetoothProfile.STATE_DISCONNECTED && host?.address == device.address) {
                                host = null
                            }
                        }
                    })
                }

                override fun onServiceDisconnected(profile: Int) {
                    hid = null
                    host = null
                    asked = false
                }
            }, BluetoothProfile.HID_DEVICE)
        } catch (_: SecurityException) {
        }
    }

    /** Connects to the TV used last time. */
    private fun reconnect(c: Context, a: BluetoothAdapter) {
        if (host != null) return
        val saved = Prefs.str(c, "bt")
        a.bondedDevices.firstOrNull { it.address == saved }?.let { hid?.connect(it) }
    }

    /** Presses or releases a key. False if Bluetooth can't do it, so the caller uses the network. */
    fun key(name: String, down: Boolean): Boolean {
        val code = CODES[name] ?: return false
        val h = host ?: return false
        val report = ByteArray(8)
        if (down) report[2] = code.toByte()
        return try {
            hid?.sendReport(h, 1, report) ?: false
        } catch (_: SecurityException) {
            false
        }
    }
}
