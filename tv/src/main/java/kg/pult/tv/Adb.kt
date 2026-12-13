package kg.pult.tv

import android.content.Context
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.Executors
import javax.crypto.Cipher

/**
 * "Full remote": PultTV connects to the TV's own ADB service (127.0.0.1:5555) — the same thing
 * a computer uses for debugging. Through it Android presses REAL remote buttons (works in every app),
 * taps at the mouse cursor and installs apps without extra windows.
 *
 * The user enables "ADB / network debugging" on the TV once and allows PultTV in the dialog.
 * Minimal implementation of the ADB protocol (CNXN / AUTH / OPEN / WRTE / OKAY / CLSE).
 */
object Adb {
    private const val TAG = "PultTV-ADB"
    private const val CNXN = 0x4e584e43
    private const val AUTH = 0x48545541
    private const val OPEN = 0x4e45504f
    private const val OKAY = 0x59414b4f
    private const val CLSE = 0x45534c43
    private const val WRTE = 0x45545257
    private const val MAX_DATA = 4096

    @Volatile var ready = false
        private set
    @Volatile var status: String = "Не подключено"
        private set

    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var nextId = 1
    private val lock = Any()
    private val queue = Executors.newSingleThreadExecutor()

    fun enabled(c: Context) = c.getSharedPreferences("pult", Context.MODE_PRIVATE).getBoolean("adb", false)

    // ------------------------------------------------------------ public actions

    /** Presses a real key (KEYCODE_*) in the background; returns false if ADB is not connected. */
    fun key(code: Int): Boolean {
        if (!ready) return false
        queue.execute { runCatching { shell("input keyevent $code") } }
        return true
    }

    fun tap(x: Int, y: Int): Boolean {
        if (!ready) return false
        queue.execute { runCatching { shell("input tap $x $y") } }
        return true
    }

    fun longTap(x: Int, y: Int): Boolean {
        if (!ready) return false
        queue.execute { runCatching { shell("input swipe $x $y $x $y 800") } }
        return true
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int): Boolean {
        if (!ready) return false
        queue.execute { runCatching { shell("input swipe $x1 $y1 $x2 $y2 250") } }
        return true
    }

    /** Installs APK files silently. Returns the output of the package manager ("Success" or an error). */
    fun install(paths: List<String>): String {
        val quoted = paths.joinToString(" ") { "'" + it.replace("'", "") + "'" }
        val cmd = if (paths.size == 1) "pm install -r -d $quoted" else "pm install-multiple -r -d $quoted"
        return shell(cmd, timeoutMs = 180_000)
    }

    // ------------------------------------------------------------ connection

    /** Connects to the TV's ADB. The first time Android shows "Allow debugging?" — the user presses OK. */
    fun connect(c: Context, waitForUserMs: Int = 60_000): Boolean {
        synchronized(lock) { return connectLocked(c, waitForUserMs) }
    }

