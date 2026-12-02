package io.github.grassified.wristprompt.openrouter

import io.github.grassified.wristprompt.auth.OpenRouterKeyLease
import io.github.grassified.wristprompt.auth.OpenRouterKeyProtocol
import io.github.grassified.wristprompt.openai.ApiFailure
import io.github.grassified.wristprompt.openai.ApiProblem
import io.github.grassified.wristprompt.openai.ConversationImages
import io.github.grassified.wristprompt.openai.ImageInput
import io.github.grassified.wristprompt.storage.ConversationEntry
import io.github.grassified.wristprompt.storage.ConversationStore
import io.github.grassified.wristprompt.storage.OpenRouterReplayBinding
import io.github.grassified.wristprompt.storage.OpenRouterReplayCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

private const val CHAT_URL = "https://openrouter.ai/api/v1/chat/completions"
private const val REQUEST_LIMIT = 128 * 1024
private const val IMAGE_REQUEST_LIMIT = REQUEST_LIMIT + ImageInput.MAX_ENCODED_IMAGE_BYTES + 128 * ImageInput.MAX_REQUEST_IMAGES
// GPT-4.1 low detail uses 85 tokens per image. Allow additional protocol overhead.
private const val IMAGE_TOKEN_RESERVE = 256
private val JSON = "application/json".toMediaType()

// Explicitly turn off documented defaults that otherwise can modify or process the request.
private val PLUGINS = listOf(
    "armor", "auto-beta-router", "auto-router", "context-compression", "file-parser",
    "fusion", "pareto-router", "response-healing", "web",
)

internal class PreparedOpenRouterText(
    val target: OpenRouterTarget,
    private val payload: ByteArray,
    val beforeDispatch: suspend () -> Unit = {},
) {
    fun body(): RequestBody = object : RequestBody() {
        override fun contentType() = JSON
        override fun contentLength() = payload.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sink.write(payload) }
    }
    override fun toString() = "[redacted]"
}

internal fun prepareOpenRouterText(target: OpenRouterTarget, messages: List<JsonObject>): PreparedOpenRouterText {
    validateTextBudget(target, messages)
    val payload = requestPayload(target, messages)
    if (payload.size > REQUEST_LIMIT) invalidRequest()
    return PreparedOpenRouterText(target, payload)
}

