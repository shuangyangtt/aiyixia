package app.aiyixia.remote

import android.util.Base64
import java.io.DataInputStream
import java.io.File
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
import javax.crypto.Cipher

/**
 * Minimal ADB-over-WiFi client: connect + RSA auth + "shell:" commands.
 * One connection is kept open and reused; each command opens a new stream.
 */
class Adb(private val keyDir: File) {
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var nextLocalId = 1
    private var peerMaxData = 4096
    private val keys: KeyPair by lazy { loadOrCreateKeys() }

    val connected get() = socket?.isConnected == true && socket?.isClosed == false

    private class Msg(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    @Synchronized
    fun connect(host: String, port: Int = 5555, authWaitMs: Int = 60_000) {
        close()
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 3000)
        s.soTimeout = 8000
        s.tcpNoDelay = true
        socket = s; input = DataInputStream(s.getInputStream().buffered()); output = s.getOutputStream()
        send(CNXN, 0x01000000, MAX_DATA, "host::\u0000".toByteArray())
        var sentKey = false
        var sentSig = false
        while (true) {
            val m = read()
            when (m.cmd) {
                CNXN -> { s.soTimeout = 8000; peerMaxData = m.arg1; return }
                AUTH -> {
                    if (m.arg0 != AUTH_TOKEN) throw IllegalStateException("bad auth")
                    if (!sentSig) {
                        send(AUTH, AUTH_SIGNATURE, 0, sign(m.data)); sentSig = true
                    } else if (!sentKey) {
                        // first time: the projector shows "Allow USB debugging?"
                        send(AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyBytes())
                        sentKey = true
                        s.soTimeout = authWaitMs
                    } else throw IllegalStateException("auth refused")
                }
                else -> {}
            }
        }
    }

    /** Runs a shell command and returns its output. */
    @Synchronized
    fun shell(cmd: String): String {
        if (!connected) throw IllegalStateException("not connected")
        val local = nextLocalId++
        send(OPEN, local, 0, "shell:$cmd\u0000".toByteArray())
        val out = java.io.ByteArrayOutputStream()
        var remote = 0
        while (true) {
            val m = read()
            if (m.arg1 != local) continue
            when (m.cmd) {
                OKAY -> remote = m.arg0
                WRTE -> { out.write(m.data); send(OKAY, local, m.arg0, ByteArray(0)) }
                CLSE -> { send(CLSE, local, remote.takeIf { it != 0 } ?: m.arg0, ByteArray(0)); return out.toString(Charsets.UTF_8.name()) }
            }
        }
    }

    /** 连到投影仪上应用自己的本地通道，发一行，收一行。应用没在运行时抛 [NoService]。 */
    @Synchronized
    fun request(service: String, line: String): String {
        if (!connected) throw IllegalStateException("not connected")
        val local = nextLocalId++
        send(OPEN, local, 0, "$service\u0000".toByteArray())
        val out = java.io.ByteArrayOutputStream()
        val data = (line + "\n").toByteArray()
        var sent = 0
        while (true) {
            val m = read()
            if (m.arg1 != local) continue
            when (m.cmd) {
                OKAY -> if (sent < data.size) {          // 每个 OKAY 之后才能发下一块
                    val n = minOf(peerMaxData, data.size - sent)
                    send(WRTE, local, m.arg0, data.copyOfRange(sent, sent + n)); sent += n
                }
                WRTE -> { out.write(m.data); send(OKAY, local, m.arg0, ByteArray(0)) }
                CLSE -> {
                    if (sent == 0) throw NoService()
                    send(CLSE, local, m.arg0, ByteArray(0))
                    return out.toString(Charsets.UTF_8.name())
                }
            }
        }
    }

    class NoService : java.io.IOException("应用没在运行")

