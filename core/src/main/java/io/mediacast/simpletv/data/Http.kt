package io.mediacast.simpletv.data

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.zip.GZIPInputStream

/** Минимальный HTTP-клиент: свой User-Agent, ручные редиректы (http↔https), ETag. */
object Http {
    class Response(
        val code: Int,
        val url: String,
        val etag: String?,
        val lastModified: String?,
        val contentType: String?,
        private val conn: HttpURLConnection?,
        val body: InputStream?,
    ) : AutoCloseable {
        val notModified get() = code == 304
        val ok get() = code in 200..299
        val contentLength: Long get() = conn?.contentLength?.toLong() ?: -1L

        override fun close() {
            runCatching { body?.close() }
            runCatching { conn?.disconnect() }
        }
    }

    /** Заголовки, которые нельзя переносить на другой origin через редирект. */
    private val sensitiveHeaders =
        setOf("authorization", "cookie", "proxy-authorization")

    fun open(
        url: String,
        userAgent: String?,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        etag: String? = null,
        lastModified: String? = null,
        connectTimeoutMs: Int = 15000,
        readTimeoutMs: Int = 30000,
        followRedirects: Boolean = true,
        gunzip: Boolean = true,
    ): Response {
        var current = url
        // Секреты (Authorization/Cookie) остаются только на исходном origin:
        // сторона, управляющая редиректом, не должна их получать.
        val activeHeaders = headers.toMutableMap()
        repeat(8) {
            val base =
                try {
                    URI(current)
                } catch (e: Exception) {
                    throw IOException("Bad URL: $current", e)
                }
            val scheme = base.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                throw IOException("Unsupported protocol: ${base.scheme}")
            }
            val conn =
                (base.toURL().openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = method
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                    activeHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
                    if (etag != null) setRequestProperty("If-None-Match", etag)
                    if (lastModified != null) setRequestProperty("If-Modified-Since", lastModified)
                }
            val code =
                try {
                    conn.responseCode
                } catch (e: IOException) {
                    conn.disconnect()
                    throw e
                }
            if (followRedirects && code in 300..399 && code != 304) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrEmpty()) throw IOException("Redirect without Location")
                val next =
                    try {
                        base.resolve(loc)
                    } catch (e: Exception) {
                        throw IOException("Bad redirect: $loc", e)
                    }
                if (!sameOrigin(base, next)) {
                    activeHeaders.keys.removeAll { it.lowercase() in sensitiveHeaders }
                }
                current = next.toString()
                return@repeat
            }
            val stream =
                if (method == "HEAD") {
                    null
                } else {
                    try {
                        if (code >= 400) conn.errorStream else conn.inputStream
                    } catch (e: IOException) {
                        null
                    }
                }
            return Response(
                code,
                current,
                conn.getHeaderField("ETag"),
                conn.getHeaderField("Last-Modified"),
                conn.contentType,
                conn,
                stream?.let { if (gunzip) maybeGunzip(it) else it },
            )
        }
        throw IOException("Too many redirects")
    }

    private fun sameOrigin(
        a: URI,
        b: URI,
    ): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)

    private fun effectivePort(uri: URI): Int =
        when {
            uri.port != -1 -> uri.port
            uri.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }

    /** XMLTV часто отдают как .xml.gz без Content-Encoding — распаковываем по сигнатуре. */
    fun maybeGunzip(input: InputStream): InputStream {
        val bis = BufferedInputStream(input, 64 * 1024)
        bis.mark(4)
        val b1 = bis.read()
        val b2 = bis.read()
        bis.reset()
        return if (b1 == 0x1f && b2 == 0x8b) BufferedInputStream(GZIPInputStream(bis, 64 * 1024), 64 * 1024) else bis
    }

    /** Обрывает поток, если он отдал больше [limit] байт (защита от gzip-бомб). */
    fun bounded(
        input: InputStream,
        limit: Long,
    ): InputStream =
        object : FilterInputStream(input) {
            private var total = 0L

            override fun read(): Int {
                val value = super.read()
                if (value >= 0) count(1)
                return value
            }

            override fun read(
                b: ByteArray,
                off: Int,
                len: Int,
            ): Int {
                val value = super.read(b, off, len)
                if (value > 0) count(value.toLong())
                return value
            }

            private fun count(value: Long) {
                total += value
                if (total > limit) throw IOException("Response body is too large")
            }
        }

    fun getBytes(
        url: String,
        userAgent: String?,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = 64L * 1024 * 1024,
    ): ByteArray =
        open(url, userAgent, headers).use { r ->
            if (!r.ok) throw IOException("HTTP ${r.code}")
            val body = r.body ?: return ByteArray(0)
            if (r.contentLength > maxBytes) throw IOException("HTTP response is too large")
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = body.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw IOException("HTTP response is too large")
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        }

    fun getText(
        url: String,
        userAgent: String?,
        headers: Map<String, String> = emptyMap(),
    ): String =
        Text.decodePlaylist(getBytes(url, userAgent, headers))
}
