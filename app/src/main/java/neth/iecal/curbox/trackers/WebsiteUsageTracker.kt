package neth.iecal.curbox.trackers

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.WebsiteStatsDao
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import neth.iecal.curbox.hardcoded.URL_BAR_ID_LIST
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.AccessibilityHelper
import neth.iecal.curbox.utils.TimeTools
import java.time.Instant
import java.time.ZoneId

class WebsiteUsageTracker {

    companion object {
        // Flush the running session this often so time is recorded even when a
        // browser (e.g. Firefox/GeckoView) does not fire a url change or leave
        // event that would otherwise trigger a commit.
        private const val HEARTBEAT_MS = 15_000L
    }

    private lateinit var service: BaseBlockingService
    private lateinit var websiteStatsDao: WebsiteStatsDao
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // All timing state is read and written on the main thread (accessibility
    // events, the heartbeat and rechecks all post here) so it never races.
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentPackage: String? = null
    private var currentDomain: String? = null
    private var currentUrlIdentifier: String? = null
    private var domainStartTimeMs: Long = 0L
    private var onWebsiteObserved: (WebsiteObservation?) -> Unit = {}

    private var settingsJob: Job? = null
    private var recheckJob: Job? = null
    @Volatile private var destroyed = false
    @Volatile private var trackingEnabled = true

