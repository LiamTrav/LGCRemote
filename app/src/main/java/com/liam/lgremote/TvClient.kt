package com.liam.lgremote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

typealias Reply = (Boolean, JSONObject) -> Unit

enum class TvState { NOT_SET_UP, CONNECTING, PAIRING, CONNECTED, OFFLINE }

data class TvInput(val id: String, val label: String, val connected: Boolean)

/**
 * The TV's certificate is self-signed, so instead of trusting everything we remember its fingerprint the
 * first time we pair and only trust that one afterwards.
 */
private class PinTrust(private val ctx: Context) : X509TrustManager {
    @Volatile
    var seen: String? = null

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val fp = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
            .joinToString("") { "%02x".format(it) }
        seen = fp
        val pinned = Prefs.str(ctx, "pin")
        if (pinned.isNotEmpty() && pinned != fp) throw CertificateException("TV certificate changed")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}

/**
 * Talks to an LG webOS TV over its local network API (SSAP over a secure WebSocket on port 3001).
 * One connection takes requests (launch app, power off...), a second "input socket" carries remote buttons
 * and the pointer.
 */
object TvClient {

    // Declared in the clear (no signature), which is the only form that current webOS firmware accepts.
    private val PERMISSIONS = listOf(
        "LAUNCH", "LAUNCH_WEBAPP", "APP_TO_APP", "CLOSE", "TEST_OPEN", "TEST_PROTECTED",
        "CONTROL_AUDIO", "CONTROL_DISPLAY", "CONTROL_INPUT_JOYSTICK",
        "CONTROL_INPUT_MEDIA_RECORDING", "CONTROL_INPUT_MEDIA_PLAYBACK", "CONTROL_INPUT_TV",
        "CONTROL_POWER", "CONTROL_TV_SCREEN", "CONTROL_INPUT_TEXT", "CONTROL_MOUSE_AND_KEYBOARD",
        "READ_APP_STATUS", "READ_CURRENT_CHANNEL", "READ_INPUT_DEVICE_LIST", "READ_NETWORK_STATE",
        "READ_RUNNING_APPS", "READ_TV_CHANNEL_LIST", "READ_POWER_STATE", "READ_COUNTRY_INFO",
        "READ_INSTALLED_APPS", "READ_SETTINGS", "WRITE_NOTIFICATION_TOAST"
    )

    // kind -> text to look for in the app's name on the TV
    private val APP_MATCH = listOf("iplayer" to "iplayer", "emby" to "emby", "netflix" to "netflix")

    // Used only if the input socket is not available.
    private val FALLBACK: Map<String, Pair<String, JSONObject?>> = mapOf(
        "VOLUMEUP" to Pair("ssap://audio/volumeUp", null),
        "VOLUMEDOWN" to Pair("ssap://audio/volumeDown", null),
        "CHANNELUP" to Pair("ssap://tv/channelUp", null),
        "CHANNELDOWN" to Pair("ssap://tv/channelDown", null),
        "PLAY" to Pair("ssap://media.controls/play", null),
        "PAUSE" to Pair("ssap://media.controls/pause", null),
        "STOP" to Pair("ssap://media.controls/stop", null),
        "REWIND" to Pair("ssap://media.controls/rewind", null),
        "FASTFORWARD" to Pair("ssap://media.controls/fastForward", null),
        "ENTER" to Pair("ssap://com.webos.service.ime/sendEnterKey", null),
        "HOME" to Pair("ssap://system.launcher/launch", JSONObject().put("id", "com.webos.app.home"))
    )

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    var state = TvState.NOT_SET_UP
        private set

    @Volatile
    var message = ""
        private set

    @Volatile
    var modelName = ""
        private set

    @Volatile
    var onChange: (() -> Unit)? = null

    /** Called (on the main thread) whenever the connection state or model name changes. Used by the keep-alive service. */
    @Volatile
    var onState: (() -> Unit)? = null

