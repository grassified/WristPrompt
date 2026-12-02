package io.github.grassified.wristprompt.openrouter

import io.github.grassified.wristprompt.auth.OpenRouterKeyLease
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

internal const val OPENROUTER_TEXT_OUTPUT_TOKENS = 1024

internal data class OpenRouterProvider(val slug: String, val name: String)
internal data class OpenRouterProviderCandidate(
    val provider: OpenRouterProvider,
    val outputTokens: Int,
    val inputTokens: Int,
)

internal sealed interface OpenRouterProviders {
    data class Loaded(val providers: List<OpenRouterProviderCandidate>, val endpoints: List<PublicEndpointMetadata>) : OpenRouterProviders
    data class Failed(val problem: CatalogProblem) : OpenRouterProviders
}

internal fun interface OpenRouterProviderDiscovery {
    suspend fun load(model: PublicModelCandidate, lease: OpenRouterKeyLease): OpenRouterProviders
}

internal fun isBaseOpenRouterProvider(slug: String): Boolean = slug.length <= 64 && BASE_PROVIDER.matches(slug)
private val BASE_PROVIDER = Regex("[a-z0-9][a-z0-9-]*")

internal fun isConcreteOpenRouterModel(id: String): Boolean = isPublicModelId(id) &&
    !id.startsWith('~') && !id.substringBefore('/').equals("openrouter", true) && ':' !in id

internal fun modelEndpointsUrl(id: String): HttpUrl {
    if (!isPublicModelId(id)) fail(CatalogProblem.MALFORMED)
    return OPENROUTER_MODELS_URL.newBuilder()
        .addPathSegment(id.substringBefore('/'))
        .addPathSegment(id.substringAfter('/'))
        .addPathSegment("endpoints")
        .build()
}

internal class OpenRouterMetadata(builder: OkHttpClient.Builder = OkHttpClient.Builder()) : OpenRouterProviderDiscovery {
    private val get = PublicOpenRouterGet(builder)
    private val providersUrl = OPENROUTER_MODELS_URL.newBuilder().setPathSegment(2, "providers").build()

    override suspend fun load(model: PublicModelCandidate, lease: OpenRouterKeyLease): OpenRouterProviders =
        withTimeoutOrNull(20_000) {
            try {
                val providers = get.read(providersUrl, lease, ::parseRegistry)
                val endpoints = get.read(modelEndpointsUrl(model.id), lease) { parseEndpoints(it, model) }
                OpenRouterProviders.Loaded(compatibleProviders(model, providers, endpoints), endpoints)
            } catch (error: CatalogReadException) {
                OpenRouterProviders.Failed(error.problem)
            }
        } ?: OpenRouterProviders.Failed(CatalogProblem.TIMEOUT)
}

internal fun parseRegistry(bytes: ByteArray): List<OpenRouterProvider> {
    val data = parseBoundedPublicObject(bytes)["data"] as? JsonArray ?: fail(CatalogProblem.MALFORMED)
    if (data.size > 256) fail(CatalogProblem.TOO_LARGE)
    val providers = data.map { entry ->
        val row = entry as? JsonObject ?: fail(CatalogProblem.MALFORMED)
        val slug = row.requiredText("slug", 64)
        val name = row.optionalText("name", 120) ?: fail(CatalogProblem.MALFORMED)
        if (!isBaseOpenRouterProvider(slug)) fail(CatalogProblem.MALFORMED)
        OpenRouterProvider(slug, name)
    }
    if (providers.map(OpenRouterProvider::slug).toSet().size != providers.size) fail(CatalogProblem.MALFORMED)
    return providers
}

internal fun compatibleProviders(
    model: PublicModelCandidate,
    registry: List<OpenRouterProvider>,
    endpoints: List<PublicEndpointMetadata>,
): List<OpenRouterProviderCandidate> {
    if (!isConcreteOpenRouterModel(model.id) || model.inputModalities?.contains("text") != true ||
        model.outputModalities?.contains("text") != true
    ) return emptyList()
    val names = registry.groupBy(OpenRouterProvider::name)
    return endpoints.mapNotNull { endpoint ->
        // The name joins descriptive records. The selector itself always comes from the registry.
        val provider = names[endpoint.providerName]?.singleOrNull() ?: return@mapNotNull null
        if (endpoint.supportedParameters?.contains("max_tokens") != true) return@mapNotNull null
        val context = endpoint.contextTokens ?: return@mapNotNull null
        val output = minOf(OPENROUTER_TEXT_OUTPUT_TOKENS, endpoint.maxCompletionTokens ?: return@mapNotNull null)
        val input = minOf(context - output, endpoint.maxPromptTokens ?: context)
        if (input <= 0) return@mapNotNull null
        OpenRouterProviderCandidate(provider, output, input)
    }.groupBy { it.provider.slug }.values.map { candidates ->
        OpenRouterProviderCandidate(candidates.first().provider,
            candidates.minOf { it.outputTokens }, candidates.minOf { it.inputTokens })
    }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.provider.name })
}
