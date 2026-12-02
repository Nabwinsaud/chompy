package com.jeffarese.rexmobile.rex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Files go to the terminal's machine as rex.data.bytes.v1 streams, as Rex's own clients send them. */
class FileUploadTest {
    /** A server for data connections: it welcomes a HELLO, keeps what follows, and closes on the empty message. */
    private class FakeData(val reject: Int? = null, val closeEarly: Boolean = false) : OkHttpClient() {
        class Stream(val request: Request) {
            var hello: ByteArray? = null
            val frames = CopyOnWriteArrayList<ByteArray>()
            val received get() = ByteArrayOutputStream().also { o -> frames.filter { it.isNotEmpty() }.forEach { o.write(it) } }.toByteArray()
        }
        val streams = CopyOnWriteArrayList<Stream>()

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val stream = Stream(request).also { streams += it }
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(text: String) = false
                override fun send(bytes: ByteString): Boolean {
                    val b = bytes.toByteArray()
                    thread {
                        synchronized(stream) {
                            if (stream.hello == null) {
                                stream.hello = b
                                val reply = if (reject != null) byteArrayOf(0x82.toByte(), reject.toByte())
                                else ByteArray(32).also { it[0] = 0x81.toByte(); it[24] = 1 }
                                listener.onMessage(this, reply.toByteString())
                                if (closeEarly) listener.onClosing(this, 1011, "data provider failed")
                            } else {
                                stream.frames += b
                                if (b.isEmpty()) listener.onClosing(this, 1000, "")
                            }
                        }
                    }.join()
                    return true
                }
                override fun close(code: Int, reason: String?) = true
                override fun cancel() {}
            }
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("").build())
            return socket
        }
    }

    private val ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16) { (it + 1).toByte() })
    private val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    /** How many control connections were opened, and how many are still open. */
    private var opened = 0
    private var open = 0
    private val method: suspend () -> UploadCalls = {
        opened++
        open++
        object : UploadCalls {
            override suspend fun blockMethod(method: String, args: JsonObject): JsonElement {
                assertEquals("the connection stays open while files go", 1, open)
                calls += method to args
                return buildJsonObject { put("ticket", ticket); put("expires_in_ms", 60_000) }
            }
            override fun close() { open-- }
        }
    }

    @Test
    fun aFileGoesInFramesOfAtMost64KiBThenAnEmptyOne() = runBlocking {
        val server = FakeData()
        val bytes = ByteArray(200_000) { (it * 31).toByte() }
        val progress = CopyOnWriteArrayList<Long>()
        FileUpload(server, "https://studio.example.ts.net", method).upload(listOf(UploadFile("shot.png", bytes))) { sent, total ->
            assertEquals(200_000L, total)
            progress += sent
        }
        val stream = server.streams.single()
        assertEquals("wss://studio.example.ts.net/api/data", stream.request.url.toString().replace("https://", "wss://"))
        assertEquals(BYTES_SUBPROTOCOL, stream.request.header("Sec-WebSocket-Protocol"))
        assertArrayEquals(byteArrayOf(1) + ByteArray(16) { (it + 1).toByte() }, stream.hello)
        assertTrue(stream.frames.all { it.size <= FileUpload.FRAME_BYTES })
        assertEquals(0, stream.frames.last().size)
        assertArrayEquals(bytes, stream.received)
        assertEquals(200_000L, progress.last())

        val (name, args) = calls.single()
        assertEquals("upload_begin", name)
        assertEquals("shot.png", args["name"]!!.jsonPrimitive.content)
        assertEquals(200_000, args["size"]!!.jsonPrimitive.int)
        assertTrue(Regex("upload:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(args["ref"]!!.jsonPrimitive.content))
        assertTrue("one file is no batch", "batch" !in args)
    }

    @Test
    fun filesPickedTogetherAreOneBatchInOrder() = runBlocking {
        val server = FakeData()
        val files = listOf(UploadFile("a.jpg", byteArrayOf(1, 2)), UploadFile("b.pdf", byteArrayOf(3)), UploadFile("c.txt", ByteArray(0)))
        FileUpload(server, "https://h", method).upload(files)
        assertEquals(3, server.streams.size)
        assertEquals("one connection for the batch", 1, opened)
        assertEquals("closed once it is done", 0, open)
        val batches = calls.map { it.second["batch"]!!.jsonPrimitive.content }.toSet()
        assertEquals(1, batches.size)
        assertEquals(listOf(0, 1, 2), calls.map { it.second["index"]!!.jsonPrimitive.int })
        assertTrue(calls.all { it.second["count"]!!.jsonPrimitive.int == 3 })
        assertEquals(listOf("a.jpg", "b.pdf", "c.txt"), calls.map { it.second["name"]!!.jsonPrimitive.content })
        assertArrayEquals(byteArrayOf(3), server.streams[1].received)
        assertEquals(listOf(0), server.streams[2].frames.map { it.size })
    }

    @Test
    fun aRefusedTicketFailsTheUpload() = runBlocking {
        try {
            FileUpload(FakeData(reject = 1), "https://h", method).upload(listOf(UploadFile("x", byteArrayOf(1))))
            fail("sent")
        } catch (e: UploadException) {
            assertTrue(e.message, e.message!!.isNotBlank())
        }
    }

    @Test
    fun theServerClosingBeforeTheEndFailsTheUpload() = runBlocking {
        try {
            FileUpload(FakeData(closeEarly = true), "https://h", method).upload(listOf(UploadFile("x", ByteArray(100_000))))
            fail("sent")
        } catch (e: UploadException) {
            assertEquals("data provider failed", e.message)
        }
        assertEquals("a failed upload closes its connection too", 0, open)
    }
}
