// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.utils

import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.*

class CachedHttpResourceTest {

    private lateinit var tempDir: Path
    private lateinit var cacheDir: Path
    private val servers = mutableListOf<HttpServer>()

    @BeforeTest
    fun setUp() {
        tempDir = createTempDirectory("cached-http-resource-test")
        cacheDir = tempDir.resolve("cache").createDirectories()
    }

    @AfterTest
    fun tearDown() {
        servers.forEach { it.stop(0) }
        servers.clear()
        tempDir.toFile().deleteRecursively()
    }

    private fun startServer(handler: HttpHandler) = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        .apply {
            createContext("/data.json", handler)
            start()
            servers += this
        }

    private fun serverUrl(server: HttpServer) = "http://127.0.0.1:${server.address.port}/data.json"

    @Test
    fun `read Http resource online writes cache and validator files`() {
        val body = """{"key":"value"}"""
        val etag = "\"etag-123\""
        val lastModified = "Mon, 01 Jan 2026 00:00:00 GMT"

        val server = startServer { exchange ->
            exchange.responseHeaders.add("ETag", etag)
            exchange.responseHeaders.add("Last-Modified", lastModified)
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        val url = serverUrl(server)
        var refreshCalled = false
        val content = CachedHttpResource.read(
            url = url,
            cacheDirectory = cacheDir,
            onRefresh = { text, _ ->
                refreshCalled = true
                assertEquals(body, text)
            },
        )

        assertEquals(body, content)
        assertTrue(refreshCalled)

        val cacheFile = CachedHttpResource.cacheFile(url, cacheDir)
        assertEquals(body, cacheFile.readText())
        assertEquals(etag, cacheFile.resolveSibling("${cacheFile.fileName}.etag").readText())
        assertEquals(lastModified, cacheFile.resolveSibling("${cacheFile.fileName}.last-modified").readText())
    }

    @Test
    fun `read Http resource with 304 reuses cache without overwriting`() {
        val body = """{"key":"initial"}"""
        val etag = "\"etag-initial\""
        val lastModified = "Mon, 01 Jan 2026 00:00:00 GMT"
        val requestCount = AtomicInteger()
        val receivedEtag = AtomicReference<String?>()

        val server = startServer { exchange ->
            val count = requestCount.incrementAndGet()
            receivedEtag.set(exchange.requestHeaders.getFirst("If-None-Match"))
            if (count == 1) {
                exchange.responseHeaders.add("ETag", etag)
                exchange.responseHeaders.add("Last-Modified", lastModified)
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                exchange.sendResponseHeaders(304, -1)
            }
        }

        val url = serverUrl(server)
        val result1 = CachedHttpResource.read(url = url, cacheDirectory = cacheDir)
        assertEquals(body, result1)
        assertEquals(1, requestCount.get())
        assertNull(receivedEtag.get())

        var cacheHit = false
        val result2 = CachedHttpResource.read(
            url = url,
            cacheDirectory = cacheDir,
            onCacheHit = { _, is304 ->
                if (is304) cacheHit = true
            },
        )
        assertEquals(body, result2)
        assertEquals(2, requestCount.get())
        assertEquals(etag, receivedEtag.get())
        assertTrue(cacheHit)
    }

    @Test
    fun `read Http resource within max age reuses cache without a request`() {
        val requestCount = AtomicInteger()
        val body = "cached"
        val server = startServer { exchange ->
            requestCount.incrementAndGet()
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val url = serverUrl(server)

        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = Duration.ofHours(1)))
        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = Duration.ofHours(1)))

        assertEquals(1, requestCount.get())
    }

    @Test
    fun `read Http resource after max age revalidates and renews cache age on 304`() {
        val requestCount = AtomicInteger()
        val body = "cached"
        val etag = "\"etag\""
        val receivedEtag = AtomicReference<String?>()
        val server = startServer { exchange ->
            receivedEtag.set(exchange.requestHeaders.getFirst("If-None-Match"))
            if (requestCount.incrementAndGet() == 1) {
                exchange.responseHeaders.add("ETag", etag)
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                exchange.sendResponseHeaders(304, -1)
            }
        }
        val url = serverUrl(server)
        val maxAge = Duration.ofMinutes(30)
        val cacheFile = CachedHttpResource.cacheFile(url, cacheDir)
        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = maxAge))
        val expiredAt = FileTime.from(Instant.now().minus(Duration.ofHours(1)))
        Files.setLastModifiedTime(cacheFile, expiredAt)

        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = maxAge))
        assertEquals(etag, receivedEtag.get())
        assertTrue(Files.getLastModifiedTime(cacheFile).toInstant().isAfter(expiredAt.toInstant()))
        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = maxAge))

        assertEquals(2, requestCount.get())
    }

    @Test
    fun `read Http resource refresh bypasses max age`() {
        val requestCount = AtomicInteger()
        val body = "cached"
        val server = startServer { exchange ->
            requestCount.incrementAndGet()
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val url = serverUrl(server)
        val maxAge = Duration.ofHours(1)

        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = maxAge))
        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = maxAge, refresh = true))

        assertEquals(2, requestCount.get())
    }

    @Test
    fun `read Http resource error fallback does not renew cache age`() {
        val requestCount = AtomicInteger()
        val shouldFail = AtomicBoolean(false)
        val body = "cached"
        val server = startServer { exchange ->
            requestCount.incrementAndGet()
            if (shouldFail.get()) {
                exchange.sendResponseHeaders(500, -1)
            } else {
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        val url = serverUrl(server)
        val maxAge = Duration.ofMinutes(30)
        val cacheFile = CachedHttpResource.cacheFile(url, cacheDir)
        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = maxAge))
        val expiredAt = FileTime.from(Instant.now().minus(Duration.ofHours(1)))
        Files.setLastModifiedTime(cacheFile, expiredAt)
        shouldFail.set(true)

        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = maxAge))
        assertEquals(expiredAt, Files.getLastModifiedTime(cacheFile))
        assertEquals(body, CachedHttpResource.read(url, cacheDir, maxAge = maxAge))

        assertEquals(3, requestCount.get())
    }

    @Test
    fun `read Http resource offline returns cached content when present`() {
        val cachedBody = """{"offline":true}"""
        val url = "http://offline.local/data.json"
        val cacheFile = CachedHttpResource.cacheFile(url, cacheDir)
        cacheFile.writeText(cachedBody)

        var offlineHit = false
        val content = CachedHttpResource.read(
            url = url,
            cacheDirectory = cacheDir,
            offline = true,
            onOfflineCacheHit = { offlineHit = true },
        )

        assertEquals(cachedBody, content)
        assertTrue(offlineHit)
    }

    @Test
    fun `read Http resource offline returns null when no cache exists`() {
        var offlineMiss = false
        val content = CachedHttpResource.read(
            url = "http://offline.local/data.json",
            cacheDirectory = cacheDir,
            offline = true,
            onOfflineCacheMiss = { offlineMiss = true },
        )

        assertNull(content)
        assertTrue(offlineMiss)
    }

    @Test
    fun `read Http resource falls back to cache on server error`() {
        val body = """{"fallback":true}"""
        val shouldFail = AtomicBoolean(false)

        val server = startServer { exchange ->
            if (shouldFail.get()) {
                exchange.sendResponseHeaders(500, -1)
            } else {
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }

        val url = serverUrl(server)
        assertEquals(body, CachedHttpResource.read(url = url, cacheDirectory = cacheDir))

        shouldFail.set(true)
        var fallbackTriggered = false
        val result = CachedHttpResource.read(
            url = url,
            cacheDirectory = cacheDir,
            onErrorFallback = { _, _, _ -> fallbackTriggered = true },
        )

        assertEquals(body, result)
        assertTrue(fallbackTriggered)
    }

    @Test
    fun `read Http resource throws exception on server error when no cache exists`() {
        val server = startServer { exchange ->
            exchange.sendResponseHeaders(500, -1)
        }

        assertFailsWith<IOException> {
            CachedHttpResource.read(url = serverUrl(server), cacheDirectory = cacheDir)
        }
    }

    @Test
    fun `read non-Http URL reads and caches content`() {
        val localFile = tempDir.resolve("local-data.json").apply { writeText("""{"local":true}""") }
        val url = localFile.toUri().toString()

        val result = CachedHttpResource.read(url = url, cacheDirectory = cacheDir)
        assertEquals("""{"local":true}""", result)

        val cacheFile = CachedHttpResource.cacheFile(url, cacheDir)
        assertEquals("""{"local":true}""", cacheFile.readText())
    }

    @Test
    fun `read non-Http URL sees source changes within max age`() {
        val localFile = tempDir.resolve("local-data.json").apply { writeText("initial") }
        val url = localFile.toUri().toString()
        val maxAge = Duration.ofHours(1)

        assertEquals("initial", CachedHttpResource.read(url, cacheDir, maxAge = maxAge))
        localFile.writeText("updated")

        assertEquals("updated", CachedHttpResource.read(url, cacheDir, maxAge = maxAge))
    }
}
