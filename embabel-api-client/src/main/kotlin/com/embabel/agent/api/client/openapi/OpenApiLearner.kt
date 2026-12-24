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

import com.embabel.agent.api.client.*
import com.embabel.agent.api.client.model.ApiModel
import com.embabel.agent.api.client.model.ApiOperation
import com.embabel.agent.api.client.model.canonicalOpId
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.progressive.ProgressiveTool
import com.embabel.agent.api.tool.progressive.UnfoldingTool
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.security.SecurityScheme
import io.swagger.v3.oas.models.servers.Server
import io.swagger.parser.OpenAPIParser
import io.swagger.v3.parser.core.models.ParseOptions
import org.slf4j.LoggerFactory
import org.springframework.web.client.RestClient
import java.net.http.HttpClient

/**
 * [ApiLearner] that learns APIs from OpenAPI specs.
 *
 * Supports both OpenAPI 3.x and Swagger 2.0 specs (auto-converted).
 *
 * Example:
 * ```kotlin
 * val learner = OpenApiLearner()
 * val learned = learner.inspect("https://petstore3.swagger.io/api/v3/openapi.json")
 *
 * // Check what auth is needed
 * println(learned.authRequirements) // [AuthRequirement.ApiKey(name="api_key", location=HEADER)]
 *
 * // Provide credentials and get a tool
 * val petstore = learned.create(ApiCredentials.ApiKey("my-key"))
 * // petstore is a ProgressiveTool — hand it directly to an agent
 * ```
 */