    private val heartbeat = object : Runnable {
        override fun run() {
            if (destroyed) return
            saveSession()
            mainHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    fun setup(
        service: BaseBlockingService,
        onWebsiteObserved: (WebsiteObservation?) -> Unit = {}
    ) {
        this.service = service
        this.onWebsiteObserved = onWebsiteObserved
        val db = AppDatabase.getInstance(service)
        this.websiteStatsDao = db.websiteStatsDao()
        startObservingRecheckTime()
        mainHandler.postDelayed(heartbeat, HEARTBEAT_MS)
    }

    private fun startObservingRecheckTime() {
        settingsJob?.cancel()
        settingsJob = scope.launch {
            service.dataStoreManager.settings.collect { settings ->
                val enabled = settings.isWebsiteUsageTrackingEnabled
                val wasEnabled = trackingEnabled
                trackingEnabled = enabled
                mainHandler.post {
                    if (destroyed) return@post
                    when {
                        !enabled -> pauseUsageSession()
                        !wasEnabled -> resumeUsageSession()
                    }
                }
                val nextRecheck = settings.nextWebsiteRecheckTime
                if (nextRecheck > System.currentTimeMillis()) {
                    scheduleRecheck(nextRecheck)
                }
            }
        }
    }

    private fun scheduleRecheck(recheckTime: Long) {
        if (destroyed) return
        recheckJob?.cancel()
        recheckJob = scope.launch {
            val delayMs = recheckTime - System.currentTimeMillis()
            if (delayMs > 0) {
                kotlinx.coroutines.delay(delayMs)
                Log.d("WebsiteUsageTracker", "Executing scheduled recheck")
                mainHandler.post {
                    if (destroyed) return@post
                    saveSession()
                    emitCurrentObservation()
                }
            }
        }
    }

    fun onEvent(event: AccessibilityEvent?) {
        if (destroyed || event == null) return
        
        val packageName = event.packageName?.toString() ?: return
        
        if (!URL_BAR_ID_LIST.containsKey(packageName)) {
            mainHandler.post { if (!destroyed) leaveCurrentWebsite() }
            return
        }

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_FOCUSED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
        ) {
            return
        }

        val rootNode = service.rootInActiveWindow ?: return
        if (rootNode.packageName?.toString() != packageName) return
        val urlBarInfo = URL_BAR_ID_LIST[packageName] ?: return


        Log.d("w source node",event.source.toString())
        try {
            val nodes = AccessibilityHelper.findElementById(
                rootNode,
                urlBarInfo.displayUrlBarId
            ) ?: AccessibilityHelper.findElementById(
                event.source,
                urlBarInfo.displayUrlBarId
            ) ?: return
            Log.d("found node",nodes.toString())
            val observation = WebsiteObservation.fromUrlBar(
                packageName,
                (nodes.text ?: nodes.contentDescription)?.toString(),
                nodes.isFocused,
                urlBarInfo.ignoreWhileFocused
            )
            mainHandler.post {
                if (!destroyed) {
                    if (observation == null) leaveCurrentWebsite()
                    else observeWebsite(observation)
                }
            }
        } catch (e: Exception) {
            Log.e("WebsiteUsageTracker", "Failed to find node", e)
        }
    }

    private data class HourSlice(val date: String, val hour: Int, val durationMs: Long)

    private fun observeWebsite(observation: WebsiteObservation) {
        if (destroyed) return
        if (observation.urlIdentifier == currentUrlIdentifier && observation.packageName == currentPackage) return

        Log.d("saving session", observation.urlIdentifier)
        saveSession()
        currentDomain = observation.domain
        currentUrlIdentifier = observation.urlIdentifier
        currentPackage = observation.packageName
        domainStartTimeMs = if (trackingEnabled) SystemClock.uptimeMillis() else 0L
        emitCurrentObservation()
        saveInitialSession()
    }

    private fun emitCurrentObservation() {
        val packageName = currentPackage ?: return
        val domain = currentDomain ?: return
        val urlIdentifier = currentUrlIdentifier ?: return
        onWebsiteObserved(WebsiteObservation(packageName, domain, urlIdentifier))
    }

    private fun leaveCurrentWebsite() {
        recheckJob?.cancel()
        recheckJob = null
        if (currentPackage == null) return
        saveSession()
        currentPackage = null
        currentDomain = null
        currentUrlIdentifier = null
        domainStartTimeMs = 0L
        onWebsiteObserved(null)
    }

    private fun pauseUsageSession() {
        domainStartTimeMs = 0L
    }

    private fun resumeUsageSession() {
        if (currentPackage == null || currentDomain == null || currentUrlIdentifier == null) return
        domainStartTimeMs = SystemClock.uptimeMillis()
        saveInitialSession()
    }

    private fun splitByLocalHour(startMs: Long, endMs: Long): List<HourSlice> {
        if (endMs <= startMs) return emptyList()
        val zone = ZoneId.systemDefault()
        val slices = ArrayList<HourSlice>(2)
        var cursor = startMs
        while (cursor < endMs) {
            val current = Instant.ofEpochMilli(cursor).atZone(zone)
            val nextHour = current.withMinute(0).withSecond(0).withNano(0)
                .plusHours(1).toInstant().toEpochMilli()
            val sliceEnd = minOf(endMs, nextHour.coerceAtLeast(cursor + 1))
            slices += HourSlice(
                date = TimeTools.dayKey(current.toLocalDate()),
                hour = current.hour,
                durationMs = sliceEnd - cursor
            )
            cursor = sliceEnd
        }
        return slices
    }

    private fun saveInitialSession() {
        if (!trackingEnabled) return
        val domain = currentDomain
        val identifier = currentUrlIdentifier
        val packageName = currentPackage

        if (domain != null && identifier != null && packageName != null) {
            val date = TimeTools.getCurrentDate()
            val wallNow = System.currentTimeMillis()
            scope.launch {
                if (!trackingEnabled) return@launch
                try {
                    // Make the row visible immediately without ever touching
                    // totalTime, so an in flight time increment is never clobbered.
                    websiteStatsDao.insertIfAbsent(
                        WebsiteStatsEntity(
                            date = date,
                            packageName = packageName,
                            urlIdentifier = identifier,
                            domain = domain,
                            totalTime = 0L,
                            lastVisited = wallNow
                        )
                    )
                    websiteStatsDao.touch(date, packageName, identifier, wallNow)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("WebsiteUsageTracker", "Failed to save initial website trace", e)
                }
            }
        }
    }

    private fun saveSession() {
        if (!trackingEnabled) return
        val domain = currentDomain
        val identifier = currentUrlIdentifier
        val packageName = currentPackage
        val startTime = domainStartTimeMs

        if (domain == null || identifier == null || packageName == null || startTime <= 0) return

        val now = SystemClock.uptimeMillis()
        val durationMs = now - startTime
        // Advance the clock so repeated commits (rechecks, leaving the browser)
        // never double count the same span.
        domainStartTimeMs = now

        // Conserve every slice instead of discarding short ones. Browsers like
        // Firefox change the address bar text many times a second, so the elapsed
        // time arrives in sub second pieces that must be accumulated, not dropped.
        if (durationMs <= 0) return

        val wallNow = System.currentTimeMillis()
        val wallStart = (wallNow - durationMs).coerceAtMost(wallNow)
        scope.launch {
            if (!trackingEnabled) return@launch
            try {
                splitByLocalHour(wallStart, wallNow).forEach { slice ->
                    val entity = WebsiteStatsEntity(
                        date = slice.date,
                        packageName = packageName,
                        urlIdentifier = identifier,
                        domain = domain,
                        totalTime = 0L,
                        lastVisited = wallNow
                    )
                    websiteStatsDao.insertIfAbsent(entity)
                    Log.d("saving session", entity.toString())
                    websiteStatsDao.addTime(
                        slice.date,
                        packageName,
                        identifier,
                        slice.hour,
                        slice.durationMs,
                        wallNow
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("WebsiteUsageTracker", "Failed to save website trace", e)
            }
        }
    }

    fun onDestroy() {
        if (destroyed) return
        destroyed = true
        settingsJob?.cancel()
        recheckJob?.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        try {
            leaveCurrentWebsite()
            // Finish queued writes, including the final session, before cancelling the scope.
            runBlocking(Dispatchers.IO) {
                scope.coroutineContext[Job]?.children?.toList()?.joinAll()
            }
        } finally {
            onWebsiteObserved = {}
            scope.cancel()
        }
    }
}
