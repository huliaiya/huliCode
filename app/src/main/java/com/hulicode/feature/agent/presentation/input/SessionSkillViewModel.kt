package com.hulicode.feature.agent.presentation.input

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.R
import com.hulicode.feature.agent.domain.command.SlashCommandRegistry
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.prompt.SessionSkills
import com.hulicode.feature.agent.domain.prompt.SkillEvent
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.presentation.run.AgentRunManager
import com.hulicode.feature.agent.presentation.run.RunContextResolver
import com.hulicode.feature.execution.domain.BackendExecutionContext
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class SessionSkillViewModel @Inject constructor(
    registry: SlashCommandRegistry,
    private val messages: MessageRepository,
    private val persistence: MessagePersistenceUseCase,
    private val resolver: RunContextResolver,
    private val runs: AgentRunManager,
    @ApplicationContext private val context: Context
) : ViewModel() {
    val commands = registry.commands

    fun remove(sessionId: String, messageId: String, name: String) {
        viewModelScope.launch {
            val label = try {
                val removed = withContext(Dispatchers.IO) {
                    val run = resolver.resolve(sessionId) ?: return@withContext false
                    val active = SessionSkills.active(messages.getSkillEvents(sessionId))
                    if (active[name.lowercase()]?.id != messageId) return@withContext false
                    withContext(BackendExecutionContext.bind(run.backend, run.workspace)) {
                        persistence.persist(
                            sessionId, MessageRole.TOOL, "/$name",
                            toolName = SkillEvent.MARKER, isContextExcluded = true
                        )
                        if (!runs.isSessionRunning(sessionId)) runs.estimateRewoundContext(sessionId)
                    }
                    true
                }
                if (removed) R.string.chat_skill_removed else R.string.chat_skill_remove_failed
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                R.string.chat_skill_remove_failed
            }
            Toast.makeText(context, context.getString(label, name), Toast.LENGTH_SHORT).show()
        }
    }
}