class OpenApiLearner(
    private val clientProperties: OpenApiClientProperties = OpenApiClientProperties(),
) : ApiLearner {

    override fun learn(source: String): LearnedApi {
        val rawSpec = fetchRawSpec(source)
        val openApi = parseSpec(source, rawSpec)

        val name = deriveApiName(openApi)
        val description = deriveApiDescription(openApi, source)
        val authRequirements = extractAuthRequirements(openApi)
        val spec = LearnedApiSpec.OpenApi(source = source, rawSpec = rawSpec)

        return LearnedApi(
            name = name,
            description = description,
            authRequirements = authRequirements,
            spec = spec,
            factory = { credentials -> buildTool(source, openApi, credentials, clientProperties = clientProperties) },
        )
    }

    companion object {

        private val logger = LoggerFactory.getLogger(OpenApiLearner::class.java)

        /**
         * Fetch the raw spec content from a URL or file path.
         */
        internal fun fetchRawSpec(source: String): String {
            // A Windows absolute path is not a parseable URI: "C:\..." throws
            // URISyntaxException on the backslash, and "C:/..." parses the drive
            // letter as a single-character scheme. Treat both as local files, the
            // same as a scheme-less Unix path.
            val uri = runCatching { java.net.URI(source) }.getOrNull()
            val scheme = uri?.scheme
            if (uri == null || scheme == "file" || scheme == null || scheme.length == 1) {
                // Local file — read directly
                val path = if (scheme == "file") java.nio.file.Path.of(uri) else java.nio.file.Path.of(source)
                return java.nio.file.Files.readString(path)
            }
            /* Shared: a client per fetch held a selector thread until it was collected. */
            val httpClient = SharedHttpClients.redirectFollowing
            val request = java.net.http.HttpRequest.newBuilder()
                .uri(uri)
                .GET()
                .build()
            val response = httpClient.send(request, java.net.http.HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                throw IllegalArgumentException("Failed to fetch spec from $source: HTTP ${response.statusCode()}")
            }
            return response.body()
        }

        /**
         * Parse an OpenAPI spec from raw content. If [rawContent] is provided,
         * parses from the string directly; otherwise fetches from [source].
         *
         * Returns a fully-resolved [OpenAPI] — internal `$ref` nodes are
         * inlined into their referenced schema bodies. This is the form the
         * runtime tool path ([OpenApiOperationTool]) expects: it walks
         * `operation.requestBody.content.schema.properties` directly and
         * needs the full inline structure to build [Tool.InputSchema] and
         * the JSON-string output schema.
         *
         * For ref-preserving consumers (the IR, the data dictionary), use
         * [parseSpecPreservingRefs] — that variant keeps `$ref` nodes intact
         * so downstream can emit named-type references instead of inlining.
         */
        fun parseSpec(source: String, rawContent: String? = null): OpenAPI =
            parseInternal(source, rawContent, resolveFully = true)

        /**
         * Parse an OpenAPI spec while preserving internal `$ref` nodes.
         *
         * The Swagger parser leaves `$ref: "#/components/schemas/Foo"` as a
         * bare node whose `.type` and `.properties` are null, with the
         * original `$ref` string still on the schema. Used by
         * [LearnedApiSpec.OpenApi.toModel] so the IR can emit
         * [com.embabel.agent.api.client.model.ApiSchema.Ref] entries that
         * survive into the [com.embabel.agent.core.DataDictionary] as
         * cross-type links.
         *
         * `components.schemas` is preserved in the resulting [OpenAPI]
         * either way; this variant additionally preserves the ref nodes
         * inside operation request/response bodies and inside other
         * components' property schemas.
         */
        fun parseSpecPreservingRefs(source: String, rawContent: String? = null): OpenAPI =
            parseInternal(source, rawContent, resolveFully = false)

        private fun parseInternal(
            source: String,
            rawContent: String?,
            resolveFully: Boolean,
        ): OpenAPI {
            val parseOptions = ParseOptions().apply {
                isResolve = true
                isResolveFully = resolveFully
                isResolveCombinators = true
            }
            val result = if (rawContent != null) {
                OpenAPIParser().readContents(rawContent, null, parseOptions)
            } else {
                OpenAPIParser().readLocation(source, null, parseOptions)
            }

            if (result.openAPI == null) {
                val errors = result.messages?.joinToString("; ") ?: "Unknown error"
                throw IllegalArgumentException("Failed to parse OpenAPI spec from $source: $errors")
            }

            return result.openAPI
        }

        /**
         * Build an [ApiModel] from a parsed OpenAPI spec.
         *
         * This is the canonical intermediate representation that preserves
         * full schema information. Use it for interface generation, client
         * codegen, or any downstream consumer that needs more than the lossy
         * tool projection.
         */
        fun buildModel(
            source: String,
            openApi: OpenAPI,
            serverVariables: Map<String, String> = emptyMap(),
        ): ApiModel = OpenApiModelBuilder.build(source, openApi, serverVariables)

        /**
         * Build a [ProgressiveTool] from a parsed OpenAPI spec.
         * Called by both the learner and [LearnedApiSpec.OpenApi.toFactory].
         *
         * Internally constructs an [ApiModel] and uses it for grouping and
         * optional tag filtering, then materializes [OpenApiOperationTool]s
         * for HTTP execution.
         *
         * @param tags optional set of OpenAPI tag names to include. When non-null,
         *   only operations tagged with one of these values are exposed as tools.
         *   Tag matching is case-insensitive.
         * @param serverVariables values for the `{name}` variables in the spec's
         *   `servers` URLs, overriding each variable's `default`. This is how one
         *   spec reaches a per-tenant host such as `https://{pageId}.statuspage.io`.
         */
        fun buildTool(
            source: String,
            openApi: OpenAPI,
            credentials: ApiCredentials,
            tags: Set<String>? = null,
            operationIds: Set<String>? = null,
            nameOverride: String? = null,
            clientProperties: OpenApiClientProperties = OpenApiClientProperties(),
            serverVariables: Map<String, String> = emptyMap(),
        ): ProgressiveTool = buildTool(
            source, openApi, credentials, tags, operationIds, nameOverride, clientProperties, serverVariables, httpClient = null,
        )

        /**
         * The same, sending the tools' calls through [httpClient], which the caller owns and closes. It must be built
         * with `Redirect.NEVER`, since [CredentialSafeRedirects] follows redirects over it, one request per hop. Its
         * connect timeout and trusted certificates are its own: [clientProperties] gives only the read timeout, and
         * naming `trustedCertificates` there as well is refused. Null is a shared client.
         */
        fun buildTool(
            source: String,
            openApi: OpenAPI,
            credentials: ApiCredentials,
            tags: Set<String>? = null,
            operationIds: Set<String>? = null,
            nameOverride: String? = null,
            clientProperties: OpenApiClientProperties = OpenApiClientProperties(),
            serverVariables: Map<String, String> = emptyMap(),
            httpClient: HttpClient?,
        ): ProgressiveTool {
            val model = buildModel(source, openApi, serverVariables)
            val tagFiltered = if (tags != null) model.filterByTags(tags) else model
            // operationIds, when set, narrows further. The two filters
            // compose: tags narrow to a coarse subset, operationIds picks
            // exact ops from within. Specifying only operationIds (no
            // tags) lets the user pin a curated micro-surface from the
            // entire spec without the tag intermediate.
            val filtered = if (operationIds != null) tagFiltered.filterByOperationIds(operationIds) else tagFiltered
            if (operationIds != null) {
                // Surface op-ids that didn't match anything — silent drops
                // turn a typo in apis.yml into "tool quietly missing" hours
                // later. Compare against the post-tag-filter model so an
                // op-id that exists but was excluded by a tag also warns.
                val present = tagFiltered.allOperations
                    .flatMap { listOfNotNull(it.operationId, it.name) }
                    .mapTo(mutableSetOf()) { it.canonicalOpId() }
                val missing = operationIds.filter { it.canonicalOpId() !in present }
                if (missing.isNotEmpty()) {
                    logger.warn(
                        "Requested operationIds not found in spec '{}': {}",
                        filtered.name, missing,
                    )
                }
            }

            val restClient = buildRestClient(openApi, credentials, clientProperties, httpClient)
            // Use the model's resource grouping (respects tag filtering)
            val includedNames = filtered.allOperations.map { it.name }.toSet()
            // Pre-computing the curated name set lets `materializeTools`
            // scope the per-source named-types JSON to types reachable
            // from these operations only — uncurated ops' types get
            // dropped from the registry, which for big specs (Sheets,
            // Docs, GitHub) cuts the JSON the LLM has to load by ~95%.
            val allTools = materializeTools(
                openApi,
                source,
                filtered.baseUrl,
                restClient,
                model.allOperations,
                includedNames,
                serverVariables,
            )
            warnUnusedServerVariables(openApi, serverVariables, filtered.name)
            val includedTools = allTools.filterKeys { it in includedNames }

            val toolsByResource = filtered.resources.associate { resource ->
                resource.name to resource.operations.mapNotNull { op ->
                    includedTools[op.name]
                }
            }.filterValues { it.isNotEmpty() }

            logger.info(
                "Learned API '{}' from {}: {} operations in {} resources{}",
                filtered.name, source, includedTools.size, toolsByResource.size,
                if (tags != null) " (filtered from ${allTools.size} total)" else "",
            )

            // The pack/workspace can override the spec-derived name so the
            // gateway namespace matches what the pack author declared in
            // apis.yml (and what their prompt examples reference). Without
            // this, a pack with `name: gh` lands on `gateway.<spec-title>`,
            // the model follows the examples to `gateway.gh.*`, and every
            // call errors out — see issue trail in the assistant repo.
            val toolName = nameOverride?.takeIf { it.isNotBlank() } ?: filtered.name
            return if (toolsByResource.size == 1) {
                UnfoldingTool.of(
                    name = toolName,
                    description = filtered.description,
                    innerTools = toolsByResource.values.single(),
                )
            } else {
                UnfoldingTool.byCategory(
                    name = toolName,
                    description = filtered.description,
                    toolsByCategory = toolsByResource,
                    removeOnInvoke = false,
                )
            }
        }

        private fun buildRestClient(
            openApi: OpenAPI,
            credentials: ApiCredentials,
            clientProperties: OpenApiClientProperties,
            httpClient: HttpClient?,
        ): RestClient {
            /* Redirects are followed by CredentialSafeRedirects, not the JDK client, so the
             * credential applied below never follows a hop to another origin. */
            val credentialQueryParameters = queryCredentialNames(openApi, credentials)
            val requestFactory = if (httpClient == null) {
                CredentialSafeRedirects.overJdkClient(
                    connectTimeout = clientProperties.connectTimeout,
                    readTimeout = clientProperties.readTimeout,
                    credentialQueryParameters = credentialQueryParameters,
                    trustedCertificates = clientProperties.trustedCertificates,
                )
            } else {
                require(clientProperties.trustedCertificates.isNullOrBlank()) {
                    "trustedCertificates does not apply to a client the caller supplies; set its SSLContext when building it"
                }
                CredentialSafeRedirects.overClient(httpClient, clientProperties.readTimeout, credentialQueryParameters)
            }
            val builder = RestClient.builder().requestFactory(requestFactory)
            applyCredentials(builder, openApi, credentials)
            return builder.build()
        }

        /** The query parameters [applyCredentials] puts a credential in, mirroring its choice of scheme. */
        private fun queryCredentialNames(openApi: OpenAPI, credentials: ApiCredentials): Set<String> =
            when (credentials) {
                is ApiCredentials.ApiKey -> listOfNotNull(apiKeyScheme(openApi))
                    .filter { it.`in` == SecurityScheme.In.QUERY }
                    .mapTo(mutableSetOf()) { it.name }
                is ApiCredentials.Multiple -> credentials.credentials
                    .flatMapTo(mutableSetOf()) { queryCredentialNames(openApi, it) }
                else -> emptySet()
            }

        private fun apiKeyScheme(openApi: OpenAPI): SecurityScheme? =
            openApi.components?.securitySchemes?.values
                ?.filterIsInstance<SecurityScheme>()
                ?.find { it.type == SecurityScheme.Type.APIKEY }

        private fun applyCredentials(
            builder: RestClient.Builder,
            openApi: OpenAPI,
            credentials: ApiCredentials,
        ) {
            when (credentials) {
                is ApiCredentials.None -> {}

                is ApiCredentials.Token -> {
                    builder.defaultHeader("Authorization", "Bearer ${credentials.token}")
                }

                is ApiCredentials.ApiKey -> {
                    val apiKeyScheme = apiKeyScheme(openApi)

                    if (apiKeyScheme != null) {
                        when (apiKeyScheme.`in`) {
                            SecurityScheme.In.HEADER ->
                                builder.defaultHeader(apiKeyScheme.name, credentials.value)
                            SecurityScheme.In.QUERY ->
                                builder.requestInterceptor { request, body, execution ->
                                    val uri = request.uri
                                    val separator = if (uri.query != null) "&" else "?"
                                    val newUri = java.net.URI("${uri}${separator}${apiKeyScheme.name}=${credentials.value}")
                                    execution.execute(
                                        object : org.springframework.http.HttpRequest by request {
                                            override fun getURI() = newUri
                                        },
                                        body,
                                    )
                                }
                            SecurityScheme.In.COOKIE ->
                                builder.defaultHeader("Cookie", "${apiKeyScheme.name}=${credentials.value}")
                            else ->
                                builder.defaultHeader(apiKeyScheme.name, credentials.value)
                        }
                    } else {
                        builder.defaultHeader("Authorization", credentials.value)
                    }
                }

                is ApiCredentials.CustomHeaders -> {
                    credentials.headers.forEach { (name, value) ->
                        builder.defaultHeader(name, value)
                    }
                }

                is ApiCredentials.Multiple -> {
                    credentials.credentials.forEach { applyCredentials(builder, openApi, it) }
                }

                is ApiCredentials.OAuth2 -> {
                    builder.defaultHeader("Authorization", "Bearer ${credentials.accessToken}")
                }

                is ApiCredentials.ClientApp -> {
                    // App identity is consumed by the token-exchange flow, not API calls.
                }
            }
        }

        internal fun extractAuthRequirements(openApi: OpenAPI): List<AuthRequirement> {
            val schemes = openApi.components?.securitySchemes ?: return listOf(AuthRequirement.None)

            val requirements = schemes.values.mapNotNull { scheme ->
                when (scheme.type) {
                    SecurityScheme.Type.APIKEY -> AuthRequirement.ApiKey(
                        name = scheme.name,
                        location = when (scheme.`in`) {
                            SecurityScheme.In.HEADER -> ApiKeyLocation.HEADER
                            SecurityScheme.In.QUERY -> ApiKeyLocation.QUERY
                            SecurityScheme.In.COOKIE -> ApiKeyLocation.COOKIE
                            else -> ApiKeyLocation.HEADER
                        },
                    )

                    SecurityScheme.Type.HTTP -> AuthRequirement.Bearer(
                        scheme = scheme.scheme ?: "bearer",
                    )

                    SecurityScheme.Type.OAUTH2 -> {
                        val scopes = scheme.flows?.let { flows ->
                            (flows.authorizationCode?.scopes?.keys
                                ?: flows.clientCredentials?.scopes?.keys
                                ?: flows.implicit?.scopes?.keys
                                ?: emptySet())
                                .toList()
                        } ?: emptyList()
                        AuthRequirement.OAuth2(scopes = scopes)
                    }

                    else -> null
                }
            }

            return requirements.ifEmpty { listOf(AuthRequirement.None) }
        }

        internal fun resolveBaseUrl(
            openApi: OpenAPI,
            source: String,
            serverVariables: Map<String, String> = emptyMap(),
        ): String {
            return resolveServerUrl(openApi.servers, source, serverVariables)
                ?: openApi.paths?.values?.firstNotNullOfOrNull { resolveServerUrl(it.servers, source, serverVariables) }
                ?: sourceAuthority(source)
        }

        /**
         * Resolve a single [Server] list to a usable absolute base URL.
         * Returns null if the list is empty / null / contains only the
         * auto-generated `"/"` placeholder. Relative server URLs are
         * resolved against the spec [source].
         *
         * Used both for spec-level resolution and for OpenAPI 3
         * operation/path-level `servers:` overrides.
         */
        private fun resolveServerUrl(
            servers: List<Server>?,
            source: String,
            serverVariables: Map<String, String>,
        ): String? {
            val server = servers?.firstOrNull() ?: return null
            val raw = server.url?.takeIf { it.isNotBlank() && it != "/" }
                ?.let { expandServerVariables(it, server, serverVariables) }
                ?: return null
            return if (raw.startsWith("http://") || raw.startsWith("https://")) raw
            else sourceAuthority(source) + raw
        }

        /**
         * Substitute each `{name}` in a server URL: the caller's value first, then
         * the variable's `default`. OpenAPI makes `default` required, so a variable
         * with neither is an invalid spec. It is refused here, because the
         * alternative is a request to the literal host `%7Bname%7D`, which fails
         * far from its cause.
         */
        private fun expandServerVariables(url: String, server: Server, values: Map<String, String>): String =
            SERVER_VARIABLE.replace(url) { match ->
                val name = match.groupValues[1]
                val declared = server.variables?.get(name)
                val value = values[name] ?: declared?.default
                    ?: throw IllegalArgumentException(
                        "Server URL '$url' uses variable '{$name}', which has no default and was given no value",
                    )
                val allowed = declared?.enum
                if (!allowed.isNullOrEmpty() && value !in allowed) {
                    logger.warn("Server variable '{}' = '{}' is not one of the spec's values {}", name, value, allowed)
                }
                value
            }

        /** A supplied value that no server URL uses is almost always a misspelt name. */
        private fun warnUnusedServerVariables(openApi: OpenAPI, values: Map<String, String>, apiName: String) {
            if (values.isEmpty()) return
            val serverLists = sequenceOf(openApi.servers) +
                openApi.paths.orEmpty().values.asSequence().flatMap { pathItem ->
                    sequenceOf(pathItem.servers) + pathItem.readOperations().orEmpty().map { it.servers }
                }
            val used = serverLists.filterNotNull().flatten()
                .flatMap { server -> SERVER_VARIABLE.findAll(server.url.orEmpty()).map { it.groupValues[1] } }
                .toSet()
            val unused = values.keys - used
            if (unused.isNotEmpty()) {
                logger.warn("Server variables supplied for '{}' that no server URL uses: {}", apiName, unused.sorted())
            }
        }

        private val SERVER_VARIABLE = Regex("[{]([^{}]+)[}]")

        private fun sourceAuthority(source: String): String {
            // A local spec file (including Windows paths, which don't even parse as
            // URIs) has no authority to resolve a relative server URL against —
            // return "" so the relative URL passes through instead of throwing.
            val u = runCatching { java.net.URI(source) }.getOrNull() ?: return ""
            if (u.scheme == null || u.authority == null) return ""
            return "${u.scheme}://${u.authority}"
        }

        internal fun deriveApiName(openApi: OpenAPI): String {
            val title = openApi.info?.title ?: "api"
            return title
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
        }

        internal fun deriveApiDescription(openApi: OpenAPI, source: String): String {
            return openApi.info?.description
                ?: openApi.info?.title?.let { "API operations for $it" }
                ?: "API operations from $source"
        }

        private fun materializeTools(
            openApi: OpenAPI,
            source: String,
            baseUrl: String,
            restClient: RestClient,
            modeledOperations: List<ApiOperation>,
            curatedOperationNames: Set<String>,
            serverVariables: Map<String, String>,
        ): Map<String, Tool> {
            val tools = mutableMapOf<String, Tool>()
            val modeledByLocation = modeledOperations.associateBy { it.method.name to it.path }
            // Snapshot the named-types registry once so each operation's
            // `$ref` deref / output-schema serialization sees the same
            // map. `components.schemas` is preserved by both
            // `parseSpec` (resolved) and `parseSpecPreservingRefs` (refs
            // intact), so this works in either parse mode.
            @Suppress("UNCHECKED_CAST")
            val componentsSchemas: Map<String, Schema<*>> =
                (openApi.components?.schemas as? Map<String, Schema<*>>) ?: emptyMap()

            // First pass: build the curated Operation set. We need to
            // know the Swagger-level operation objects (not just names)
            // to feed the named-types reachability walk. Done as a
            // single pre-pass to avoid duplicating the path-walk logic.
            val curatedOps = mutableListOf<Operation>()
            val mergedByName = mutableMapOf<String, OperationLocation>()
            openApi.paths?.forEach { (path, pathItem) ->
                // OpenAPI 3 servers precedence: operation > path > spec.
                // The spec-level fallback was already computed by the caller
                // and passed in as `baseUrl`.
                val pathBaseUrl = resolveServerUrl(pathItem.servers, source, serverVariables) ?: baseUrl
                pathItem.readOperationsMap()?.forEach { (method, operation) ->
                    val mergedOperation = operation.apply {
                        val pathParams = pathItem.parameters ?: emptyList()
                        val opParams = parameters ?: emptyList()
                        val existingNames = opParams.map { it.name }.toSet()
                        parameters = opParams + pathParams.filter { it.name !in existingNames }
                    }
                    val opBaseUrl = resolveServerUrl(mergedOperation.servers, source, serverVariables) ?: pathBaseUrl
                    val modeledOperation = modeledByLocation[method.name to path]
                        ?: error("No modeled operation for ${method.name} $path in '$source'")
                    val previous = mergedByName.put(
                        modeledOperation.name,
                        OperationLocation(path, method, mergedOperation, opBaseUrl),
                    )
                    check(previous == null) { "Duplicate callable operation name '${modeledOperation.name}'" }
                    if (modeledOperation.name in curatedOperationNames) curatedOps.add(mergedOperation)
                }
            }

            // Compute the per-source named-types JSON ONCE, scoped to
            // types reachable from curated ops, and share the resulting
            // String by reference across every sibling tool. Each
            // `Tool.Definition.metadata[NAMED_TYPES_KEY]` then points at
            // the same trimmed JSON instead of one independent copy.
            val namedTypesJson = OpenApiOperationTool.namedTypesAsJson(componentsSchemas, curatedOps)

            for ((name, location) in mergedByName) {
                val tool = OpenApiOperationTool(
                    callableName = name,
                    baseUrl = location.baseUrl,
                    path = location.path,
                    httpMethod = location.method,
                    operation = location.operation,
                    restClient = restClient,
                    componentsSchemas = componentsSchemas,
                    namedTypesJson = namedTypesJson,
                )
                check(tools.put(tool.definition.name, tool) == null) {
                    "Duplicate materialized tool name '${tool.definition.name}'"
                }
            }

            return tools
        }

        private data class OperationLocation(
            val path: String,
            val method: PathItem.HttpMethod,
            val operation: Operation,
            val baseUrl: String,
        )
    }
}
