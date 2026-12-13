package com.v2ray.ang.service

import android.app.Service
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.util.AutoPilotPolicy
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.NetworkIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Probes the tunnel while the service runs and keeps AutoPilot's memory of this network current:
 * a probe that answers records the profile that answered, and
 * [AutoPilotPolicy.FAILURE_THRESHOLD] probes that do not earn the service a switch to the next
 * candidate.
 *
 * The probe is a socket of the app itself, so it rides the tunnel in the VPN mode. In the
 * proxy-only and root modes the app's own traffic may bypass the tunnel, and a probe that cannot
 * fail then records successes without ever switching — it can never switch a working tunnel by
 * mistake. A network that is down entirely looks like a dead tunnel the same bounded way: the
 * round cap of [AutoPilotPolicy.MAX_SWITCHES_PER_ROUND] stops the switching and the next success
 * resets the round.
 *
 * The watchdog runs only as a child of the scope its owner, `CoreServiceManager`, stores and
 * cancels on every stop, so no probe loop outlives the service. A switch sets the selection and
 * asks for a restart through `LauncherManager`, the same path a restart from the UI takes; the
 * restart stops this instance and the new start brings its own.
 *
 * The counters a restart must not forget — how many switches this network has taken and when the
 * last one was — live in the network's memory entry, so a dead network cannot cycle through the
 * group once per restart. The consecutive-failure count is this instance's alone: a fresh start
 * re-earns the threshold before it switches.
 */
