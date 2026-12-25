package io.mediacast.simpletv.data

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HttpTest {
    private val servers = mutableListOf<HttpServer>()

    private fun server(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                handler(exchange)
            } finally {
                exchange.close()
            }
        }
        server.start()
        servers += server
        return server
    }

    @AfterTest
    fun stopServers() {
        servers.forEach { it.stop(0) }
    }

    private fun reply(
        exchange: HttpExchange,
        body: String,
    ) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @Test
    fun dropsSensitiveHeadersOnCrossOriginRedirect() {
        val target =
            server { exchange ->
                reply(
                    exchange,
                    "auth=${exchange.requestHeaders.getFirst("Authorization")};" +
                        "cookie=${exchange.requestHeaders.getFirst("Cookie")};" +
                        "keep=${exchange.requestHeaders.getFirst("X-Keep")}",
                )
            }
        val origin =
            server { exchange ->
                exchange.responseHeaders.add(
                    "Location",
                    "http://127.0.0.1:${target.address.port}/next",
                )
                exchange.sendResponseHeaders(302, -1)
            }
        val body =
            Http
                .open(
                    "http://127.0.0.1:${origin.address.port}/start",
                    "test",
                    headers =
                        mapOf(
                            "Authorization" to "Bearer secret",
                            "Cookie" to "sid=1",
                            "X-Keep" to "yes",
                        ),
                ).use { it.body?.readBytes()?.decodeToString() }
        assertEquals("auth=null;cookie=null;keep=yes", body)
    }

    @Test
    fun keepsSensitiveHeadersOnSameOriginRedirect() {
        var origin: HttpServer? = null
        val server =
            server { exchange ->
                when (exchange.requestURI.path) {
                    "/start" -> {
                        exchange.responseHeaders.add(
                            "Location",
                            "http://127.0.0.1:${origin!!.address.port}/next",
                        )
                        exchange.sendResponseHeaders(302, -1)
                    }
                    else -> reply(exchange, "auth=${exchange.requestHeaders.getFirst("Authorization")}")
                }
            }
        origin = server
        val body =
            Http
                .open(
                    "http://127.0.0.1:${server.address.port}/start",
                    "test",
                    headers = mapOf("Authorization" to "Bearer secret"),
                ).use { it.body?.readBytes()?.decodeToString() }
        assertEquals("auth=Bearer secret", body)
    }

    @Test
    fun getBytesRejectsOversizedBody() {
        val server = server { exchange -> reply(exchange, "x".repeat(4096)) }
        assertFailsWith<IOException> {
            Http.getBytes("http://127.0.0.1:${server.address.port}/big", "test", maxBytes = 1024)
        }
    }

    @Test
    fun boundedInputStreamStopsAtLimit() {
        val stream = Http.bounded(ByteArrayInputStream(ByteArray(1024)), 16)
        assertFailsWith<IOException> { stream.readBytes() }
    }

    @Test
    fun acceptsUppercaseHttpScheme() {
        val server = server { exchange -> reply(exchange, "ok") }
        val body =
            Http
                .open("HTTP://127.0.0.1:${server.address.port}/upper", "test")
                .use { it.body?.readBytes()?.decodeToString() }
        assertEquals("ok", body)
    }
}
