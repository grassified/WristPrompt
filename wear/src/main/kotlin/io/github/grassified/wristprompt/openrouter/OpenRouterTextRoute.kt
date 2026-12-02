package io.github.grassified.wristprompt.openrouter

import io.github.grassified.wristprompt.auth.InferenceRoute
import io.github.grassified.wristprompt.auth.OpenRouterKeyLease
import io.github.grassified.wristprompt.auth.OpenRouterKeyRepository
import io.github.grassified.wristprompt.auth.RouteSelection
import io.github.grassified.wristprompt.auth.RouteSelectionState
import io.github.grassified.wristprompt.openai.ApiFailure
import io.github.grassified.wristprompt.openai.ApiProblem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

internal const val OPENROUTER_POLICY_VERSION = 1
internal const val OPENROUTER_BILLING_POLICY = "openrouter_shared"

internal class OpenRouterTarget(
    val model: PublicModelCandidate,
    val candidate: OpenRouterProviderCandidate,
    val route: RouteSelection,
    val keyGeneration: Long,
    val metadataTime: Long,
)

internal class OpenRouterTextRoute(
    private val routes: StateFlow<RouteSelectionState>,
    private val keys: OpenRouterKeyRepository,
    val transport: OpenRouterTextTransport,
    val inferenceAccepted: Boolean = false,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val keyState = keys.state
    private val mutableTarget = MutableStateFlow<OpenRouterTarget?>(null)
    val target = mutableTarget.asStateFlow()
    private var accepted: Pair<RouteSelection, Long>? = null

    fun select(model: PublicModelCandidate, candidate: OpenRouterProviderCandidate, metadataTime: Long) {
        val route = currentRoute() ?: return
        val key = keyState.value
        val generation = key.generation ?: return
        if (!key.configured || key.storageError) return
        mutableTarget.value = OpenRouterTarget(model, candidate, route, generation, metadataTime)
    }

    fun invalidateSelection() { mutableTarget.value = null }

    fun availableTarget(): OpenRouterTarget? = target.value?.takeIf(::isCurrent)

    fun metadataIsFresh(loadedAt: Long) = now() - loadedAt in 0..300_000L

    fun isCurrent(expected: OpenRouterTarget): Boolean =
        target.value === expected && currentRoute() == expected.route && keyState.value.let {
            it.configured && !it.storageError && it.generation == expected.keyGeneration
        } && metadataIsFresh(expected.metadataTime)

    fun disclosureAccepted(): Boolean = availableTarget()?.let { accepted == (it.route to it.keyGeneration) } == true

    fun acceptDisclosure() {
        availableTarget()?.let { accepted = it.route to it.keyGeneration }
    }

    suspend fun discoveryLease(): OpenRouterKeyLease? {
        val route = currentRoute() ?: return null
        val lease = keys.credential() ?: return null
        return lease.takeIf { currentRoute() == route && keyState.value.generation == lease.generation }
    }

    suspend fun ownerIdentity(): String? {
        val lease = discoveryLease() ?: return null
        return ownerIdentity(lease)
    }

    fun ownerIdentity(lease: OpenRouterKeyLease): String =
        MessageDigest.getInstance("SHA-256")
            .digest("openrouter:api-key:${lease.localIdentity}".encodeToByteArray())
            .joinToString("") { "%02x".format(it) }

    suspend fun lease(expected: OpenRouterTarget): OpenRouterKeyLease {
        if (!inferenceAccepted || !disclosureAccepted() || !isCurrent(expected)) stale()
        val lease = discoveryLease() ?: stale()
        if (lease.generation != expected.keyGeneration || !isCurrent(expected)) stale()
        return lease
    }

    suspend fun requireCurrent(expected: OpenRouterTarget, lease: OpenRouterKeyLease) {
        if (!inferenceAccepted || !disclosureAccepted() || !isCurrent(expected) || !keys.current(lease) || !isCurrent(expected)) stale()
    }

    private fun currentRoute() = routes.value.availableSelection?.takeIf { it.route == InferenceRoute.OPENROUTER_API_KEY }
    private fun stale(): Nothing = throw ApiFailure(ApiProblem.STALE_ACCOUNT, requestNotSent = true)
}
