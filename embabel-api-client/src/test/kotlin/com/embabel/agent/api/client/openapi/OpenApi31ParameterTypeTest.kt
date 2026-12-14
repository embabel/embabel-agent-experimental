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
package com.embabel.agent.api.client.openapi

import com.embabel.agent.api.client.ApiCredentials
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.progressive.ProgressiveTool
import com.embabel.agent.core.AgentProcess
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An OpenAPI 3.1 document is parsed with each schema's type in `types`, not `type`. Every parameter
 * of such a document was declared as a string, so a caller that follows the declared schema sent an
 * integer id and a nested object as strings, and the server could not read them. Asserted on the
 * tool's declared parameters and on the body a real server receives, for both versions of the same
 * document.
 */
class OpenApi31ParameterTypeTest {

    private val mapper = jacksonObjectMapper()
    private val bodies = CopyOnWriteArrayList<String>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            bodies += exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val bytes = "{}".toByteArray()
            exchange.sendResponseHeaders(201, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @ParameterizedTest
    @ValueSource(strings = ["3.0.3", "3.1.0"])
    fun `parameters keep their declared types`(version: String) {
        val types = addPet(version).definition.inputSchema.parameters.associate { it.name to it.type }

        assertEquals(Tool.ParameterType.INTEGER, types["ownerId"])
        assertEquals(Tool.ParameterType.OBJECT, types["type"])
        assertEquals(Tool.ParameterType.ARRAY, types["tagIds"])
        assertEquals(Tool.ParameterType.BOOLEAN, types["neutered"])
    }

    @ParameterizedTest
    @ValueSource(strings = ["3.0.3", "3.1.0"])
    fun `an array's items keep their declared type`(version: String) {
        val tagIds = addPet(version).definition.inputSchema.parameters.single { it.name == "tagIds" }

        assertEquals(Tool.ParameterType.INTEGER, tagIds.itemType)
    }

    @ParameterizedTest
    @ValueSource(strings = ["3.0.3", "3.1.0"])
    fun `a nested object in the body is sent as an object`(version: String) {
        val input = mapOf(
            "ownerId" to 7,
            "name" to "Milo",
            "type" to mapOf("id" to 1, "name" to "cat"),
            "tagIds" to listOf(3, 4),
            "neutered" to true,
        )

        val result = addPet(version).call(mapper.writeValueAsString(input))

        assertFalse(result is Tool.Result.Error, result.toString())
        assertEquals(
            mapper.readTree("""{"name":"Milo","type":{"id":1,"name":"cat"},"tagIds":[3,4],"neutered":true}"""),
            mapper.readTree(bodies.single()),
        )
    }

    private fun addPet(version: String): Tool {
        val spec = """
            {
              "openapi": "$version",
              "info": { "title": "Clinic", "version": "1.0.0" },
              "servers": [{ "url": "http://127.0.0.1:${server.address.port}" }],
              "paths": {
                "/owners/{ownerId}/pets": {
                  "post": {
                    "operationId": "addPet",
                    "parameters": [{ "name": "ownerId", "in": "path", "required": true, "schema": { "type": "integer" } }],
                    "requestBody": { "required": true, "content": { "application/json": { "schema": { "${'$'}ref": "#/components/schemas/PetFields" } } } },
                    "responses": { "201": { "description": "created" } }
                  }
                }
              },
              "components": {
                "schemas": {
                  "PetType": {
                    "type": "object",
                    "properties": { "id": { "type": "integer" }, "name": { "type": "string" } },
                    "required": ["id", "name"]
                  },
                  "PetFields": {
                    "type": "object",
                    "properties": {
                      "name": { "type": "string" },
                      "type": { "${'$'}ref": "#/components/schemas/PetType" },
                      "tagIds": { "type": "array", "items": { "type": "integer" } },
                      "neutered": { "type": "boolean" }
                    },
                    "required": ["name", "type"]
                  }
                }
              }
            }
        """.trimIndent()
        val tool = OpenApiLearner.buildTool("inline", OpenApiLearner.parseSpec("inline", spec), ApiCredentials.None)
        return leafTools(tool).single()
    }

    private fun leafTools(tool: Tool): List<Tool> = when (tool) {
        is ProgressiveTool -> tool.innerTools(Mockito.mock(AgentProcess::class.java)).flatMap(::leafTools)
        else -> listOf(tool)
    }
}