class AutoPilotWatchdog(
    private val service: Service,
    private val scope: CoroutineScope,
    private val probe: (host: String, port: Int, timeoutMs: Long) -> Long = { host, port, timeoutMs ->
        // socketConnectTime counts its timeout in Int milliseconds; the policy keeps its own in Long.
        SpeedtestManager.socketConnectTime(host, port, timeoutMs.toInt())
    },
    private val now: () -> Long = System::currentTimeMillis,
) {

    private var job: Job? = null

    /** Consecutive failed probes of this instance; see the class note on what outlives a restart. */
    @Volatile
    private var consecutiveFailures = 0

    /** Set while a switch is on its way, so a second probe result cannot start a second one. */
    @Volatile
    private var switching = false

    /** Starts probing unless this watchdog already is; a second call changes nothing. */
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { run() }
    }

    /** Stops probing. Idempotent, and safe to call after the scope was cancelled. */
    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * The upstream network changed under the tunnel: the failures counted against the old network
     * say nothing about the new one, so the count starts over. Called by the reload a handover
     * starts, before the new network carries anything.
     */
    fun onNetworkChanged() {
        consecutiveFailures = 0
        switching = false
    }

    private suspend fun run() {
        // The first probe waits out a tunnel still coming up — an Aether session warms for up to
        // thirty seconds — so a slow start is not read as a dead one.
        delay(AutoPilotPolicy.PROBE_INITIAL_DELAY_MS)
        while (currentCoroutineContext().isActive) {
            tick()
            delay(AutoPilotPolicy.PROBE_INTERVAL_MS)
        }
    }

    /** One probe and whatever its result decides; every early return is a reason not to judge yet. */
    private suspend fun tick() {
        // Both switches off: nothing to learn and nothing to switch. Read on every tick so that
        // turning one on takes effect on the running service, without a restart of its own.
        if (!SettingsManager.isAutoPilotEnabled() && !SettingsManager.isAutoPilotFailoverEnabled()) return

        val guid = MmkvManager.getSelectServer()?.takeIf { it.isNotBlank() } ?: return
        val networkKey = NetworkIdentity.currentKey(service) ?: return
        val target = AutoPilotPolicy.probeTarget(SettingsManager.getDelayTestUrl()) ?: return

        val result = try {
            withContext(Dispatchers.IO) {
                probe(target.host, target.port, AutoPilotPolicy.PROBE_TIMEOUT_MS)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            LogUtil.e(
                AppConfig.TAG,
                "AutoPilot: probe threw phase=probe mode=${service.javaClass.simpleName} guid=$guid host=${target.host}",
                e
            )
            -1L
        }

        val succeeded = result >= 0L
        consecutiveFailures = AutoPilotPolicy.nextFailureCount(consecutiveFailures, succeeded)
        if (succeeded) {
            recordSuccess(networkKey, guid)
        } else if (SettingsManager.isAutoPilotFailoverEnabled()) {
            considerFailover(networkKey, guid)
        }
    }

    /** Remembers that [guid] answered on this network; a write only when the entry changed. */
    private fun recordSuccess(networkKey: String, guid: String) {
        val prev = MmkvManager.decodeNetworkMemory(networkKey)
        val next = AutoPilotPolicy.afterSuccess(prev, guid, now())
        if (next != prev) {
            MmkvManager.encodeNetworkMemory(networkKey, next)
            LogUtil.d(
                AppConfig.TAG,
                "AutoPilot: recorded success phase=memory mode=${service.javaClass.simpleName} guid=$guid network=$networkKey"
            )
        }
    }

    /**
     * Switches to the next candidate when the probes have earned it, under
     * [AutoPilotPolicy.maySwitch] — threshold, cooldown, round cap, no switch already on its way.
     */
    private fun considerFailover(networkKey: String, currentGuid: String) {
        val nowMs = now()
        val entry = MmkvManager.decodeNetworkMemory(networkKey)
        val maySwitch = AutoPilotPolicy.maySwitch(
            consecutiveFailures = consecutiveFailures,
            switches = entry?.switches ?: 0,
            switchedAt = entry?.switchedAt ?: 0L,
            nowMs = nowMs,
            switching = switching,
        )
        if (!maySwitch) {
            // Logged at the threshold alone: a tunnel with no way out would log on every probe.
            if (consecutiveFailures == AutoPilotPolicy.FAILURE_THRESHOLD) {
                LogUtil.w(
                    AppConfig.TAG,
                    "AutoPilot: tunnel not answering phase=failover mode=${service.javaClass.simpleName} " +
                        "guid=$currentGuid network=$networkKey failures=$consecutiveFailures"
                )
            }
            return
        }

        val next = chooseCandidate(currentGuid, entry?.guid)
        if (next == null) {
            if (consecutiveFailures == AutoPilotPolicy.FAILURE_THRESHOLD) {
                LogUtil.w(
                    AppConfig.TAG,
                    "AutoPilot: no candidate phase=failover mode=${service.javaClass.simpleName} " +
                        "guid=$currentGuid network=$networkKey"
                )
            }
            return
        }

        switching = true
        val updated = AutoPilotPolicy.afterSwitch(entry, next, nowMs)
        MmkvManager.encodeNetworkMemory(networkKey, updated)
        MmkvManager.setSelectServer(next)
        LogUtil.i(
            AppConfig.TAG,
            "AutoPilot: switched phase=failover mode=${service.javaClass.simpleName} " +
                "from=$currentGuid to=$next network=$networkKey switches=${updated.switches}"
        )
        try {
            LauncherManager.restartService(service)
        } catch (e: Exception) {
            // The old profile still runs: clear the way for a later attempt, the round's cap
            // already counted this one.
            switching = false
            LogUtil.e(
                AppConfig.TAG,
                "AutoPilot: restart after switch failed phase=failover mode=${service.javaClass.simpleName} to=$next",
                e
            )
        }
    }

    /**
     * The next profile to try: the group the running profile belongs to plus the profile this
     * network remembers when it belongs to another, ordered by [AutoPilotPolicy.orderCandidates]
     * and filtered to profiles a start can actually run.
     */
    private fun chooseCandidate(currentGuid: String, memoryGuid: String?): String? {
        val profile = MmkvManager.decodeServerConfig(currentGuid) ?: return null
        val group = MmkvManager.decodeServerList(profile.subscriptionId)
        val pool = group + listOfNotNull(memoryGuid)
        val delays = pool.associateWith { MmkvManager.decodeServerAffiliationInfo(it)?.testDelayMillis ?: 0L }
        return AutoPilotPolicy
            .orderCandidates(currentGuid, pool, memoryGuid, delays)
            .firstOrNull { candidate ->
                MmkvManager.decodeServerConfig(candidate)?.let { LauncherManager.hasUsableServer(it) } == true
            }
    }
}
