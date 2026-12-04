package com.lgmagicremote.app

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class DiscoveredTv(val ip: String, val server: String)

class LgWebOsClient(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("lg_magic_remote", Context.MODE_PRIVATE)
    private val reqCounter = AtomicInteger(1)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var mainWs: WebSocket? = null
    @Volatile private var pointerWs: WebSocket? = null
    @Volatile private var pointerReqId: String? = null

    @Volatile
    var isPaired: Boolean = false
        private set

    /** Always invoked on the main thread. */
    var onStatusChange: ((paired: Boolean, message: String) -> Unit)? = null

    private fun postStatus(paired: Boolean, message: String) {
        mainHandler.post { onStatusChange?.invoke(paired, message) }
    }

    // The TV uses a self-signed certificate on wss://:3001, so trust it. This is a LAN-only remote.
    private val client: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS) // detect a dead TV connection
            .build()
    }

    fun getSavedIp(): String = prefs.getString("last_ip", "") ?: ""
    fun getSavedMac(): String = prefs.getString("last_mac", "") ?: ""

    fun saveConnectionInfo(ip: String, mac: String) {
        prefs.edit().putString("last_ip", ip).putString("last_mac", mac).apply()
    }

    // ---------------------------------------------------------------- discovery

    suspend fun discoverTvs(timeoutMs: Int = 3000): List<DiscoveredTv> = withContext(Dispatchers.IO) {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("lg_ssdp_lock").apply {
            setReferenceCounted(false)
            acquire()
        }
        val results = linkedMapOf<String, DiscoveredTv>()
        try {
            val query = (
                "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 2\r\n" +
                    "ST: urn:lge-com:service:webos-second-screen:1\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)

            DatagramSocket().use { socket ->
                socket.soTimeout = 500
                val group = InetAddress.getByName("239.255.255.250")
                // UDP is lossy: send the query twice.
                repeat(2) { socket.send(DatagramPacket(query, query.size, group, 1900)) }

                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val ip = packet.address.hostAddress ?: continue
                        if (results.containsKey(ip)) continue
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val server = text.lines()
                            .firstOrNull { it.startsWith("SERVER:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim() ?: "LG webOS TV"
                        results[ip] = DiscoveredTv(ip, server)
                    } catch (e: SocketTimeoutException) {
                        // keep polling until the overall deadline
                    }
                }
            }
        } finally {
            if (lock.isHeld) lock.release()
        }
        results.values.toList()
    }

    // ------------------------------------------------------------- wake-on-lan

    suspend fun sendWakeOnLan(mac: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = mac.replace(":", "").replace("-", "").replace(".", "").trim()
            require(Regex("[0-9A-Fa-f]{12}").matches(clean)) {
                "Invalid MAC (expected XX:XX:XX:XX:XX:XX)"
            }
            val macBytes = ByteArray(6) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            val payload = ByteArray(6 + 16 * 6)
            for (i in 0 until 6) payload[i] = 0xFF.toByte()
            for (i in 6 until payload.size step 6) System.arraycopy(macBytes, 0, payload, i, 6)

            // Global broadcast plus the subnet-directed broadcast of every interface;
            // many routers/APs only forward the latter.
            val targets = linkedSetOf("255.255.255.255")
            runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.interfaceAddresses }
                    .mapNotNull { it.broadcast?.hostAddress }
                    .forEach { targets.add(it) }
            }

            DatagramSocket().use { sock ->
                sock.broadcast = true
                for (addr in targets) {
                    val inet = InetAddress.getByName(addr)
                    for (port in intArrayOf(9, 7)) {
                        sock.send(DatagramPacket(payload, payload.size, inet, port))
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------- connection

    fun connect(ip: String, useTlsFallback: Boolean = false) {
        disconnect()
        val url = if (useTlsFallback) "wss://$ip:3001" else "ws://$ip:3000"
        postStatus(false, "Connecting to $url...")

        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            postStatus(false, "Invalid TV IP: $ip")
            return
        }

        val listener = object : WebSocketListener() {
            // Callbacks from a socket that has since been replaced/closed must not touch state.
            private fun isCurrent(ws: WebSocket) = ws === mainWs

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrent(webSocket)) return
                postStatus(false, "Accept pairing prompt on TV...")
                webSocket.send(buildRegisterJson(ip).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrent(webSocket)) return
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                val type = msg.optString("type")
                val id = msg.optString("id")

                when {
                    type == "registered" -> {
                        val key = msg.optJSONObject("payload")?.optString("client-key")
                        if (!key.isNullOrEmpty()) {
                            prefs.edit().putString("key_$ip", key).apply()
                        }
                        isPaired = true
                        postStatus(true, "Paired ($ip)")
                        requestPointerSocket()
                    }
                    type == "error" && id == REGISTER_ID -> {
                        // Pairing rejected (user pressed "No" / timed out / bad key).
                        isPaired = false
                        // A stale saved key can cause this; drop it so the next Pair re-prompts.
                        prefs.edit().remove("key_$ip").apply()
                        postStatus(false, msg.optString("error", "Pairing rejected"))
                    }
                    type == "error" -> {
                        // A single failed command (e.g. unsupported on this model) must not unpair us.
                        postStatus(isPaired, msg.optString("error", "Command failed"))
                    }
                    pointerReqId != null && id == pointerReqId -> {
                        val sockPath = msg.optJSONObject("payload")?.optString("socketPath")
                        if (!sockPath.isNullOrEmpty()) openPointerSocket(sockPath)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrent(webSocket)) return
                if (!useTlsFallback && !isPaired) {
                    connect(ip, useTlsFallback = true)
                } else {
                    teardownAfterDrop()
                    postStatus(false, "Connection failed: ${t.localizedMessage ?: "unreachable"}")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrent(webSocket)) return
                teardownAfterDrop()
                postStatus(false, "Disconnected")
            }
        }
        mainWs = client.newWebSocket(request, listener)
    }

    private fun teardownAfterDrop() {
        isPaired = false
        pointerWs?.close(1000, null)
        pointerWs = null
        mainWs = null
    }

    private fun requestPointerSocket() {
        val rid = "req_${reqCounter.incrementAndGet()}"
        pointerReqId = rid
        val req = JSONObject()
            .put("type", "request")
            .put("id", rid)
            .put("uri", "ssap://com.webos.service.networkinput/getPointerInputSocket")
        mainWs?.send(req.toString())
    }

    private fun openPointerSocket(socketPath: String) {
        pointerWs?.close(1000, null)
        val req = try {
            Request.Builder().url(socketPath).build()
        } catch (e: IllegalArgumentException) {
            postStatus(isPaired, "Bad pointer socket URL")
            return
        }
        pointerWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === pointerWs) pointerWs = null
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket === pointerWs) pointerWs = null
            }
        })
    }

    fun disconnect() {
        isPaired = false
        val p = pointerWs
        val m = mainWs
        // Clear first so late callbacks from these sockets are ignored (see isCurrent()).
        pointerWs = null
        mainWs = null
        p?.close(1000, null)
        m?.close(1000, null)
    }

    // ----------------------------------------------------------------- commands

    fun sendSsap(uri: String, payload: JSONObject? = null) {
        val ws = mainWs
        if (ws == null || !isPaired) {
            postStatus(false, "Not connected - tap Pair")
            return
        }
        val req = JSONObject()
            .put("type", "request")
            .put("id", "req_${reqCounter.incrementAndGet()}")
            .put("uri", uri)
        if (payload != null) req.put("payload", payload)
        ws.send(req.toString())
    }

    fun sendButton(name: String) {
        val ws = pointerWs
        if (ws == null) {
            postStatus(isPaired, if (isPaired) "Remote channel not ready yet" else "Not connected - tap Pair")
            return
        }
        ws.send("type:button\nname:$name\n\n")
    }

    fun sendMove(dx: Int, dy: Int) {
        pointerWs?.send("type:move\ndx:$dx\ndy:$dy\ndown:0\n\n")
    }

    fun sendClick() {
        pointerWs?.send("type:click\n\n")
    }

    fun sendScroll(dy: Int) {
        pointerWs?.send("type:scroll\ndx:0\ndy:$dy\n\n")
    }

    private fun buildRegisterJson(ip: String): JSONObject {
        val permissions = JSONArray(
            listOf(
                "LAUNCH", "LAUNCH_WEBAPP", "APP_TO_APP", "CLOSE",
                "TEST_OPEN", "TEST_PROTECTED", "CONTROL_AUDIO", "CONTROL_DISPLAY",
                "CONTROL_INPUT_JOYSTICK", "CONTROL_INPUT_MEDIA_RECORDING",
                "CONTROL_INPUT_MEDIA_PLAYBACK", "CONTROL_INPUT_TV", "CONTROL_POWER",
                "READ_APP_STATUS", "READ_CURRENT_CHANNEL", "READ_INPUT_DEVICE_LIST",
                "READ_NETWORK_STATE", "READ_RUNNING_APPS", "READ_TV_CHANNEL_LIST",
                "WRITE_NOTIFICATION_TOAST", "READ_POWER_STATE", "READ_COUNTRY_INFO",
                "CONTROL_INPUT_TEXT", "CONTROL_MOUSE_AND_KEYBOARD"
            )
        )
        val manifest = JSONObject()
            .put("manifestVersion", 1)
            .put("appVersion", "1.1")
            .put("permissions", permissions)

        val payload = JSONObject()
            .put("forcePairing", false)
            .put("pairingType", "PROMPT")
            .put("manifest", manifest)

        val savedKey = prefs.getString("key_$ip", null)
        if (!savedKey.isNullOrEmpty()) {
            payload.put("client-key", savedKey)
        }

        return JSONObject()
            .put("type", "register")
            .put("id", REGISTER_ID)
            .put("payload", payload)
    }

    private companion object {
        const val REGISTER_ID = "register_0"
    }
}
