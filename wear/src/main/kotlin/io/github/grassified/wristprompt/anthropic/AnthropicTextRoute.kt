package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.images.*
import io.github.grassified.wristprompt.bridge.SafeDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response

internal const val ANTHROPIC_BILLING_POLICY = 1

/** Identity is significant, including across two discoveries of the same model. No secret in UI state. */
internal class AnthropicTarget(
    val route: RouteSelection,
    val workspace: String,
    val model: NativeModel,
    lease: AnthropicKeyLease,
) {
    private val owner = lease.owner
    private val generation = lease.generation
    val epoch = lease.epoch
    fun matches(lease: AnthropicKeyLease) = lease.epoch === epoch && lease.owner == owner &&
        lease.generation == generation && model.matches(workspace, lease)
    override fun toString() = SafeDiagnostics.REDACTED
}

private val validateJpeg: (LibraryImage, ImageContent) -> Unit = { record, content ->
    AndroidImages.validate(record, content)
}

internal class AnthropicTextRoute private constructor(
    val keys: AnthropicKeyRepository,
    val catalog: AnthropicCatalog,
    val transport: AnthropicTextTransport,
    val validate: (LibraryImage, ImageContent) -> Unit = validateJpeg,
) {
    companion object {
        private const val ENABLED = false

        fun production(keys: AnthropicKeyRepository): AnthropicTextRoute? {
            if (!ENABLED) return null
            return AnthropicTextRoute(keys, AnthropicCatalog.production(keys) ?: return null,
                AnthropicTextTransport.production(keys) ?: return null)
        }

        fun synthetic(keys: AnthropicKeyRepository,
            models: (Request, Call) -> Response,
            messages: (Request, Call) -> Response,
            validate: (LibraryImage, ImageContent) -> Unit = validateJpeg,
        ) = AnthropicTextRoute(keys,
            AnthropicCatalog.synthetic(keys, models), AnthropicTextTransport.synthetic(keys, messages), validate)
    }

    private val mutableTarget = MutableStateFlow<AnthropicTarget?>(null)
    val target = mutableTarget.asStateFlow()

    fun invalidate() { mutableTarget.value = null }

    fun select(selection: RouteSelection, workspace: String, model: NativeModel, lease: AnthropicKeyLease) {
        if (selection.route == InferenceRoute.ANTHROPIC_API_KEY && model.matches(workspace, lease) &&
            keys.leaseEpoch.value === lease.epoch
        ) mutableTarget.value = AnthropicTarget(selection, workspace, model, lease)
    }

    fun current(expected: AnthropicTarget, selection: RouteSelection?) =
        expected === target.value && expected.route == selection && expected.epoch === keys.leaseEpoch.value
}

internal fun AnthropicProblem.guidance() = when (this) {
    AnthropicProblem.CHECK_STORAGE -> "Recheck secure storage on the watch."
    AnthropicProblem.CHECK_KEY -> "Check or replace the Anthropic key."
    AnthropicProblem.CHECK_BILLING -> "Check billing in Claude Console."
    AnthropicProblem.CHECK_ACCESS -> "Check the workspace ID and key permissions."
    AnthropicProblem.CHECK_LIMITS_OR_WAIT -> "Check workspace limits and wait before sending again."
    AnthropicProblem.SERVICE_BUSY -> "Anthropic is busy. Try later."
    AnthropicProblem.CHECK_CONNECTION, AnthropicProblem.INTERRUPTED -> "Check the watch connection."
    AnthropicProblem.CHECK_REQUEST, AnthropicProblem.LIMIT, AnthropicProblem.TRUNCATED -> "Try a shorter request or ask for a shorter answer."
    AnthropicProblem.CANCELLED -> "Response stopped. Charges may still apply."
    AnthropicProblem.MODEL_MISMATCH, AnthropicProblem.UNSUPPORTED -> "Refresh models and choose a compatible text model."
    AnthropicProblem.REFUSED -> "Request declined. Review your message."
    AnthropicProblem.PROVIDER_ERROR, AnthropicProblem.MALFORMED, AnthropicProblem.EMPTY ->
        "Could not verify the reply. Refresh models or try later."
}
