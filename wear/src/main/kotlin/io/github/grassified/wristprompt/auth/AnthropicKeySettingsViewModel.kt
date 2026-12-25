package io.github.grassified.wristprompt.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal enum class AnthropicSetupStatus { IDLE, CHECKING, REQUESTING, PHONE_READY, REMOVING, UNAVAILABLE, ERROR }

internal class AnthropicKeySettingsViewModel(
    private val keys: AnthropicKeyRepository,
    private val bridge: AnthropicKeySetupBridge,
) : ViewModel() {
    val state = keys.state
    private val mutableStatus = MutableStateFlow(AnthropicSetupStatus.IDLE)
    val status = mutableStatus.asStateFlow()

    init {
        reload()
        viewModelScope.launch {
            state.collectLatest { snapshot ->
                snapshot.pendingUntil?.let {
                    delay((it - System.currentTimeMillis()).coerceAtLeast(0))
                    keys.load()
                }
            }
        }
    }

    fun reload() = run(AnthropicSetupStatus.CHECKING) {
        keys.load()
        AnthropicSetupStatus.IDLE
    }

    fun request() = run(AnthropicSetupStatus.REQUESTING) {
        if (bridge.request()) AnthropicSetupStatus.PHONE_READY else AnthropicSetupStatus.UNAVAILABLE
    }

    fun remove() = run(AnthropicSetupStatus.REMOVING) {
        keys.remove()
        AnthropicSetupStatus.IDLE
    }

    private fun run(working: AnthropicSetupStatus, operation: suspend () -> AnthropicSetupStatus) {
        if (status.value in setOf(AnthropicSetupStatus.CHECKING, AnthropicSetupStatus.REQUESTING, AnthropicSetupStatus.REMOVING)) return
        mutableStatus.value = working
        viewModelScope.launch {
            mutableStatus.value = try {
                operation()
            } catch (_: TimeoutCancellationException) {
                AnthropicSetupStatus.UNAVAILABLE
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AnthropicSetupStatus.ERROR
            }
        }
    }
}
