/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.modelstore

import java.io.ByteArrayInputStream
import java.io.File
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class HTTPSModelDownloaderTest {
    private class Reply(url: URL, private val location: String? = null): HttpsURLConnection(url) {
        var disconnected = false
        override fun getResponseCode(): Int {
            check(!instanceFollowRedirects)
            return if (location != null) 302 else 200
        }
        override fun getHeaderField(name: String): String? = if (name == "Location") location else null
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf(1, 2, 3))
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
    }

    private val model = ModelFile("model.bin", "https://models.example/start", 3, "0".repeat(64))

    @Test
    fun rejectsUnapprovedRedirectBeforeConnecting(): Unit = runBlocking {
        val reply = Reply(URL(model.url), "https://elsewhere.example/model")
        val opened = mutableListOf<String>()
        val downloader = HTTPSModelDownloader(setOf("models.example")) { url ->
            opened += url.toExternalForm()
            reply
        }
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val output = File(dir, "model.bin")
            assertFailsWith<IllegalArgumentException> { downloader.download(model, output) {} }
            assertEquals(listOf(model.url), opened)
            assertTrue(reply.disconnected)
            assertFalse(output.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun followsApprovedRelativeRedirect(): Unit = runBlocking {
        val redirected = "https://models.example/model"
        val opened = mutableListOf<String>()
        val downloader = HTTPSModelDownloader(setOf("models.example")) { url ->
            opened += url.toExternalForm()
            Reply(url, if (opened.size == 1) "/model" else null)
        }
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val output = File(dir, "model.bin")
            downloader.download(model, output) {}
            assertEquals(listOf(model.url, redirected), opened)
            assertContentEquals(byteArrayOf(1, 2, 3), output.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }
}
