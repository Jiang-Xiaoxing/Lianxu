package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

internal enum class PluginRunMode { UI, TOOL, CONTEXT, SCHEDULE }

internal interface PluginLlmCredentialProvider {
    suspend fun resolve(pluginId: String): Result<ModelCredential>
    fun isCurrent(pluginId: String, stamp: String): Boolean
}

internal class VaultPluginLlmCredentialProvider(
    private val vault: ModelVault,
    private val registry: PluginRegistry,
) : PluginLlmCredentialProvider {
    private val access = ModelAccess(vault)

    override suspend fun resolve(pluginId: String): Result<ModelCredential> = withContext(Dispatchers.IO) {
        val overrideResult = AppMutationGate.read {
            val override = registry.llmModelOverride(pluginId) ?: return@read null
            val cfg = vault.list().firstOrNull { it.id == override.modelId }
                ?: return@read Result.failure(IllegalStateException("plugin_model_missing"))
            val liveStamp = vault.recordStamp(cfg.id)
            if (liveStamp.isEmpty() || liveStamp != override.recordStamp) {
                return@read Result.failure(IllegalStateException("plugin_model_changed"))
            }
            val key = vault.secret(cfg.id)
            if (key.isBlank()) return@read Result.failure(IllegalStateException("plugin_model_missing"))
            Diagnostics.registerSecret(key)
            Result.success(ModelCredential(cfg, key, "override:${cfg.id}:$liveStamp"))
        }
        if (overrideResult != null) return@withContext overrideResult
        // Default chain strictly reuses review -> memory -> chat without holding nested read locks.
        val cred = access.reviewCredential()
            ?: return@withContext Result.failure(IllegalStateException("plugin_model_unconfigured"))
        Diagnostics.registerSecret(cred.key)
        Result.success(cred)
    }

    override fun isCurrent(pluginId: String, stamp: String): Boolean = AppMutationGate.read {
        if (stamp.startsWith("override:")) {
            val override = registry.llmModelOverride(pluginId) ?: return@read false
            val liveStamp = vault.recordStamp(override.modelId)
            liveStamp.isNotEmpty() && liveStamp == override.recordStamp &&
                stamp == "override:${override.modelId}:$liveStamp"
        } else {
            if (registry.llmModelOverride(pluginId) != null) return@read false
            access.reviewCurrent(stamp)
        }
    }
}

