package com.lgmagicremote.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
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

    private var lastPaired = false
    private var lastMessage = "Disconnected"

    /** Always invoked on the main thread. Setting a listener replays the latest status. */
    var onStatusChange: ((paired: Boolean, message: String) -> Unit)? = null
        set(value) {
            field = value
            value?.invoke(lastPaired, lastMessage)
        }

    private fun postStatus(paired: Boolean, message: String) {
        mainHandler.post {
            lastPaired = paired
            lastMessage = message
            onStatusChange?.invoke(paired, message)
        }
    }

    // Responses to requests made through request() (one-shot)
    private val callbacks = ConcurrentHashMap<String, (JSONObject) -> Unit>()

    // Long-lived subscriptions (the TV keeps pushing updates under the same request id)
    private val subscriptions = ConcurrentHashMap<String, (JSONObject) -> Unit>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeJob: Job? = null

    private var lastMuted = false
    private var lastVolume = -1

    /** Real mute/volume state as reported by the TV (volume is -1 if unknown). Main thread; replays latest. */
    var onAudioState: ((muted: Boolean, volume: Int) -> Unit)? = null
        set(value) {
            field = value
            value?.invoke(lastMuted, lastVolume)
        }

    /** Called on the main thread when the TV reports its own MAC address after pairing. */
    var onMacDiscovered: ((mac: String) -> Unit)? = null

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
            .build()
    }

    fun getSavedIp(): String = prefs.getString("last_ip", "") ?: ""
    fun getSavedMac(): String = prefs.getString("last_mac", "") ?: ""

    fun hasSavedKey(ip: String): Boolean = !prefs.getString("key_$ip", null).isNullOrEmpty()

    /**
     * Reconnects to the last TV if this phone has already been paired with it
     * (the saved client-key means the TV will accept us without a prompt).
     * Returns true if a connection attempt was started.
     */
    fun autoConnect(): Boolean {
        val ip = getSavedIp()
        if (ip.isBlank() || !hasSavedKey(ip) || isPaired || mainWs != null) return false
        connect(ip)
        return true
    }

    fun saveConnectionInfo(ip: String, mac: String) {
        prefs.edit().putString("last_ip", ip).putString("last_mac", mac).apply()
    }

    // ---------------------------------------------------------------- discovery

    @Suppress("DEPRECATION")
    private fun wifiNetwork(): Network? {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun localIpv4(network: Network?): String? {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val fromNet = network?.let { cm.getLinkProperties(it) }
            ?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }?.hostAddress
        if (fromNet != null) return fromNet
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()
    }

    /** Layer 1: SSDP. Layer 2: probe the /24 for webOS control ports. Results are merged. */
    suspend fun discoverTvs(timeoutMs: Int = 3000): List<DiscoveredTv> = withContext(Dispatchers.IO) {
        val network = wifiNetwork()
        val results = linkedMapOf<String, DiscoveredTv>()
        coroutineScope {
            val ssdp = async { runCatching { ssdpScan(network, timeoutMs) }.getOrDefault(emptyList()) }
            val ports = async { runCatching { portScan(network) }.getOrDefault(emptyList()) }
            ssdp.await().forEach { results[it.ip] = it }
            ports.await().forEach { if (!results.containsKey(it.ip)) results[it.ip] = it }
        }
        results.values.toList()
    }

    private fun ssdpScan(network: Network?, timeoutMs: Int): List<DiscoveredTv> {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("lg_ssdp_lock").apply {
            setReferenceCounted(false)
            acquire()
        }
        val results = linkedMapOf<String, DiscoveredTv>()
        try {
            fun query(st: String) = (
                "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 2\r\n" +
                    "ST: $st\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)

            val queries = listOf(
                "urn:lge-com:service:webos-second-screen:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "ssdp:all"
            ).map { query(it) }

            DatagramSocket().use { socket ->
                network?.let { runCatching { it.bindSocket(socket) } } // force the Wi-Fi interface
                socket.soTimeout = 500
                val group = InetAddress.getByName("239.255.255.250")
                repeat(2) { // UDP is lossy
                    queries.forEach { q -> socket.send(DatagramPacket(q, q.size, group, 1900)) }
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val ip = packet.address.hostAddress ?: continue
                        if (results.containsKey(ip)) continue
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val lower = text.lowercase()
                        // ssdp:all returns every device on the LAN; keep only LG / webOS ones.
                        if ("webos" !in lower && "lge" !in lower && "lg-" !in lower) continue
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
        return results.values.toList()
    }

    /** Fallback that needs no multicast: a TV with LG Connect Apps on listens on 3000 / 3001. */
    private suspend fun portScan(network: Network?): List<DiscoveredTv> = coroutineScope {
        val me = localIpv4(network) ?: return@coroutineScope emptyList()
        val prefix = me.substringBeforeLast('.')
        val own = me.substringAfterLast('.').toIntOrNull()
        (1..254).filter { it != own }.map { host ->
            async(Dispatchers.IO) {
                val ip = "$prefix.$host"
                val open = intArrayOf(3000, 3001).filter { port -> portOpen(network, ip, port) }
                if (open.isEmpty()) null
                else DiscoveredTv(ip, "LG webOS TV? (port ${open.joinToString("/")} open)")
            }
        }.awaitAll().filterNotNull()
    }

    private fun portOpen(network: Network?, ip: String, port: Int): Boolean = try {
        val sock = network?.socketFactory?.createSocket() ?: Socket()
        sock.use { it.connect(InetSocketAddress(ip, port), 400); true }
    } catch (e: Exception) {
        false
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

                if (id.isNotEmpty()) {
                    subscriptions[id]?.let { cb ->
                        mainHandler.post { cb(msg) }
                        return
                    }
                    callbacks.remove(id)?.let { cb ->
                        mainHandler.post { cb(msg) }
                        return
                    }
                }

                when {
                    type == "registered" -> {
                        val key = msg.optJSONObject("payload")?.optString("client-key")
                        if (!key.isNullOrEmpty()) {
                            prefs.edit().putString("key_$ip", key).apply()
                        }
                        isPaired = true
                        postStatus(true, "Paired ($ip)")
                        requestPointerSocket()
                        subscribeAudioState()
                        fetchTvMac()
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
                if (!useTlsFallback && !isPaired) {
                    // Newer webOS versions may close plain ws:// instead of refusing it.
                    connect(ip, useTlsFallback = true)
                    return
                }
                teardownAfterDrop()
                postStatus(false, "Disconnected")
            }
        }
        mainWs = client.newWebSocket(request, listener)
    }

    private fun teardownAfterDrop() {
        callbacks.clear()
        subscriptions.clear()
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
        subscriptions.clear()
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

    /** Sends an SSAP request and delivers the TV's response (success or error) on the main thread. */
    fun request(uri: String, payload: JSONObject? = null, onResult: (JSONObject) -> Unit) {
        val ws = mainWs
        if (ws == null || !isPaired) {
            postStatus(false, "Not connected - tap Pair")
            return
        }
        val id = "req_${reqCounter.incrementAndGet()}"
        callbacks[id] = onResult
        val req = JSONObject().put("type", "request").put("id", id).put("uri", uri)
        if (payload != null) req.put("payload", payload)
        ws.send(req.toString())
    }

    /** Subscribes to an SSAP URI; [onResult] is called on the main thread for every update the TV pushes. */
    fun subscribe(uri: String, payload: JSONObject? = null, onResult: (JSONObject) -> Unit) {
        val ws = mainWs
        if (ws == null || !isPaired) return
        val id = "sub_${reqCounter.incrementAndGet()}"
        subscriptions[id] = onResult
        val req = JSONObject().put("type", "subscribe").put("id", id).put("uri", uri)
        if (payload != null) req.put("payload", payload)
        ws.send(req.toString())
    }

    /** Keeps [onAudioState] in sync with the TV, so mute/volume reflect reality (also changes made with the physical remote). */
    private fun subscribeAudioState() {
        subscribe("ssap://audio/getVolume") { msg ->
            val p = msg.optJSONObject("payload") ?: return@subscribe
            val vs = p.optJSONObject("volumeStatus") // newer webOS nests the values here
            val muted = when {
                vs != null && vs.has("muteStatus") -> vs.optBoolean("muteStatus")
                p.has("muted") -> p.optBoolean("muted")
                p.has("mute") -> p.optBoolean("mute")
                else -> return@subscribe
            }
            val volume = when {
                vs != null && vs.has("volume") -> vs.optInt("volume", -1)
                p.has("volume") -> p.optInt("volume", -1)
                else -> lastVolume
            }
            lastMuted = muted
            lastVolume = volume
            onAudioState?.invoke(muted, volume)
        }
    }

    /** Asks the TV for its own MAC (the interface that is actually connected) and remembers it for Wake-on-LAN. */
    private fun fetchTvMac() {
        request("ssap://com.webos.service.connectionmanager/getinfo") { msg ->
            val p = msg.optJSONObject("payload") ?: return@request
            val wired = p.optJSONObject("wiredInfo")?.optString("macAddress").orEmpty()
            val wifi = p.optJSONObject("wifiInfo")?.optString("macAddress").orEmpty()
            val raw = when {
                p.optBoolean("isWiredConnected") && wired.isNotBlank() -> wired
                p.optBoolean("isWifiConnected") && wifi.isNotBlank() -> wifi
                wired.isNotBlank() -> wired
                else -> wifi
            }
            val clean = raw.filter { it.isLetterOrDigit() }.uppercase()
            if (!Regex("[0-9A-F]{12}").matches(clean)) return@request
            val mac = clean.chunked(2).joinToString(":")
            prefs.edit().putString("last_mac", mac).apply()
            onMacDiscovered?.invoke(mac)
        }
    }

    /**
     * Sends Wake-on-LAN, then keeps trying to connect while the TV boots (up to ~45 s).
     * Only auto-connects if this phone is already paired with the TV, so it never spams pairing prompts.
     */
    fun wakeAndConnect(mac: String, ip: String) {
        wakeJob?.cancel()
        wakeJob = scope.launch {
            val res = sendWakeOnLan(mac)
            if (res.isFailure) {
                postStatus(isPaired, res.exceptionOrNull()?.message ?: "Wake-on-LAN error")
                return@launch
            }
            if (isPaired) {
                postStatus(true, "Wake packet sent")
                return@launch
            }
            if (ip.isBlank() || !hasSavedKey(ip)) {
                postStatus(false, "Wake packet sent - tap Pair once the TV is on")
                return@launch
            }
            val start = System.currentTimeMillis()
            val deadline = start + 45_000
            while (isActive && !isPaired && System.currentTimeMillis() < deadline) {
                val secs = (System.currentTimeMillis() - start) / 1000
                val up = withContext(Dispatchers.IO) { portOpen(null, ip, 3000) || portOpen(null, ip, 3001) }
                if (up) {
                    connect(ip)
                    // Give the handshake time to finish before deciding to retry.
                    var waited = 0
                    while (isActive && !isPaired && waited < 8_000) { delay(500); waited += 500 }
                } else {
                    postStatus(false, "Waking TV... (${secs}s)")
                    delay(2_000)
                }
            }
            if (isActive && !isPaired) postStatus(false, "TV didn't respond - tap Pair to retry")
        }
    }

    /** Stops a pending wake-and-connect (e.g. when the user taps Pair manually). */
    fun cancelWake() {
        wakeJob?.cancel()
        wakeJob = null
    }

    /** Releases background work. Call from Activity.onDestroy(). */
    fun shutdown() {
        cancelWake()
        scope.cancel()
    }

    /**
     * Launches an app by its exact webOS app id. If the TV rejects the id (wrong id / different
     * region build), falls back to searching the TV's app list by [keywords].
     */
    fun launchAppById(label: String, id: String, keywords: List<String> = emptyList()) {
        request("ssap://system.launcher/launch", JSONObject().put("id", id)) { res ->
            if (res.optString("type") == "error") {
                if (keywords.isNotEmpty()) {
                    launchAppByTitle(label, keywords)
                } else {
                    postStatus(isPaired, "$label failed: ${res.optString("error", "launch error")} [$id]")
                }
            } else {
                postStatus(isPaired, "Opening $label")
            }
        }
    }

    /**
     * Launches an installed app by looking it up in the TV's own app list, so it works
     * whatever internal app id the TV's region/firmware uses. [fallbackIds] are tried if the
     * list can't be read.
     */
    fun launchAppByTitle(label: String, keywords: List<String>, fallbackIds: List<String> = emptyList()) {
        fun launch(id: String) = request(
            "ssap://system.launcher/launch",
            JSONObject().put("id", id)
        ) { res ->
            if (res.optString("type") == "error") {
                // Surface the TV's own reason so a bad app id is diagnosable.
                postStatus(isPaired, "$label failed: ${res.optString("error", "launch error")} [$id]")
            } else {
                postStatus(isPaired, "Opening $label")
            }
        }

        // First entry matching a keyword (keywords are tried in priority order) -> its app id.
        fun find(arr: JSONArray?): String? {
            if (arr == null) return null
            for (kw in keywords) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val appId = o.optString("id")
                    val hay = (o.optString("title") + " " + appId).lowercase()
                    if (hay.contains(kw)) return appId
                }
            }
            return null
        }

        request("ssap://com.webos.applicationManager/listLaunchPoints") { msg ->
            val points = msg.optJSONObject("payload")?.optJSONArray("launchPoints")
            val fromPoints = find(points)
            if (fromPoints != null) {
                launch(fromPoints)
                return@request
            }
            // Not on the launcher list: some apps only show up in the full installed-app list.
            request("ssap://com.webos.applicationManager/listApps") { appsMsg ->
                val apps = appsMsg.optJSONObject("payload")?.optJSONArray("apps")
                val fromApps = find(apps)
                val readable = (points?.length() ?: 0) + (apps?.length() ?: 0)
                when {
                    fromApps != null -> launch(fromApps)
                    readable > 0 ->
                        postStatus(isPaired, "$label not found among ${apps?.length() ?: points?.length()} apps on this TV")
                    fallbackIds.isNotEmpty() -> fallbackIds.forEach { launch(it) }
                    else -> postStatus(isPaired, "Could not read the TV's app list")
                }
            }
        }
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
        // Identical to the manifest used by the working Python bridge (server.py),
        // including the "signed" block that many webOS versions require to show the pairing prompt.
        val manifest = JSONObject(REGISTER_MANIFEST_JSON)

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

        const val REGISTER_MANIFEST_JSON = """
{
  "manifestVersion": 1,
  "appVersion": "1.1",
  "signed": {
    "created": "20140509",
    "appId": "com.lge.test",
    "vendorId": "com.lge",
    "localizedAppNames": {"": "LG Magic Remote"},
    "localizedVendorNames": {"": "LG Electronics"},
    "permissions": [
      "TEST_SECURE", "CONTROL_INPUT_TEXT", "CONTROL_MOUSE_AND_KEYBOARD",
      "READ_INSTALLED_APPS", "READ_LGE_SDX", "READ_NOTIFICATIONS",
      "SEARCH", "WRITE_SETTINGS", "WRITE_NOTIFICATION_ALERT",
      "CONTROL_POWER", "READ_CURRENT_CHANNEL", "READ_RUNNING_APPS",
      "READ_UPDATE_INFO", "UPDATE_FROM_REMOTE_APP",
      "READ_LGE_TV_INPUT_EVENTS", "READ_TV_CURRENT_TIME"
    ],
    "serial": "2f930e2d2cfe083771f68e4fe7bb07"
  },
  "permissions": [
    "LAUNCH", "LAUNCH_WEBAPP", "APP_TO_APP", "CLOSE",
    "TEST_OPEN", "TEST_PROTECTED", "CONTROL_AUDIO", "CONTROL_DISPLAY",
    "CONTROL_INPUT_JOYSTICK", "CONTROL_INPUT_MEDIA_RECORDING",
    "CONTROL_INPUT_MEDIA_PLAYBACK", "CONTROL_INPUT_TV", "CONTROL_POWER",
    "READ_APP_STATUS", "READ_CURRENT_CHANNEL", "READ_INPUT_DEVICE_LIST",
    "READ_NETWORK_STATE", "READ_RUNNING_APPS", "READ_TV_CHANNEL_LIST",
    "WRITE_NOTIFICATION_TOAST", "READ_POWER_STATE", "READ_COUNTRY_INFO",
    "CONTROL_INPUT_TEXT", "CONTROL_MOUSE_AND_KEYBOARD"
  ]
}
"""
    }
}