    /** One-line status, as shown at the top of the app and in the notification. */
    fun statusLine(): String {
        val model = if (modelName.isNotEmpty()) " \u00B7 " + modelName else ""
        return when (state) {
            TvState.CONNECTED -> "Connected$model"
            TvState.CONNECTING -> "Connecting\u2026"
            TvState.PAIRING -> message
            TvState.OFFLINE -> message + model
            TvState.NOT_SET_UP -> "Not set up"
        }
    }

    /** Short messages for the user (shown as a toast). */
    @Volatile
    var onNotice: ((String) -> Unit)? = null

    /** App icons fetched from the TV, by kind ("iplayer", "emby", "netflix"). */
    val icons = ConcurrentHashMap<String, Bitmap>()

    private val apps = ConcurrentHashMap<String, String>() // lower-case title -> app id
    private val pending = HashMap<String, Reply>()
    private val plain = OkHttpClient()

    private val trust by lazy { PinTrust(app) }
    private val client: OkHttpClient by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trust), null)
        OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(10, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var mainWs: WebSocket? = null

    @Volatile
    private var pointerWs: WebSocket? = null
    private var gen = 0
    private var active = false

    /** True while the app is on screen. Background reconnects behave more quietly (see connectLocked). */
    @Volatile
    private var uiVisible = false
    private var pairingFailed = false
    private var pointerAsking = false
    private var tvOff = false
    private var retryMs = 400L
    private var networkWatched = false
    private var reqId = 0

    private val log = java.util.ArrayDeque<String>()

    private val retry = Runnable {
        synchronized(lock) {
            if (active && !pairingFailed && state == TvState.OFFLINE) connectLocked()
        }
    }

    // ------------------------------------------------------------ public API

    fun setup(ctx: Context) {
        if (!::app.isInitialized) app = ctx.applicationContext
        watchNetwork()
        if (Prefs.str(app, "ip").isNotEmpty() && state == TvState.NOT_SET_UP) {
            state = TvState.OFFLINE
            modelName = Prefs.str(app, "model")
        }
    }

    /** Call when the app comes on screen. */
    fun start() {
        synchronized(lock) {
            uiVisible = true
            active = true
            pairingFailed = false
            retryMs = 400L
            connectLocked()
        }
    }

    /** Call when the app goes off screen. */
    fun stop() {
        synchronized(lock) {
            uiVisible = false
            active = false
            recording = false
            rec.clear()
            macroRunning = false
            main.removeCallbacks(macroStep)
            gen++
            main.removeCallbacks(retry)
            closeLocked()
            if (state != TvState.NOT_SET_UP) set(TvState.OFFLINE, "Paused")
        }
    }

    /**
     * The app went off screen but the keep-alive service is holding the connection open.
     * Cancels anything that only makes sense with the screen on, and leaves the sockets alone.
     */
    fun uiPaused() {
        synchronized(lock) {
            uiVisible = false
            recording = false
            rec.clear()
            macroRunning = false
            main.removeCallbacks(macroStep)
        }
    }

    /** The keep-alive service is ending. Disconnects unless the app is on screen. */
    fun release() {
        if (!uiVisible) stop()
    }

    fun uiVisibleNow(): Boolean = uiVisible

    /** True once a TV address has been saved. */
    fun hasTv(): Boolean = Prefs.str(app, "ip").isNotEmpty()

    /**
     * Screen turned on or phone unlocked. If we are offline, retry straight away with the backoff reset,
     * so the connection is usually back before the app is opened.
     */
    fun wakeUp() {
        synchronized(lock) {
            if (!::app.isInitialized || !active || pairingFailed) return
            if (state == TvState.OFFLINE) {
                logIt("Screen on, reconnecting now")
                retryMs = 400L
                main.removeCallbacks(retry)
                main.post(retry)
            }
        }
    }

    /** Reconnect now (also clears a previous pairing failure). */
    fun connect() {
        synchronized(lock) {
            pairingFailed = false
            retryMs = 400L
            if (state == TvState.OFFLINE || state == TvState.NOT_SET_UP) connectLocked()
        }
    }

    /** Use this TV (from a scan or typed in). Pairing starts straight away. */
    fun useTv(ip: String) {
        synchronized(lock) {
            val old = Prefs.str(app, "ip")
            Prefs.setStr(app, "ip", ip)
            if (old != ip) {
                for (k in listOf("key", "pin", "mac", "model")) Prefs.setStr(app, k, "")
                modelName = ""
            }
            gen++
            closeLocked()
            pairingFailed = false
            state = TvState.OFFLINE
            active = true
            connectLocked()
        }
    }

    /** Forget the pairing but keep the TV's address. The TV will ask to accept the connection again. */
    fun pairAgain() {
        synchronized(lock) {
            Prefs.setStr(app, "key", "")
            Prefs.setStr(app, "pin", "")
            gen++
            closeLocked()
            pairingFailed = false
            state = TvState.OFFLINE
            connectLocked()
        }
    }

    fun logText(): String = synchronized(log) { log.joinToString("\n") }

    /** Presses a remote button. Returns false if it could not be sent. */
    fun button(name: String): Boolean {
        if (recording) recordStep(name)
        val p = pointerWs
        if (state == TvState.CONNECTED) {
            if (p != null) return p.send("type:button\nname:$name\n\n")
            ensurePointer()
            return fallback(name)
        }
        kick()
        return false
    }

    // ------------------------------------------------------------ temporary hold tests

    /** Test A: a normal button message with an undocumented down flag, on touch and on release. */
    fun testDownFlag(name: String, down: Boolean) {
        val flag = if (down) 1 else 0
        pointerWs?.send("type:button\nname:$name\ndown:$flag\n\n")
        logIt("Test A $name down:$flag")
    }

    /** Test B: undocumented keydown / keyup message types. */
    fun testKeyType(name: String, down: Boolean) {
        val type = if (down) "keydown" else "keyup"
        pointerWs?.send("type:$type\nname:$name\n\n")
        logIt("Test B $name $type")
    }

    /** Test C: the media playback commands, which are separate from the remote buttons. */
    fun testMedia(command: String) {
        val sent = request("ssap://media.controls/$command") { ok, p ->
            val result = if (ok) "accepted" else "refused: " + p.optString("error")
            logIt("Test C $command $result")
            notice("$command $result")
        }
        if (!sent) notice("Not connected")
    }

    fun move(dx: Int, dy: Int) {
        pointerWs?.send("type:move\ndx:$dx\ndy:$dy\ndown:0\n\n")
    }

    fun click() {
        val p = pointerWs
        if (p != null) p.send("type:click\n\n") else button("ENTER")
    }

    /** Types [text] into the text field that is focused on the TV, then optionally presses Enter. */
    fun sendText(text: String, enter: Boolean = true) {
        if (state != TvState.CONNECTED) {
            kick()
            return
        }
        if (text.isNotEmpty()) {
            request("ssap://com.webos.service.ime/insertText", JSONObject().put("text", text).put("replace", 0)) { ok, p ->
                if (!ok) {
                    logIt("Text failed: " + p.optString("error"))
                    notice("Open a text field on the TV first")
                }
            }
        }
        if (enter) request("ssap://com.webos.service.ime/sendEnterKey")
    }

    fun backspace() {
        request("ssap://com.webos.service.ime/deleteCharacters", JSONObject().put("count", 1))
    }

    fun scroll(dx: Int, dy: Int) {
        pointerWs?.send("type:scroll\ndx:$dx\ndy:$dy\n\n")
    }

    fun launch(id: String): Boolean {
        if (state != TvState.CONNECTED) {
            kick()
            return false
        }
        return request("ssap://com.webos.applicationManager/launch", JSONObject().put("id", id))
    }

    /** kind is "iplayer", "emby" or "netflix". Returns false if the app could not be found or we are not connected. */
    fun launchApp(kind: String): Boolean {
        val needle = APP_MATCH.firstOrNull { it.first == kind }?.second ?: return false
        var id: String? = null
        for ((title, appId) in apps) {
            if (title.contains(needle)) {
                id = appId
                break
            }
        }
        if (id == null && kind == "netflix") id = "netflix"
        if (id == null) {
            if (state != TvState.CONNECTED) kick()
            return false
        }
        return launch(id)
    }

    /** Asks the TV which inputs it has. [done] gets null if that failed. It runs on a background thread. */
    fun listInputs(done: (List<TvInput>?) -> Unit) {
        if (state != TvState.CONNECTED) {
            kick()
            done(null)
            return
        }
        val sent = request("ssap://tv/getExternalInputList") { ok, p ->
            val arr = p.optJSONArray("devices")
            if (!ok || arr == null) {
                logIt("Input list failed: " + p.optString("error"))
                done(null)
            } else {
                val list = ArrayList<TvInput>()
                for (i in 0 until arr.length()) {
                    val d = arr.optJSONObject(i) ?: continue
                    val id = d.optString("id")
                    if (id.isEmpty()) continue
                    list.add(TvInput(id, d.optString("label").ifEmpty { id }, d.optBoolean("connected", false)))
                }
                done(list)
            }
        }
        if (!sent) done(null)
    }

    fun switchInput(id: String) {
        request("ssap://tv/switchInput", JSONObject().put("inputId", id)) { ok, p ->
            if (!ok) logIt("Switch input failed: " + p.optString("error"))
        }
    }

    /** Power: off if connected, otherwise try to wake. Returns a short message to show, or "". */
    fun power(): String {
        synchronized(lock) {
            if (state == TvState.CONNECTED) {
                tvOff = true
                request("ssap://system/turnOff")
                return ""
            }
        }
        connect()
        return wake()
    }

    fun wake(): String {
        val mac = Prefs.str(app, "mac")
        if (mac.isEmpty()) return "Can't wake the TV yet. Its address is learned the first time you connect."
        Net.wake(mac, Prefs.str(app, "ip"))
        return "Waking the TV\u2026"
    }

    // ------------------------------------------------------------ headphones sequence
    // The TV's own menus are the only way to connect Bluetooth headphones, so we record the button presses
    // you make once and replay them, with the same pauses, from the Headphones button.

    private fun notice(m: String) {
        main.post { onNotice?.invoke(m) }
    }

    @Volatile
    var recording = false
        private set

    @Volatile
    var recordedSteps = 0
        private set
    private val rec = ArrayList<Pair<String, Long>>()
    private var lastRecAt = 0L
    private var macroRunning = false
    private var macroSteps: List<Pair<String, Long>> = emptyList()
    private var macroIdx = 0

    private fun encode(steps: List<Pair<String, Long>>): String =
        steps.joinToString(";") { it.first + ":" + it.second }

    private fun decode(s: String): List<Pair<String, Long>> =
        s.split(";").mapNotNull { part ->
            val bits = part.split(":")
            if (bits.size == 2 && bits[0].isNotEmpty()) Pair(bits[0], bits[1].toLongOrNull() ?: 0L) else null
        }

    fun hasSequence(): Boolean = Prefs.str(app, "macroHp").isNotEmpty()

    fun startRecording() {
        synchronized(lock) {
            macroRunning = false
            main.removeCallbacks(macroStep)
            rec.clear()
            lastRecAt = 0L
            recordedSteps = 0
            recording = true
        }
        main.post { onChange?.invoke() }
    }

    /** Stops recording and saves the sequence. Returns how many steps were saved (0 keeps any earlier sequence). */
    fun stopRecording(): Int {
        var n = 0
        synchronized(lock) {
            recording = false
            if (rec.isNotEmpty()) {
                Prefs.setStr(app, "macroHp", encode(rec))
                logIt("Saved headphones sequence: " + rec.joinToString(" ") { it.first })
                n = rec.size
            }
            rec.clear()
        }
        main.post { onChange?.invoke() }
        return n
    }

    private fun recordStep(name: String) {
        synchronized(lock) {
            if (!recording) return
            val now = System.currentTimeMillis()
            rec.add(Pair(name, if (rec.isEmpty()) 0L else now - lastRecAt))
            lastRecAt = now
            recordedSteps = rec.size
        }
        main.post { onChange?.invoke() }
    }

    private val macroStep = object : Runnable {
        override fun run() {
            if (!macroRunning) return
            val key = macroSteps[macroIdx].first
            if (!button(key)) {
                macroRunning = false
                notice("Stopped: lost connection to the TV")
                return
            }
            macroIdx++
            if (macroIdx < macroSteps.size) {
                main.postDelayed(this, macroSteps[macroIdx].second.coerceIn(350L, 3000L))
            } else {
                macroRunning = false
                main.postDelayed({ checkSoundOutput() }, 4000)
            }
        }
    }

    /** Replays the recorded sequence (tap again to stop). Returns a short message to show. */
    fun runHeadphones(): String {
        return synchronized(lock) {
            if (recording) {
                "Finish recording first (tap the red bar at the top)"
            } else if (macroRunning) {
                macroRunning = false
                main.removeCallbacks(macroStep)
                "Stopped"
            } else {
                val steps = decode(Prefs.str(app, "macroHp"))
                if (steps.isEmpty()) {
                    "No sequence yet. Open the TV menu and choose Record headphones sequence."
                } else if (state != TvState.CONNECTED) {
                    kick()
                    "Not connected to the TV yet"
                } else {
                    macroSteps = steps
                    macroIdx = 0
                    macroRunning = true
                    main.post(macroStep)
                    "Connecting headphones\u2026 (tap again to stop)"
                }
            }
        }
    }

    /** After the sequence has run, report where the TV's sound is going. */
    private fun checkSoundOutput() {
        request("ssap://com.webos.service.apiadapter/audio/getSoundOutput") { ok, p ->
            val out = p.optString("soundOutput")
            if (ok && out.isNotEmpty()) {
                logIt("Sound output: $out")
                notice(if (out == "bt_soundbar") "Headphones connected" else "TV sound is on: $out")
            } else {
                logIt("Sound output check failed: " + p.optString("error"))
            }
        }
    }

    // ------------------------------------------------------------ connection

    /** When the phone's network comes up (for example just after unlocking), try the TV straight away. */
    private fun watchNetwork() {
        if (networkWatched) return
        networkWatched = true
        try {
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(lock) {
                        if (active && !pairingFailed && state == TvState.OFFLINE) {
                            logIt("Network available, retrying now")
                            retryMs = 400L
                            main.removeCallbacks(retry)
                            main.post(retry)
                        }
                    }
                }
            })
        } catch (_: Exception) {
        }
    }

    private fun set(s: TvState, m: String) {
        state = s
        message = m
        main.post {
            onChange?.invoke()
            onState?.invoke()
        }
    }

    private fun logIt(s: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.UK).format(java.util.Date())
        synchronized(log) {
            log.addLast("$t $s")
            while (log.size > 60) log.removeFirst()
        }
    }

    private fun kick() {
        synchronized(lock) {
            if (active && !pairingFailed && state == TvState.OFFLINE) connectLocked()
        }
    }

    private fun closeLocked() {
        mainWs?.cancel()
        pointerWs?.cancel()
        mainWs = null
        pointerWs = null
        pointerAsking = false
        pending.clear()
    }

    private fun connectLocked() {
        val ip = Prefs.str(app, "ip")
        if (ip.isEmpty()) {
            set(TvState.NOT_SET_UP, "")
            return
        }
        if (state == TvState.CONNECTING || state == TvState.PAIRING || state == TvState.CONNECTED) return
        if (!uiVisible && Prefs.str(app, "key").isEmpty()) {
            // Never start a first-time pairing in the background: it would pop a prompt up on the TV.
            set(TvState.OFFLINE, "Open the app to pair")
            return
        }
        main.removeCallbacks(retry)
        gen++
        val g = gen
        closeLocked()
        trust.seen = null
        set(TvState.CONNECTING, "Connecting\u2026")
        logIt("Connecting to $ip")
        val req = Request.Builder().url("wss://$ip:3001").build()
        mainWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (g == gen) webSocket.send(registerMessage())
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(text, g)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                lost(g, "closed ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lost(g, t.message ?: t.javaClass.simpleName)
            }
        })
    }

    private fun lost(g: Int, why: String) {
        synchronized(lock) {
            if (g != gen) return
            gen++
            closeLocked()
            logIt("Connection lost: $why")
            if (why.contains("certificate", true)) {
                pairingFailed = true
                set(TvState.OFFLINE, "The TV's security certificate changed. Open the TV menu and choose Pair again.")
            } else {
                set(TvState.OFFLINE, if (!active) "Paused" else if (tvOff) "TV is off" else "TV not reachable")
                if (active) scheduleRetry()
            }
        }
    }

    private fun scheduleRetry() {
        main.removeCallbacks(retry)
        main.postDelayed(retry, retryMs)
        retryMs = minOf(retryMs * 2, if (uiVisible) 5000L else 30000L)
    }

    private fun registerMessage(): String {
        val manifest = JSONObject()
            .put("manifestVersion", 1)
            .put("appVersion", "1.0")
            .put("permissions", JSONArray(PERMISSIONS))
        val payload = JSONObject()
            .put("forcePairing", false)
            .put("pairingType", "PROMPT")
            .put("manifest", manifest)
        val key = Prefs.str(app, "key")
        if (key.isNotEmpty()) payload.put("client-key", key)
        return JSONObject().put("type", "register").put("id", "register_0").put("payload", payload).toString()
    }

    private fun handle(text: String, g: Int) {
        val o = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        val type = o.optString("type")
        val id = o.optString("id")
        val payload = o.optJSONObject("payload") ?: JSONObject()
        var reply: Reply? = null
        var ok = true
        synchronized(lock) {
            if (g == gen) {
                if (id == "register_0") {
                    handleRegister(type, payload, o)
                } else {
                    reply = pending.remove(id)
                    ok = type != "error" && payload.optBoolean("returnValue", true)
                    if (type == "error") payload.put("error", o.optString("error"))
                }
            }
        }
        reply?.invoke(ok, payload)
    }

    private fun handleRegister(type: String, payload: JSONObject, o: JSONObject) {
        when (type) {
            "response" -> {
                if (payload.optString("pairingType") == "PROMPT") {
                    set(TvState.PAIRING, "Accept the pairing request on your TV")
                }
            }
            "registered" -> {
                val key = payload.optString("client-key")
                if (key.isNotEmpty()) Prefs.setStr(app, "key", key)
                val seen = trust.seen
                if (seen != null && Prefs.str(app, "pin").isEmpty()) Prefs.setStr(app, "pin", seen)
                retryMs = 400L
                tvOff = false
                logIt("Registered")
                set(TvState.CONNECTED, "Connected")
                afterRegistered()
            }
            "error" -> {
                val err = o.optString("error")
                logIt("Registration refused: $err")
                if (err.startsWith("401") && Prefs.str(app, "key").isNotEmpty() && !uiVisible) {
                    // Don't re-pair behind the user's back: wait until the app is opened.
                    pairingFailed = true
                    gen++
                    closeLocked()
                    set(TvState.OFFLINE, "Pairing needs renewing. Open the app to continue.")
                } else if (err.startsWith("401") && Prefs.str(app, "key").isNotEmpty()) {
                    // The TV no longer knows our key. Forget it and pair again.
                    Prefs.setStr(app, "key", "")
                    gen++
                    closeLocked()
                    state = TvState.OFFLINE
                    connectLocked()
                } else {
                    pairingFailed = true
                    gen++
                    closeLocked()
                    set(TvState.OFFLINE, "Pairing refused: $err")
                }
            }
        }
    }

    // ------------------------------------------------------------ after pairing

    private fun afterRegistered() {
        ensurePointer()

        request("ssap://system/getSystemInfo") { ok, p ->
            val m = p.optString("modelName")
            if (ok && m.isNotEmpty()) {
                modelName = m
                Prefs.setStr(app, "model", m)
                main.post {
                    onChange?.invoke()
                    onState?.invoke()
                }
            }
        }

        request("ssap://com.webos.service.connectionmanager/getinfo") { ok, p ->
            if (ok) {
                val wired = p.optJSONObject("wiredInfo")?.optString("macAddress").orEmpty()
                val wifi = p.optJSONObject("wifiInfo")?.optString("macAddress").orEmpty()
                val mac = if (wired.isNotEmpty()) wired else wifi
                if (mac.isNotEmpty()) Prefs.setStr(app, "mac", mac)
            }
        }

        request("ssap://com.webos.applicationManager/listLaunchPoints") { ok, p ->
            val arr = p.optJSONArray("launchPoints")
            if (ok && arr != null) {
                apps.clear()
                for (i in 0 until arr.length()) {
                    val a = arr.optJSONObject(i) ?: continue
                    val appId = a.optString("id")
                    val title = a.optString("title").lowercase()
                    if (appId.isNotEmpty() && title.isNotEmpty()) apps[title] = appId
                }
                fetchIcons(arr)
            } else {
                logIt("App list unavailable: " + p.optString("error"))
            }
        }
    }

    private fun ensurePointer() {
        synchronized(lock) {
            if (pointerWs != null || pointerAsking || state != TvState.CONNECTED) return
            pointerAsking = true
        }
        request("ssap://com.webos.service.networkinput/getPointerInputSocket") { ok, p ->
            val path = p.optString("socketPath")
            synchronized(lock) {
                pointerAsking = false
                if (ok && path.isNotEmpty()) openPointer(path) else logIt("Input socket refused: " + p.optString("error"))
            }
        }
    }

    private fun openPointer(path: String) {
        val g = gen
        pointerWs = client.newWebSocket(Request.Builder().url(path).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                logIt("Input socket open")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                pointerGone(g)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                logIt("Input socket failed: " + (t.message ?: ""))
                pointerGone(g)
            }
        })
    }

    private fun pointerGone(g: Int) {
        synchronized(lock) {
            if (g == gen) pointerWs = null
        }
    }

    private fun fallback(name: String): Boolean {
        val r = FALLBACK[name] ?: return false
        return request(r.first, r.second)
    }

    private fun request(uri: String, payload: JSONObject? = null, reply: Reply? = null): Boolean {
        val ws = mainWs ?: return false
        val id = synchronized(lock) {
            reqId++
            "r$reqId"
        }
        if (reply != null) synchronized(lock) { pending[id] = reply }
        val m = JSONObject().put("type", "request").put("id", id).put("uri", uri)
        if (payload != null) m.put("payload", payload)
        return ws.send(m.toString())
    }

    private fun fetchIcons(arr: JSONArray) {
        for ((kind, needle) in APP_MATCH) {
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                if (!a.optString("title").lowercase().contains(needle)) continue
                val url = a.optString("largeIcon").ifEmpty { a.optString("icon") }
                if (url.startsWith("http")) {
                    loadIcon(kind, url)
                } else {
                    logIt("Icon for $kind is not a web address: " + url.take(90))
                }
                break
            }
        }
    }

    private fun loadIcon(kind: String, url: String) {
        logIt("Icon for $kind: " + url.take(90))
        Thread {
            try {
                // Addresses on the TV itself use the pinned connection; anything else uses a plain client.
                val host = android.net.Uri.parse(url).host
                val c = if (host == Prefs.str(app, "ip")) client else plain
                c.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        logIt("Icon $kind: HTTP " + resp.code)
                    } else {
                        val bmp = BitmapFactory.decodeStream(resp.body?.byteStream())
                        if (bmp != null) {
                            icons[kind] = bmp
                            main.post { onChange?.invoke() }
                        } else {
                            logIt("Icon $kind: not an image")
                        }
                    }
                }
            } catch (e: Exception) {
                logIt("Icon $kind failed: " + (e.message ?: e.javaClass.simpleName))
            }
        }.start()
    }
}