/** Isolated, non-chat-pool, zero-retry, quota-gated LLM proxy for plugins. */
internal class PluginLlmProxy(
    private val registry: PluginRegistry,
    private val credentials: PluginLlmCredentialProvider,
    private val client: TextChatClient = HttpsTextChatClient(executor = isolatedPool, timeoutMillis = PER_CALL_TIMEOUT_MS),
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    companion object {
        const val MAX_INPUT_CHARS = 8_000
        const val MAX_OUTPUT_TOKENS = 1_000
        const val PER_CALL_TIMEOUT_MS = 60_000
        const val TOTAL_TIMEOUT_MS = 90_000L
        const val DEFAULT_DAILY_QUOTA = PluginRegistry.DEFAULT_DAILY_LLM_QUOTA
        /** Shared per-(plugin, role, date) ceiling when invoked from visible UI mode; never unbounded. */
        const val UI_DAILY_TOTAL_QUOTA = 6

        private val isolatedPool = Executors.newSingleThreadExecutor { r ->
            Thread(r, "lx-plugin-llm").apply { isDaemon = true }
        }
    }

    data class CompletionResult(val ok: Boolean, val text: String = "", val error: String = "")

    private fun localDateToday(): String =
        Instant.ofEpochMilli(clock()).atZone(zone()).toLocalDate().toString()

    suspend fun complete(
        plugin: InstalledPlugin,
        roleId: String?,
        mode: PluginRunMode,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 512,
        scheduleContext: Pair<String, String>? = null,
        guard: () -> Boolean,
    ): CompletionResult = withContext(Dispatchers.IO) {
        if (!plugin.approvedPermissions.llm) {
            return@withContext CompletionResult(false, error = "llm_permission_denied")
        }
        if (mode == PluginRunMode.CONTEXT) {
            return@withContext CompletionResult(false, error = "llm_forbidden_in_context")
        }
        if (roleId.isNullOrBlank()) {
            return@withContext CompletionResult(false, error = "role_required")
        }
        if (!guard()) {
            return@withContext CompletionResult(false, error = "plugin_revoked")
        }
        val sys = systemPrompt.trim()
        val usr = userPrompt.trim()
        if (usr.isEmpty()) {
            return@withContext CompletionResult(false, error = "invalid_prompt")
        }
        if (sys.length + usr.length > MAX_INPUT_CHARS) {
            return@withContext CompletionResult(false, error = "prompt_too_large")
        }
        val cappedOutput = maxTokens.coerceIn(1, MAX_OUTPUT_TOKENS)

        // Resolve and verify local credentials BEFORE reserving quota so misconfigured/changed models never burn daily slots.
        val cred = credentials.resolve(plugin.id).getOrElse { err ->
            val code = when (err.message) {
                "plugin_model_missing" -> "model_missing"
                "plugin_model_changed" -> "model_changed"
                "plugin_model_unconfigured" -> "model_unconfigured"
                else -> "model_unavailable"
            }
            return@withContext CompletionResult(false, error = code)
        }
        Diagnostics.registerSecret(cred.key)

        if (!guard() || !credentials.isCurrent(plugin.id, cred.stamp)) {
            return@withContext CompletionResult(false, error = "plugin_revoked")
        }
        val maxPerDay = if (mode == PluginRunMode.UI) UI_DAILY_TOTAL_QUOTA else DEFAULT_DAILY_QUOTA
        val today = localDateToday()
        val reserved = if (mode == PluginRunMode.SCHEDULE && scheduleContext != null) {
            registry.tryReserveLlmQuotaAndMarkScheduleDispatched(
                pluginId = plugin.id,
                roleId = roleId,
                localDate = today,
                maxPerDay = maxPerDay,
                scheduleId = scheduleContext.first,
                targetDate = scheduleContext.second,
                updatedAt = clock(),
            )
        } else {
            registry.tryReserveLlmQuota(plugin.id, roleId, today, maxPerDay)
        }
        if (!reserved) {
            return@withContext CompletionResult(false, error = "daily_quota_exceeded")
        }

        val messages = buildList {
            if (sys.isNotEmpty()) add(WireMessage("system", sys))
            add(WireMessage("user", usr))
        }
        val request = TextChatRequest(
            messages = messages,
            outputLimit = cappedOutput,
            timeoutMillis = PER_CALL_TIMEOUT_MS,
            tools = emptyList(),
            omitPayloadLogs = true,
        )
        if (!guard() || !credentials.isCurrent(plugin.id, cred.stamp)) {
            return@withContext CompletionResult(false, error = "plugin_revoked")
        }

        try {
            val outcome = withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
                client.complete(cred.config, cred.key, request)
            } ?: return@withContext CompletionResult(false, error = "unknown_outcome")

            if (!guard() || !credentials.isCurrent(plugin.id, cred.stamp)) {
                return@withContext CompletionResult(false, error = "plugin_revoked")
            }
            when (outcome) {
                is TextChatResult.Success -> {
                    val safeText = Diagnostics.redact(outcome.text, listOf(cred.key))
                    CompletionResult(true, text = safeText)
                }
                is TextChatResult.Failure -> {
                    val code = when (outcome.reason) {
                        ChatFailure.TIMEOUT, ChatFailure.NETWORK, ChatFailure.INTERRUPTED -> "unknown_outcome"
                        else -> "llm_failed"
                    }
                    CompletionResult(false, error = code)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Never auto-retry after dispatch; mask any secret echo.
            CompletionResult(false, error = "unknown_outcome")
        }
    }
}
