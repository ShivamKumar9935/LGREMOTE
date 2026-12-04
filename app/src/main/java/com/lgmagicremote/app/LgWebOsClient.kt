package com.lgmagicremote.app

import android.content.Context
import android.net.wifi.WifiManager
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
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class DiscoveredTv(val ip: String, val server: String)

class LgWebOsClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("lg_magic_remote", Context.MODE_PRIVATE)
    private val reqCounter = AtomicInteger(1)

    private var mainWs: WebSocket? = null
    private var pointerWs: WebSocket? = null
    private var pointerReqId: String? = null

    var isPaired: Boolean = false
        private set

    var onStatusChange: ((paired: Boolean, message: String) -> Unit)? = null

    private val client: OkHttpClient by lazy {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, trustAll, SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustAll[0] as X509TrustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    fun getSavedIp(): String = prefs.getString("last_ip", "") ?: ""
    fun getSavedMac(): String = prefs.getString("last_mac", "") ?: ""

    fun saveConnectionInfo(ip: String, mac: String) {
        prefs.edit().putString("last_ip", ip).putString("last_mac", mac).apply()
    }

    suspend fun discoverTvs(timeoutMs: Int = 2500): List<DiscoveredTv> = withContext(Dispatchers.IO) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("lg_ssdp_lock").apply {
            setReferenceCounted(true)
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
                socket.soTimeout = timeoutMs
                val group = InetAddress.getByName("239.255.255.250")
                socket.send(DatagramPacket(query, query.size, group, 1900))
                val buf = ByteArray(4096)
                while (true) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val ip = packet.address.hostAddress ?: continue
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        if (!results.containsKey(ip)) {
                            val server = text.lines()
                                .firstOrNull { it.startsWith("SERVER:", ignoreCase = true) }
                                ?.substringAfter(":")?.trim() ?: "LG webOS TV"
                            results[ip] = DiscoveredTv(ip, server)
                        }
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                }
            }
        } finally {
            if (lock.isHeld) lock.release()
        }
        results.values.toList()
    }

    suspend fun sendWakeOnLan(mac: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = mac.replace(":", "").replace("-", "").replace(".", "").trim()
            require(clean.length == 12) { "Invalid MAC format (expected XX:XX:XX:XX:XX:XX)" }
            val macBytes = ByteArray(6) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            val payload = ByteArray(6 + 16 * 6)
            for (i in 0 until 6) payload[i] = 0xFF.toByte()
            for (i in 6 until payload.size step 6) {
                System.arraycopy(macBytes, 0, payload, i, 6)
            }
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName("255.255.255.255"), 9))
            }
        }
    }

    fun connect(ip: String, useTlsFallback: Boolean = false) {
        disconnect()
        val url = if (useTlsFallback) "wss://$ip:3001" else "ws://$ip:3000"
        onStatusChange?.invoke(false, "Connecting to $url...")

        val request = Request.Builder().url(url).build()
        mainWs = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onStatusChange?.invoke(false, "Accept pairing prompt on TV...")
                webSocket.send(buildRegisterJson(ip).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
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
                        onStatusChange?.invoke(true, "Paired ($ip)")
                        requestPointerSocket()
                    }
                    type == "error" -> {
                        isPaired = false
                        onStatusChange?.invoke(false, msg.optString("error", "Pairing rejected"))
                    }
                    id == pointerReqId -> {
                        val sockPath = msg.optJSONObject("payload")?.optString("socketPath")
                        if (!sockPath.isNullOrEmpty()) {
                            openPointerSocket(sockPath)
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!useTlsFallback && !isPaired) {
                    connect(ip, useTlsFallback = true)
                } else {
                    isPaired = false
                    onStatusChange?.invoke(false, "Connection failed: ${t.localizedMessage ?: "unreachable"}")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isPaired = false
                onStatusChange?.invoke(false, "Disconnected")
            }
        })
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
        val req = Request.Builder().url(socketPath).build()
        pointerWs = client.newWebSocket(req, object : WebSocketListener() {})
    }

    fun disconnect() {
        isPaired = false
        pointerWs?.close(1000, null)
        pointerWs = null
        mainWs?.close(1000, null)
        mainWs = null
    }

    fun sendSsap(uri: String, payload: JSONObject? = null) {
        val req = JSONObject()
            .put("type", "request")
            .put("id", "req_${reqCounter.incrementAndGet()}")
            .put("uri", uri)
        if (payload != null) req.put("payload", payload)
        mainWs?.send(req.toString())
    }

    fun sendButton(name: String) {
        pointerWs?.send("type:button\nname:$name\n\n")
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
            .put("id", "register_0")
            .put("payload", payload)
    }
}
