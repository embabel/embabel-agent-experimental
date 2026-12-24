/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.api.client

import com.embabel.agent.api.client.graphql.GraphQlLearner
import com.embabel.agent.api.client.openapi.OpenApiClientProperties
import com.embabel.agent.api.client.openapi.OpenApiLearner
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.progressive.ProgressiveTool
import com.embabel.agent.core.AgentProcess
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A learned API's calls, and GraphQL introspection, go through the client the caller supplies, redirects included.
 * The JDK client asks its proxy selector about each one, so a selector that takes notes sees them.
 */
class CallerHttpClientTest {

    private val asked = CopyOnWriteArrayList<String>()

    private val notes = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY).also { asked += uri.path }
        override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) = Unit
    }

    private val client = HttpClient.newBuilder().proxy(notes).followRedirects(HttpClient.Redirect.NEVER).build()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/moved") { exchange ->
            exchange.responseHeaders.set("Location", "/here")
            exchange.sendResponseHeaders(307, -1)
            exchange.close()
        }
        createContext("/here") { exchange ->
            val body = """{"data":{"__schema":{"queryType":{"name":"Query"}},"__type":{"fields":[$PING]},"ping":"pong"}}""".toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    private val url = "http://127.0.0.1:${server.address.port}"

    private val spec = LearnedApiSpec.OpenApi(
        source = "inline",
        rawSpec = """
            {
              "openapi": "3.0.3",
              "info": { "title": "Moved", "version": "1.0.0" },
              "servers": [{ "url": "$url" }],
              "paths": { "/moved": { "get": { "operationId": "moved", "responses": { "200": { "description": "ok" } } } } }
            }
        """.trimIndent(),
    )

    @AfterEach
    fun close() {
        client.close()
        server.stop(0)
    }

    @Test
    fun `an OpenAPI tool sends its call and each redirect through the caller's client`() {
        val tool = spec.toFactory(httpClient = client)(ApiCredentials.None)

        val result = leafTools(tool).single().call("")

        assertFalse(result is Tool.Result.Error, result.toString())
        assertEquals(listOf("/moved", "/here"), asked)
    }

    @Test
    fun `GraphQL introspection and tools go through the caller's client, redirects included`() {
        val learned = GraphQlLearner(httpClient = client).learn("$url/moved")

        assertEquals(listOf("/moved", "/here"), asked.take(2))
        asked.clear()
        learned.create(ApiCredentials.None)
        assertEquals(listOf("/moved", "/here"), asked.take(2), "the learner's own factory")
        asked.clear()
        val tool = requireNotNull(learned.spec).toFactory(httpClient = client)(ApiCredentials.None)
        assertEquals(listOf("/moved", "/here"), asked.take(2), "a factory from the saved spec")
        asked.clear()
        val result = leafTools(tool).single().call("{}")
        assertTrue("pong" in result.toString(), result.toString())
        assertEquals(listOf("/moved", "/here"), asked, "an operation")
    }

    @Test
    fun `certificates belong to the caller's client, so naming them beside it is refused`() {
        val properties = OpenApiClientProperties(trustedCertificates = "-----BEGIN CERTIFICATE-----")

        val refused = assertThrows<IllegalArgumentException> {
            OpenApiLearner.buildTool(
                "inline", OpenApiLearner.parseSpec("inline", spec.rawSpec), ApiCredentials.None,
                clientProperties = properties, httpClient = client,
            )
        }

        assertTrue("SSLContext" in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `a client that follows redirects itself is refused`() {
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build().use { following ->
            assertThrows<IllegalArgumentException> { GraphQlLearner(httpClient = following).learn("$url/moved") }
            assertThrows<IllegalArgumentException> { spec.toFactory(httpClient = following)(ApiCredentials.None) }
        }
    }

    private fun leafTools(tool: Tool): List<Tool> = when (tool) {
        is ProgressiveTool -> tool.innerTools(mock(AgentProcess::class.java)).flatMap(::leafTools)
        else -> listOf(tool)
    }

    private companion object {
        const val PING = """{"name":"ping","description":null,"args":[],"type":{"kind":"SCALAR","name":"String","ofType":null}}"""
    }
}
