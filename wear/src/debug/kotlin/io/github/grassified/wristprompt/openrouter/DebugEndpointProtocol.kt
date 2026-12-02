package io.github.grassified.wristprompt.openrouter

import okhttp3.OkHttpClient

/** Debug-only protocol client. The production API declares bearer authentication. */
internal class DebugEndpointProtocol(builder: OkHttpClient.Builder) : PublicEndpointSource {
    private val http = PublicOpenRouterGet(builder)

    override suspend fun load(candidate: PublicModelCandidate): EndpointDetails = try {
        val url = modelEndpointsUrl(candidate.id)
        EndpointDetails.Loaded(http.read(url) { parseEndpoints(it, candidate) })
    } catch (failure: CatalogReadException) {
        EndpointDetails.Failed(failure.problem)
    }
}
