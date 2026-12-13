package kg.pult.phone

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

const val TV_PORT = 8765
const val STREAM_PORT = 8766
const val SERVICE_TYPE = "_pulttv._tcp."

data class Tv(val name: String, val host: String, val port: Int = TV_PORT)

/** Talks to the PultTV app on the television. All calls are blocking: run them on Dispatchers.IO. */
class TvClient(val tv: Tv) {

    private fun hostPart(): String = if (tv.host.contains(':')) "[${tv.host.substringBefore('%')}]" else tv.host

    private fun url(path: String, params: Map<String, String>): String = buildString {
        append("http://").append(hostPart()).append(':').append(tv.port).append(path)
        if (params.isNotEmpty()) {
            append('?')
            append(params.entries.joinToString("&") {
                URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
            })
        }
    }

    fun get(path: String, params: Map<String, String> = emptyMap(), timeoutMs: Int = 6000): JSONObject {
        val c = URL(url(path, params)).openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = timeoutMs
        try {
            return readResult(c)
        } finally {
            c.disconnect()
        }
    }

    fun bytes(path: String, params: Map<String, String> = emptyMap()): ByteArray {
        val c = URL(url(path, params)).openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 8000
        try {
            if (c.responseCode !in 200..299) throw IOException("Ошибка ТВ (${c.responseCode})")
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    fun upload(
        path: String,
        params: Map<String, String>,
        size: Long,
        input: InputStream,
        progress: (Long) -> Unit
    ): JSONObject {
        val c = URL(url(path, params)).openConnection() as HttpURLConnection
        c.requestMethod = "PUT"
        c.doOutput = true
        c.connectTimeout = 3000
        c.readTimeout = 180_000
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.setFixedLengthStreamingMode(size)
        try {
            c.outputStream.use { out ->
                val buf = ByteArray(256 * 1024)
                var sent = 0L
                var lastReport = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    if (sent - lastReport > 512 * 1024 || sent == size) {
                        progress(sent)
                        lastReport = sent
                    }
                }
            }
            return readResult(c)
        } finally {
            c.disconnect()
        }
    }

    private fun readResult(c: HttpURLConnection): JSONObject {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        val json = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        if (code !in 200..299) {
            throw IOException(json.optString("error").ifBlank { "Ошибка ТВ ($code)" })
        }
        return json
    }

    /** The phone's own address as seen from the TV (used for streaming links). */
    fun phoneIp(): String = DatagramSocket().use { s ->
        s.connect(InetAddress.getByName(tv.host.substringBefore('%')), tv.port)
        val a = s.localAddress
        val h = a.hostAddress ?: throw IOException("Нет сети")
        if (a is Inet4Address) h else "[${h.substringBefore('%')}]"
    }
}

/** Finds PultTV televisions in the local network (mDNS / NSD). */
class Discovery(context: Context, private val onChange: (List<Tv>) -> Unit) {
    private val ctx = context.applicationContext
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val found = ConcurrentHashMap<String, Tv>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null
    private val lock = (ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        .createMulticastLock("pulttv").apply { setReferenceCounted(false) }

    fun start() {
        stop()
        found.clear()
        emit()
        try { lock.acquire() } catch (_: Exception) {}
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = enqueue(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                found.remove(info.serviceName)
                emit()
            }
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        listener = l
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            listener = null
        }
    }

    fun stop() {
        listener?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
        listener = null
        try { if (lock.isHeld) lock.release() } catch (_: Exception) {}
    }

    private fun enqueue(i: NsdServiceInfo) {
        synchronized(this) {
            queue.addLast(i)
            if (resolving) return
            resolving = true
        }
        resolveNext()
    }

    private fun resolveNext() {
        val info = synchronized(this) {
            val n = queue.removeFirstOrNull()
            if (n == null) resolving = false
            n
        } ?: return
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, code: Int) = resolveNext()
                override fun onServiceResolved(si: NsdServiceInfo) {
                    hostOf(si)?.let {
                        found[si.serviceName] = Tv(si.serviceName, it, si.port)
                        emit()
                    }
                    resolveNext()
                }
            })
        } catch (e: Exception) {
            resolveNext()
        }
    }

    private fun hostOf(si: NsdServiceInfo): String? {
        val addr: InetAddress? = if (Build.VERSION.SDK_INT >= 34) {
            si.hostAddresses.firstOrNull { it is Inet4Address } ?: si.hostAddresses.firstOrNull()
        } else {
            @Suppress("DEPRECATION")
            si.host
        }
        return addr?.hostAddress
    }

    private fun emit() {
        val list = found.values.sortedBy { it.name }
        main.post { onChange(list) }
    }
}
