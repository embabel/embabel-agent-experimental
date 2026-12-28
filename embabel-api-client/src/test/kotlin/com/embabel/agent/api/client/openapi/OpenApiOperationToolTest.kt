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

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.progressive.ProgressiveTool
import com.fasterxml.jackson.databind.ObjectMapper
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.media.*
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.parameters.RequestBody
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.*
import org.springframework.test.web.client.response.MockRestResponseCreators.*
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.client.RestClient

class OpenApiOperationToolTest {

    // --- Shared spec loading ---

    private val minimalSpec: OpenAPI by lazy {
        OpenApiLearner.parseSpec(
            javaClass.classLoader.getResource("petstore-minimal.json")!!.toString()
        )
    }

    private val extendedSpec: OpenAPI by lazy {
        OpenApiLearner.parseSpec(
            javaClass.classLoader.getResource("petstore-extended.json")!!.toString()
        )
    }

    private val authSpec: OpenAPI by lazy {
        OpenApiLearner.parseSpec(
            javaClass.classLoader.getResource("petstore-with-auth.json")!!.toString()
        )
    }

    // ======================================================================
    // operationName
    // ======================================================================

    @Nested
    inner class OperationNameTests {

        @Test
        fun `retains the original JVM constructor`() {
            assertDoesNotThrow {
                OpenApiOperationTool::class.java.getConstructor(
                    String::class.java,
                    String::class.java,
                    PathItem.HttpMethod::class.java,
                    Operation::class.java,
                    RestClient::class.java,
                    ObjectMapper::class.java,
                    Map::class.java,
                    String::class.java,
                    List::class.java,
                )
            }
        }

        @Test
        fun `carries the operation's HTTP method in its definition metadata`() {
            val restClient = RestClient.builder().baseUrl("https://api.example.com").build()
            fun methodOf(method: PathItem.HttpMethod) = OpenApiOperationTool(
                "https://api.example.com", "/pets", method, Operation().apply { operationId = "pets" }, restClient,
            ).definition.metadata[OpenApiOperationTool.HTTP_METHOD_KEY]
            assertEquals("GET", methodOf(PathItem.HttpMethod.GET))
            assertEquals("HEAD", methodOf(PathItem.HttpMethod.HEAD))
            assertEquals("POST", methodOf(PathItem.HttpMethod.POST))
            assertEquals("DELETE", methodOf(PathItem.HttpMethod.DELETE))
        }

        @Test
        fun `uses operationId when available`() {
            val op = Operation().apply { operationId = "listPets" }
            assertEquals(
                "listPets",
                OpenApiOperationTool.operationName(PathItem.HttpMethod.GET, "/pets", op),
            )
        }

        @Test
        fun `synthesizes name from method and simple path`() {
            val op = Operation()
            assertEquals(
                "get_pets",
                OpenApiOperationTool.operationName(PathItem.HttpMethod.GET, "/pets", op),
            )
        }

        @Test
        fun `sanitizes dots in synthesized path names`() {
            val op = Operation()
            val name = OpenApiOperationTool.operationName(PathItem.HttpMethod.GET, "/info.0.json", op)
            assertTrue(name.matches(Regex("^[a-zA-Z0-9_-]+$")), "Name '$name' contains invalid characters")
            assertEquals("get_info_0_json", name)
        }

        @Test
        fun `sanitizes dots in synthesized path with parameters`() {
            val op = Operation()
            val name = OpenApiOperationTool.operationName(PathItem.HttpMethod.GET, "/{comicId}/info.0.json", op)
            assertTrue(name.matches(Regex("^[a-zA-Z0-9_-]+$")), "Name '$name' contains invalid characters")
            assertEquals("get_by_comicId_info_0_json", name)
        }

        @Test
        fun `synthesizes name with path parameters`() {
            val op = Operation()
            assertEquals(
                "get_pets_by_petId",
                OpenApiOperationTool.operationName(PathItem.HttpMethod.GET, "/pets/{petId}", op),
            )
        }

        @Test
        fun `synthesizes name for nested path with parameters`() {
            val op = Operation()
            assertEquals(
                "post_pets_by_petId_uploadImage",
                OpenApiOperationTool.operationName(PathItem.HttpMethod.POST, "/pets/{petId}/uploadImage", op),
            )
        }

        @Test
        fun `sanitizes operationId with dots and slashes`() {
            val op = Operation().apply { operationId = "get/info.0.json" }
            val name = OpenApiOperationTool.operationName(PathItem.HttpMethod.GET, "/info.0.json", op)
            assertTrue(name.matches(Regex("^[a-zA-Z0-9_-]+$")), "Name '$name' contains invalid characters")
            assertEquals("get_info_0_json", name)
        }

        @Test
        fun `sanitizes operationId with special characters`() {
            val op = Operation().apply { operationId = "my.api:operation#1" }
            val name = OpenApiOperationTool.operationName(PathItem.HttpMethod.GET, "/test", op)
            assertTrue(name.matches(Regex("^[a-zA-Z0-9_-]+$")), "Name '$name' contains invalid characters")
            assertEquals("my_api_operation_1", name)
        }

        @Test
        fun `sanitizes hyphens in path`() {
            val op = Operation()
            assertEquals(
                "get_my_pets",
                OpenApiOperationTool.operationName(PathItem.HttpMethod.GET, "/my-pets", op),
            )
        }

        @Test
        fun `handles multiple path parameters`() {
            val op = Operation()
            val name = OpenApiOperationTool.operationName(
                PathItem.HttpMethod.GET, "/owners/{ownerId}/pets/{petId}", op,
            )
            assertTrue(name.contains("by_ownerId"))
            assertTrue(name.contains("by_petId"))
        }

        @Test
        fun `post method uses post prefix`() {
            val op = Operation()
            assertTrue(
                OpenApiOperationTool.operationName(PathItem.HttpMethod.POST, "/pets", op)
                    .startsWith("post_"),
            )
        }

        @Test
        fun `delete method uses delete prefix`() {
            val op = Operation()
            assertTrue(
                OpenApiOperationTool.operationName(PathItem.HttpMethod.DELETE, "/pets/{petId}", op)
                    .startsWith("delete_"),
            )
        }

        @Test
        fun `put method uses put prefix`() {
            val op = Operation()
            assertTrue(
                OpenApiOperationTool.operationName(PathItem.HttpMethod.PUT, "/pets/{petId}", op)
                    .startsWith("put_"),
            )
        }

        // Verify names from all 3 specs

        @Test
        fun `minimal spec - all operationIds are used`() {
            val tools = materializeFromSpec(minimalSpec)
            val names = tools.map { it.definition.name }.toSet()
            assertTrue("listPets" in names)
            assertTrue("addPet" in names)
            assertTrue("getPetById" in names)
            assertTrue("deletePet" in names)
            assertTrue("getInventory" in names)
            assertTrue("createUser" in names)
        }

        @Test
        fun `minimal spec - operation without operationId gets synthesized name`() {
            val tools = materializeFromSpec(minimalSpec)
            val names = tools.map { it.definition.name }.toSet()
            assertTrue(names.any { it.contains("no_tags") }, "Expected synthesized name for /no-tags: $names")
        }

        @Test
        fun `extended spec - all operationIds are used`() {
            val tools = materializeFromSpec(extendedSpec)
            val names = tools.map { it.definition.name }.toSet()
            assertTrue("listPets" in names)
            assertTrue("addPet" in names)
            assertTrue("getPetById" in names)
            assertTrue("updatePet" in names)
            assertTrue("deletePet" in names)
            assertTrue("uploadPetImage" in names)
            assertTrue("getInventory" in names)
            assertTrue("placeOrder" in names)
            assertTrue("getOrderById" in names)
            assertTrue("deleteOrder" in names)
            assertTrue("createUser" in names)
            assertTrue("getUserByName" in names)
            assertTrue("updateUser" in names)
            assertTrue("deleteUser" in names)
            assertTrue("findPetsByStatus" in names)
        }

        @Test
        fun `auth spec - operationId is used`() {
            val tools = materializeFromSpec(authSpec)
            val names = tools.map { it.definition.name }.toSet()
            assertTrue("listPets" in names)
        }
    }

    // ======================================================================
    // operationDescription
    // ======================================================================

    @Nested
    inner class OperationDescriptionTests {

        @Test
        fun `summary only`() {
            val op = Operation().apply { summary = "List all pets" }
            assertEquals("List all pets", OpenApiOperationTool.operationDescription(op))
        }

        @Test
        fun `description only`() {
            val op = Operation().apply { description = "Returns all pets in the store" }
            assertEquals("Returns all pets in the store", OpenApiOperationTool.operationDescription(op))
        }

        @Test
        fun `combines summary and description`() {
            val op = Operation().apply {
                summary = "List all pets"
                description = "Returns all pets in the store"
            }
            val desc = OpenApiOperationTool.operationDescription(op)
            assertTrue(desc.contains("List all pets"))
            assertTrue(desc.contains("Returns all pets in the store"))
        }

        @Test
        fun `deduplicates when summary equals description`() {
            val op = Operation().apply {
                summary = "List all pets"
                description = "List all pets"
            }
            assertEquals("List all pets", OpenApiOperationTool.operationDescription(op))
        }

        @Test
        fun `no summary or description`() {
            val op = Operation()
            assertEquals("No description available", OpenApiOperationTool.operationDescription(op))
        }

        @Test
        fun `extended spec - listPets combines summary and description`() {
            val listPets = findToolFromSpec(extendedSpec, "listPets")!!
            assertTrue(listPets.definition.description.contains("List all pets"))
            assertTrue(listPets.definition.description.contains("optional filtering"))
        }

        @Test
        fun `extended spec - findPetsByStatus combines summary and description`() {
            val tool = findToolFromSpec(extendedSpec, "findPetsByStatus")!!
            assertTrue(tool.definition.description.contains("Finds pets by status"))
            assertTrue(tool.definition.description.contains("comma separated"))
        }
    }

