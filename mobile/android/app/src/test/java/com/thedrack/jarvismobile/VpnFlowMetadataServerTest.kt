package com.thedrack.jarvismobile

import java.net.Socket
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnFlowMetadataServerTest {
    @Test
    fun servesFlowSnapshotOnlyAfterLoopbackBearerAuthorization() {
        val server = VpnFlowMetadataServer(
            port = 0,
            authorizer = { it == "Bearer test-token" },
            snapshotProvider = { JSONObject().put("flow_count", 2) }
        )
        server.start()
        try {
            val response = exchange(
                server.boundPort,
                "GET /v1/network/flows HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer test-token\r\nConnection: close\r\n\r\n"
            )
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertTrue(response.contains("\"flow_count\":2"))
        } finally {
            server.close()
        }
    }

    @Test
    fun rejectsRequestsWithoutThePairingBearerToken() {
        var snapshotCalled = false
        val server = VpnFlowMetadataServer(
            port = 0,
            authorizer = { false },
            snapshotProvider = {
                snapshotCalled = true
                JSONObject().put("flow_count", 1)
            }
        )
        server.start()
        try {
            val response = exchange(
                server.boundPort,
                "GET /v1/network/flows HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
            )
            assertTrue(response.startsWith("HTTP/1.1 401"))
            assertFalse(snapshotCalled)
        } finally {
            server.close()
        }
    }

    @Test
    fun rejectsUnknownRoutesWithoutInvokingSnapshotProvider() {
        var snapshotCalled = false
        val server = VpnFlowMetadataServer(
            port = 0,
            authorizer = { true },
            snapshotProvider = {
                snapshotCalled = true
                JSONObject()
            }
        )
        server.start()
        try {
            val response = exchange(
                server.boundPort,
                "GET /v1/screenshot HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer test-token\r\nConnection: close\r\n\r\n"
            )
            assertTrue(response.startsWith("HTTP/1.1 404"))
            assertFalse(snapshotCalled)
        } finally {
            server.close()
        }
    }

    private fun exchange(port: Int, request: String): String {
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 2_000
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            socket.getInputStream().bufferedReader(Charsets.UTF_8).readText()
        }
    }
}
