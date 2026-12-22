package app.pubky.rustadapter.testhooks

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * A TLS server on 127.0.0.1 that presents [leaf]'s chain and answers every request with `204 No Content`. One
 * connection at a time, on its own thread; nothing leaves the device.
 */
internal class LoopbackTlsServer(leaf: TestCa.Leaf) : Closeable {
    private val socket: SSLServerSocket
    private val serving: Thread

    /** Connections accepted, handshakes completed, and what failed (a refused handshake fails here too). */
    val accepted = AtomicInteger()
    val handshakes = AtomicInteger()
    val failures = ConcurrentLinkedQueue<Throwable>()

    /** One permit per accepted connection the server is done with, its handshake completed or failed. */
    private val finished = Semaphore(0)

    init {
        val password = CharArray(0)
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setKeyEntry("server", leaf.keyPair.private, password, leaf.chain.toTypedArray())
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, password) }.keyManagers
        val context = SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
        socket = context.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        serving = thread(name = "loopback-tls-${socket.localPort}") { serve() }
    }

    val port: Int get() = socket.localPort

    fun url(host: String) = "https://$host:$port/"

    private fun serve() {
        while (true) {
            val client = try {
                socket.accept() as SSLSocket
            } catch (closed: IOException) {
                return
            }
            accepted.incrementAndGet()
            try {
                client.use {
                    it.soTimeout = SOCKET_TIMEOUT_MS
                    it.startHandshake()
                    handshakes.incrementAndGet()
                    readRequestHead(it.inputStream)
                    it.outputStream.write(
                        "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
                    )
                    it.outputStream.flush()
                }
            } catch (error: IOException) {
                failures.add(error)
            } finally {
                finished.release()
            }
        }
    }

    /**
     * Whether the server finished with [count] accepted connections within [seconds]: a bounded wait, so that what it
     * counted for them ([handshakes], [failures]) is final. A client can see a refusal before the server does.
     */
    fun awaitFinished(count: Int, seconds: Long): Boolean =
        finished.tryAcquire(count, seconds, TimeUnit.SECONDS).also { if (it) finished.release(count) }

    override fun close() {
        socket.close()
        serving.join(SOCKET_TIMEOUT_MS.toLong())
    }
}

/**
 * A plain HTTP server on 127.0.0.1 that serves [bodies] by path and counts every request, for CRL fetches. Android
 * blocks cleartext HTTP unless the app's network security config allows it: the test APK allows it to 127.0.0.1 only
 * (`res/xml/test_network_security_config.xml`), so the same server reached as `localhost` is what an app that allows no
 * cleartext sees.
 */
internal class LoopbackHttpServer(private val bodies: Map<String, ByteArray>) : Closeable {
    private val requests = ConcurrentHashMap<String, AtomicInteger>()
    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val serving = thread(name = "loopback-http-${socket.localPort}") { serve() }

    val port: Int get() = socket.localPort

    fun requests(path: String) = requests[path]?.get() ?: 0

    private fun serve() {
        while (true) {
            val client: Socket = try {
                socket.accept()
            } catch (closed: IOException) {
                return
            }
            try {
                client.use {
                    it.soTimeout = SOCKET_TIMEOUT_MS
                    val path = readRequestHead(it.inputStream).split(' ').getOrElse(1) { "" }
                    requests.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
                    val body = bodies[path]
                    val head = if (body == null) {
                        "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    } else {
                        "HTTP/1.1 200 OK\r\nContent-Type: application/pkix-crl\r\nContent-Length: ${body.size}\r\n" +
                            "Connection: close\r\n\r\n"
                    }
                    it.outputStream.write(head.toByteArray())
                    if (body != null) it.outputStream.write(body)
                    it.outputStream.flush()
                }
            } catch (ignored: IOException) {
                // A client that went away: counted already, nothing to answer.
            }
        }
    }

    override fun close() {
        socket.close()
        serving.join(SOCKET_TIMEOUT_MS.toLong())
    }
}

private const val SOCKET_TIMEOUT_MS = 10_000

/** Reads an HTTP request head up to its blank line and returns its first line. */
private fun readRequestHead(input: InputStream): String {
    val head = StringBuilder()
    while (!head.endsWith("\r\n\r\n")) {
        val byte = input.read()
        if (byte < 0) break
        head.append(byte.toChar())
    }
    return head.lineSequence().first()
}