    // ======================================================================
    // buildInputSchema — parameter mapping
    // ======================================================================

    @Nested
    inner class InputSchemaTests {

        // --- Path parameters ---

        @Test
        fun `path parameter is required with correct type`() {
            val getPet = findToolFromSpec(minimalSpec, "getPetById")!!
            val petIdParam = getPet.definition.inputSchema.parameters.find { it.name == "petId" }
            assertNotNull(petIdParam)
            assertEquals(Tool.ParameterType.INTEGER, petIdParam!!.type)
            assertTrue(petIdParam.required)
        }

        @Test
        fun `string path parameter`() {
            val tool = findToolFromSpec(extendedSpec, "getUserByName")!!
            val param = tool.definition.inputSchema.parameters.find { it.name == "username" }
            assertNotNull(param)
            assertEquals(Tool.ParameterType.STRING, param!!.type)
            assertTrue(param.required)
        }

        // --- Query parameters ---

        @Test
        fun `string query parameter with enum values`() {
            val listPets = findToolFromSpec(minimalSpec, "listPets")!!
            val statusParam = listPets.definition.inputSchema.parameters.find { it.name == "status" }
            assertNotNull(statusParam)
            assertEquals(Tool.ParameterType.STRING, statusParam!!.type)
            assertFalse(statusParam.required)
            assertEquals(listOf("available", "pending", "sold"), statusParam.enumValues)
        }

        @Test
        fun `integer query parameter`() {
            val listPets = findToolFromSpec(minimalSpec, "listPets")!!
            val limitParam = listPets.definition.inputSchema.parameters.find { it.name == "limit" }
            assertNotNull(limitParam)
            assertEquals(Tool.ParameterType.INTEGER, limitParam!!.type)
            assertFalse(limitParam.required)
        }

        @Test
        fun `array query parameter has correct type and itemType`() {
            val listPets = findToolFromSpec(extendedSpec, "listPets")!!
            val statusParam = listPets.definition.inputSchema.parameters.find { it.name == "status" }
            assertNotNull(statusParam)
            assertEquals(Tool.ParameterType.ARRAY, statusParam!!.type)
            assertNotNull(statusParam.itemType, "Array parameter must have itemType")
            assertEquals(Tool.ParameterType.STRING, statusParam.itemType)
        }

        @Test
        fun `array query parameter with enum on items`() {
            val tool = findToolFromSpec(extendedSpec, "findPetsByStatus")!!
            val statusParam = tool.definition.inputSchema.parameters.find { it.name == "status" }
            assertNotNull(statusParam)
            assertEquals(Tool.ParameterType.ARRAY, statusParam!!.type)
            assertEquals(Tool.ParameterType.STRING, statusParam.itemType)
            assertTrue(statusParam.required)
        }

        @Test
        fun `string array query parameter without enum`() {
            val listPets = findToolFromSpec(extendedSpec, "listPets")!!
            val tagsParam = listPets.definition.inputSchema.parameters.find { it.name == "tags" }
            assertNotNull(tagsParam)
            assertEquals(Tool.ParameterType.ARRAY, tagsParam!!.type)
            assertEquals(Tool.ParameterType.STRING, tagsParam.itemType)
            assertFalse(tagsParam.required)
        }

        // --- Request body — INLINED at top level (flat surface) ---
        // The request body's properties appear as top-level parameters
        // alongside path/query params. There is no `body` wrapper for
        // object-shaped bodies; that wrapper caused HTTP 422 collisions
        // with operations whose body has a property literally named `body`
        // (every GitHub `issues/create`, `pulls/create`, etc.).

        @Test
        fun `body properties inlined at top level for object body`() {
            val addPet = findToolFromSpec(minimalSpec, "addPet")!!
            val params = addPet.definition.inputSchema.parameters
            // Body wrapper is gone; body properties are top-level.
            assertTrue(params.none { it.name == "body" }, "Expected no body wrapper, got: ${params.map { it.name }}")
            assertTrue(params.any { it.name == "name" })
            assertTrue(params.any { it.name == "tag" })
        }

        @Test
        fun `required body properties marked required`() {
            val addPet = findToolFromSpec(minimalSpec, "addPet")!!
            val params = addPet.definition.inputSchema.parameters
            val nameParam = params.find { it.name == "name" }!!
            assertTrue(nameParam.required, "name is in body's required list")
            val tagParam = params.find { it.name == "tag" }!!
            assertFalse(tagParam.required)
        }

        @Test
        fun `body enum property surfaces at top level`() {
            val addPet = findToolFromSpec(extendedSpec, "addPet")!!
            val params = addPet.definition.inputSchema.parameters
            val statusParam = params.find { it.name == "status" }!!
            assertEquals(listOf("available", "pending", "sold"), statusParam.enumValues)
        }

        @Test
        fun `body array property carries itemType`() {
            val addPet = findToolFromSpec(extendedSpec, "addPet")!!
            val params = addPet.definition.inputSchema.parameters
            val photoUrlsParam = params.find { it.name == "photoUrls" }!!
            assertEquals(Tool.ParameterType.ARRAY, photoUrlsParam.type)
            assertEquals(Tool.ParameterType.STRING, photoUrlsParam.itemType)
        }

        @Test
        fun `body nested object property keeps its own properties`() {
            val addPet = findToolFromSpec(extendedSpec, "addPet")!!
            val params = addPet.definition.inputSchema.parameters
            val categoryParam = params.find { it.name == "category" }!!
            assertEquals(Tool.ParameterType.OBJECT, categoryParam.type)
            assertNotNull(categoryParam.properties)
            assertTrue(categoryParam.properties!!.any { it.name == "id" })
            assertTrue(categoryParam.properties!!.any { it.name == "name" })
        }

        @Test
        fun `body boolean property keeps its type`() {
            val placeOrder = findToolFromSpec(extendedSpec, "placeOrder")!!
            val params = placeOrder.definition.inputSchema.parameters
            val completeParam = params.find { it.name == "complete" }!!
            assertEquals(Tool.ParameterType.BOOLEAN, completeParam.type)
        }

        @Test
        fun `body integer property keeps its type`() {
            val placeOrder = findToolFromSpec(extendedSpec, "placeOrder")!!
            val params = placeOrder.definition.inputSchema.parameters
            val petIdParam = params.find { it.name == "petId" }!!
            assertEquals(Tool.ParameterType.INTEGER, petIdParam.type)
        }

        // --- Operations with both path params and body ---

        @Test
        fun `PUT with path param flattens body alongside`() {
            val updatePet = findToolFromSpec(extendedSpec, "updatePet")!!
            val params = updatePet.definition.inputSchema.parameters
            val petIdParam = params.find { it.name == "petId" }!!
            assertTrue(petIdParam.required)
            // Body fields appear at top level — no wrapper.
            assertTrue(params.none { it.name == "body" })
            assertTrue(params.any { it.name == "name" }, "Expected updatePet body 'name' inlined")
        }

        @Test
        fun `PUT user with string path param flattens body alongside`() {
            val updateUser = findToolFromSpec(extendedSpec, "updateUser")!!
            val params = updateUser.definition.inputSchema.parameters
            val usernameParam = params.find { it.name == "username" }!!
            assertEquals(Tool.ParameterType.STRING, usernameParam.type)
            assertTrue(usernameParam.required)
            // No `body` wrapper — body fields at top level.
            assertTrue(params.none { it.name == "body" })
        }

        // --- Operation with no parameters ---

        @Test
        fun `operation with no params has empty schema`() {
            val getInventory = findToolFromSpec(minimalSpec, "getInventory")!!
            assertTrue(getInventory.definition.inputSchema.parameters.isEmpty())
        }

        // --- Programmatic edge cases ---

        @Test
        fun `array parameter without ArraySchema still gets itemType`() {
            // Simulate a parameter that's typed "array" but not an ArraySchema instance
            val schema = Schema<Any>().apply { type = "array" }
            val param = Parameter().apply {
                name = "ids"
                `in` = "query"
                this.schema = schema
            }
            val op = Operation().apply { parameters = listOf(param) }
            val inputSchema = OpenApiOperationTool.buildInputSchema(op, emptyMap())
            val idsParam = inputSchema.parameters.find { it.name == "ids" }!!
            assertEquals(Tool.ParameterType.ARRAY, idsParam.type)
            assertEquals(Tool.ParameterType.STRING, idsParam.itemType, "Should default to STRING")
        }

        @Test
        fun `array parameter with integer items`() {
            val schema = ArraySchema().apply {
                items = IntegerSchema()
            }
            val param = Parameter().apply {
                name = "ids"
                `in` = "query"
                this.schema = schema
            }
            val op = Operation().apply { parameters = listOf(param) }
            val inputSchema = OpenApiOperationTool.buildInputSchema(op, emptyMap())
            val idsParam = inputSchema.parameters.find { it.name == "ids" }!!
            assertEquals(Tool.ParameterType.ARRAY, idsParam.type)
            assertEquals(Tool.ParameterType.INTEGER, idsParam.itemType)
        }
    }