internal suspend fun prepareOpenRouterImages(
    route: OpenRouterTextRoute,
    target: OpenRouterTarget,
    lease: OpenRouterKeyLease,
    database: ConversationStore,
    entry: ConversationEntry,
    images: ConversationImages,
    selected: List<String>,
    userText: String,
    sentArchiveToken: String? = null,
): PreparedOpenRouterText {
    // This pair is documented by OpenRouter's GPT-4.1 provider page and OpenAI's vision guide.
    // The Chat Completions endpoint listing does not attest to per-provider image support.
    if (target.model.id != "openai/gpt-4.1" || target.candidate.provider.slug != "openai" ||
        target.model.inputModalities?.containsAll(listOf("text", "image")) != true ||
        target.model.outputModalities?.contains("text") != true
    ) throw ApiFailure(ApiProblem.IMAGES_UNSUPPORTED, requestNotSent = true)

    route.requireCurrent(target, lease)
    if (!OpenRouterReplayCodec.supports(entry.key) || entry.model != target.model.id ||
        entry.openRouterBinding != OpenRouterReplayBinding(target.candidate.provider.slug) ||
        entry.owner != database.owner(route.ownerIdentity(lease))
    ) throw ApiFailure(ApiProblem.STALE_ACCOUNT, requestNotSent = true)

    val user = try {
        ImageInput.user(userText, selected)
    } catch (_: IllegalArgumentException) { invalidRequest() }
    val input = entry.snapshot.replay + user
    val imageCount = input.sumOf { (it["content"] as? JsonArray)?.size?.minus(1)?.coerceAtLeast(0) ?: 0 }
    if (imageCount == 0) invalidRequest()
    if (imageCount > ImageInput.MAX_REQUEST_IMAGES) imageLimit()
    // Check text and envelope bounds before reading or reserving any image files.
    val textMessages = input.map { message ->
        val content = message["content"] as? JsonArray ?: return@map message
        val text = (content.firstOrNull() as? JsonObject)?.get("text") as? JsonPrimitive ?: invalidRequest()
        JsonObject(message + ("content" to text))
    }
    validateTextBudget(target, textMessages, imageCount)
    if (requestPayload(target, textMessages).size > REQUEST_LIMIT) invalidRequest()

    // The archive verifies canonical replay, ownership, digests, JPEG decoding and order.
    val wire = images.prepare(database, entry, selected, input, sentArchiveToken).map { message ->
        val content = message["content"] as? JsonArray ?: return@map message
        val parts = content.mapIndexed { index, part ->
            if (index == 0) buildJsonObject {
                put("type", "text")
                put("text", part.jsonObject.getValue("text"))
            } else buildJsonObject {
                put("type", "image_url")
                putJsonObject("image_url") {
                    put("url", part.jsonObject.getValue("image_url").jsonPrimitive)
                    put("detail", "low")
                }
            }
        }
        JsonObject(message + ("content" to JsonArray(parts)))
    }
    val payload = requestPayload(target, wire)
    if (payload.size > IMAGE_REQUEST_LIMIT) imageLimit()
    route.requireCurrent(target, lease)
    return PreparedOpenRouterText(target, payload) {
        try {
            database.requireReplayTarget(entry)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { throw ApiFailure(ApiProblem.IMAGE_UNAVAILABLE, requestNotSent = true) }
    }
}

private fun validateTextBudget(target: OpenRouterTarget, messages: List<JsonObject>, imageCount: Int = 0) {
    val model = target.model.id
    val provider = target.candidate
    if (!isConcreteOpenRouterModel(model) || !isBaseOpenRouterProvider(provider.provider.slug) ||
        provider.outputTokens !in 1..OPENROUTER_TEXT_OUTPUT_TOKENS ||
        provider.inputTokens <= 0 || messages.size !in 1..23 || messages.size % 2 != 1
    ) invalidRequest()
    var inputBytes = 0L
    messages.forEachIndexed { index, message ->
        val role = if (index % 2 == 0) "user" else "assistant"
        val content = message["content"] as? JsonPrimitive ?: invalidRequest()
        if (message.keys != setOf("role", "content") || message["role"] != JsonPrimitive(role) ||
            !content.isString || content.content.isBlank() ||
            content.content.length > OPENROUTER_MAX_OUTPUT_CHARS ||
            !Charsets.UTF_8.newEncoder().canEncode(content.content)
        ) invalidRequest()
        inputBytes += content.content.encodeToByteArray().size
    }
    // A conservative app budget with overhead reserve. The server applies the actual tokenizer.
    if (inputBytes + (32L * messages.size) + 256L + IMAGE_TOKEN_RESERVE * imageCount > provider.inputTokens) invalidRequest()
}

private fun requestPayload(target: OpenRouterTarget, messages: List<JsonObject>): ByteArray =
    buildJsonObject {
        put("model", target.model.id)
        put("messages", JsonArray(messages))
        put("stream", true)
        put("max_tokens", target.candidate.outputTokens)
        putJsonObject("provider") {
            putJsonArray("only") { add(JsonPrimitive(target.candidate.provider.slug)) }
            put("allow_fallbacks", false)
            put("require_parameters", true)
            put("data_collection", "deny")
        }
        putJsonArray("plugins") {
            PLUGINS.forEach { id -> add(buildJsonObject { put("id", id); put("enabled", false) }) }
        }
    }.toString().encodeToByteArray()

private fun imageLimit(): Nothing = throw ApiFailure(ApiProblem.IMAGE_LIMIT, requestNotSent = true)
private fun invalidRequest(): Nothing = throw ApiFailure(ApiProblem.INVALID_REQUEST, requestNotSent = true)

internal class OpenRouterTextTransport(builder: OkHttpClient.Builder = OkHttpClient.Builder()) {
    private val client = builder
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .cache(null)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS)
        .build()

    suspend fun stream(
        request: PreparedOpenRouterText,
        lease: OpenRouterKeyLease,
        owner: Job,
        validate: suspend () -> Unit,
        progress: suspend (String) -> Unit,
        onDispatch: suspend () -> Unit = {},
    ): String = coroutineScope {
        if (!OpenRouterKeyProtocol.validKey(lease.key) || lease.generation != request.target.keyGeneration) invalidRequest()
        val call = client.newCall(Request.Builder().url(CHAT_URL)
            .header("Authorization", "Bearer ${lease.key}")
            .header("Accept", "text/event-stream")
            .header("Accept-Encoding", "identity")
            .post(request.body())
            .build())
        val upstream = request.target.candidate.provider
        val adapter = OpenRouterStreamAdapter(request.target.model.id, owner,
            expectedProviders = setOf(upstream.slug, upstream.name), requireSharedBilling = true)
        val task = async(Dispatchers.IO) {
            try {
                request.beforeDispatch()
                validate()
                owner.ensureActive()
                onDispatch()
                owner.ensureActive()
                call.execute().use { response ->
                    if (response.code != 200) {
                        call.cancel()
                        throw ApiFailure(httpProblem(response.code))
                    }
                    val media = response.body.contentType()
                    val encodings = response.headers.values("Content-Encoding")
                    if (media?.type != "text" || media.subtype != "event-stream" ||
                        (encodings.isNotEmpty() && (encodings.size != 1 || !encodings.single().equals("identity", true)))
                    ) {
                        call.cancel()
                        throw ApiFailure(ApiProblem.PROTOCOL)
                    }
                    val source = response.body.byteStream()
                    val buffer = ByteArray(8192)
                    var last = ""
                    var count = source.read(buffer)
                    while (count != -1) {
                        val accepted = adapter.feed(buffer, count = count)
                        val current = adapter.previewText()
                        if (current != last) {
                            validate()
                            progress(current)
                            last = current
                        }
                        if (!accepted) { call.cancel(); break }
                        owner.ensureActive()
                        count = source.read(buffer)
                    }
                    when (val result = adapter.finish(OpenRouterStreamEnd.EOF)) {
                        is OpenRouterStreamResult.Completed -> result.text
                        is OpenRouterStreamResult.Incomplete -> throw ApiFailure(streamProblem(result.problem))
                    }
                }
            } catch (_: InterruptedIOException) {
                currentCoroutineContext().ensureActive()
                throw ApiFailure(ApiProblem.TEMPORARY)
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                throw ApiFailure(ApiProblem.NETWORK)
            }
        }
        try { task.await() } finally { call.cancel() }
    }

    private fun httpProblem(status: Int) = when (status) {
        401 -> ApiProblem.INVALID_API_KEY
        402, 429 -> ApiProblem.API_LIMIT
        403 -> ApiProblem.PERMISSION
        404, 503 -> ApiProblem.NO_MODELS
        408, 502, 504 -> ApiProblem.TEMPORARY
        400, 422 -> ApiProblem.INVALID_REQUEST
        else -> ApiProblem.PROTOCOL
    }

    private fun streamProblem(problem: OpenRouterStreamProblem) = when (problem) {
        OpenRouterStreamProblem.LENGTH, OpenRouterStreamProblem.CONTENT_FILTER,
        OpenRouterStreamProblem.EMPTY_OUTPUT -> ApiProblem.INCOMPLETE
        OpenRouterStreamProblem.PROVIDER_ERROR -> ApiProblem.TEMPORARY
        OpenRouterStreamProblem.INTERRUPTED -> ApiProblem.INTERRUPTED
        else -> ApiProblem.PROTOCOL
    }
}