    private fun connectLocked(c: Context, waitForUserMs: Int): Boolean {
        if (ready) return true
        close()
        try {
            status = "Подключаюсь к ADB…"
            val s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", 5555), 2000)
            s.tcpNoDelay = true
            s.soTimeout = waitForUserMs
            socket = s
            input = DataInputStream(s.getInputStream())
            output = s.getOutputStream()
            val keys = keyPair(c)

            send(CNXN, 0x01000000, MAX_DATA, "host::\u0000".toByteArray())
            var sentSignature = false
            var sentKey = false
            while (true) {
                val m = read()
                when (m.cmd) {
                    CNXN -> {
                        s.soTimeout = 15_000
                        ready = true
                        status = "Полный пульт включён ✓"
                        enableAccessibilityLater(c)
                        c.getSharedPreferences("pult", Context.MODE_PRIVATE).edit().putBoolean("adb", true).apply()
                        return true
                    }
                    AUTH -> {
                        if (m.arg0 != 1) throw IOException("bad auth")
                        if (!sentSignature) {
                            sentSignature = true
                            send(AUTH, 2, 0, sign(keys, m.data))
                        } else if (!sentKey) {
                            sentKey = true
                            status = "Разрешите отладку в окне на ТВ (отметьте «Всегда разрешать»)"
                            send(AUTH, 3, 0, publicKeyBytes(keys.public as RSAPublicKey))
                        } else {
                            throw IOException("Доступ к ADB не разрешён")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "connect failed", e)
            status = when {
                e is java.net.ConnectException ->
                    "ADB на ТВ выключен. Включите «Отладка по USB / по сети» в настройках разработчика"
                e is java.net.SocketTimeoutException -> "Нет ответа: разрешите отладку в окне на ТВ и нажмите ещё раз"
                else -> "Ошибка ADB: ${e.message}"
            }
            close()
            return false
        }
    }

    @Volatile private var connecting = false

    fun connectInBackground(c: Context) {
        if (connecting || ready) return
        connecting = true
        Thread({
            try { connect(c, 60_000) } finally { connecting = false }
        }, "adb-connect").start()
    }

    /** Turns PultTV's accessibility service back on (Android may switch it off after an update). */
    private fun enableAccessibilityLater(c: Context) {
        queue.execute {
            try {
                if (RemoteAccessibilityService.instance != null) return@execute
                val me = c.packageName + "/" + RemoteAccessibilityService::class.java.name
                val cur = shell("settings get secure enabled_accessibility_services").trim()
                val list = if (cur.isBlank() || cur == "null") me
                else if (cur.contains(me)) cur else "$cur:$me"
                shell("settings put secure enabled_accessibility_services $list")
                shell("settings put secure accessibility_enabled 1")
            } catch (_: Exception) {
            }
        }
    }

    fun fixAccessibility(c: Context) {
        if (ready && RemoteAccessibilityService.instance == null) enableAccessibilityLater(c)
    }

    /** Reconnects automatically if the full remote was set up before. */
    fun ensure(c: Context) {
        if (!ready && enabled(c)) connectInBackground(c)
    }

    private fun close() {
        ready = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    /** Runs one shell command and returns its output. */
    fun shell(cmd: String, timeoutMs: Int = 15_000): String {
        synchronized(lock) { return shellLocked(cmd, timeoutMs) }
    }

    private fun shellLocked(cmd: String, timeoutMs: Int): String {
        if (!ready) throw IOException("ADB не подключён")
        val s = socket ?: throw IOException("ADB не подключён")
        val local = nextId++
        var remote = 0
        val out = ByteArrayOutputStream()
        try {
            s.soTimeout = timeoutMs
            send(OPEN, local, 0, "shell:$cmd\u0000".toByteArray())
            while (true) {
                val m = read()
                if (m.arg1 != local) continue
                when (m.cmd) {
                    OKAY -> remote = m.arg0
                    WRTE -> {
                        remote = m.arg0
                        out.write(m.data)
                        send(OKAY, local, remote, ByteArray(0))
                    }
                    CLSE -> {
                        send(CLSE, local, m.arg0, ByteArray(0))
                        return out.toString("UTF-8")
                    }
                }
            }
        } catch (e: Exception) {
            close()
            status = "Соединение ADB потеряно"
            throw e
        }
    }

    // ------------------------------------------------------------ protocol

    private class Msg(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun send(cmd: Int, arg0: Int, arg1: Int, data: ByteArray) {
        val b = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0
        for (x in data) sum += (x.toInt() and 0xff)
        b.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.size).putInt(sum).putInt(cmd.inv())
        b.put(data)
        val o = output ?: throw IOException("closed")
        o.write(b.array())
        o.flush()
    }

    private fun read(): Msg {
        val i = input ?: throw IOException("closed")
        val h = ByteArray(24)
        i.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int
        val a0 = b.int
        val a1 = b.int
        val len = b.int
        if (len < 0 || len > 1 shl 20) throw IOException("bad message")
        val data = ByteArray(len)
        i.readFully(data)
        return Msg(cmd, a0, a1, data)
    }

    // ------------------------------------------------------------ keys

    private fun keyPair(c: Context): KeyPair {
        val p = c.getSharedPreferences("adbkey", Context.MODE_PRIVATE)
        val priv = p.getString("priv", null)
        val pub = p.getString("pub", null)
        if (priv != null && pub != null) {
            try {
                val kf = KeyFactory.getInstance("RSA")
                return KeyPair(
                    kf.generatePublic(X509EncodedKeySpec(Base64.decode(pub, Base64.NO_WRAP))),
                    kf.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(priv, Base64.NO_WRAP)))
                )
            } catch (_: Exception) {
            }
        }
        val g = KeyPairGenerator.getInstance("RSA")
        g.initialize(2048)
        val kp = g.generateKeyPair()
        p.edit()
            .putString("priv", Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP))
            .putString("pub", Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP))
            .apply()
        return kp
    }

    /** ADB signs the 20-byte token as if it were a SHA-1 digest (PKCS#1 v1.5, RSA-2048). */
    private fun sign(kp: KeyPair, token: ByteArray): ByteArray {
        val prefix = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )
        val block = ByteArray(256)
        block[0] = 0x00
        block[1] = 0x01
        val padEnd = 256 - prefix.size - token.size - 1
        for (k in 2 until padEnd) block[k] = 0xff.toByte()
        block[padEnd] = 0x00
        System.arraycopy(prefix, 0, block, padEnd + 1, prefix.size)
        System.arraycopy(token, 0, block, padEnd + 1 + prefix.size, token.size)
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, kp.private)
        return cipher.doFinal(block)
    }

    /** Public key in Android's "mincrypt" format, base64, followed by a name. */
    private fun publicKeyBytes(pub: RSAPublicKey): ByteArray {
        val words = 64
        val n = pub.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32).toLong().toInt()
        val rr = BigInteger.ONE.shiftLeft(4096).mod(n)
        val b = ByteBuffer.allocate(4 + 4 + words * 4 + words * 4 + 4).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(words)
        b.putInt(n0inv)
        val mask = BigInteger.valueOf(0xffffffffL)
        for (k in 0 until words) b.putInt(n.shiftRight(32 * k).and(mask).toLong().toInt())
        for (k in 0 until words) b.putInt(rr.shiftRight(32 * k).and(mask).toLong().toInt())
        b.putInt(pub.publicExponent.toInt())
        val text = Base64.encodeToString(b.array(), Base64.NO_WRAP) + " PultTV@tv\u0000"
        return text.toByteArray()
    }
}
