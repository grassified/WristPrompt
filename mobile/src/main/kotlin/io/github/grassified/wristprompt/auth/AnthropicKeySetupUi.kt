package io.github.grassified.wristprompt.auth

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AnthropicKeySetupUi(model: PhoneAnthropicKeyViewModel) {
    val stage by model.stage.collectAsStateWithLifecycle()
    val request by model.activeRequest.collectAsStateWithLifecycle()
    Column {
        Text("Anthropic API key · Direct API billing", style = MaterialTheme.typography.titleMedium)
        Text(when (stage) {
            PhoneKeyStage.WAITING -> "Start Anthropic key setup on your watch."
            PhoneKeyStage.READY -> "Only enter a native Anthropic Developer API key. This replaces any saved Anthropic key on the requesting watch."
            PhoneKeyStage.SENDING -> "Transferring to the requesting watch…"
            PhoneKeyStage.RETRY -> "The watch did not confirm storage. Retry the same transfer before it expires."
            PhoneKeyStage.ACKNOWLEDGED -> "Key saved securely on your watch. Anthropic chat is unavailable in this build."
            PhoneKeyStage.EXPIRED -> "Setup expired. Start again from the watch."
            PhoneKeyStage.FORMAT_ERROR -> "Enter 1–1024 visible ASCII characters without spaces."
        })
        val binding = request
        if (binding != null && (stage == PhoneKeyStage.READY || stage == PhoneKeyStage.FORMAT_ERROR)) {
            val entry = remember(binding) { TextFieldState() }
            LifecycleStartEffect(entry) {
                onStopOrDispose { entry.edit { replace(0, length, "") } }
            }
            OutlinedSecureTextField(
                state = entry, label = { Text("Your Anthropic API key") },
                textObfuscationMode = TextObfuscationMode.Hidden,
                inputTransformation = InputTransformation.maxLength(AnthropicKeyProtocol.MAX_KEY_LENGTH),
            )
            Button(onClick = { model.submit(binding, entry.text.toString()) }) { Text("Transfer Anthropic key") }
        }
        if (stage == PhoneKeyStage.RETRY) Button(onClick = model::retryTransfer) { Text("Retry Anthropic transfer") }
    }
}
