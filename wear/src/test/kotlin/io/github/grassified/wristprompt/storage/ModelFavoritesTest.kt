package io.github.grassified.wristprompt.storage

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.grassified.wristprompt.auth.InferenceRoute
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelFavoritesTest {
    @get:Rule val temporary = TemporaryFolder()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private fun repository() = ModelFavorites(PreferenceDataStoreFactory.create(scope = scope) {
        File(temporary.root, "favorites.preferences_pb")
    })
    private val plan = HistoryScope("owner-a", InferenceRoute.CHATGPT_PLAN)

    @After fun close() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    @Test fun persistsAcrossRecreationAndSupportsRemoval() = runBlocking {
        val first = repository()
        first.set(plan, "shared/model", true)
        first.set(plan, "second", true)
        scope.coroutineContext.job.cancelAndJoin()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val restored = repository()
        assertEquals(setOf("shared/model", "second"), restored.models(plan).first())
        restored.set(plan, "shared/model", false)
        assertEquals(setOf("second"), restored.models(plan).first())
    }

    @Test fun isolatesEveryRouteAndOwnerAndConcurrentUpdates() = runBlocking {
        val repository = repository()
        val others = listOf(plan.copy(owner = "owner-b"), plan.copy(route = InferenceRoute.OPENAI_API_KEY),
            plan.copy(route = InferenceRoute.OPENROUTER_API_KEY))
        coroutineScope {
            (1..20).map { id -> async { repository.set(plan, "model-$id", true) } }.awaitAll()
        }
        assertEquals(20, repository.models(plan).first().size)
        for (other in others) {
            assertTrue(repository.models(other).first().isEmpty())
            repository.set(other, "model-1", true)
            assertEquals(setOf("model-1"), repository.models(other).first())
        }
        repository.set(plan, "model-1", false)
        for (other in others) assertEquals(setOf("model-1"), repository.models(other).first())
    }
}
