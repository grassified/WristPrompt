package io.github.grassified.wristprompt.openrouter

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Public descriptions with no account eligibility or routing selector. */
internal data class PublicEndpointMetadata(
    val providerName: String?,
    val reportedTag: String?,
    val endpointName: String?,
    val modelId: String?,
    val supportedParameters: List<String>?,
    val contextTokens: Int?,
    val maxPromptTokens: Int?,
    val maxCompletionTokens: Int?,
    val quantization: String?,
    val serviceTier: String?,
    val prices: Map<EndpointPrice, String>,
)

internal enum class EndpointPrice(val field: String, val label: String, val unit: String) {
    INPUT("prompt", "Input", "token"),
    OUTPUT("completion", "Output", "token"),
    REQUEST("request", "Request", "request"),
    INPUT_IMAGE("image", "Input image", "image"),
    OUTPUT_IMAGE("image_output", "Output image", "image"),
    IMAGE_TOKEN("image_token", "Image token", "token"),
    AUDIO("audio", "Audio input", "token"),
    AUDIO_OUTPUT("audio_output", "Audio output", "token"),
    CACHE_READ("input_cache_read", "Cache read", "token"),
    CACHE_WRITE("input_cache_write", "Cache write", "token"),
    CACHE_WRITE_HOUR("input_cache_write_1h", "One-hour cache write", "token"),
    AUDIO_CACHE("input_audio_cache", "Audio cache read", "token"),
    REASONING("internal_reasoning", "Internal reasoning", "token"),
    WEB_SEARCH("web_search", "Web search", "search"),
}

internal sealed interface EndpointDetails {
    data object Unavailable : EndpointDetails
    data object Idle : EndpointDetails
    data object Loading : EndpointDetails
    data class Loaded(val rows: List<PublicEndpointMetadata>) : EndpointDetails
    data class Failed(val problem: CatalogProblem) : EndpointDetails
}

internal fun interface PublicEndpointSource {
    suspend fun load(candidate: PublicModelCandidate): EndpointDetails
}

internal fun parseEndpoints(bytes: ByteArray, candidate: PublicModelCandidate): List<PublicEndpointMetadata> {
    val data = parseBoundedPublicObject(bytes).optionalObject("data") ?: fail(CatalogProblem.MALFORMED)
    if (data.requiredText("id", 160) != candidate.id) fail(CatalogProblem.MALFORMED)
    val endpoints = data["endpoints"] as? JsonArray ?: fail(CatalogProblem.MALFORMED)
    if (endpoints.size > 64) fail(CatalogProblem.TOO_LARGE)
    return endpoints.map { element ->
        val row = element as? JsonObject ?: fail(CatalogProblem.MALFORMED)
        val modelId = row.optionalText("model_id", 160)
        if (modelId != null && modelId != candidate.id && modelId != candidate.canonicalSlug) {
            fail(CatalogProblem.MALFORMED)
        }
        val pricing = row.optionalObject("pricing")
        val prices = buildMap {
            for (price in EndpointPrice.entries) {
                val value = pricing?.optionalText(price.field, 48) ?: continue
                if (!decimal.matches(value)) fail(CatalogProblem.MALFORMED)
                put(price, value)
            }
        }
        PublicEndpointMetadata(
            providerName = row.optionalText("provider_name", 120),
            reportedTag = row.optionalText("tag", 160),
            endpointName = row.optionalText("name", 200),
            modelId = modelId,
            supportedParameters = row.labels("supported_parameters", 64),
            contextTokens = row.positiveLimit("context_length"),
            maxPromptTokens = row.positiveLimit("max_prompt_tokens"),
            maxCompletionTokens = row.positiveLimit("max_completion_tokens"),
            quantization = row.optionalText("quantization", 64),
            serviceTier = row.optionalText("service_tier", 64),
            prices = prices,
        )
    }
}

private val decimal = Regex("[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]{1,3})?")