    /**
     * Installs an APK the way `adb install` does on Android 7+: `cmd package install -S <size>` reads the file
     * from the stream. Returns the package manager's answer ("Success" or the error).
     */
    @Synchronized
    fun install(apk: File): String {
        if (!connected) throw IllegalStateException("not connected")
        val local = nextLocalId++
        send(OPEN, local, 0, "exec:cmd package install -r -S ${apk.length()}\u0000".toByteArray())
        var remote = 0
        val out = java.io.ByteArrayOutputStream()
        val old = socket!!.soTimeout
        socket!!.soTimeout = 120_000
        try {
            fun awaitOkay() {
                while (true) {
                    val m = read()
                    if (m.arg1 != local) continue
                    when (m.cmd) {
                        OKAY -> { remote = m.arg0; return }
                        WRTE -> { out.write(m.data); send(OKAY, local, m.arg0, ByteArray(0)) }
                        CLSE -> throw IllegalStateException("install closed: " + out.toString(Charsets.UTF_8.name()))
                    }
                }
            }
            awaitOkay()
            val chunk = ByteArray(minOf(peerMaxData, 64 * 1024))
            apk.inputStream().use { ins ->
                while (true) {
                    val n = ins.read(chunk)
                    if (n <= 0) break
                    send(WRTE, local, remote, chunk.copyOf(n))
                    awaitOkay()
                }
            }
            while (true) {
                val m = read()
                if (m.arg1 != local) continue
                when (m.cmd) {
                    WRTE -> { out.write(m.data); send(OKAY, local, m.arg0, ByteArray(0)) }
                    CLSE -> { send(CLSE, local, remote, ByteArray(0)); return out.toString(Charsets.UTF_8.name()).trim() }
                }
            }
        } finally {
            socket?.soTimeout = old
        }
    }

    @Synchronized
    fun close() {
        runCatching { socket?.close() }
        socket = null; input = null; output = null
    }

    // ---- wire format ----

    private fun send(cmd: Int, a0: Int, a1: Int, data: ByteArray) {
        val b = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0
        for (x in data) sum += x.toInt() and 0xff
        b.putInt(cmd).putInt(a0).putInt(a1).putInt(data.size).putInt(sum).putInt(cmd.inv()).put(data)
        output!!.write(b.array()); output!!.flush()
    }

    private fun read(): Msg {
        val h = ByteArray(24); input!!.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int
        val data = ByteArray(len); input!!.readFully(data)
        return Msg(cmd, a0, a1, data)
    }

    // ---- keys ----

    private fun loadOrCreateKeys(): KeyPair {
        val pri = File(keyDir, "adbkey"); val pub = File(keyDir, "adbkey.pub")
        val kf = KeyFactory.getInstance("RSA")
        if (pri.exists() && pub.exists()) runCatching {
            return KeyPair(kf.generatePublic(X509EncodedKeySpec(pub.readBytes())),
                kf.generatePrivate(PKCS8EncodedKeySpec(pri.readBytes())))
        }
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        pri.writeBytes(kp.private.encoded); pub.writeBytes(kp.public.encoded)
        return kp
    }

    private fun sign(token: ByteArray): ByteArray {
        val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        c.init(Cipher.ENCRYPT_MODE, keys.private)
        return c.doFinal(SHA1_PREFIX + token)
    }

    /** Android's mincrypt RSAPublicKey struct, base64, + " name\0". */
    private fun publicKeyBytes(): ByteArray {
        val k = keys.public as RSAPublicKey
        val words = 64
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n = k.modulus
        val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32)
        val rr = BigInteger.ONE.shiftLeft(4096).mod(n)
        val b = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(words).putInt(n0inv.toInt())
        putWords(b, n, words); putWords(b, rr, words)
        b.putInt(k.publicExponent.toInt())
        val text = Base64.encodeToString(b.array(), Base64.NO_WRAP) + " aiyixia-remote@tablet\u0000"
        return text.toByteArray()
    }

    private fun putWords(b: ByteBuffer, v: BigInteger, words: Int) {
        var x = v
        val mask = BigInteger.valueOf(0xffffffffL)
        repeat(words) { b.putInt(x.and(mask).toLong().toInt()); x = x.shiftRight(32) }
    }

    companion object {
        const val CNXN = 0x4e584e43
        const val AUTH = 0x48545541
        const val OPEN = 0x4e45504f
        const val OKAY = 0x59414b4f
        const val CLSE = 0x45534c43
        const val WRTE = 0x45545257
        const val AUTH_TOKEN = 1
        const val AUTH_SIGNATURE = 2
        const val AUTH_RSAPUBLICKEY = 3
        const val MAX_DATA = 256 * 1024
        val SHA1_PREFIX = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)
    }
}
