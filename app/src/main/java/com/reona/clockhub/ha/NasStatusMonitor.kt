package com.reona.clockhub.ha

import com.reona.clockhub.model.NasStatusState
import com.reona.clockhub.util.PrefsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Periodically pulls NAS CPU usage, CPU temperature, and RAM usage from Home Assistant via
 * `POST /api/template`, reusing the existing HA base URL and long-lived access token.
 *
 * Pauses polling while the panel is in deep sleep and backs off exponentially on network errors.
 */
class NasStatusMonitor(
    private val prefs: PrefsManager,
    private val isDeepSleep: () -> Boolean = { false }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(NasStatusState(enabled = prefs.nasMonitorEnabled))
    val state: StateFlow<NasStatusState> = _state.asStateFlow()

    private var job: Job? = null
    private var lastTemplate: String? = null

    fun start() {
        if (job?.isActive == true) return
        if (!prefs.nasMonitorEnabled) {
            lastTemplate = null
            _state.value = NasStatusState(enabled = false)
            return
        }

        val template = NasStatusParser.buildTemplate(
            NasStatusParser.EntityConfig(
                cpuUseEntity = prefs.nasCpuUseEntity,
                cpuTempEntity = prefs.nasCpuTempEntity,
                ramUseEntity = prefs.nasRamUseEntity
            )
        )
        if (template == null) {
            lastTemplate = null
            _state.value = NasStatusState(
                enabled = true,
                lastError = "请至少填写一个有效的 HA 实体 ID"
            )
            return
        }

        if (template != lastTemplate) {
            lastTemplate = template
            _state.value = NasStatusState(enabled = true)
        } else {
            _state.update { it.copy(enabled = true, lastError = null) }
        }

        job = scope.launch {
            val client = withContext(Dispatchers.IO) {
                HaClient.create(prefs.haBaseUrl, prefs.haToken)
            }
            if (client == null) {
                _state.value = NasStatusState(
                    enabled = true,
                    lastError = "未填写 HA 地址或长期访问令牌"
                )
                return@launch
            }

            runLoop(client, template)
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        if (!prefs.nasMonitorEnabled) {
            lastTemplate = null
            _state.value = NasStatusState(enabled = false)
        }
    }

    fun restart() {
        stop()
        start()
    }

    private suspend fun runLoop(client: HaClient, template: String) {
        var consecutiveFailures = 0
        while (currentCoroutineContext().isActive) {
            if (isDeepSleep()) {
                delay(SLEEP_CHECK_INTERVAL_MS)
                continue
            }

            val result = withContext(Dispatchers.IO) { client.renderTemplate(template) }
            val now = System.currentTimeMillis()
            if (result.ok) {
                val parsed = NasStatusParser.parseResponse(result.message, enabled = true, nowMs = now)
                if (parsed != null && parsed.hasAnyMetric()) {
                    consecutiveFailures = 0
                    _state.value = parsed
                } else {
                    consecutiveFailures++
                    val err = parsed?.lastError ?: "返回数据格式无效"
                    _state.update { it.copy(enabled = true, lastError = err) }
                }
            } else {
                consecutiveFailures++
                _state.update {
                    it.copy(
                        enabled = true,
                        lastError = result.message.ifBlank { "拉取失败" }
                    )
                }
            }

            val nextDelay = backoffDelayMs(consecutiveFailures)
            delay(nextDelay)
        }
    }

    private fun backoffDelayMs(failures: Int): Long = when {
        failures <= 0 -> POLL_INTERVAL_MS
        failures == 1 -> POLL_INTERVAL_MS
        failures == 2 -> 30_000L
        else -> MAX_BACKOFF_MS
    }

    companion object {
        const val POLL_INTERVAL_MS = 15_000L
        private const val SLEEP_CHECK_INTERVAL_MS = 5_000L
        private const val MAX_BACKOFF_MS = 60_000L
    }
}
