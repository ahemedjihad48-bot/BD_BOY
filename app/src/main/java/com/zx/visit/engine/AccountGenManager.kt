package com.zx.visit.engine

import android.content.Context
import com.zx.visit.core.AppConfigStore
import com.zx.visit.service.VisitStateBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class GenUiState(
    val running: Boolean = false,
    val region: String = "BD",
    val target: Int = 100,
    val done: Int = 0,
    val created: Int = 0,
    val jwtReady: Int = 0,
    val failed: Int = 0,
    val liveProxies: Int = 0,
    val status: String = "READY",
    val recentAccounts: List<String> = emptyList()
)

object AccountGenManager {
    const val MAX_GEN_LIMIT = 100

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private val stopFlag = AtomicBoolean(false)

    private val _state = MutableStateFlow(GenUiState())
    val state: StateFlow<GenUiState> = _state

    fun start(context: Context, region: String, count: Int) {
        val reg = LocalVaultStore.normalizeRegion(region)
        val target = count.coerceIn(1, MAX_GEN_LIMIT)
        stop()
        stopFlag.set(false)

        val appCtx = context.applicationContext
        _state.value = GenUiState(
            running = true,
            region = reg,
            target = target,
            done = 0,
            created = 0,
            jwtReady = 0,
            failed = 0,
            liveProxies = AppConfigStore.loadProxiesForRegionGen(appCtx, reg).size,
            status = "AUTO PROXY GEN...",
            recentAccounts = listOf("• Checking cloud & generating fresh proxies...")
        )
        VisitStateBus.log("INFO", "GEN START • Target $target ($reg) • Auto-Proxy ON")

        activeJob = scope.launch {
            val proxyQueue = ArrayList<String>()
            val queueLock = Any()

            suspend fun ensureProxies(minNeeded: Int) {
                if (stopFlag.get()) return
                PublicCloudSync.pullProxiesFromCloud(appCtx)
                val saved = AppConfigStore.loadProxiesForRegionGen(appCtx, reg)
                synchronized(queueLock) {
                    for (p in saved) {
                        if (!proxyQueue.contains(p)) proxyQueue.add(p)
                    }
                }
                val curSize = synchronized(queueLock) { proxyQueue.size }
                if (curSize >= minNeeded) {
                    _state.value = _state.value.copy(liveProxies = curSize, status = "GENERATING")
                    return
                }

                _state.value = _state.value.copy(status = "GEN PROXIES...")
                VisitStateBus.log("INFO", "Auto-generating live $reg proxies...")
                val summary = ProxyPoolEngine.scrapeAndValidateProxies(
                    context = appCtx,
                    region = if (reg == "IND") "IND" else "ALL",
                    desiredLive = maxOf(28, minNeeded),
                    maxTestPool = 160
                ) { chk, tot, live ->
                    _state.value = _state.value.copy(
                        liveProxies = live,
                        status = "PROXY $chk/$tot (LIVE:$live)"
                    )
                }
                if (summary.liveProxies.isNotEmpty()) {
                    synchronized(queueLock) {
                        for (p in summary.liveProxies) {
                            if (!proxyQueue.contains(p)) proxyQueue.add(p)
                        }
                    }
                    VisitStateBus.log("OK", "Auto-Proxy ready: ${summary.liveCount} live proxies")
                } else {
                    VisitStateBus.log("WARN", "0 live free proxies -> falling back to paced Direct IP")
                }
                val afterCnt = synchronized(queueLock) { proxyQueue.size }
                _state.value = _state.value.copy(liveProxies = afterCnt, status = "GENERATING")
            }

            ensureProxies(minNeeded = 12)
            if (stopFlag.get()) {
                _state.value = _state.value.copy(running = false, status = "STOPPED")
                return@launch
            }

            val okAcc = AtomicInteger(0)
            val okJwt = AtomicInteger(0)
            val failCnt = AtomicInteger(0)
            val attempts = AtomicInteger(0)
            val inFlight = AtomicInteger(0)
            val refillCount = AtomicInteger(0)
            val maxAttempts = maxOf(target * 6, 120)
            val lock = Any()
            val pendingCloudAcc = ArrayList<GuestAccount>()
            val pendingCloudTok = ArrayList<CachedToken>()
            val preview = ArrayList<String>()

            suspend fun flushCloudBatch() {
                var accCopy: List<GuestAccount>
                var tokCopy: List<CachedToken>
                synchronized(lock) {
                    if (pendingCloudAcc.isEmpty() && pendingCloudTok.isEmpty()) return
                    accCopy = pendingCloudAcc.toList()
                    tokCopy = pendingCloudTok.toList()
                    pendingCloudAcc.clear()
                    pendingCloudTok.clear()
                }
                val cloudRes = PublicCloudSync.mergeAndPushGeneratedAccounts(appCtx, reg, accCopy, tokCopy)
                if (cloudRes.ok) {
                    VisitStateBus.log("OK", cloudRes.message)
                }
            }

            fun popNextProxy(): String? {
                return synchronized(queueLock) {
                    if (proxyQueue.isNotEmpty()) proxyQueue.removeAt(0) else null
                }
            }

            val hasProxiesInit = synchronized(queueLock) { proxyQueue.isNotEmpty() }
            val slotWorkers = if (hasProxiesInit) 5 else 2

            try {
                coroutineScope {
                    (0 until slotWorkers).map { slotIdx ->
                        async(Dispatchers.IO) {
                            if (slotIdx > 0) delay(slotIdx * 220L)
                            while (isActive && !stopFlag.get()) {
                                if (okJwt.get() >= target || attempts.get() >= maxAttempts) {
                                    break
                                }
                                if (okJwt.get() + inFlight.get() >= target) {
                                    delay(120L)
                                    continue
                                }

                                var pUrl = popNextProxy()
                                if (pUrl == null && refillCount.get() < 2 && okJwt.get() < target) {
                                    if (refillCount.incrementAndGet() <= 2) {
                                        ensureProxies(minNeeded = 15)
                                        pUrl = popNextProxy()
                                    }
                                }

                                val remPx = synchronized(queueLock) { proxyQueue.size }
                                val burstN = if (pUrl != null) {
                                    minOf(4, maxOf(1, target - (okJwt.get() + inFlight.get())))
                                } else {
                                    1
                                }

                                val batchJobs = (0 until burstN).map { bIdx ->
                                    async(Dispatchers.IO) {
                                        if (bIdx > 0) delay(bIdx * 160L)
                                        if (stopFlag.get() || okJwt.get() >= target) return@async
                                        attempts.incrementAndGet()
                                        inFlight.incrementAndGet()
                                        val res = try {
                                            DirectOb56Engine.generateAndActivateAccount(reg, pUrl)
                                        } catch (e: Exception) {
                                            GeneratedAccountResult(ok = false, error = e.javaClass.simpleName)
                                        } finally {
                                            inFlight.decrementAndGet()
                                        }

                                        var shouldFlush = false
                                        var cNow: Int
                                        var jNow: Int
                                        var fNow: Int
                                        var snap: List<String>
                                        synchronized(lock) {
                                            if (res.ok && res.account != null && res.token != null && okJwt.get() < target) {
                                                val saveReg = LocalVaultStore.normalizeRegion(res.actualRegion.ifBlank { reg })
                                                okAcc.incrementAndGet()
                                                val nowOk = okJwt.incrementAndGet()
                                                LocalVaultStore.saveRegionAccounts(appCtx, saveReg, listOf(res.account), replace = false, userOwn = true)
                                                LocalVaultStore.saveRegionTokens(appCtx, saveReg, listOf(res.token), merge = true, userOwn = true)
                                                pendingCloudAcc.add(res.account)
                                                pendingCloudTok.add(res.token)
                                                preview.add("✓ #$nowOk ${res.nickname} [$saveReg] ${res.account.uid}")
                                                if (pendingCloudTok.size >= 10) shouldFlush = true
                                                if (nowOk >= target) stopFlag.set(true)
                                            } else if (!res.ok) {
                                                failCnt.incrementAndGet()
                                                preview.add("× ${res.error}")
                                            }
                                            if (preview.size > 60) preview.removeAt(0)
                                            cNow = okAcc.get()
                                            jNow = okJwt.get()
                                            fNow = failCnt.get()
                                            snap = preview.reversed()
                                        }

                                        _state.value = _state.value.copy(
                                            done = jNow,
                                            created = cNow,
                                            jwtReady = jNow,
                                            failed = fNow,
                                            liveProxies = remPx,
                                            status = if (pUrl != null) "GEN (PX:$remPx)" else "GEN (DIRECT)",
                                            recentAccounts = snap
                                        )

                                        if (shouldFlush) {
                                            flushCloudBatch()
                                        }
                                        if (pUrl == null && (res.error.contains("429") || res.error.contains("1006"))) {
                                            delay(2600L)
                                        }
                                    }
                                }
                                batchJobs.awaitAll()

                                if (pUrl == null) {
                                    delay(900L)
                                } else {
                                    delay(150L)
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                flushCloudBatch()
                val finalJwt = okJwt.get()
                val finalAcc = okAcc.get()
                val finalFail = failCnt.get()
                if (finalAcc > 0) {
                    PublicCloudSync.sendUserHeartbeat(appCtx, region = reg, visitsDelta = 0, accountsDelta = finalAcc)
                }
                val st = if (finalJwt >= target) "COMPLETED" else if (stopFlag.get() && finalJwt > 0) "READY" else if (finalJwt > 0) "DONE" else "FAILED"
                _state.value = _state.value.copy(
                    running = false,
                    done = finalJwt,
                    created = finalAcc,
                    jwtReady = finalJwt,
                    failed = finalFail,
                    status = st
                )
                VisitStateBus.log(
                    if (finalJwt > 0) "OK" else "ERR",
                    "GEN $st [$reg] • Created:$finalJwt/$target (Fail:$finalFail)"
                )
            }
        }
    }

    fun stop() {
        stopFlag.set(true)
        activeJob?.cancel()
        activeJob = null
        if (_state.value.running) {
            _state.value = _state.value.copy(running = false, status = "STOPPED")
        }
    }
}