    // ======================================================================
    // HTTP execution — GET requests
    // ======================================================================

    @Nested
    inner class GetRequestTests {

        @Test
        fun `GET with no parameters`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/store/inventory",
                operation = Operation().apply { operationId = "getInventory" },
            )
            server.expect(requestTo("https://api.example.com/store/inventory"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""{"sold": 5}""", MediaType.APPLICATION_JSON))

            val result = tool.call("")
            assertIsText(result, """{"sold": 5}""")
            server.verify()
        }

        @Test
        fun `a text body with no charset is read as UTF-8, not ISO-8859-1`() {
            // Google Drive's export answers text/markdown with no charset; read as a String,
            // Spring fell back to ISO-8859-1 and '·' arrived as 'Â·'.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/files/f1/export",
                operation = Operation().apply { operationId = "files.export" },
            )
            server.expect(requestTo("https://api.example.com/files/f1/export"))
                .andRespond(withSuccess("1 Dec 2026 · @Lynda — naïve café".toByteArray(Charsets.UTF_8), MediaType.parseMediaType("text/markdown")))

            assertIsText(tool.call(""), "1 Dec 2026 · @Lynda — naïve café")
            server.verify()
        }

        @Test
        fun `a file comes back whole, as base64 under its type`() {
            val bytes = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D, 0xE2.toByte(), 0xE3.toByte(), 0x00, 0xFF.toByte())
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/files/f1",
                operation = Operation().apply { operationId = "files.get" },
            )
            server.expect(requestTo("https://api.example.com/files/f1"))
                .andRespond(withSuccess(bytes, MediaType.APPLICATION_PDF))

            val result = tool.call("")
            assertTrue(result is Tool.Result.Text)
            val reply = ObjectMapper().readTree((result as Tool.Result.Text).content)
            assertEquals("application/pdf", reply["contentType"].asText())
            assertEquals(bytes.size, reply["bytes"].asInt())
            assertEquals("base64", reply["encoding"].asText())
            assertArrayEquals(bytes, java.util.Base64.getDecoder().decode(reply["base64"].asText()))
            server.verify()
        }

        @Test
        fun `JSON and XML are still read as text`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/feed",
                operation = Operation().apply { operationId = "feed" },
            )
            server.expect(requestTo("https://api.example.com/feed"))
                .andRespond(withSuccess("<feed>é</feed>".toByteArray(Charsets.UTF_8), MediaType.parseMediaType("application/atom+xml")))

            assertIsText(tool.call(""), "<feed>é</feed>")
            server.verify()
        }

        @Test
        fun `a vendor type that carries text stays text`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/raw",
                operation = Operation().apply { operationId = "raw" },
            )
            server.expect(requestTo("https://api.example.com/raw"))
                .andRespond(withSuccess("# README — café".toByteArray(Charsets.UTF_8), MediaType.parseMediaType("application/vnd.github.raw")))

            assertIsText(tool.call(""), "# README — café")
            server.verify()
        }

        @Test
        fun `a declared charset is honoured`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/legacy",
                operation = Operation().apply { operationId = "legacy" },
            )
            server.expect(requestTo("https://api.example.com/legacy"))
                .andRespond(withSuccess("café".toByteArray(Charsets.ISO_8859_1), MediaType.parseMediaType("text/plain;charset=ISO-8859-1")))

            assertIsText(tool.call(""), "café")
            server.verify()
        }

        @Test
        fun `GET with string query parameter`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "name"
                            `in` = "query"
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets?name=Fido"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"name": "Fido"}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `GET query value with spaces reaches the server percent-encoded exactly once`() {
            // GitHub-search shape (embabel/me#459): a multi-term `q` must arrive as
            // q=repo:embabel/me%20is:issue — not raw spaces (an invalid request line)
            // and not double-encoded %2520 (the server then searches a literal
            // "repo:embabel/me%20is:issue" and 422s or silently matches nothing).
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/search/issues",
                operation = Operation().apply {
                    operationId = "searchIssuesAndPullRequests"
                    parameters = listOf(
                        Parameter().apply {
                            name = "q"
                            `in` = "query"
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/search/issues?q=repo:embabel/me%20is:issue%20is:open"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""{"total_count": 3}""", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"q": "repo:embabel/me is:issue is:open"}""")
            assertIsText(result, """{"total_count": 3}""")
            server.verify()
        }

        @Test
        fun `GET query value with reserved characters is encoded, not corrupted`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/search/issues",
                operation = Operation().apply {
                    operationId = "searchIssuesAndPullRequests"
                    parameters = listOf(
                        Parameter().apply {
                            name = "q"
                            `in` = "query"
                            schema = StringSchema()
                        },
                    )
                },
            )
            // `&` and `#` in a VALUE must not terminate the query string or the URI.
            server.expect(requestTo("https://api.example.com/search/issues?q=C%23%20%26%20me"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"q": "C# & me"}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `a query parameter whose NAME has brackets is sent, percent-encoded`() {
            /* Rails-style array parameters — `status[]=active&status[]=terminated` — are how a great
             * many APIs take a list. The VALUE was encoded and the NAME was not, so `build(true)`
             * refused the whole request ("Invalid character '[' for QUERY_PARAM") and an operation
             * that declared such a parameter could never be called at all. */
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/subscriptions",
                operation = Operation().apply {
                    operationId = "subscriptionsList"
                    parameters = listOf(
                        Parameter().apply {
                            name = "status[]"
                            `in` = "query"
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/subscriptions?status%5B%5D=terminated"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"status[]": "terminated"}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `GET with integer query parameter`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "limit"
                            `in` = "query"
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets?limit=10"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"limit": 10}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `GET with multiple query parameters`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "name"
                            `in` = "query"
                            schema = StringSchema()
                        },
                        Parameter().apply {
                            name = "limit"
                            `in` = "query"
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            // Order may vary, so match with Hamcrest
            server.expect(requestTo(allOf(
                containsString("name=Fido"),
                containsString("limit=5"),
            )))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"name": "Fido", "limit": 5}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `GET with path parameter`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets/{petId}",
                operation = Operation().apply {
                    operationId = "getPetById"
                    parameters = listOf(
                        Parameter().apply {
                            name = "petId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets/42"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""{"id": 42, "name": "Rex"}""", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"petId": 42}""")
            assertIsText(result, """{"id": 42, "name": "Rex"}""")
            server.verify()
        }

        @Test
        fun `GET with string path parameter`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/users/{username}",
                operation = Operation().apply {
                    operationId = "getUserByName"
                    parameters = listOf(
                        Parameter().apply {
                            name = "username"
                            `in` = "path"
                            required = true
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/users/johndoe"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""{"username": "johndoe"}""", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"username": "johndoe"}""")
            assertIsText(result, """{"username": "johndoe"}""")
            server.verify()
        }

        @Test
        fun `GET with multiple path parameters`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/owners/{ownerId}/pets/{petId}",
                operation = Operation().apply {
                    operationId = "getOwnerPet"
                    parameters = listOf(
                        Parameter().apply {
                            name = "ownerId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                        Parameter().apply {
                            name = "petId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/owners/1/pets/42"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"ownerId": 1, "petId": 42}""")
            assertIsText(result, "{}")
            server.verify()
        }

        @Test
        fun `GET with path and query parameters`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/owners/{ownerId}/pets",
                operation = Operation().apply {
                    operationId = "listOwnerPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "ownerId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                        Parameter().apply {
                            name = "status"
                            `in` = "query"
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/owners/1/pets?status=available"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"ownerId": 1, "status": "available"}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `GET forwards undeclared parameters as query string (permissive mode)`() {
            // Real-world specs — and especially synthesized specs from API
            // discovery — frequently omit query params that the server
            // actually accepts. Silently dropping them sends the model into
            // a retry loop because it sees an empty / unfiltered response
            // and assumes its arguments were wrong. Forward them instead;
            // the server will reject genuinely unknown params with a real
            // error the model can act on.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "limit"
                            `in` = "query"
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            server.expect(requestTo(allOf(
                containsString("limit=10"),
                containsString("unknown=value"),
            )))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"limit": 10, "unknown": "value"}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `GET with null query param value omits it`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "limit"
                            `in` = "query"
                            schema = IntegerSchema()
                        },
                        Parameter().apply {
                            name = "name"
                            `in` = "query"
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets?limit=10"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"limit": 10, "name": null}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `GET with empty input`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/store/inventory",
                operation = Operation().apply { operationId = "getInventory" },
            )
            server.expect(requestTo("https://api.example.com/store/inventory"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))

            val result = tool.call("")
            assertIsText(result, "{}")
            server.verify()
        }
    }

    // ======================================================================
    // Array query parameter serialization
    // ======================================================================

    @Nested
    inner class ArrayQueryParamTests {

        @Test
        fun `array query param with single value`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "status"
                            `in` = "query"
                            schema = ArraySchema().apply {
                                items = StringSchema()
                            }
                        },
                    )
                },
            )
            // Should produce ?status=available, NOT ?status=[available]
            server.expect(requestTo("https://api.example.com/pets?status=available"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"status": ["available"]}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `array query param with multiple values`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "status"
                            `in` = "query"
                            schema = ArraySchema().apply {
                                items = StringSchema()
                            }
                        },
                    )
                },
            )
            // Should produce repeated params: ?status=available&status=pending
            server.expect(requestTo(allOf(
                containsString("status=available"),
                containsString("status=pending"),
            )))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"status": ["available", "pending"]}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `array query param passed as single string value works`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "status"
                            `in` = "query"
                            schema = ArraySchema().apply {
                                items = StringSchema()
                            }
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets?status=available"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            // LLM might send a single string even though schema says array
            val result = tool.call("""{"status": "available"}""")
            assertIsText(result, "[]")
            server.verify()
        }

        @Test
        fun `array and scalar query params together`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = Operation().apply {
                    operationId = "listPets"
                    parameters = listOf(
                        Parameter().apply {
                            name = "status"
                            `in` = "query"
                            schema = ArraySchema().apply {
                                items = StringSchema()
                            }
                        },
                        Parameter().apply {
                            name = "limit"
                            `in` = "query"
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            server.expect(requestTo(allOf(
                containsString("status=available"),
                containsString("limit=10"),
            )))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"status": ["available"], "limit": 10}""")
            assertIsText(result, "[]")
            server.verify()
        }
    }

    // ======================================================================
    // HTTP execution — POST, PUT, PATCH, DELETE
    // ======================================================================

    @Nested
    inner class WriteRequestTests {

        @Test
        fun `POST with JSON body — flat call`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/pets",
                operation = Operation().apply {
                    operationId = "addPet"
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType("application/json", io.swagger.v3.oas.models.media.MediaType().apply {
                                schema = ObjectSchema().apply {
                                    addProperty("name", StringSchema())
                                }
                            })
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/pets"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""{"name": "Rex"}"""))
                .andRespond(withSuccess("""{"id": 1, "name": "Rex"}""", MediaType.APPLICATION_JSON))

            // Flat call (preferred — what the typed surface emits)
            val result = tool.call("""{"name": "Rex"}""")
            assertIsText(result, """{"id": 1, "name": "Rex"}""")
            server.verify()
        }

        @Test
        fun `POST with JSON body — legacy wrapper still accepted`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/pets",
                operation = Operation().apply {
                    operationId = "addPet"
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType("application/json", io.swagger.v3.oas.models.media.MediaType().apply {
                                schema = ObjectSchema().apply {
                                    addProperty("name", StringSchema())
                                }
                            })
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/pets"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""{"name": "Rex"}"""))
                .andRespond(withSuccess("""{"id": 1, "name": "Rex"}""", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"body": {"name": "Rex"}}""")
            assertIsText(result, """{"id": 1, "name": "Rex"}""")
            server.verify()
        }

        @Test
        fun `POST with body property literally named 'body' — no collision`() {
            // Regression: GitHub `issues/create` request body shape — has
            // properties `title` and `body`. Before the fix the tool input
            // schema wrapped everything under `body`, so a flat call from
            // the typed surface ended up with `params["body"] = "<issue
            // body text>"` (a string). RestClient sent the raw string and
            // GitHub returned HTTP 422 with a confusing schema error.
            // After the fix, body fields are inlined; `title` and `body`
            // are separate top-level params and reach the wire correctly.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/repos/{owner}/{repo}/issues",
                operation = Operation().apply {
                    operationId = "issues/create"
                    parameters = listOf(
                        Parameter().apply { name = "owner"; `in` = "path"; required = true; schema = StringSchema() },
                        Parameter().apply { name = "repo"; `in` = "path"; required = true; schema = StringSchema() },
                    )
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType("application/json", io.swagger.v3.oas.models.media.MediaType().apply {
                                schema = ObjectSchema().apply {
                                    addProperty("title", StringSchema())
                                    addProperty("body", StringSchema())
                                }
                                schema.required = listOf("title")
                            })
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/repos/embabel/assistant/issues"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""{"title": "Hello", "body": "World"}"""))
                .andRespond(withSuccess("""{"number": 1}""", MediaType.APPLICATION_JSON))

            val result = tool.call(
                """{"owner": "embabel", "repo": "assistant", "title": "Hello", "body": "World"}""",
            )
            assertIsText(result, """{"number": 1}""")
            server.verify()
        }

        @Test
        fun `POST with no body`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/pets",
                operation = Operation().apply { operationId = "addPet" },
            )
            server.expect(requestTo("https://api.example.com/pets"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))

            val result = tool.call("")
            assertIsText(result, "{}")
            server.verify()
        }

        @Test
        fun `PUT with path param and body`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.PUT, "/pets/{petId}",
                operation = Operation().apply {
                    operationId = "updatePet"
                    parameters = listOf(
                        Parameter().apply {
                            name = "petId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                    )
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType("application/json", io.swagger.v3.oas.models.media.MediaType().apply {
                                schema = ObjectSchema().apply {
                                    addProperty("name", StringSchema())
                                    addProperty("status", StringSchema())
                                }
                            })
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/pets/42"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andRespond(withSuccess("""{"id": 42}""", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"petId": 42, "body": {"name": "Rex", "status": "sold"}}""")
            assertIsText(result, """{"id": 42}""")
            server.verify()
        }

        @Test
        fun `PATCH request`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.PATCH, "/pets/{petId}",
                operation = Operation().apply {
                    operationId = "patchPet"
                    parameters = listOf(
                        Parameter().apply {
                            name = "petId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                    )
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType("application/json", io.swagger.v3.oas.models.media.MediaType().apply {
                                schema = ObjectSchema()
                            })
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/pets/42"))
                .andExpect(method(HttpMethod.PATCH))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"petId": 42, "body": {"status": "sold"}}""")
            assertIsText(result, "{}")
            server.verify()
        }

        @Test
        fun `DELETE with path parameter and 204 returns success indicator not empty text`() {
            // 204 No Content is the standard success response for DELETE.
            // The tool must produce a non-empty Text result so downstream
            // consumers (which wrap it in a TextPart that rejects empty
            // strings) don't crash.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.DELETE, "/pets/{petId}",
                operation = Operation().apply {
                    operationId = "deletePet"
                    parameters = listOf(
                        Parameter().apply {
                            name = "petId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets/42"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NO_CONTENT))

            val result = tool.call("""{"petId": 42}""")
            val text = assertInstanceOf(Tool.Result.Text::class.java, result)
            assertTrue(text.content.isNotBlank(), "must be non-empty, got: '${text.content}'")
            assertTrue(text.content.contains("204"), "should mention status, got: ${text.content}")
            server.verify()
        }

        // --- Form-encoded request bodies (Stripe and friends) ---
        //
        // Stripe's API only accepts `application/x-www-form-urlencoded`
        // and explicitly rejects JSON. When a spec declares ONLY
        // form-urlencoded for an op's request body, the tool encodes the
        // params as form pairs using Rails / Stripe bracket syntax for
        // nested objects and arrays.

        @Test
        fun `POST with form-urlencoded body — flat params`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/v1/customers",
                operation = Operation().apply {
                    operationId = "customersCreate"
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType(
                                "application/x-www-form-urlencoded",
                                io.swagger.v3.oas.models.media.MediaType().apply {
                                    schema = ObjectSchema().apply {
                                        addProperty("email", StringSchema())
                                        addProperty("name", StringSchema())
                                    }
                                },
                            )
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/v1/customers"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(content().formData(LinkedMultiValueMap<String, String>().apply {
                    add("email", "alice@acme.com")
                    add("name", "Alice")
                }))
                .andRespond(withSuccess("""{"id": "cus_1"}""", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"email": "alice@acme.com", "name": "Alice"}""")
            assertIsText(result, """{"id": "cus_1"}""")
            server.verify()
        }

        @Test
        fun `POST with form-urlencoded body — nested object uses bracket syntax`() {
            // Stripe's `metadata` field is a nested object; the wire form
            // is `metadata[order_id]=ord_1&metadata[source]=cli`.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/v1/customers",
                operation = Operation().apply {
                    operationId = "customersCreate"
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType(
                                "application/x-www-form-urlencoded",
                                io.swagger.v3.oas.models.media.MediaType().apply {
                                    schema = ObjectSchema().apply {
                                        addProperty("email", StringSchema())
                                        addProperty("metadata", ObjectSchema())
                                    }
                                },
                            )
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/v1/customers"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(content().formData(LinkedMultiValueMap<String, String>().apply {
                    add("email", "alice@acme.com")
                    add("metadata[order_id]", "ord_1")
                    add("metadata[source]", "cli")
                }))
                .andRespond(withSuccess("""{"id": "cus_1"}""", MediaType.APPLICATION_JSON))

            val result = tool.call(
                """{"email": "alice@acme.com", "metadata": {"order_id": "ord_1", "source": "cli"}}""",
            )
            assertIsText(result, """{"id": "cus_1"}""")
            server.verify()
        }

        @Test
        fun `POST with form-urlencoded body — list of objects uses indexed brackets`() {
            // Stripe's `line_items` and `items` use `items[0][price]=p_1`
            // syntax. Verify list-of-map flattening.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/v1/payment_links",
                operation = Operation().apply {
                    operationId = "paymentLinksCreate"
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType(
                                "application/x-www-form-urlencoded",
                                io.swagger.v3.oas.models.media.MediaType().apply {
                                    schema = ObjectSchema().apply {
                                        addProperty("line_items", ArraySchema())
                                    }
                                },
                            )
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/v1/payment_links"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(content().formData(LinkedMultiValueMap<String, String>().apply {
                    add("line_items[0][price]", "price_1")
                    add("line_items[0][quantity]", "2")
                    add("line_items[1][price]", "price_2")
                    add("line_items[1][quantity]", "1")
                }))
                .andRespond(withSuccess("""{"id": "plink_1"}""", MediaType.APPLICATION_JSON))

            val result = tool.call(
                """{"line_items": [{"price": "price_1", "quantity": 2}, {"price": "price_2", "quantity": 1}]}""",
            )
            assertIsText(result, """{"id": "plink_1"}""")
            server.verify()
        }

        @Test
        fun `POST with form-urlencoded body — booleans render as true-false strings, nulls dropped`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/v1/refunds",
                operation = Operation().apply {
                    operationId = "refundsCreate"
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType(
                                "application/x-www-form-urlencoded",
                                io.swagger.v3.oas.models.media.MediaType().apply {
                                    schema = ObjectSchema().apply {
                                        addProperty("charge", StringSchema())
                                        addProperty("refund_application_fee", BooleanSchema())
                                        addProperty("reason", StringSchema())
                                    }
                                },
                            )
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/v1/refunds"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(content().formData(LinkedMultiValueMap<String, String>().apply {
                    add("charge", "ch_1")
                    add("refund_application_fee", "true")
                }))
                .andRespond(withSuccess("""{"id": "re_1"}""", MediaType.APPLICATION_JSON))

            val result = tool.call(
                """{"charge": "ch_1", "refund_application_fee": true, "reason": null}""",
            )
            assertIsText(result, """{"id": "re_1"}""")
            server.verify()
        }

        @Test
        fun `POST falls back to JSON when both JSON and form are declared`() {
            // Conservative behaviour: if a spec lists both JSON and form
            // for the same op, JSON wins so we don't break any existing
            // pack that happened to include both content types.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.POST, "/dual",
                operation = Operation().apply {
                    operationId = "dual"
                    requestBody = RequestBody().apply {
                        content = Content().apply {
                            addMediaType(
                                "application/x-www-form-urlencoded",
                                io.swagger.v3.oas.models.media.MediaType().apply {
                                    schema = ObjectSchema().apply { addProperty("a", StringSchema()) }
                                },
                            )
                            addMediaType(
                                "application/json",
                                io.swagger.v3.oas.models.media.MediaType().apply {
                                    schema = ObjectSchema().apply { addProperty("a", StringSchema()) }
                                },
                            )
                        }
                    }
                },
            )
            server.expect(requestTo("https://api.example.com/dual"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""{"a": "x"}"""))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"a": "x"}""")
            assertIsText(result, "{}")
            server.verify()
        }
    }

    // ======================================================================
    // Error handling
    // ======================================================================

    @Nested
    inner class ErrorHandlingTests {

        @Test
        fun `HTTP 404 returns error result`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets/{petId}",
                operation = Operation().apply {
                    operationId = "getPetById"
                    parameters = listOf(
                        Parameter().apply {
                            name = "petId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets/999"))
                .andRespond(withResourceNotFound().body("Pet not found"))

            val result = tool.call("""{"petId": 999}""")
            assertInstanceOf(Tool.Result.Error::class.java, result)
            val error = result as Tool.Result.Error
            assertTrue(error.message.contains("404"))
        }

        @Test
        fun `an HTTP error names the URL actually called, not the path template`() {
            // The defect: the error said `.../pets/{petId}`, so a call whose path parameter was
            // never substituted and one that simply asked for a missing pet produced the SAME
            // message. Debugging a realm against a live API, that difference is the whole answer —
            // and this string is also what the model is handed to correct itself from, so a
            // template teaches it nothing about which value was wrong.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets/{petId}",
                operation = Operation().apply {
                    operationId = "getPetById"
                    parameters = listOf(
                        Parameter().apply {
                            name = "petId"
                            `in` = "path"
                            required = true
                            schema = IntegerSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets/999"))
                .andRespond(withResourceNotFound().body("Pet not found"))

            val error = tool.call("""{"petId": 999}""") as Tool.Result.Error
            assertTrue(
                error.message.contains("https://api.example.com/pets/999"),
                "should name the resolved URL, got: ${error.message}",
            )
            assertFalse(
                error.message.contains("{petId}"),
                "must not leave the path template in the message, got: ${error.message}",
            )
        }

        @Test
        fun `a path parameter containing a slash is encoded as one segment`() {
            // deps.dev keys projects on a host-qualified path: github.com/apache/logging-log4j2.
            // Substituting raw and encoding afterwards left the slashes as SEPARATORS, so the
            // request became /v3/projects/github.com — truncated at the first slash, the rest
            // silently lost, and a 400 that looked like a bad key rather than a mangled URL.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/v3/projects/{projectKey}",
                operation = Operation().apply {
                    operationId = "getProject"
                    parameters = listOf(
                        Parameter().apply {
                            name = "projectKey"
                            `in` = "path"
                            required = true
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/v3/projects/github.com%2Fapache%2Flogging-log4j2"))
                .andRespond(withSuccess("""{"ok":true}""", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"projectKey": "github.com/apache/logging-log4j2"}""")

            assertInstanceOf(Tool.Result.Text::class.java, result)
            server.verify()
        }

        @Test
        fun `a path parameter is not double-encoded`() {
            // The obvious workaround — pre-encoding the value — was the one thing that could not
            // work, because the old pass then encoded the `%` and shipped `%252F`. A caller who
            // still pre-encodes must not be silently mangled: a literal `%2F` in the value is a
            // percent sign followed by 2F, and round-trips as `%252F` by definition. What must
            // NOT happen is a RAW slash arriving as `%252F`.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/things/{id}",
                operation = Operation().apply {
                    operationId = "getThing"
                    parameters = listOf(
                        Parameter().apply {
                            name = "id"
                            `in` = "path"
                            required = true
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/things/a%2Fb"))
                .andRespond(withSuccess("""{"ok":true}""", MediaType.APPLICATION_JSON))

            tool.call("""{"id": "a/b"}""")
            server.verify()
        }

        @Test
        fun `an ordinary path parameter is unchanged, and a space still encodes`() {
            // The overwhelmingly common case must not move. A space encoded to %20 before and
            // must still: the static template and the value are encoded separately now, not less.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets/{name}",
                operation = Operation().apply {
                    operationId = "getPetByName"
                    parameters = listOf(
                        Parameter().apply {
                            name = "name"
                            `in` = "path"
                            required = true
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets/mr%20bojangles"))
                .andRespond(withSuccess("""{"ok":true}""", MediaType.APPLICATION_JSON))

            tool.call("""{"name": "mr bojangles"}""")
            server.verify()
        }

        @Test
        fun `an HTTP error keeps the query string, so a bad parameter value is visible`() {
            // A wrong query value is the commonest cause of a 4xx from a well-formed request, and
            // it is invisible unless the query string survives into the message.
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets/findByStatus",
                operation = Operation().apply {
                    operationId = "findPetsByStatus"
                    parameters = listOf(
                        Parameter().apply {
                            name = "status"
                            `in` = "query"
                            schema = StringSchema()
                        },
                    )
                },
            )
            server.expect(requestTo("https://api.example.com/pets/findByStatus?status=banana"))
                .andRespond(withBadRequest().body("unknown status"))

            val error = tool.call("""{"status": "banana"}""") as Tool.Result.Error
            assertTrue(
                error.message.contains("status=banana"),
                "the offending value should be in the message, got: ${error.message}",
            )
        }

        @Test
        fun `HTTP 500 returns error result`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/store/inventory",
                operation = Operation().apply { operationId = "getInventory" },
            )
            server.expect(requestTo("https://api.example.com/store/inventory"))
                .andRespond(withServerError().body("Internal error"))

            val result = tool.call("")
            assertInstanceOf(Tool.Result.Error::class.java, result)
            val error = result as Tool.Result.Error
            assertTrue(error.message.contains("500"))
        }
    }

    // ======================================================================
    // Path parameter validation
    // ======================================================================

    @Nested
    inner class PathParameterValidationTests {

        /** A learned streaming API's `getShow` operation declares `GET /shows/{id}`. */
        private fun getShowOperation() = Operation().apply {
            operationId = "getShow"
            parameters = listOf(
                Parameter().apply {
                    name = "id"
                    `in` = "path"
                    required = true
                    schema = StringSchema()
                },
            )
        }

        @Test
        fun `missing path parameter fails fast instead of sending the literal placeholder`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/shows/{id}",
                operation = getShowOperation(),
            )

            val result = tool.call("{}")

            assertInstanceOf(Tool.Result.Error::class.java, result)
            val error = result as Tool.Result.Error
            assertTrue(error.message.contains("path parameter 'id'"), "Error should name the missing path parameter: ${error.message}")
            assertTrue(error.message.contains("getShow"), "Error should name the operation: ${error.message}")
            server.verify() // no request expectations registered -- a request would fail verification
        }

        @Test
        fun `null path parameter fails before sending a request`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/shows/{id}",
                operation = getShowOperation(),
            )

            val result = tool.call("""{"id": null}""")

            assertInstanceOf(Tool.Result.Error::class.java, result)
            val error = result as Tool.Result.Error
            assertTrue(error.message.contains("path parameter 'id'"), "Error should name the null path parameter: ${error.message}")
            server.verify()
        }

        @Test
        fun `misnamed path parameter fails fast and lists the provided keys`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/shows/{id}",
                operation = getShowOperation(),
            )

            val result = tool.call("""{"imdbId": "tt1234567"}""")

            assertInstanceOf(Tool.Result.Error::class.java, result)
            val error = result as Tool.Result.Error
            assertTrue(error.message.contains("id"), "Error should name the missing parameter 'id': ${error.message}")
            assertTrue(error.message.contains("imdbId"), "Error should list the provided key 'imdbId': ${error.message}")
            server.verify() // no request expectations registered -- a request would fail verification
        }

        @Test
        fun `correctly supplied path parameter still builds the substituted URL`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/shows/{id}",
                operation = getShowOperation(),
            )
            server.expect(requestTo("https://api.example.com/shows/tt1234567"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""{"id": "tt1234567"}""", MediaType.APPLICATION_JSON))

            val result = tool.call("""{"id": "tt1234567"}""")
            assertIsText(result, """{"id": "tt1234567"}""")
            server.verify()
        }
    }

    // ======================================================================
    // URI building
    // ======================================================================

    @Nested
    inner class UriBuildingTests {

        @Test
        fun `base URL trailing slash is normalized`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                baseUrl = "https://api.example.com/",
                operation = Operation().apply { operationId = "listPets" },
            )
            server.expect(requestTo("https://api.example.com/pets"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            tool.call("")
            server.verify()
        }

        @Test
        fun `base URL without trailing slash works`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                baseUrl = "https://api.example.com",
                operation = Operation().apply { operationId = "listPets" },
            )
            server.expect(requestTo("https://api.example.com/pets"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            tool.call("")
            server.verify()
        }

        @Test
        fun `base URL with path prefix`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                baseUrl = "https://api.example.com/api/v2",
                operation = Operation().apply { operationId = "listPets" },
            )
            server.expect(requestTo("https://api.example.com/api/v2/pets"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            tool.call("")
            server.verify()
        }
    }

    @Nested
    inner class HeaderParameterTests {

        private fun headerOp(vararg headers: String) = Operation().apply {
            operationId = "listPets"
            parameters = headers.map { h -> Parameter().apply { name = h; `in` = "header" } }
        }

        @Test
        fun `declared header parameters are sent as headers, not query params`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = headerOp("PageSize", "PageNumber"),
            )
            server.expect(requestTo("https://api.example.com/pets"))
                .andExpect(header("PageSize", "400"))
                .andExpect(header("PageNumber", "1"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            tool.call("""{"PageSize":400,"PageNumber":1}""")
            server.verify()
        }

        /**
         * The regression that motivated header support: a header value carrying
         * JSON contains `{`, `"` and `,`. Swept into the query string it makes
         * URI construction throw `Illegal character in query`, so the request
         * never leaves the process and the API is unusable through the tool
         * surface even though the spec described it correctly.
         */
        @Test
        fun `a JSON-valued header does not corrupt the URI`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/OnlineDA",
                operation = headerOp("filters"),
            )
            val filters = """{"filters":{"CouncilName":["Waverley Council"]}}"""
            server.expect(requestTo("https://api.example.com/OnlineDA"))
                .andExpect(header("filters", filters))
                .andRespond(withSuccess("""{"TotalCount":1}""", MediaType.APPLICATION_JSON))

            // The header value is itself JSON, so it is escaped into the argument JSON.
            val escaped = filters.replace("\"", "\\\"")
            val result = tool.call("""{"filters":"$escaped"}""")
            assertFalse(
                result.toString().contains("Illegal character"),
                "JSON-valued header must not reach the query string",
            )
            server.verify()
        }

        @Test
        fun `undeclared arguments are not promoted to headers`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = headerOp("PageSize"),
            )
            // `limit` is undeclared: it stays a query param (permissive
            // forwarding), and must NOT become a header — otherwise
            // model-supplied input could set Authorization or Host.
            server.expect(requestTo("https://api.example.com/pets?limit=5"))
                .andExpect(header("PageSize", "10"))
                .andExpect(headerDoesNotExist("limit"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            tool.call("""{"PageSize":10,"limit":5}""")
            server.verify()
        }

        @Test
        fun `a list-valued header is joined rather than repeated`() {
            val (tool, server) = createToolWithMock(
                PathItem.HttpMethod.GET, "/pets",
                operation = headerOp("Accept-Kinds"),
            )
            server.expect(requestTo("https://api.example.com/pets"))
                .andExpect(header("Accept-Kinds", "cat,dog"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            tool.call("""{"Accept-Kinds":["cat","dog"]}""")
            server.verify()
        }
    }

    // ======================================================================
    // Spec-based integration tests (petstore-minimal.json)
    // ======================================================================

    @Nested
    inner class PetstoreMinimalIntegrationTests {

        @Test
        fun `all operations materialize correctly`() {
            val tools = materializeFromSpec(minimalSpec)
            assertEquals(7, tools.size)
        }

        @Test
        fun `listPets has expected params`() {
            val tool = findToolFromSpec(minimalSpec, "listPets")!!
            val paramNames = tool.definition.inputSchema.parameters.map { it.name }.toSet()
            assertEquals(setOf("status", "limit"), paramNames)
        }

        @Test
        fun `addPet has body with required name`() {
            val tool = findToolFromSpec(minimalSpec, "addPet")!!
            val params = tool.definition.inputSchema.parameters
            val nameParam = params.find { it.name == "name" }!!
            assertTrue(nameParam.required)
            assertEquals(Tool.ParameterType.STRING, nameParam.type)
        }

        @Test
        fun `getPetById has required integer path param`() {
            val tool = findToolFromSpec(minimalSpec, "getPetById")!!
            val param = tool.definition.inputSchema.parameters.single()
            assertEquals("petId", param.name)
            assertEquals(Tool.ParameterType.INTEGER, param.type)
            assertTrue(param.required)
        }

        @Test
        fun `deletePet has required integer path param`() {
            val tool = findToolFromSpec(minimalSpec, "deletePet")!!
            val param = tool.definition.inputSchema.parameters.single()
            assertEquals("petId", param.name)
            assertTrue(param.required)
        }

        @Test
        fun `getInventory has no params`() {
            val tool = findToolFromSpec(minimalSpec, "getInventory")!!
            assertTrue(tool.definition.inputSchema.parameters.isEmpty())
        }

        @Test
        fun `createUser has body with required username`() {
            val tool = findToolFromSpec(minimalSpec, "createUser")!!
            val params = tool.definition.inputSchema.parameters
            val usernameParam = params.find { it.name == "username" }!!
            assertTrue(usernameParam.required)
        }
    }

    // ======================================================================
    // Spec-based integration tests (petstore-extended.json)
    // ======================================================================

    @Nested
    inner class PetstoreExtendedIntegrationTests {

        @Test
        fun `all operations materialize correctly`() {
            val tools = materializeFromSpec(extendedSpec)
            // listPets, addPet, getPetById, updatePet, deletePet, uploadPetImage,
            // getInventory, placeOrder, getOrderById, deleteOrder,
            // createUser, getUserByName, updateUser, deleteUser,
            // no-tags-or-id, findPetsByStatus
            assertEquals(16, tools.size)
        }

        @Test
        fun `findPetsByStatus has required array param`() {
            val tool = findToolFromSpec(extendedSpec, "findPetsByStatus")!!
            val param = tool.definition.inputSchema.parameters.find { it.name == "status" }!!
            assertEquals(Tool.ParameterType.ARRAY, param.type)
            assertEquals(Tool.ParameterType.STRING, param.itemType)
            assertTrue(param.required)
        }

        @Test
        fun `listPets has array and scalar params`() {
            val tool = findToolFromSpec(extendedSpec, "listPets")!!
            val params = tool.definition.inputSchema.parameters
            assertEquals(4, params.size)

            val statusParam = params.find { it.name == "status" }!!
            assertEquals(Tool.ParameterType.ARRAY, statusParam.type)

            val tagsParam = params.find { it.name == "tags" }!!
            assertEquals(Tool.ParameterType.ARRAY, tagsParam.type)

            val limitParam = params.find { it.name == "limit" }!!
            assertEquals(Tool.ParameterType.INTEGER, limitParam.type)

            val nameParam = params.find { it.name == "name" }!!
            assertEquals(Tool.ParameterType.STRING, nameParam.type)
        }

        @Test
        fun `addPet body has nested object and array properties`() {
            val tool = findToolFromSpec(extendedSpec, "addPet")!!
            val params = tool.definition.inputSchema.parameters

            val photoUrls = params.find { it.name == "photoUrls" }!!
            assertEquals(Tool.ParameterType.ARRAY, photoUrls.type)
            assertEquals(Tool.ParameterType.STRING, photoUrls.itemType)

            val category = params.find { it.name == "category" }!!
            assertEquals(Tool.ParameterType.OBJECT, category.type)
            val catId = category.properties!!.find { it.name == "id" }!!
            assertEquals(Tool.ParameterType.INTEGER, catId.type)
        }

        @Test
        fun `placeOrder body has multiple types`() {
            val tool = findToolFromSpec(extendedSpec, "placeOrder")!!
            val props = tool.definition.inputSchema.parameters.associate { it.name to it.type }
            assertEquals(Tool.ParameterType.INTEGER, props["petId"])
            assertEquals(Tool.ParameterType.INTEGER, props["quantity"])
            assertEquals(Tool.ParameterType.STRING, props["shipDate"])
            assertEquals(Tool.ParameterType.STRING, props["status"])
            assertEquals(Tool.ParameterType.BOOLEAN, props["complete"])
        }

        @Test
        fun `placeOrder status has enum values`() {
            val tool = findToolFromSpec(extendedSpec, "placeOrder")!!
            val statusParam = tool.definition.inputSchema.parameters.find { it.name == "status" }!!
            assertEquals(listOf("placed", "approved", "delivered"), statusParam.enumValues)
        }

        @Test
        fun `updatePet has both path param and inlined body fields`() {
            val tool = findToolFromSpec(extendedSpec, "updatePet")!!
            val params = tool.definition.inputSchema.parameters
            assertTrue(params.any { it.name == "petId" && it.required })
            assertTrue(params.none { it.name == "body" }, "Expected body wrapper to be removed")
            // updatePet body has the same shape as addPet — name appears at top level.
            assertTrue(params.any { it.name == "name" })
        }

        @Test
        fun `uploadPetImage has path param and inlined body fields`() {
            val tool = findToolFromSpec(extendedSpec, "uploadPetImage")!!
            val params = tool.definition.inputSchema.parameters
            val petIdParam = params.find { it.name == "petId" }!!
            assertTrue(petIdParam.required)
            // body wrapper gone — `url` lifted to top level.
            assertTrue(params.any { it.name == "url" })
        }

        @Test
        fun `getUserByName has string path param`() {
            val tool = findToolFromSpec(extendedSpec, "getUserByName")!!
            val param = tool.definition.inputSchema.parameters.single()
            assertEquals("username", param.name)
            assertEquals(Tool.ParameterType.STRING, param.type)
            assertTrue(param.required)
        }

        @Test
        fun `updateUser has string path param and body`() {
            val tool = findToolFromSpec(extendedSpec, "updateUser")!!
            val params = tool.definition.inputSchema.parameters
            val usernameParam = params.find { it.name == "username" }!!
            assertEquals(Tool.ParameterType.STRING, usernameParam.type)
            assertTrue(usernameParam.required)
            // No `body` wrapper — body fields lifted to top level.
            assertTrue(params.none { it.name == "body" })
        }

        @Test
        fun `deleteOrder has integer path param`() {
            val tool = findToolFromSpec(extendedSpec, "deleteOrder")!!
            val param = tool.definition.inputSchema.parameters.single()
            assertEquals("orderId", param.name)
            assertEquals(Tool.ParameterType.INTEGER, param.type)
            assertTrue(param.required)
        }

        @Test
        fun `createUser body has required username and optional fields`() {
            val tool = findToolFromSpec(extendedSpec, "createUser")!!
            val params = tool.definition.inputSchema.parameters
            val usernameParam = params.find { it.name == "username" }!!
            assertTrue(usernameParam.required)
            val emailParam = params.find { it.name == "email" }!!
            assertFalse(emailParam.required)
            val phoneParam = params.find { it.name == "phone" }!!
            assertFalse(phoneParam.required)
            val statusParam = params.find { it.name == "userStatus" }!!
            assertEquals(Tool.ParameterType.INTEGER, statusParam.type)
        }

        @Test
        fun `no-tags-or-id operation gets synthesized name`() {
            val tools = materializeFromSpec(extendedSpec)
            val names = tools.map { it.definition.name }.toSet()
            assertTrue(names.any { it.contains("no_tags_or_id") }, "Expected synthesized name: $names")
        }
    }

    // ======================================================================
    // Spec-based integration tests (petstore-with-auth.json)
    // ======================================================================

    @Nested
    inner class PetstoreAuthIntegrationTests {

        @Test
        fun `auth spec materializes tools`() {
            val tools = materializeFromSpec(authSpec)
            assertEquals(1, tools.size)
            assertEquals("listPets", tools[0].definition.name)
        }

        @Test
        fun `auth spec listPets has no params`() {
            val tool = findToolFromSpec(authSpec, "listPets")!!
            assertTrue(tool.definition.inputSchema.parameters.isEmpty())
        }

        @Test
        fun `auth spec listPets has correct description`() {
            val tool = findToolFromSpec(authSpec, "listPets")!!
            assertEquals("List all pets", tool.definition.description)
        }
    }

    // ======================================================================
    // Learner integration tests across all specs
    // ======================================================================

    @Nested
    inner class LearnerIntegrationTests {

        private val learner = OpenApiLearner()
        private val minimalUrl = javaClass.classLoader.getResource("petstore-minimal.json")!!.toString()
        private val extendedUrl = javaClass.classLoader.getResource("petstore-extended.json")!!.toString()
        private val authUrl = javaClass.classLoader.getResource("petstore-with-auth.json")!!.toString()

        @Test
        fun `minimal spec creates UnfoldingTool with all operations`() {
            val tool = learner.learn(minimalUrl).create()
            assertInstanceOf(ProgressiveTool::class.java, tool)
            val allTools = collectAllLeafTools(tool)
            assertEquals(7, allTools.size)
        }

        @Test
        fun `extended spec creates UnfoldingTool with all operations`() {
            val tool = learner.learn(extendedUrl).create()
            assertInstanceOf(ProgressiveTool::class.java, tool)
            val allTools = collectAllLeafTools(tool)
            assertEquals(16, allTools.size)
        }

        @Test
        fun `auth spec creates tool`() {
            val tool = learner.learn(authUrl).create()
            assertInstanceOf(ProgressiveTool::class.java, tool)
            val allTools = collectAllLeafTools(tool)
            assertEquals(1, allTools.size)
        }

        @Test
        fun `extended spec groups by tag`() {
            val learned = learner.learn(extendedUrl)
            val tool = learned.create()
            // Extended spec has pets, store, user tags + one untagged
            // With multiple tags, it should create category-based progressive tool
            assertInstanceOf(ProgressiveTool::class.java, tool)
        }

        @Test
        fun `minimal spec has correct name`() {
            assertEquals("petstore", learner.learn(minimalUrl).name)
        }

        @Test
        fun `extended spec has correct name`() {
            assertEquals("petstore_extended", learner.learn(extendedUrl).name)
        }

        @Test
        fun `minimal spec has correct description`() {
            assertEquals("A minimal petstore API for testing", learner.learn(minimalUrl).description)
        }

        @Test
        fun `extended spec has correct description`() {
            assertEquals("Extended petstore API for thorough testing", learner.learn(extendedUrl).description)
        }

        @Test
        fun `minimal spec has no auth requirements`() {
            val reqs = learner.learn(minimalUrl).authRequirements
            assertEquals(1, reqs.size)
            assertInstanceOf(com.embabel.agent.api.client.AuthRequirement.None::class.java, reqs[0])
        }

        @Test
        fun `auth spec has api key and bearer requirements`() {
            val reqs = learner.learn(authUrl).authRequirements
            assertTrue(reqs.any { it is com.embabel.agent.api.client.AuthRequirement.ApiKey })
            assertTrue(reqs.any { it is com.embabel.agent.api.client.AuthRequirement.Bearer })
        }

        @Test
        fun `tool tree can be formatted for all specs`() {
            listOf(minimalUrl, extendedUrl, authUrl).forEach { url ->
                val tool = learner.learn(url).create()
                val tree = Tool.formatToolTree("test", listOf(tool))
                assertTrue(tree.isNotBlank())
            }
        }
    }

    // ======================================================================
    // Permissive query-param forwarding for GET/DELETE
    // (regression: synthesized specs frequently miss query params; silently
    // dropping them sends the model into a retry loop with no diagnostic.)
    // ======================================================================

    @Nested
    inner class PermissiveQueryParams {

        @Test
        fun `GET with no declared params still forwards caller args`() {
            // The open-meteo bug: synthesized spec has zero declared params,
            // LLM passes latitude+longitude+hourly, request must include them.
            val operation = Operation().apply {
                operationId = "get_v1_forecast"
                responses = io.swagger.v3.oas.models.responses.ApiResponses().apply {
                    addApiResponse(
                        "200",
                        io.swagger.v3.oas.models.responses.ApiResponse().description("OK"),
                    )
                }
            }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.GET,
                path = "/v1/forecast",
                operation = operation,
                baseUrl = "https://api.open-meteo.com",
            )
            server.expect(requestTo(allOf(
                containsString("https://api.open-meteo.com/v1/forecast"),
                containsString("latitude=-33.7"),
                containsString("longitude=150.3"),
                containsString("hourly=temperature_2m"),
            )))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""{"hourly":{"temperature_2m":[18.5]}}""", MediaType.APPLICATION_JSON))

            val result = tool.call(
                """{"latitude":-33.7,"longitude":150.3,"hourly":["temperature_2m"]}""",
            )
            assertInstanceOf(Tool.Result.Text::class.java, result)
            server.verify()
        }

        @Test
        fun `DELETE with no declared params still forwards caller args`() {
            val operation = Operation().apply {
                operationId = "delete_thing"
                responses = io.swagger.v3.oas.models.responses.ApiResponses().apply {
                    addApiResponse(
                        "200",
                        io.swagger.v3.oas.models.responses.ApiResponse().description("OK"),
                    )
                }
            }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.DELETE,
                path = "/thing",
                operation = operation,
            )
            server.expect(requestTo(containsString("token=abc")))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("ok", MediaType.TEXT_PLAIN))

            val result = tool.call("""{"token":"abc"}""")
            assertInstanceOf(Tool.Result.Text::class.java, result)
            server.verify()
        }

        @Test
        fun `GET array params forward as repeated query keys`() {
            val operation = Operation().apply { operationId = "list" }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.GET,
                path = "/list",
                operation = operation,
            )
            server.expect(requestTo(allOf(
                containsString("tag=a"),
                containsString("tag=b"),
                containsString("tag=c"),
            )))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            tool.call("""{"tag":["a","b","c"]}""")
            server.verify()
        }

        @Test
        fun `GET path param is consumed and not duplicated as query`() {
            val operation = Operation().apply {
                operationId = "get_thing"
                addParametersItem(
                    Parameter().apply {
                        name = "id"
                        `in` = "path"
                        required = true
                        schema = StringSchema()
                    },
                )
            }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.GET,
                path = "/things/{id}",
                operation = operation,
            )
            server.expect(requestTo("https://api.example.com/things/42?extra=foo"))
                .andRespond(withSuccess("""{"ok":true}""", MediaType.APPLICATION_JSON))

            tool.call("""{"id":"42","extra":"foo"}""")
            server.verify()
        }

        @Test
        fun `POST does not forward undeclared keys as query`() {
            // Permissive forwarding only kicks in for GET/DELETE — POST/PUT/PATCH
            // have a request body and undeclared keys are unsafe to coerce.
            val operation = Operation().apply {
                operationId = "create_thing"
                requestBody = RequestBody().apply {
                    content = io.swagger.v3.oas.models.media.Content().addMediaType(
                        "application/json",
                        io.swagger.v3.oas.models.media.MediaType().schema(
                            io.swagger.v3.oas.models.media.ObjectSchema().apply {
                                properties = mapOf("name" to StringSchema())
                            },
                        ),
                    )
                }
            }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.POST,
                path = "/things",
                operation = operation,
            )
            server.expect(requestTo("https://api.example.com/things"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""{"id":1}""", MediaType.APPLICATION_JSON))

            tool.call("""{"name":"foo"}""")
            server.verify()
        }

        @Test
        fun `null-valued args are not forwarded`() {
            val operation = Operation().apply { operationId = "list" }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.GET,
                path = "/list",
                operation = operation,
            )
            server.expect(requestTo("https://api.example.com/list?keep=yes"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

            tool.call("""{"keep":"yes","drop":null}""")
            server.verify()
        }
    }

    // ======================================================================
    // Empty 200 body produces a useful error
    // (regression: empty Tool.Result.Text caused the model to loop because
    // it saw "" as the result with no signal that something was wrong.)
    // ======================================================================

    @Nested
    inner class EmptyResponseBodyHandling {

        @Test
        fun `empty 200 body returns error not empty text`() {
            // Real-world case: open-meteo returns 200 with empty body when
            // required query params are missing.
            val operation = Operation().apply { operationId = "get_v1_forecast" }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.GET,
                path = "/v1/forecast",
                operation = operation,
                baseUrl = "https://api.open-meteo.com",
            )
            server.expect(requestTo(containsString("https://api.open-meteo.com/v1/forecast")))
                .andRespond(withSuccess("", MediaType.APPLICATION_JSON))

            val result = tool.call("{}")
            val error = assertInstanceOf(Tool.Result.Error::class.java, result)
            assertTrue(
                error.message.contains("Empty response body", ignoreCase = true),
                "got: ${error.message}",
            )
            assertTrue(error.message.contains("/v1/forecast"), "should mention path, got: ${error.message}")
        }

        @Test
        fun `whitespace-only 200 body returns error`() {
            val operation = Operation().apply { operationId = "list" }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.GET,
                path = "/list",
                operation = operation,
            )
            server.expect(requestTo(containsString("/list")))
                .andRespond(withSuccess("   \n\t  \n", MediaType.APPLICATION_JSON))

            val result = tool.call("{}")
            assertInstanceOf(Tool.Result.Error::class.java, result)
        }

        @Test
        fun `non-empty 200 body returns text result`() {
            val operation = Operation().apply { operationId = "list" }
            val (tool, server) = createToolWithMock(
                method = PathItem.HttpMethod.GET,
                path = "/list",
                operation = operation,
            )
            server.expect(requestTo(containsString("/list")))
                .andRespond(withSuccess("""{"ok":true}""", MediaType.APPLICATION_JSON))

            val result = tool.call("{}")
            val text = assertInstanceOf(Tool.Result.Text::class.java, result)
            assertTrue(text.content.contains("ok"))
        }
    }

    /**
     * A query value containing BRACES.
     *
     * `UriComponentsBuilder` reads `{...}` in any component as a URI-template placeholder, so a
     * value like an ArcGIS polygon (`{"rings":[[...]]}`) became an unexpanded variable and the URI
     * could not be constructed at all — "Illegal character in query at index 96". The request never
     * left the process, which reads downstream as a source failure rather than a client defect.
     */
    @Nested
    inner class BracesInQueryValues {

        private fun geometryOp() = Operation().apply {
            operationId = "queryGeometry"
            parameters = listOf(
                Parameter().name("geometry").`in`("query").schema(StringSchema()),
                Parameter().name("f").`in`("query").schema(StringSchema()),
            )
        }

        @Test
        fun `a JSON polygon in a query value is sent, percent-encoded, not rejected`() {
            val (tool, server) = createToolWithMock(PathItem.HttpMethod.GET, "/9/query", geometryOp())

            server.expect(requestTo(containsString("geometry=%7B%22rings%22")))
                .andRespond(withSuccess("""{"features":[]}""", MediaType.APPLICATION_JSON))

            // The real shape an ArcGIS polygon query sends. Escaped by hand rather than built with
            // a mapper so the braces and quotes under test are visible in the source.
            val call = "{\"geometry\": \"{\\\"rings\\\":[[[150.31,-33.73],[150.32,-33.74]]]}\", \"f\": \"json\"}"
            val result = tool.call(call)

            assertInstanceOf(Tool.Result.Text::class.java, result)
            server.verify()
        }

        /**
         * The regression guard for the fix itself: encoding the value must not double-encode it.
         * A `%20` that becomes `%2520` reaches the server as the literal text "%20".
         */
        @Test
        fun `a space is encoded exactly once`() {
            val (tool, server) = createToolWithMock(PathItem.HttpMethod.GET, "/9/query", geometryOp())
            server.expect(requestTo(allOf(containsString("geometry=a%20b"), org.hamcrest.Matchers.not(containsString("%2520")))))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))

            tool.call("""{"geometry": "a b", "f": "json"}""")
            server.verify()
        }

        /** An ampersand in a value must not split into a second parameter. */
        @Test
        fun `a reserved character cannot corrupt the query`() {
            val (tool, server) = createToolWithMock(PathItem.HttpMethod.GET, "/9/query", geometryOp())
            server.expect(requestTo(containsString("geometry=a%26f%3Dpwned")))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))

            tool.call("""{"geometry": "a&f=pwned", "f": "json"}""")
            server.verify()
        }
    }

    // ======================================================================
    // Helpers
    // ======================================================================

    private fun createToolWithMock(
        method: PathItem.HttpMethod,
        path: String,
        operation: Operation,
        baseUrl: String = "https://api.example.com",
    ): Pair<OpenApiOperationTool, MockRestServiceServer> {
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val tool = OpenApiOperationTool(
            baseUrl = baseUrl,
            path = path,
            httpMethod = method,
            operation = operation,
            restClient = builder.build(),
        )
        return tool to server
    }

    private fun materializeFromSpec(spec: OpenAPI): List<Tool> {
        val baseUrl = spec.servers?.firstOrNull()?.url ?: "https://example.com"
        val restClient = RestClient.builder().build()
        val tools = mutableListOf<Tool>()
        spec.paths?.forEach { (path, pathItem) ->
            pathItem.readOperationsMap()?.forEach { (method, operation) ->
                val pathParams = pathItem.parameters ?: emptyList()
                val opParams = operation.parameters ?: emptyList()
                val existingNames = opParams.map { it.name }.toSet()
                operation.parameters = opParams + pathParams.filter { it.name !in existingNames }
                tools.add(
                    OpenApiOperationTool(
                        baseUrl = baseUrl,
                        path = path,
                        httpMethod = method,
                        operation = operation,
                        restClient = restClient,
                    )
                )
            }
        }
        return tools
    }

    private fun findToolFromSpec(spec: OpenAPI, name: String): Tool? =
        materializeFromSpec(spec).find { it.definition.name == name }

    private fun assertIsText(result: Tool.Result, expected: String) {
        assertInstanceOf(Tool.Result.Text::class.java, result)
        assertEquals(expected, (result as Tool.Result.Text).content)
    }

    private fun collectAllLeafTools(tool: Tool): List<Tool> {
        return when (tool) {
            is ProgressiveTool -> {
                val inner = tool.innerTools(
                    org.mockito.Mockito.mock(com.embabel.agent.core.AgentProcess::class.java),
                )
                inner.flatMap { collectAllLeafTools(it) }
            }
            else -> listOf(tool)
        }
    }
}
