package io.github.grassified.wristprompt.favorites

import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.grassified.wristprompt.auth.KeySetupStatus
import io.github.grassified.wristprompt.openai.DebugScenario
import io.github.grassified.wristprompt.openai.DebugScenarios
import io.github.grassified.wristprompt.openai.ScenarioOwner
import io.github.grassified.wristprompt.storage.ModelFavorites
import io.github.grassified.wristprompt.ui.ConnectionActions
import io.github.grassified.wristprompt.ui.WearShellContent
import io.github.grassified.wristprompt.ui.WristPromptTheme

private val Context.favoriteFixtureStore by preferencesDataStore(name = "debug_model_favorites")

/** Explicit synthetic catalog with separate persistent favorites for disposable restart testing. */
class DebugModelFavoritesActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setTurnScreenOn(true)
        val favorites = ModelFavorites(applicationContext.favoriteFixtureStore)
        setContent {
            val owner: ScenarioOwner = viewModel(factory = viewModelFactory {
                initializer { ScenarioOwner(DebugScenarios(DebugScenario.MANY_MODELS, favoriteFixture = true)) }
            })
            val fixture = owner.fixture
            WristPromptTheme {
                WearShellContent(fixture.accounts, fixture.authState, fixture.key, KeySetupStatus.IDLE,
                    false, fixture.vm, ConnectionActions({}, {}, {}, {}, {}, {}), fixture.surface,
                    modelFavorites = favorites)
            }
        }
    }
}
