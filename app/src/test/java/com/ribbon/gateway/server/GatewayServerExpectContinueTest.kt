package com.ribbon.gateway.server

import com.ribbon.gateway.store.AccountPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** 真实本地 Socket 验证 Expect: 100-continue：客户端发完头先收到 100 再发 body，且不影响后续响应。 */
class GatewayServerExpectContinueTest {

    @Test
    fun `带 Expect 100-continue 的请求先收到 100 再返回正常响应`() {
        val dir = Files.createTempDirectory("gateway-expect-test").toFile()
        val freePort = ServerSocket(0).use { it.localPort }
        val pool = AccountPool(File(dir, "accounts.json"))
        val runtime = GatewayRuntime()
        val server = GatewayServer(
            pool, Router(pool), Forwarder(), runtime,
            port = { freePort }, bindAddress = { "127.0.0.1" },
        )
        try {
            server.start()
            val deadline = System.currentTimeMillis() + 5_000L
            while (!runtime.isRunning && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertTrue("网关应已启动监听: ${runtime.lastError}", runtime.isRunning)

            val bodyText = "{\"model\":\"nonexistent_model\"}"
            Socket("127.0.0.1", freePort).use { sock ->
                sock.soTimeout = 4_000
                val out = sock.getOutputStream()
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII))
                val headers = (
                    "POST /v1/chat/completions HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$freePort\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Expect: 100-continue\r\n" +
                        "Content-Length: ${bodyText.toByteArray(StandardCharsets.UTF_8).size}\r\n\r\n"
                    ).toByteArray(StandardCharsets.US_ASCII)
                out.write(headers)
                out.flush()

                val interim = reader.readLine()
                assertEquals("HTTP/1.1 100 Continue", interim)
                val blank = reader.readLine()
                assertEquals("", blank)

                out.write(bodyText.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                val status = reader.readLine()
                assertTrue("正式响应应以 HTTP/1.1 开头: $status", status.orEmpty().startsWith("HTTP/1.1 "))
            }
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `请求头数量超上限直接回 400`() {
        val dir = Files.createTempDirectory("gateway-headers-test").toFile()
        val freePort = ServerSocket(0).use { it.localPort }
        val pool = AccountPool(File(dir, "accounts.json"))
        val runtime = GatewayRuntime()
        val server = GatewayServer(
            pool, Router(pool), Forwarder(), runtime,
            port = { freePort }, bindAddress = { "127.0.0.1" },
        )
        try {
            server.start()
            val deadline = System.currentTimeMillis() + 5_000L
            while (!runtime.isRunning && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertTrue("网关应已启动监听: ${runtime.lastError}", runtime.isRunning)

            Socket("127.0.0.1", freePort).use { sock ->
                sock.soTimeout = 4_000
                val sb = StringBuilder("GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\n")
                for (i in 0 until 205) sb.append("X-H-").append(i).append(": 1\r\n")
                sb.append("\r\n")
                sock.getOutputStream().write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
                sock.getOutputStream().flush()
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII))
                val status = reader.readLine()
                assertEquals("HTTP/1.1 400 Bad Request", status)
            }
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }
}
