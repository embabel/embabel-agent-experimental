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

import com.embabel.agent.api.client.ApiCall
import com.embabel.agent.api.client.ApiCallError
import com.embabel.agent.api.client.ApiCallInterceptor
import com.embabel.agent.api.tool.Tool
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.media.ArraySchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.parameters.Parameter
import org.slf4j.LoggerFactory
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.util.UriComponentsBuilder
import org.springframework.web.util.UriUtils
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.net.URI

/**
 * A [Tool] that wraps a single OpenAPI operation, executing it via [RestClient].
 *
 * Each instance represents one API operation (e.g., `GET /pets/{petId}`)
 * materialized at runtime from an OpenAPI spec — no code generation needed.
 */
class OpenApiOperationTool(
    internal val baseUrl: String,
    private val path: String,
    private val httpMethod: PathItem.HttpMethod,
    private val operation: Operation,
    private val restClient: RestClient,
    private val objectMapper: ObjectMapper = jacksonObjectMapper(),
    // Map of named OpenAPI component schemas (`#/components/schemas/*`)
    // keyed by name. Used to follow `$ref` nodes when the spec was parsed
    // via OpenApiLearner.parseSpecPreservingRefs (the default for the
    // tool path since v8 of the schema-emission pipeline). Empty when the
    // spec was parsed fully-resolved or has no component schemas — the
    // tool then walks the inline structure as before.
    private val componentsSchemas: Map<String, Schema<*>> = emptyMap(),
    // Pre-serialised per-source named-types JSON, supplied by
    // [OpenApiLearner.materializeTools] so every sibling tool from the
    // same spec shares the same String reference rather than each
    // re-serialising the registry in its constructor — that re-
    // serialisation cost was O(operations × component-graph-size), which
    // for Google's specs meant ~1.8 MB of identical JSON per source
    // sitting in `Tool.Definition.metadata`. With this in place the
    // duplicated copies collapse to one.
    private val namedTypesJson: String? = null,
    /**
     * Cross-cutting hooks around this call. EMPTY BY DEFAULT, and deliberately so.
     *
     * [resolveQueryParams] is permissive: on GET and DELETE it forwards arguments the spec does not
     * declare, because specs in the wild — especially synthesized ones — omit real parameters, and
     * silently dropping them produces an unfiltered request the caller cannot diagnose. A pre-flight
     * interceptor that REJECTS undeclared names is the exact opposite policy. Both are defensible,
     * they cannot both be on, and which one is right depends on how trustworthy the spec is. So the
     * choice belongs to whoever wires the client up, and the default preserves existing behaviour.
     */
    private val interceptors: List<ApiCallInterceptor> = emptyList(),
    private val callableName: String = OpenApiModelBuilder.operationName(httpMethod, path, operation),
) : Tool {

    constructor(
        baseUrl: String,
        path: String,
        httpMethod: PathItem.HttpMethod,
        operation: Operation,
        restClient: RestClient,
        objectMapper: ObjectMapper,
        componentsSchemas: Map<String, Schema<*>>,
        namedTypesJson: String?,
        interceptors: List<ApiCallInterceptor>,
    ) : this(
        baseUrl,
        path,
        httpMethod,
        operation,
        restClient,
        objectMapper,
        componentsSchemas,
        namedTypesJson,
        interceptors,
        OpenApiModelBuilder.operationName(httpMethod, path, operation),
    )

    override val definition: Tool.Definition = Tool.Definition(
        name = callableName,
        description = operationDescription(operation),
        inputSchema = buildInputSchema(operation, componentsSchemas),
    ).let { def ->
        // The HTTP method, so a caller deciding whether a failed call may be sent again can tell a
        // read (GET, HEAD) from a write without parsing the tool's name or description.
        var withMeta = def.withMetadata(HTTP_METHOD_KEY, httpMethod.name)
        extractOutputSchema(operation, componentsSchemas)?.let {
            withMeta = withMeta.withMetadata(OUTPUT_SCHEMA_KEY, it)
        }
        // Per-source named-types JSON pre-computed by `materializeTools`
        // and shared by reference across every sibling tool (one
        // serialisation per spec instead of one per operation). See
        // `[namedTypesJson]` for context.
        namedTypesJson?.let {
            withMeta = withMeta.withMetadata(NAMED_TYPES_KEY, it)
        }
        withMeta
    }

    override fun call(input: String): Tool.Result {
        val started = System.currentTimeMillis()
        var uriForLog: String? = null
        var interceptedCall: ApiCall? = null
        return try {
            @Suppress("UNCHECKED_CAST")
            val params: Map<String, Any?> = if (input.isBlank()) {
                emptyMap()
            } else {
                objectMapper.readValue(input, Map::class.java) as Map<String, Any?>
            }

            val resolvedPath = resolvePath(path, params)
            val queryParams = resolveQueryParams(params)
            val headerParams = resolveHeaderParams(params)
            val body = resolveBody(params)
            refuseUndeclaredBodyProperties(requestBodySchema(), body, "")

            val uri = buildUri(resolvedPath, queryParams)
            uriForLog = uri.toString()

            val call = ApiCall(
                operationName = operation.operationId ?: path,
                httpMethod = httpMethod.name,
                url = uri.toString(),
                suppliedArgumentNames = params.keys,
                declaredParameterNames = declaredParameterNames(),
            )
            // Rejected here means the request is NOT sent: no latency, and no slice of the remote's
            // rate limit spent on a mistake that was provable locally.
            chain()?.beforeCall(call)?.let { rejected ->
                logger.info("Rejected {} {} before dialling out: {}", httpMethod, uri, rejected.message)
                return Tool.Result.error(rejected.message)
            }
            interceptedCall = call

            logger.info(
                "Calling {} {} (baseUrl={}{})", httpMethod, uri, baseUrl,
                if (headerParams.isEmpty()) "" else ", headers=${headerParams.keys}",
            )

            val response = executeRequest(uri, body, headerParams)
            val elapsed = System.currentTimeMillis() - started
            val status = response.statusCode.value()
            logger.info("Completed {} {} -> {} in {}ms", httpMethod, uri, status, "%,d".format(elapsed))
            val responseBody = response.body
            if (responseBody.isNullOrBlank()) {
                // Empty body handling differs by method:
                //  - GET with empty body is degenerate — the model can't act
                //    on nothing. Common cause: a synthesized OpenAPI spec
                //    omits required query params, so they get silently
                //    dropped and the API returns an empty 200. Without an
                //    error, the model retries the same call in a loop.
                //  - DELETE/POST/PUT/PATCH legitimately return 204 No
                //    Content (or 200 with empty body) on success. Return a
                //    non-empty status indicator so the caller knows the
                //    operation succeeded — and so we never produce
                //    Tool.Result.text("") (which downstream wraps in a
                //    TextPart that rejects empty content).
                return if (httpMethod == PathItem.HttpMethod.GET) {
                    Tool.Result.error(
                        "Empty response body from GET $uri (HTTP $status with no content). " +
                            "If this operation requires query parameters, they may not be declared in the OpenAPI spec.",
                    )
                } else {
                    Tool.Result.text("HTTP $status (no response body)")
                }
            }
            Tool.Result.text(responseBody)
        } catch (e: RestClientResponseException) {
            // Keep enough of the body to carry the API's own diagnostic — e.g.
            // Google's `errors[].location`/`reason` naming the bad parameter,
            // which a 200-char cut used to slice off mid-field. Both the log
            // and the LLM-visible tool error get it, so the model can correct.
            val errorBody = e.getResponseBodyAsString(StandardCharsets.UTF_8).take(2000)
            val elapsed = "%,d".format(System.currentTimeMillis() - started)
            // The URL ACTUALLY CALLED, not the template it came from. `$baseUrl$path` reads
            // `/v3/projects/{projectKey}`, which makes a substitution failure and a genuinely bad
            // parameter value look identical — the caller cannot tell whether the placeholder was
            // filled in wrongly or never filled in at all, and neither can the model, which is
            // handed this same string to correct itself from. `uriForLog` is set the moment the URI
            // is built and is what the surrounding info logs already print, so this is consistency
            // rather than new exposure. It falls back to the template only when the URI could not
            // be built at all, where the template is genuinely all there is.
            val called = uriForLog ?: "$baseUrl$path"
            val message = "HTTP ${e.statusCode.value()} from $httpMethod $called after ${elapsed}ms: $errorBody"
            logger.warn(message)
            val improved = improve(interceptedCall, ApiCallError(e.statusCode.value(), message))
            Tool.Result.error(improved.message, e)
        } catch (e: Exception) {
            logger.warn(
                "Error calling {} {} at {} after {}ms: {} ({})",
                httpMethod, uriForLog ?: path, baseUrl,
                "%,d".format(System.currentTimeMillis() - started),
                e.javaClass.simpleName, e.message,
            )
            // A transport failure carries no status; an interceptor can still annotate it, and one
            // that only handles 4xx will pass it straight through.
            // Same reasoning as above: the log line just above already names the resolved URI, so the
            // message the MODEL sees should not disagree with it.
            val improved = improve(
                interceptedCall,
                ApiCallError(null, "Error calling $httpMethod ${uriForLog ?: path} at $baseUrl: ${e.message}"),
            )
            Tool.Result.error(improved.message, e)
        }
    }

    private fun chain(): ApiCallInterceptor? =
        if (interceptors.isEmpty()) null else ApiCallInterceptor.chain(interceptors)

    /**
     * Run [onError] hooks, never letting one break the error it was asked to improve. Returns the
     * original when there is no call context — a failure raised before the [ApiCall] was built has
     * nothing for an interceptor to reason about.
     */
    private fun improve(call: ApiCall?, error: ApiCallError): ApiCallError {
        val c = call ?: return error
        val chain = chain() ?: return error
        return runCatching { chain.onError(c, error) }.getOrElse {
            logger.warn("Interceptor threw while handling an error; using the original: {}", it.message)
            error
        }
    }

    /** Every name the operation declares — path, query, header, and request-body properties. */
    private fun declaredParameterNames(): Set<String> {
        val declared = (operation.parameters ?: emptyList()).map { it.name }.toSet()
        val bodyProps = requestBodySchema()?.properties?.keys.orEmpty()
        return declared + bodyProps
    }

    private fun resolvePath(path: String, params: Map<String, Any?>): String {
        // Returns an ALREADY-ENCODED path, encoding the template and the values SEPARATELY —
        // because only here is it still known which characters came from the caller.
        //
        // Substituting raw and encoding the assembled string afterwards cannot work: `/` is legal
        // in a path, so an encoder run over the finished string leaves a slash IN A VALUE as a
        // separator. `GET /v3/projects/{projectKey}` with `github.com/apache/logging-log4j2`
        // became `/v3/projects/github.com` — truncated at the first slash, the rest silently lost.
        // Pre-encoding the value to `%2F` did not help either, since the same pass then encoded the
        // `%` to `%25`. There was no input that reached the server as `%2F`.
        //
        // So: static stretches get `encodePath` (which preserves the separators they legitimately
        // contain), and each substituted value gets `encodePathSegment` (which does NOT, because a
        // value is one segment and a slash inside it is data). An unfilled placeholder is encoded
        // as the template text it still is, exactly as before.
        val out = StringBuilder()
        var cursor = 0
        PATH_PLACEHOLDER.findAll(path).forEach { match ->
            out.append(UriUtils.encodePath(path.substring(cursor, match.range.first), StandardCharsets.UTF_8))
            val name = match.groupValues[1]
            val value = params[name]
            out.append(
                if (value != null) UriUtils.encodePathSegment(
                    refuseDotSegment(name, refuseOffEnum("path", name, pathText(name, value)).toString()),
                    StandardCharsets.UTF_8,
                )
                else UriUtils.encodePath(match.value, StandardCharsets.UTF_8),
            )
            cursor = match.range.last + 1
        }
        out.append(UriUtils.encodePath(path.substring(cursor), StandardCharsets.UTF_8))
        return out.toString()
    }

    /*
     * One path placeholder holds one value. A list used to reach here as its `toString()`, so a
     * caller that binds a list-shaped argument to a path parameter sent `GET /plans/[plan_std]`
     * (or, batched, `/plans/[a, b, c]`) and read the server's 404 as "no such plan" for every key.
     * A list of exactly one is that one value, which is what such a caller meant; a list of more
     * cannot be one segment, and is refused unsent rather than guessed at.
     */
    private fun pathText(name: String, value: Any): String {
        val items = when (value) {
            is Collection<*> -> value.toList()
            is Array<*> -> value.toList()
            else -> return value.toString()
        }
        val only = items.singleOrNull()
            ?: throw IllegalArgumentException(
                "Path parameter '$name' was given ${items.size} values, and a path segment holds one; the request was not sent",
            )
        return only?.toString()
            ?: throw IllegalArgumentException("Path parameter '$name' was given a null value; the request was not sent")
    }

    /*
     * `encodePathSegment` keeps a value inside its segment, but `.` is unreserved and never
     * encoded, so a value that IS `.` or `..` became a dot segment: `GET /things/{id}` with `..`
     * went out as `GET /things/..`, which a normalizing server or proxy reads as the parent route
     * of the declared host (embabel/me#2418). Refused rather than sent as `%2E%2E`, because servers
     * disagree on what an encoded dot means and some decode before they remove dot segments. For
     * the same reason the value is judged after percent-decoding, so `%2e%2e` and `.%2E` are
     * refused too, as is a value encoded twice for a proxy that decodes twice. A dot anywhere else,
     * as in `v1.2` or `a..b`, makes no dot segment and passes untouched.
     */
    private fun refuseDotSegment(name: String, value: String): String {
        var decoded: String? = value
        for (round in 0..DOT_SEGMENT_DECODE_ROUNDS) {
            if (decoded == "." || decoded == "..") {
                throw IllegalArgumentException(
                    "Path parameter '$name' is '$value', which a server reads as a path step rather than a value; the request was not sent",
                )
            }
            if (decoded == null || '%' !in decoded) break
            // A malformed escape is not a dot; the value is sent encoded, as any other would be.
            decoded = runCatching { UriUtils.decode(decoded, StandardCharsets.UTF_8) }.getOrNull()
        }
        return value
    }

    /**
     * Refuses a path or query value outside the `enum` its parameter declares. A spec that lists
     * the allowed values is stating a limit, and sending another value is a request the spec forbids.
     * A path value is checked as the text it is written into the path as. An array query value passes when it equals a whole enum entry or when each of its items does; an
     * `items.enum` is checked item by item.
     */
    private fun refuseOffEnum(location: String, name: String, value: Any?): Any? {
        if (value == null) return null
        val schema = operation.parameters?.firstOrNull { it.`in` == location && it.name == name }
            ?.schema?.deref(componentsSchemas) ?: return value
        val enum = schema.enum?.takeIf { it.isNotEmpty() }
        val itemEnum = schema.items?.deref(componentsSchemas)?.enum?.takeIf { it.isNotEmpty() }
        val items = (value as? Collection<*>)?.filterNotNull() ?: listOf(value)
        val allowed = (enum == null || enum.any { enumMatches(it, value) } || items.all { v -> enum.any { enumMatches(it, v) } }) &&
            (itemEnum == null || items.all { v -> itemEnum.any { enumMatches(it, v) } })
        if (!allowed) {
            throw IllegalArgumentException(
                "${location.replaceFirstChar { it.uppercase() }} parameter '$name' is '$value', which is not one of ${enum ?: itemEnum}; the request was not sent",
            )
        }
        return value
    }

    /** Compares by value: a null entry matches nothing, numbers numerically, arrays element by element. */
    private fun enumMatches(candidate: Any?, value: Any?): Boolean {
        val entry = if (candidate is JsonNode) objectMapper.treeToValue(candidate, Any::class.java) else candidate
        return when {
            entry == null || value == null -> false
            entry is Collection<*> -> value is Collection<*> && entry.size == value.size &&
                entry.zip(value).all { (e, v) -> enumMatches(e, v) }
            value is Collection<*> -> false
            entry is Number -> entry.toString().toBigDecimalOrNull()
                ?.let { e -> value.toString().toBigDecimalOrNull()?.compareTo(e) == 0 }
                ?: (entry.toString() == value.toString())
            else -> entry.toString() == value.toString()
        }
    }

    private fun requestBodySchema(): Schema<*>? = operation.requestBodyMediaSchema()?.deref(componentsSchemas)

    /**
     * Refuses a body that carries a property where its schema says `additionalProperties: false`,
     * at any depth, or a non-object where such a closed object belongs (or an object where an array
     * of them belongs), since a value of the wrong shape would otherwise skip the closure. Checked on the final body, after
     * the flat and `body`-wrapper forms are merged, because either form can carry an extra property.
     * Open schemas stay permissive.
     */
    private fun refuseUndeclaredBodyProperties(schema: Schema<*>?, value: Any?, at: String) {
        bodyViolation(schema, value, at)?.let { throw IllegalArgumentException("$it; the request was not sent") }
    }

    /** How [value] breaks a closed schema under [schema], or null when it breaks none. */
    // shortcut: closure is enforced on direct object schemas; composed schemas are not validated, so a closed body must not use allOf/oneOf/anyOf.
    private fun bodyViolation(schema: Schema<*>?, value: Any?, at: String): String? {
        val resolved = schema?.deref(componentsSchemas) ?: return null
        if (value == null) return null
        if (listOfNotNull(resolved.allOf, resolved.oneOf, resolved.anyOf).any { it.isNotEmpty() }) return null
        val what = if (at.isEmpty()) "Request body" else "Request body property '$at'"
        val closed = resolved.additionalProperties == false
        return when (value) {
            is Map<*, *> -> if (resolved.items?.deref(componentsSchemas)?.additionalProperties == false) {
                "$what is an object where the operation's schema expects an array"
            } else {
                value.entries.firstNotNullOfOrNull { (key, child) ->
                    val name = if (at.isEmpty()) "$key" else "$at.$key"
                    val declared = resolved.properties?.get(key.toString())
                    when {
                        declared != null -> bodyViolation(declared, child, name)
                        resolved.additionalProperties == false ->
                            "Request body property '$name' is not declared by the operation's schema, which allows no other properties"
                        else -> bodyViolation(resolved.additionalProperties as? Schema<*>, child, name)
                    }
                }
            }
            else -> if (closed) {
                "$what is not an object where the operation's schema expects a closed object"
            } else {
                (value as? Collection<*>)?.withIndex()?.firstNotNullOfOrNull { (i, item) -> bodyViolation(resolved.items, item, "$at[$i]") }
            }
        }
    }

    /**
     * Resolve query parameters from the caller's argument map.
     *
     * Behaviour:
     *  - Declared query params (from the spec) always pass through.
     *  - For GET and DELETE, **undeclared** scalar/array params are also
     *    forwarded as query strings. This is the permissive mode: real APIs
     *    have many query parameters, and OpenAPI specs in the wild — and
     *    especially synthesized specs — frequently omit them. Silently
     *    dropping the LLM's args produces an empty/unfiltered request and
     *    sends the model into a retry loop with no diagnostic. Forwarding
     *    them lets the call succeed; if the server rejects unknown params
     *    that's a real signal the LLM can act on.
     *  - Path params, the reserved `body` key, and request-body properties
     *    (for methods with bodies) are excluded from the query string.
     */
    private fun resolveQueryParams(params: Map<String, Any?>): Map<String, List<String>> {
        val pathParams = pathParameterNames().toSet()
        val headerParams = headerParameterNames()
        val queryParamNames = (operation.parameters ?: emptyList())
            .filter { it.`in` == "query" }
            .map { it.name }
            .toSet()

        val isReadOnly = httpMethod == PathItem.HttpMethod.GET ||
            httpMethod == PathItem.HttpMethod.DELETE
        val bodyPropNames: Set<String> = if (isReadOnly) {
            emptySet()
        } else {
            // Body schema may be a bare `$ref` node when the spec was
            // parsed via [OpenApiLearner.parseSpecPreservingRefs]; deref
            // before reading `.properties` to recover the target type's
            // declared body fields. Without this the request would forward
            // those fields as query params, which most APIs reject.
            requestBodySchema()?.properties?.keys?.toSet().orEmpty()
        }

        return params
            .filter { (k, _) ->
                k != "body" && k !in pathParams && k !in bodyPropNames &&
                    k !in headerParams &&
                    (k in queryParamNames || isReadOnly)
            }
            .filter { it.value != null }
            .mapValues { entry ->
                when (val v = refuseOffEnum("query", entry.key, entry.value)) {
                    is Collection<*> -> v.mapNotNull { it?.toString() }
                    else -> listOf(v.toString())
                }
            }
    }

    private fun pathParameterNames(): List<String> =
        PATH_PLACEHOLDER.findAll(path).map { it.groupValues[1] }.toList()

    /**
     * Names of parameters the spec declares as `in: header`.
     *
     * These must be excluded from the query string. The permissive
     * forwarding rule above (`isReadOnly`) otherwise sweeps every unmatched
     * argument into the query for GET/DELETE, which for a header parameter
     * is always wrong and can be fatal: a header value carrying JSON (a
     * filter object, say) contains `{`, `"` and `,`, and building a URI from
     * it throws `Illegal character in query`, so the call never leaves the
     * process. The API is then unusable through the tool surface even though
     * the spec described it correctly.
     */
    private fun headerParameterNames(): Set<String> =
        (operation.parameters ?: emptyList())
            .filter { it.`in` == "header" }
            .map { it.name }
            .toSet()

    /**
     * Header values for this call, taken from the caller's argument map by
     * the names the spec declares as `in: header`.
     *
     * Unlike query params this is NOT permissive: only declared header
     * parameters are forwarded. An undeclared argument is far more likely to
     * be a query param the spec forgot than a header the caller meant to set,
     * and silently promoting arbitrary arguments to headers risks setting
     * `Authorization` or `Host` from model-supplied input.
     */
    private fun resolveHeaderParams(params: Map<String, Any?>): Map<String, String> {
        val declared = headerParameterNames()
        if (declared.isEmpty()) return emptyMap()
        return params
            .filter { (k, v) -> k in declared && v != null }
            .mapValues { (_, v) ->
                when (v) {
                    is Collection<*> -> v.mapNotNull { it?.toString() }.joinToString(",")
                    else -> v.toString()
                }
            }
    }

    /**
     * Build the request body from the caller's flat argument map.
     *
     * Inputs are accepted in two shapes:
     *   1. **Flat** (preferred — matches the typed surface):
     *      `{owner, repo, title, body, labels}` — body fields appear at
     *      the top level alongside path/query params. The tool gathers
     *      every property the request-body schema declares (minus path/
     *      query names, since those win on collision).
     *   2. **Wrapper** (legacy / non-object body):
     *      `{owner, repo, body: {title, body}}` — body nested under a
     *      reserved `body` key. Used when the request body is non-object
     *      (raw string, array) or when the caller chose to send a wrapper.
     *
     * If both shapes are present (legacy `body: {...}` plus flat fields),
     * the flat fields override matching keys in the wrapper.
     *
     * The flat shape eliminates the body-name-collision bug for ops whose
     * request body has a property named `body` (e.g. GitHub `issues/create`,
     * `issues/create-comment`, `pulls/create`).
     */
    private fun resolveBody(params: Map<String, Any?>): Any? {
        // Same deref reasoning as `resolveQueryParams`: the body schema
        // may arrive as a bare ref under the ref-preserving parse.
        val bodySchema = requestBodySchema() ?: return null

        val bodyProps = bodySchema.properties?.keys?.toSet().orEmpty()
        val isObjectBody = (bodySchema.declaredType() == "object" || bodyProps.isNotEmpty())

        if (!isObjectBody) {
            // Non-object body — use the wrapper key directly.
            return params["body"]
        }

        val pathParams = pathParameterNames().toSet()
        val queryParamNames = (operation.parameters ?: emptyList())
            .filter { it.`in` == "query" }
            .map { it.name }
            .toSet()
        val flat = params.filter { (k, _) ->
            k in bodyProps && k !in pathParams && k !in queryParamNames
        }

        @Suppress("UNCHECKED_CAST")
        val wrapper = params["body"] as? Map<String, Any?>
        return when {
            wrapper != null && flat.isNotEmpty() -> wrapper + flat
            wrapper != null -> wrapper
            flat.isNotEmpty() -> flat
            else -> null
        }
    }

    private fun buildUri(resolvedPath: String, queryParams: Map<String, List<String>>): URI {
        val builder = UriComponentsBuilder
            // `resolvedPath` arrives ALREADY ENCODED from resolvePath, which is the only place that
            // still knows which characters were caller-supplied values rather than separators.
            // Re-encoding it here would turn its `%2F` into `%252F`. The base URL carries no
            // placeholders, so it is encoded on its own for the reason the path once was:
            // `build(true)` below will not encode it, and a base can carry a space or non-ASCII.
            .fromUriString(UriUtils.encodePath(baseUrl.trimEnd('/'), StandardCharsets.UTF_8) + resolvedPath)

        // Values are percent-encoded HERE, one at a time, rather than by a trailing
        // `builder.encode()`. Both make a space safe; only this survives a BRACE.
        // UriComponentsBuilder reads `{...}` in any component as a URI-template
        // placeholder, so a value like `{"rings":[[…]]}` becomes an unexpanded
        // variable and `toUri()` throws "Illegal character in query" — which is
        // what a GeoJSON-ish polygon sent to an ArcGIS `/query` endpoint does.
        // Encoding first turns the braces into %7B/%7D, and `build(true)` is then
        // told the parts are already encoded so nothing re-encodes the `%`.
        // The NAME is encoded for the same reason, and it matters as often: `status[]`, the
        // Rails/PHP spelling of "this parameter is a list", has brackets `build(true)` refuses
        // ("Invalid character '[' for QUERY_PARAM"), so an operation that declared one could not
        // be called at all. A server decodes `status%5B%5D` to `status[]` before it looks at it.
        queryParams.forEach { (key, values) ->
            val name = UriUtils.encodeQueryParam(key, StandardCharsets.UTF_8)
            values.forEach { value ->
                builder.queryParam(name, UriUtils.encodeQueryParam(value, StandardCharsets.UTF_8))
            }
        }

        // Return a java.net.URI, NOT a String: RestClient.uri(String) treats a
        // string as a URI *template* and encodes it AGAIN, turning our %20 into
        // %2520 — the server then decodes to a literal "%20" inside the value
        // (a multi-term GitHub `q` searched as one nonsense token: 422 or a
        // silent zero, embabel/me#459). RestClient.uri(URI) is used verbatim.
        return builder.build(true).toUri()
    }

    private fun executeRequest(
        uri: URI,
        body: Any?,
        headers: Map<String, String> = emptyMap(),
    ): ResponseEntity<String> {
        fun <S : RestClient.RequestHeadersSpec<S>> S.withDeclaredHeaders(): S =
            also { spec -> headers.forEach { (name, value) -> spec.header(name, value) } }

        return when (httpMethod) {
            PathItem.HttpMethod.GET -> restClient.get().uri(uri)
                .withDeclaredHeaders()
                .retrieve().toEntity(ByteArray::class.java).decoded()

            PathItem.HttpMethod.DELETE -> restClient.delete().uri(uri)
                .withDeclaredHeaders()
                .retrieve().toEntity(ByteArray::class.java).decoded()

            PathItem.HttpMethod.POST -> executeWithBody(restClient.post().uri(uri).withDeclaredHeaders(), body)
            PathItem.HttpMethod.PUT -> executeWithBody(restClient.put().uri(uri).withDeclaredHeaders(), body)
            PathItem.HttpMethod.PATCH -> executeWithBody(restClient.patch().uri(uri).withDeclaredHeaders(), body)
            PathItem.HttpMethod.TRACE -> restClient.method(HttpMethod.TRACE).uri(uri)
                .withDeclaredHeaders()
                .retrieve().toEntity(ByteArray::class.java).decoded()

            else -> throw UnsupportedOperationException("HTTP method $httpMethod not supported")
        }
    }

    /*
     * The body decoded in the charset the response declares, or UTF-8 when it declares none.
     * Reading it as a String lets Spring's converter fall back to ISO-8859-1 for a text type with
     * no charset, which is what Google's Drive export sends for text/markdown and text/plain: every
     * non-ASCII character then arrived doubled ('Â·' for '·'). JSON is UTF-8 by definition, and the
     * text formats these APIs return are UTF-8 in practice, so UTF-8 is the honest default.
     */
    private fun ResponseEntity<ByteArray>.decoded(): ResponseEntity<String> {
        val bytes = body ?: return ResponseEntity(null, headers, statusCode)
        val type = headers.contentType
        if (type != null && isBinary(type, bytes)) return ResponseEntity(binaryEnvelope(type, bytes), headers, statusCode)
        return ResponseEntity(String(bytes, type?.charset ?: StandardCharsets.UTF_8), headers, statusCode)
    }

    /*
     * A file an API hands back (a PDF, a Word document, an image) is not text in any charset, and
     * decoding it as one destroys it. It reaches the caller as JSON naming its type and carrying the
     * bytes in base64, so a caller that can convert the file (a document store) gets it intact, and
     * one that cannot reads what it is instead of noise. Past MAX_BINARY_BYTES only the type and size
     * are given, with `tooLarge`, so a very large file is said to be one rather than half-sent.
     */
    private fun binaryEnvelope(type: MediaType, bytes: ByteArray): String =
        objectMapper.writeValueAsString(
            buildMap {
                put("contentType", "${type.type}/${type.subtype}")
                put("bytes", bytes.size)
                if (bytes.size > MAX_BINARY_BYTES) {
                    put("tooLarge", true)
                } else {
                    put("encoding", "base64")
                    put("base64", Base64.getEncoder().encodeToString(bytes))
                }
            },
        )

    /*
     * A file is a type that names one (PDF, Office, images, audio, video, archives), or bytes that
     * are not UTF-8 under any other type. A vendor type whose body is text, such as GitHub's raw
     * file media type, decodes as UTF-8 and stays text.
     */
    private fun isBinary(type: MediaType, bytes: ByteArray): Boolean {
        val main = type.type.lowercase()
        val subtype = type.subtype.lowercase()
        if (main == "text" || subtype == "json" || subtype.endsWith("+json") || subtype == "xml" || subtype.endsWith("+xml")) return false
        if (main in FILE_TYPES || BINARY_SUBTYPES.any { subtype == it || subtype.startsWith(it) }) return true
        return !isUtf8(bytes)
    }

    private fun isUtf8(bytes: ByteArray): Boolean = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes))
        true
    } catch (_: java.nio.charset.CharacterCodingException) {
        false
    }

    private fun executeWithBody(
        spec: RestClient.RequestBodySpec,
        body: Any?,
    ): ResponseEntity<String> {
        if (body != null) {
            if (preferFormUrlEncoded()) {
                spec.contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(toFormBody(body))
            } else {
                spec.contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(body))
            }
        }
        return spec.retrieve().toEntity(ByteArray::class.java).decoded()
    }

    // True when the operation's requestBody declares
    // `application/x-www-form-urlencoded` AND not `application/json`.
    // Conservative on purpose — JSON wins when a spec lists both, so
    // every existing pack keeps its current wire format.
    private fun preferFormUrlEncoded(): Boolean =
        operation.requestBodyMediaType().equals(MediaType.APPLICATION_FORM_URLENCODED_VALUE, ignoreCase = true)

    // Flatten an arbitrary body graph into a `MultiValueMap<String,String>`
    // using Stripe / Rails bracket syntax: `metadata[key]=v`, `items[0][price]=p`.
    // Booleans render `true`/`false`; nulls are dropped (Stripe treats a
    // missing key as "leave unchanged"). Non-map/list scalars at the root
    // are coerced to a single `body=<toString>` pair as a last resort —
    // shouldn't happen for any reasonable form-encoded spec.
    private fun toFormBody(body: Any): MultiValueMap<String, String> {
        val out = LinkedMultiValueMap<String, String>()
        when (body) {
            is Map<*, *> -> body.forEach { (k, v) -> appendFormPair(out, k.toString(), v) }
            is Collection<*> -> body.forEachIndexed { i, v -> appendFormPair(out, "[$i]", v) }
            else -> out.add("body", body.toString())
        }
        return out
    }

    private fun appendFormPair(out: MultiValueMap<String, String>, key: String, value: Any?) {
        when (value) {
            null -> Unit
            is Map<*, *> -> value.forEach { (k, v) -> appendFormPair(out, "$key[${k}]", v) }
            is Collection<*> -> value.forEachIndexed { i, v -> appendFormPair(out, "$key[$i]", v) }
            is Boolean -> out.add(key, value.toString())
            is Number -> out.add(key, value.toString())
            else -> out.add(key, value.toString())
        }
    }

    companion object {

        /** `{name}` in a path template. Compiled once; used to find the names AND to substitute. */
        private val PATH_PLACEHOLDER = Regex("\\{([^}]+)}")

        /* Percent-decodings tried when looking for a dot segment: one per decoding layer a server
         * or a proxy in front of it might apply. */
        private const val DOT_SEGMENT_DECODE_ROUNDS = 3

        /** The largest file returned whole, as base64: 20 MiB, about 27 MiB once encoded. */
        const val MAX_BINARY_BYTES = 20 * 1024 * 1024

        /* Types that are files whatever their bytes look like. */
        private val FILE_TYPES = setOf("image", "audio", "video", "font")
        private val BINARY_SUBTYPES = listOf(
            "pdf", "zip", "gzip", "x-tar", "octet-stream", "msword", "vnd.ms-", "vnd.openxmlformats-officedocument",
            "vnd.oasis.opendocument", "rtf", "epub+zip",
        )

        /**
         * Metadata key for the JSON Schema string describing the tool's
         * response. Populated from the OpenAPI spec's `responses.2xx`
         * content schema when available.
         */
        const val OUTPUT_SCHEMA_KEY: String = "outputSchema"

        /**
         * Metadata key for the operation's HTTP method, upper case as the
         * spec declares it (`GET`, `POST`, ...). Present on every operation
         * tool, so a caller can tell a safe, idempotent read (RFC 9110
         * section 9.2) from a write before it retries a failed call.
         */
        const val HTTP_METHOD_KEY: String = "httpMethod"

        // Metadata key for the per-source named-types JSON Schema map.
        //
        // Value is a JSON string mapping each TypeName to its JSON Schema —
        // one entry per `#/components/schemas/*` in the source spec, with
        // inter-type references kept as JSON Schema $ref pointers (into a
        // `#/$defs/X` namespace) rather than inlined so the graph stays
        // compact. Same string value on every tool from the same source;
        // downstream surface generators (e.g. JavaScriptCodeSurfaceBuilder)
        // read it once and emit one `interface TypeName { ... }` per entry.
        const val NAMED_TYPES_KEY: String = "namedTypes"

        private val logger = LoggerFactory.getLogger(OpenApiOperationTool::class.java)

        // Serialize the named-types registry (`components/schemas`) reachable
        // from [entryPointOperations] into a single JSON object mapping
        // TypeName to JSON Schema, suitable for shipping on
        // `Tool.Definition.metadata[NAMED_TYPES_KEY]`. Refs between named
        // types are preserved as JSON Schema $ref pointers (into a
        // `#/$defs/X` namespace) rather than inlined.
        //
        // Reachability is computed from [entryPointOperations]'s
        // request/response/parameter schemas, following $refs transitively.
        // Types not reachable from a curated operation are dropped — for a
        // pack like Sheets that exposes 9 of 17 operations, this strips
        // hundreds of unreferenced sub-types from the JSON the LLM has to
        // load.
        //
        // Returns `null` when the spec has no component schemas (or when
        // none are reachable from the entry points), so the metadata key
        // is simply absent.
        internal fun namedTypesAsJson(
            componentsSchemas: Map<String, Schema<*>>,
            entryPointOperations: Iterable<Operation>,
        ): String? {
            if (componentsSchemas.isEmpty()) return null
            val reachable = computeReachableTypeNames(componentsSchemas, entryPointOperations)
            if (reachable.isEmpty()) return null
            return try {
                val mapped = reachable.associateWith { name ->
                    schemaToMap(componentsSchemas.getValue(name), componentsSchemas)
                }
                jacksonObjectMapper().writeValueAsString(mapped)
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Walk every schema reachable from [entryPointOperations]'s
         * parameters / request bodies / responses, following `$ref`s
         * transitively into [componentsSchemas]. Returns the set of named
         * types actually used by the curated operation surface — the
         * inverse "everything in the spec" wastes context on schemas no
         * curated method ever returns or accepts.
         */
        private fun computeReachableTypeNames(
            componentsSchemas: Map<String, Schema<*>>,
            entryPointOperations: Iterable<Operation>,
        ): Set<String> {
            val frontier = ArrayDeque<Schema<*>>()
            for (op in entryPointOperations) {
                op.parameters?.forEach { it.schema?.let(frontier::add) }
                op.requestBody?.content?.values?.forEach { it.schema?.let(frontier::add) }
                op.responses?.values?.forEach { resp ->
                    resp.content?.values?.forEach { it.schema?.let(frontier::add) }
                }
            }
            val seen = LinkedHashSet<String>()
            while (frontier.isNotEmpty()) {
                val schema = frontier.removeFirst()
                schema.`$ref`?.let { ref ->
                    val name = extractRefName(ref)
                    if (name != null && seen.add(name)) {
                        componentsSchemas[name]?.let(frontier::add)
                    }
                }
                schema.properties?.values?.forEach(frontier::add)
                (schema as? ArraySchema)?.items?.let(frontier::add)
                if (schema !is ArraySchema) schema.items?.let(frontier::add)
                schema.allOf?.forEach(frontier::add)
                schema.oneOf?.forEach(frontier::add)
                schema.anyOf?.forEach(frontier::add)
                (schema.additionalProperties as? Schema<*>)?.let(frontier::add)
            }
            return seen
        }

        // Extract the JSON Schema of the success response (first 2xx with
        // a JSON content schema) from an OpenAPI operation. Returns the
        // schema as a JSON string, or `null` if unavailable.
        //
        // The result preserves $ref markers (pointing into the
        // `#/$defs/X` namespace) for any property whose original schema
        // was a named-component reference, so downstream code-surface
        // generators can emit one `interface Foo { ... }` block instead
        // of inlining Foo's shape at every call site.
        private fun extractOutputSchema(
            operation: Operation,
            componentsSchemas: Map<String, Schema<*>>,
        ): String? {
            val responses = operation.responses ?: return null
            // Try 200, 201, then any 2xx
            val successResponse = responses["200"]
                ?: responses["201"]
                ?: responses.entries.firstOrNull { it.key.startsWith("2") }?.value
                ?: return null
            val mediaType = successResponse.content
                ?.get("application/json")
                ?: successResponse.content?.values?.firstOrNull()
                ?: return null
            val schema = mediaType.schema ?: return null
            return try {
                jacksonObjectMapper().writeValueAsString(schemaToMap(schema, componentsSchemas))
            } catch (_: Exception) {
                null
            }
        }

        // Convert a Swagger [Schema] to a Map suitable for JSON
        // serialization. Handles object, array, primitive, oneOf/anyOf
        // combinators, and nullable types.
        //
        // When [schema] is a bare $ref node (the spec was parsed via
        // [OpenApiLearner.parseSpecPreservingRefs]), emits a JSON Schema
        // $ref marker pointing into a `#/$defs/TypeName` namespace
        // rather than inlining the referenced shape. Downstream surface
        // generators emit one named interface and reference it from every
        // method that returns the type — what shrinks Sheets/Docs from
        // 200KB+ of inlined types per namespace down to the registry
        // size + a few bytes per signature.
        //
        // The output is consumed by `JavaScriptCodeSurfaceBuilder` /
        // `PythonCodeSurfaceBuilder` to emit typed interfaces; missing
        // fields here become `unknown` in the generated TypeScript.
        private fun schemaToMap(
            schema: Schema<*>,
            componentsSchemas: Map<String, Schema<*>>,
        ): Map<String, Any?> {
            // Bare `$ref`: emit a JSON-Schema reference into the `$defs`
            // namespace. Don't inline the target — the named-types map
            // ships separately and the surface builder splices it in once
            // per namespace.
            schema.`$ref`?.let { ref ->
                val name = extractRefName(ref)
                if (name != null) {
                    return buildMap<String, Any?> {
                        put("\$ref", "#/\$defs/$name")
                        schema.description?.let { put("description", it) }
                    }
                }
                // External ref or malformed — fall through to the inline
                // walk below; without a registry to dereference against,
                // it'll come out as `unknown` rather than crashing.
            }
            return buildMap {
                // Type inference: explicit `type` wins; otherwise infer from
                // structure. A schema with `properties` but no `type` is
                // implicitly object; a schema with `items` is implicitly array.
                val inferredType = schema.declaredType() ?: when {
                    schema is ArraySchema || schema.items != null -> "array"
                    schema.properties != null -> "object"
                    schema.allOf != null || schema.oneOf != null || schema.anyOf != null -> "object"
                    else -> null
                }
                inferredType?.let { put("type", it) }

                schema.description?.let { put("description", it) }
                schema.format?.let { put("format", it) }
                // OpenAPI 3.0 nullable + 3.1 type:["x","null"] both map here.
                if (schema.nullable == true) put("nullable", true)

                if (schema.properties != null) {
                    put(
                        "properties",
                        schema.properties.mapValues { (_, v) -> schemaToMap(v, componentsSchemas) },
                    )
                }
                if (schema.required != null) {
                    put("required", schema.required)
                }
                // Array items — handle both ArraySchema.items (typed) and
                // generic Schema.items (post-resolveFully sometimes lands here).
                val items = (schema as? ArraySchema)?.items ?: schema.items
                if (items != null) {
                    put("items", schemaToMap(items, componentsSchemas))
                }

                // allOf / oneOf / anyOf — emit a union or merged shape.
                // Downstream TS emitter treats these as union types when the
                // shape isn't an object merge.
                schema.allOf?.let { branches ->
                    if (branches.isNotEmpty()) put("allOf", branches.map { schemaToMap(it, componentsSchemas) })
                }
                schema.oneOf?.let { branches ->
                    if (branches.isNotEmpty()) put("oneOf", branches.map { schemaToMap(it, componentsSchemas) })
                }
                schema.anyOf?.let { branches ->
                    if (branches.isNotEmpty()) put("anyOf", branches.map { schemaToMap(it, componentsSchemas) })
                }

                schema.enum?.let { put("enum", it) }
                // Additional properties — `Record<string, T>`-like maps.
                when (val ap = schema.additionalProperties) {
                    is Schema<*> -> put("additionalProperties", schemaToMap(ap, componentsSchemas))
                    is Boolean -> put("additionalProperties", ap)
                    else -> {}
                }
            }
        }

        internal fun operationName(
            httpMethod: PathItem.HttpMethod,
            path: String,
            operation: Operation,
        ): String = OpenApiModelBuilder.operationName(httpMethod, path, operation)

        internal fun operationDescription(operation: Operation): String {
            return listOfNotNull(
                operation.summary,
                operation.description?.takeIf { it != operation.summary },
            ).joinToString(". ").ifBlank { "No description available" }
        }

        internal fun buildInputSchema(
            operation: Operation,
            componentsSchemas: Map<String, Schema<*>>,
        ): Tool.InputSchema {
            val parameters = mutableListOf<Tool.Parameter>()

            // Path and query parameters
            operation.parameters?.forEach { param ->
                parameters.add(mapParameter(param, componentsSchemas))
            }
            val pathQueryNames = parameters.map { it.name }.toSet()

            // Request body — INLINE the body's properties at the top level
            // so the typed surface presents a flat callable shape:
            //   issuesCreate({owner, repo, title, body, labels})
            // not the legacy nested wrapper:
            //   issuesCreate({owner, repo, body: {title, body, labels}})
            // The wrapper form created a name-collision footgun (a request
            // body containing a property named `body` — every GitHub
            // `issues/create`, `issues/create-comment`, `pulls/create` — got
            // reduced to a string by the LLM and rejected with HTTP 422).
            //
            // Body schema may itself be a $ref node when the spec was
            // parsed via `parseSpecPreservingRefs`; deref so the property
            // expansion below still finds the referenced shape's fields.
            operation.requestBodyMediaSchema()?.let { rawSchema ->
                val schema = rawSchema.deref(componentsSchemas)
                val bodyRequiredOverall = operation.requestBody?.required ?: false
                @Suppress("UNCHECKED_CAST")
                val properties = schema.properties as? Map<String, Schema<*>>
                if (!properties.isNullOrEmpty()) {
                    val bodyRequired = (schema.required as? List<*>)?.map { it.toString() }?.toSet().orEmpty()
                    for ((propName, propSchema) in properties) {
                        if (propName in pathQueryNames) continue // path/query wins on collision
                        parameters.add(
                            mapSchemaToParameter(
                                name = propName,
                                schema = propSchema,
                                description = propSchema.description ?: propName,
                                required = bodyRequiredOverall && propName in bodyRequired,
                                componentsSchemas = componentsSchemas,
                            ),
                        )
                    }
                } else {
                    // Non-object body (raw string, array, etc.) — keep the
                    // legacy `body` wrapper since there's nothing to flatten.
                    parameters.add(
                        mapSchemaToParameter(
                            name = "body",
                            schema = schema,
                            description = "Request body",
                            required = true,
                            componentsSchemas = componentsSchemas,
                        ),
                    )
                }
            }

            return Tool.InputSchema.of(*parameters.toTypedArray())
        }

        private fun mapParameter(
            param: Parameter,
            componentsSchemas: Map<String, Schema<*>>,
        ): Tool.Parameter {
            // Param schemas are typically primitive but specs in the wild
            // sometimes ref out to a named primitive alias (e.g.
            // `#/components/schemas/PetStatus` for an enum). Deref so the
            // type/enum extraction below sees the underlying shape.
            val schema = param.schema?.deref(componentsSchemas)
            val type = mapSchemaType(schema)
            val itemType = if (type == Tool.ParameterType.ARRAY && schema != null) {
                // Not gated on ArraySchema: an OpenAPI 3.1 array is a plain JSON schema with `items`.
                schema.items?.deref(componentsSchemas)?.let { mapSchemaType(it) } ?: Tool.ParameterType.STRING
            } else null
            return Tool.Parameter(
                name = param.name,
                type = type,
                description = param.description ?: param.name,
                required = param.required ?: (param.`in` == "path"),
                // OpenAPI 3.1 nullable enums commonly include explicit null
                // (the GitHub spec uses this for state filters). Drop nulls
                // rather than NPE on `.toString()`. Same fix as
                // `OpenApiModelBuilder.convertSchema`.
                enumValues = schema?.enum?.mapNotNull { it?.toString() },
                itemType = itemType,
            )
        }

        private fun mapSchemaToParameter(
            name: String,
            schema: Schema<*>,
            description: String,
            required: Boolean,
            componentsSchemas: Map<String, Schema<*>>,
        ): Tool.Parameter {
            // Deref the property schema so a bare $ref node (under the
            // ref-preserving parse) resolves to its target shape before we
            // read `.type`, `.properties`, etc. Without this, every $ref-
            // typed body field would land here as STRING (the fallback in
            // `mapSchemaType` for unknown type), losing structure.
            val derefed = schema.deref(componentsSchemas)
            val type = mapSchemaType(derefed)

            val properties = if (type == Tool.ParameterType.OBJECT && derefed.properties != null) {
                val requiredProps = derefed.required?.toSet() ?: emptySet()
                derefed.properties.map { (propName, propSchema) ->
                    mapSchemaToParameter(
                        name = propName,
                        schema = propSchema,
                        description = propSchema.description ?: propName,
                        required = propName in requiredProps,
                        componentsSchemas = componentsSchemas,
                    )
                }
            } else null

            val itemType = if (type == Tool.ParameterType.ARRAY) {
                // Not gated on ArraySchema: an OpenAPI 3.1 array is a plain JSON schema with `items`.
                // An array with no `items` (e.g. a Swagger 2.0 conversion) falls back to strings.
                derefed.items?.deref(componentsSchemas)?.let { mapSchemaType(it) } ?: Tool.ParameterType.STRING
            } else null

            return Tool.Parameter(
                name = name,
                type = type,
                description = derefed.description ?: description,
                required = required,
                enumValues = derefed.enum?.mapNotNull { it?.toString() },
                properties = properties,
                itemType = itemType,
            )
        }

        private fun mapSchemaType(schema: Schema<*>?): Tool.ParameterType {
            return when (schema?.declaredType()) {
                "string" -> Tool.ParameterType.STRING
                "integer" -> Tool.ParameterType.INTEGER
                "number" -> Tool.ParameterType.NUMBER
                "boolean" -> Tool.ParameterType.BOOLEAN
                "array" -> Tool.ParameterType.ARRAY
                "object" -> Tool.ParameterType.OBJECT
                else -> Tool.ParameterType.STRING
            }
        }
    }
}

/**
 * The content type the request body is sent as: JSON when the operation declares it, else form
 * encoding when declared, else the first listed. Its schema is the one the body is built and checked against.
 */
internal fun Operation.requestBodyMediaType(): String? = requestBody?.content?.keys?.let { keys ->
    listOf(MediaType.APPLICATION_JSON_VALUE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
        .firstNotNullOfOrNull { type -> keys.firstOrNull { it.equals(type, ignoreCase = true) } }
        ?: keys.firstOrNull()
}

/**
 * The schema's JSON type under either OpenAPI version. A 3.0 document sets `type`; a 3.1 document
 * is parsed into `types`, a set that may also carry "null" for a nullable value, and leaves `type`
 * unset. Reading `type` alone typed every parameter of a 3.1 document as a string, so an integer
 * id and a nested object were both sent as strings.
 */
internal fun Schema<*>.declaredType(): String? = type ?: types?.firstOrNull { it != "null" }

internal fun Operation.requestBodyMediaSchema(): Schema<*>? = requestBodyMediaType()?.let { requestBody.content[it]?.schema }

/**
 * Follow a chain of `$ref`s against [componentsSchemas] to the schema it
 * names. Returns the last schema reached if a `$ref` is missing from the
 * registry or the chain loops back on itself. Used wherever the runtime walks properties or types and
 * expects a populated schema, not a bare reference (e.g. building the
 * request body, mapping property types into [Tool.Parameter]s).
 *
 * File-scoped so both the runtime instance methods and the
 * companion-object schema helpers can call it without re-importing.
 */
internal fun Schema<*>.deref(
    componentsSchemas: Map<String, Schema<*>>,
): Schema<*> {
    var schema = this
    val seen = mutableSetOf<String>()
    while (true) {
        val name = schema.`$ref`?.let(::extractRefName) ?: return schema
        if (!seen.add(name)) return schema
        schema = componentsSchemas[name] ?: return schema
    }
}

internal fun extractRefName(ref: String): String? {
    val prefix = "#/components/schemas/"
    return if (ref.startsWith(prefix)) ref.removePrefix(prefix).takeIf { it.isNotBlank() } else null
}
