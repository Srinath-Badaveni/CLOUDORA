package com.pocketcloud.agent

import com.pocketcloud.agent.protocol.Protocol
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProtocolAndMockServerTest {
    @Test
    fun binaryFrameRoundTripMatchesBackendFormat() {
        val header = JSONObject().apply {
            put("type", Protocol.UPLOAD_CHUNK)
            put("transferId", "t-123")
            put("offset", 4096)
        }
        val payload = byteArrayOf(1, 2, 3, 4, 5, 42)
        val encoded = Protocol.encodeBinaryFrame(header, payload)
        val decoded = Protocol.decodeBinaryFrame(encoded)

        assertEquals(Protocol.UPLOAD_CHUNK, decoded.header.getString("type"))
        assertEquals("t-123", decoded.header.getString("transferId"))
        assertEquals(4096, decoded.header.getInt("offset"))
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun mockWebSocketReceivesRegisterAndSendsAck() {
        val server = MockWebServer()
        val serverReceived = CountDownLatch(1)
        val clientAcked = CountDownLatch(1)
        var registeredDeviceId = ""

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val json = JSONObject(text)
                    if (json.optString("type") == Protocol.DEVICE_REGISTER) {
                        registeredDeviceId = json.getString("deviceId")
                        serverReceived.countDown()
                        webSocket.send(
                            JSONObject().apply {
                                put("type", Protocol.DEVICE_REGISTER_ACK)
                                put("status", "ok")
                                put("deviceId", registeredDeviceId)
                            }.toString()
                        )
                    }
                }
            })
        )
        server.start()

        val client = OkHttpClient()
        val wsUrl = server.url("/ws/agent").toString().replace("http://", "ws://")
        val ws = client.newWebSocket(
            Request.Builder().url(wsUrl).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(
                        JSONObject().apply {
                            put("type", Protocol.DEVICE_REGISTER)
                            put("deviceId", "redmi-test-01")
                            put("deviceToken", "secret-token")
                        }.toString()
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val json = JSONObject(text)
                    if (json.optString("type") == Protocol.DEVICE_REGISTER_ACK && json.optString("status") == "ok") {
                        clientAcked.countDown()
                    }
                }
            }
        )

        assertTrue(serverReceived.await(5, TimeUnit.SECONDS))
        assertTrue(clientAcked.await(5, TimeUnit.SECONDS))
        assertEquals("redmi-test-01", registeredDeviceId)

        ws.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        runCatching { server.shutdown() }
    }
}
