package com.zx.visit.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.zx.visit.R
import com.zx.visit.core.AppConfigStore
import com.zx.visit.core.NativeShield
import com.zx.visit.engine.CachedToken
import com.zx.visit.engine.DirectOb56Engine
import com.zx.visit.engine.GuestAccount
import com.zx.visit.engine.LocalVaultStore
import com.zx.visit.engine.PublicCloudSync
import com.zx.visit.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

class VisitForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.zx.visit.START"
        const val ACTION_STOP = "com.zx.visit.STOP"
        const val EXTRA_UID = "uid"
        const val EXTRA_REGION = "region"
        const val EXTRA_TARGET = "target"
        const val EXTRA_USE_OWN = "use_own"
        private const val CHANNEL_ID = "zx_visit_bg"
        private const val NOTIF_ID = 707
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private fun acquireWakeLock() {
        try {
            releaseWakeLock()
            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZXVipVisit::EngineWakeLock")
            wl?.setReferenceCounted(false)
            wl?.acquire(30L * 60L * 1000L)
            wakeLock = wl
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVisitLoop("STOPPED")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val cfg = AppConfigStore.load(applicationContext)
                val uid = intent.getStringExtra(EXTRA_UID)?.trim().orEmpty()
                val region = intent.getStringExtra(EXTRA_REGION)?.trim().orEmpty().ifEmpty { "AUTO" }
                val target = intent.getIntExtra(EXTRA_TARGET, 10000).coerceIn(1, cfg.maxVisits)
                val ownTok = LocalVaultStore.loadTokensForVisit(applicationContext, region, userOwn = true).size
                val ownAcc = LocalVaultStore.getRegionCounts(applicationContext, userOwn = true).values.sumOf { it.first }
                val preferOwn = intent.getBooleanExtra(EXTRA_USE_OWN, (ownTok > 0 || ownAcc > 0))
                if (uid.isNotEmpty()) {
                    startFastAutoVisit(uid, region, target, cfg.defaultDelay, cfg.defaultConcurrency, preferOwn)
                }
            }
        }
        return START_STICKY
    }

    private fun buildAccountLookup(useOwn: Boolean): Map<String, GuestAccount> {
        val map = HashMap<String, GuestAccount>()
        for (r in LocalVaultStore.SUPPORTED_REGIONS) {
            for (a in LocalVaultStore.loadRegionAccounts(applicationContext, r, userOwn = useOwn)) {
                map[a.uid] = a
            }
        }
        return map
    }

    private fun startFastAutoVisit(
        uidStr: String,
        region: String,
        target: Int,
        cfgDelay: Float,
        maxWorkers: Int,
        useOwn: Boolean
    ) {
        val remCooldown = AppConfigStore.getCooldownRemainingSec(applicationContext, useOwn)
        if (remCooldown > 0L) {
            val mins = remCooldown / 60L
            val secs = remCooldown % 60L
            finishWithError("COOLDOWN ${mins}m ${secs}s")
            return
        }

        activeJob?.cancel()
        acquireWakeLock()
        createNotificationChannel()
        val notif = buildNotification("0 / ${formatNum(target)}", "Starting...", 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        VisitStateBus.update {
            it.copy(
                running = true,
                uid = uidStr,
                region = region,
                nickname = "UID $uidStr",
                level = 0,
                sent = 0,
                target = target,
                workers = 0,
                speedPerSec = 0f,
                etaSec = 0,
                statusText = "RUNNING",
                deliveryBanner = "",
                error = ""
            )
        }
        val modeTag = if (useOwn) "MY ACC" else "PUBLIC"
        VisitStateBus.log("INFO", "START [$modeTag] • uid=$uidStr reg=$region target=${formatNum(target)}")

        activeJob = serviceScope.launch {
            NativeShield.enforce(applicationContext)
            val uidLong = uidStr.toLongOrNull()
            if (uidLong == null) {
                finishWithError("INVALID UID")
                return@launch
            }

            if (!useOwn && PublicCloudSync.isPublicReadConfigured(applicationContext)) {
                PublicCloudSync.pullSingleRegionFromCloud(applicationContext, region)
            }

            val ownTokens = LocalVaultStore.loadTokensForVisit(applicationContext, region, userOwn = true)
            val pubTokens = LocalVaultStore.loadTokensForVisit(applicationContext, region, userOwn = false)
            val pubCooldownActive = AppConfigStore.getCooldownRemainingSec(applicationContext, useOwnPool = false) > 0L
            var tokens = if (pubCooldownActive && ownTokens.isNotEmpty()) {
                ownTokens
            } else {
                (ownTokens + pubTokens).distinctBy { it.token }
            }
            if (tokens.isEmpty()) {
                val regionsToLogin = if (region == "AUTO") {
                    LocalVaultStore.SUPPORTED_REGIONS.filter {
                        LocalVaultStore.loadRegionAccounts(applicationContext, it, userOwn = useOwn).isNotEmpty()
                    }
                } else {
                    listOf(LocalVaultStore.normalizeRegion(region))
                }
                if (regionsToLogin.isEmpty()) {
                    finishWithError("NO ACCOUNTS • OPEN GEN TAB")
                    return@launch
                }
                for (r in regionsToLogin) {
                    val accCnt = LocalVaultStore.loadRegionAccounts(applicationContext, r, userOwn = useOwn).size
                    if (accCnt == 0) continue
                    VisitStateBus.log("INFO", "Logging in $accCnt $r accounts...")
                    val res = DirectOb56Engine.refreshRegionTokens(
                        applicationContext,
                        r,
                        force = false,
                        concurrency = 8,
                        userOwn = useOwn
                    )
                    VisitStateBus.log(if (res.valid > 0) "OK" else "ERR", "[$r] Ready JWT: ${res.valid}/${res.loaded}")
                }
                tokens = LocalVaultStore.loadTokensForVisit(applicationContext, region, userOwn = useOwn)
            }

            if (tokens.isEmpty()) {
                val altTokens = LocalVaultStore.loadTokensForVisit(applicationContext, region, userOwn = !useOwn)
                if (altTokens.isNotEmpty()) {
                    tokens = altTokens
                }
            }

            if (tokens.isEmpty()) {
                finishWithError("NO VALID JWT • OPEN GEN TAB")
                return@launch
            }

            var probe = DirectOb56Engine.probeTarget(uidLong, tokens, region)
            if (!probe.ok && (probe.errorSummary.contains("401") || probe.errorSummary.contains("403"))) {
                val rRefresh = if (region == "AUTO") tokens.firstOrNull()?.region ?: "BD" else LocalVaultStore.normalizeRegion(region)
                VisitStateBus.log("WARN", "Session expired -> auto re-login $rRefresh...")
                if (!useOwn) PublicCloudSync.pullSingleRegionFromCloud(applicationContext, rRefresh)
                if (LocalVaultStore.loadRegionAccounts(applicationContext, rRefresh, userOwn = useOwn).isNotEmpty()) {
                    val sum = DirectOb56Engine.refreshRegionTokens(applicationContext, rRefresh, force = true, concurrency = 8, userOwn = useOwn)
                    VisitStateBus.log(if (sum.valid > 0) "OK" else "ERR", "Re-login [$rRefresh]: ${sum.valid}/${sum.loaded}")
                }
                tokens = LocalVaultStore.loadTokensForVisit(applicationContext, region, userOwn = useOwn)
                probe = DirectOb56Engine.probeTarget(uidLong, tokens, region)
            }

            val profile = probe.profile
            if (!probe.ok || profile == null) {
                finishWithError("PROBE FAIL: ${probe.errorSummary}")
                return@launch
            }

            if (!useOwn) {
                AppConfigStore.stampPublicRequestNow(applicationContext)
            }

            val detectedReg = profile.region.ifBlank { if (region == "AUTO") "BD" else region }
            val targetServer = probe.serverUrl
            val endpointUrl = "$targetServer/GetPlayerPersonalShow"
            val host = DirectOb56Engine.extractHost(targetServer)
            val payload = probe.payload

            val matched = if (detectedReg in setOf("IND", "IN") || DirectOb56Engine.isIndServer(targetServer)) {
                tokens.filter { it.region in setOf("IND", "IN") || DirectOb56Engine.isIndServer(it.serverUrl) }
            } else {
                tokens.filter { it.region !in setOf("IND", "IN") && !DirectOb56Engine.isIndServer(it.serverUrl) }
            }
            val poolEntries = (if (matched.isNotEmpty()) matched else tokens)
                .distinctBy { it.token }
                .shuffled()
            if (poolEntries.isEmpty()) {
                finishWithError("NO $detectedReg TOKENS")
                return@launch
            }

            val accountMap = buildAccountLookup(useOwn)
            val refreshedStore = ConcurrentHashMap<String, CachedToken>()
            val reloginSem = Semaphore(4)

            val nickLabel = profile.nickname.ifBlank { "UID $uidStr" }
            val expandedPool = if (poolEntries.size in 1..60 && target >= 500) {
                poolEntries + poolEntries
            } else {
                poolEntries
            }
            val effectiveWorkers = minOf(maxWorkers.coerceAtLeast(180), expandedPool.size).coerceAtLeast(1)
            val fastBaseDelayMs = (cfgDelay * 1000f).toLong().coerceIn(85L, 800L)
            val sharedReqBody = payload.toRequestBody(DirectOb56Engine.FORM_MEDIA_TYPE)

            VisitStateBus.log(
                "OK",
                "LOCKED $nickLabel [$detectedReg | LV:${profile.level}] • $effectiveWorkers workers"
            )

            val verified = AtomicInteger(1)
            val failed = AtomicInteger(0)
            val throttled = AtomicInteger(0)
            val deadTokens = AtomicInteger(0)
            val attempts = AtomicInteger(1)
            val inFlight = AtomicInteger(0)
            val consecFail = AtomicInteger(0)
            val burst429 = AtomicInteger(0)
            val globalOkStreak = AtomicInteger(0)
            val globalPauseUntilMs = AtomicLong(0L)
            val globalExtraDelayMs = AtomicLong(0L)
            val lastWarnLogMs = AtomicLong(0L)
            val stopFlag = AtomicBoolean(false)
            val startMs = System.currentTimeMillis()
            val maxAttempts = maxOf(target + 250, (target * 2.0).toInt())
            val sem = Semaphore(effectiveWorkers)

            val logStep = when {
                target <= 200 -> 20
                target <= 1000 -> 100
                else -> 500
            }

            VisitStateBus.update {
                it.copy(
                    running = target > 1,
                    nickname = nickLabel,
                    region = detectedReg,
                    level = profile.level,
                    sent = 1,
                    target = target,
                    workers = poolEntries.size,
                    statusText = if (target <= 1) "DONE" else "ACTIVE",
                    deliveryBanner = if (target <= 1) "✓ 1 VISIT SENT TO $nickLabel" else "",
                    error = "",
                    profile = profile
                )
            }

            if (target > 1) {
                val monitorJob = launch {
                    var lastLogged = 1
                    while (isActive && !stopFlag.get()) {
                        delay(200L)
                        val cur = verified.get().coerceAtMost(target)
                        val elapsed = ((System.currentTimeMillis() - startMs) / 1000f).coerceAtLeast(0.4f)
                        val vps = cur / elapsed
                        val eta = if (vps > 0.1f) ((target - cur) / vps).toInt() else 0
                        val prog = ((cur.toLong() * 1000L) / target.toLong()).toInt().coerceIn(0, 1000)
                        val aliveCnt = maxOf(0, poolEntries.size - deadTokens.get())

                        VisitStateBus.update {
                            it.copy(
                                sent = cur,
                                workers = aliveCnt,
                                speedPerSec = vps,
                                etaSec = eta,
                                profile = profile
                            )
                        }
                        updateNotification(
                            "${formatNum(cur)} / ${formatNum(target)}",
                            "$nickLabel • ${String.format(Locale.US, "%.0f", vps)}/s",
                            prog
                        )
                        if (cur - lastLogged >= logStep) {
                            lastLogged = cur
                            VisitStateBus.log(
                                "OK",
                                "Sent ${formatNum(cur)}/${formatNum(target)} (${String.format(Locale.US, "%.0f", vps)}/s • $aliveCnt active)"
                            )
                        }
                    }
                }

                try {
                    coroutineScope {
                        expandedPool.mapIndexed { idx, entry ->
                            async(Dispatchers.IO) {
                                var activeToken = entry.token
                                val guestAcc = if (entry.uid.isNotBlank()) accountMap[entry.uid] else null
                                var curDelayMs = fastBaseDelayMs
                                var lastTsSec = (startMs / 1000L) - 1L
                                var reloginUsed = 0
                                var authRetryOnce = false
                                var forceCloseNext = false
                                var failStreak = 0
                                var okStreak = 0

                                if (poolEntries.size > 1) {
                                    val stagger = ((idx.toFloat() / expandedPool.size) * 60f).toLong()
                                    if (stagger > 0L) delay(stagger)
                                }
                                if (activeToken == probe.probeToken) {
                                    delay(300L)
                                }

                                while (isActive && !stopFlag.get()) {
                                    if (verified.get() >= target) {
                                        stopFlag.set(true)
                                        break
                                    }
                                    if (attempts.get() >= maxAttempts) {
                                        stopFlag.set(true)
                                        break
                                    }
                                    val pauseUntil = globalPauseUntilMs.get()
                                    val nowBefore = System.currentTimeMillis()
                                    if (pauseUntil > nowBefore) {
                                        delay(minOf(pauseUntil - nowBefore, 1000L))
                                        continue
                                    }
                                    if (verified.get() + inFlight.get() >= target) {
                                        delay(25L)
                                        continue
                                    }

                                    attempts.incrementAndGet()
                                    inFlight.incrementAndGet()
                                    val tReq = System.currentTimeMillis()
                                    val sendTsSec = maxOf(tReq / 1000L, lastTsSec + 1L)
                                    lastTsSec = sendTsSec

                                    var statusCode = 0
                                    var bodyLen = 0
                                    val useClose = forceCloseNext
                                    forceCloseNext = false
                                    try {
                                        sem.withPermit {
                                            val req = DirectOb56Engine.buildVisitRequestBody(
                                                endpointUrl,
                                                host,
                                                activeToken,
                                                sharedReqBody,
                                                sendTsSec,
                                                closeConn = useClose
                                            )
                                            DirectOb56Engine.httpClient.newCall(req).execute().use { resp ->
                                                val b = resp.body?.bytes()
                                                statusCode = resp.code
                                                bodyLen = b?.size ?: 0
                                            }
                                        }
                                    } catch (_: Exception) {
                                        statusCode = 0
                                        bodyLen = 0
                                    } finally {
                                        inFlight.decrementAndGet()
                                    }

                                    if (statusCode == 200 && bodyLen >= 16) {
                                        failStreak = 0
                                        authRetryOnce = false
                                        okStreak++
                                        consecFail.set(0)
                                        burst429.set(0)
                                        if (globalOkStreak.incrementAndGet() >= 14) {
                                            globalOkStreak.set(0)
                                            val curExtra = globalExtraDelayMs.get()
                                            if (curExtra > 0L) {
                                                globalExtraDelayMs.set(maxOf(0L, curExtra - 80L))
                                            }
                                        }
                                        if (okStreak >= 6 && curDelayMs > fastBaseDelayMs) {
                                            curDelayMs = maxOf(fastBaseDelayMs, curDelayMs - 60L)
                                            okStreak = 0
                                        }
                                        val nowSent = verified.incrementAndGet()
                                        if (nowSent >= target) {
                                            stopFlag.set(true)
                                            break
                                        }
                                    } else if (statusCode == 401 || statusCode == 403) {
                                        failed.incrementAndGet()
                                        if (!authRetryOnce) {
                                            authRetryOnce = true
                                            forceCloseNext = true
                                            delay(650L)
                                            continue
                                        }
                                        if (guestAcc != null && reloginUsed < 3 && !stopFlag.get()) {
                                            reloginUsed++
                                            val fresh = reloginSem.withPermit {
                                                DirectOb56Engine.loginSingleAccount(guestAcc).first
                                            }
                                            if (fresh != null && fresh.token.isNotBlank()) {
                                                activeToken = fresh.token
                                                refreshedStore[guestAcc.uid] = fresh
                                                authRetryOnce = false
                                                forceCloseNext = true
                                                failStreak = 0
                                                lastTsSec = System.currentTimeMillis() / 1000L
                                                delay(500L)
                                                continue
                                            }
                                        }
                                        deadTokens.incrementAndGet()
                                        break
                                    } else if (statusCode == 429 || statusCode == 503 || (statusCode == 200 && bodyLen < 16)) {
                                        failStreak++
                                        okStreak = 0
                                        globalOkStreak.set(0)
                                        throttled.incrementAndGet()
                                        failed.incrementAndGet()
                                        consecFail.incrementAndGet()
                                        curDelayMs = minOf(1800L, curDelayMs + 180L)

                                        val b429 = burst429.incrementAndGet()
                                        if (b429 >= 10) {
                                            burst429.set(0)
                                            val newExtra = minOf(1100L, globalExtraDelayMs.get() + 180L)
                                            globalExtraDelayMs.set(newExtra)
                                            val coolMs = 1000L + newExtra
                                            val nowMs = System.currentTimeMillis()
                                            globalPauseUntilMs.set(nowMs + coolMs)
                                            if (nowMs - lastWarnLogMs.get() > 4500L) {
                                                lastWarnLogMs.set(nowMs)
                                                VisitStateBus.log("WARN", "Auto-pacing (${throttled.get()} 429) • cooling ${coolMs / 1000}s")
                                            }
                                        }
                                        if (failStreak >= 8) {
                                            deadTokens.incrementAndGet()
                                            break
                                        }
                                        delay(maxOf(curDelayMs + globalExtraDelayMs.get(), 500L))
                                        continue
                                    } else {
                                        failStreak++
                                        okStreak = 0
                                        failed.incrementAndGet()
                                        consecFail.incrementAndGet()
                                        forceCloseNext = true
                                        if (failStreak >= 6) {
                                            deadTokens.incrementAndGet()
                                            break
                                        }
                                        delay(500L)
                                    }

                                    if (consecFail.get() >= maxOf(250, poolEntries.size * 6)) {
                                        stopFlag.set(true)
                                        break
                                    }

                                    val elapsedReq = System.currentTimeMillis() - tReq
                                    val jitter = Random.nextLong(4L, 18L)
                                    val targetWait = curDelayMs + globalExtraDelayMs.get() + jitter
                                    val waitMs = targetWait - elapsedReq
                                    if (waitMs > 0L && !stopFlag.get()) {
                                        delay(waitMs)
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                } finally {
                    stopFlag.set(true)
                    monitorJob.cancel()
                    if (refreshedStore.isNotEmpty()) {
                        val grouped = refreshedStore.values.groupBy { LocalVaultStore.normalizeRegion(it.region) }
                        for ((r, list) in grouped) {
                            LocalVaultStore.saveRegionTokens(applicationContext, r, list, merge = true, userOwn = useOwn)
                        }
                    }
                }
            }

            val finalSent = verified.get().coerceAtMost(target)
            val totalSec = ((System.currentTimeMillis() - startMs) / 1000f).coerceAtLeast(0.1f)
            val doneStatus = if (finalSent >= target) "COMPLETED" else "DONE"
            val banner = "✓ ${formatNum(finalSent)} SENT TO $nickLabel (${String.format(Locale.US, "%.1f", totalSec)}s)"
            VisitStateBus.log("OK", "$doneStatus: $banner")
            VisitStateBus.update {
                it.copy(
                    running = false,
                    sent = finalSent,
                    target = target,
                    etaSec = 0,
                    statusText = doneStatus,
                    deliveryBanner = banner,
                    error = "",
                    profile = profile
                )
            }
            if (finalSent > 0) {
                PublicCloudSync.sendUserHeartbeat(applicationContext, region = detectedReg, visitsDelta = finalSent, accountsDelta = 0)
            }
            updateNotification("${formatNum(finalSent)} / ${formatNum(target)}", "✓ $nickLabel", 1000)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        }
    }

    private fun finishWithError(msg: String) {
        VisitStateBus.log("ERR", msg)
        VisitStateBus.update {
            it.copy(running = false, statusText = "FAILED", error = msg, deliveryBanner = "", etaSec = 0)
        }
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopVisitLoop(status: String) {
        activeJob?.cancel()
        VisitStateBus.log("WARN", "STOPPED")
        VisitStateBus.update {
            it.copy(running = false, statusText = status, etaSec = 0)
        }
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ZX VIP Visit Engine",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, subtitle: String, progress: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, VisitForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_bolt)
            .setContentTitle("ZX VIP • $title")
            .setContentText(subtitle)
            .setProgress(1000, progress, progress == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, "STOP", stopPi)
            .build()
    }

    private fun updateNotification(title: String, subtitle: String, progress: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(title, subtitle, progress))
    }

    private fun formatNum(v: Int): String = NumberFormat.getNumberInstance(Locale.US).format(v)

    override fun onDestroy() {
        releaseWakeLock()
        activeJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }
}
