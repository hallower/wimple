package kr.blogspot.charlie0301.wimple.impl.util

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.preference.PreferenceManager
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.blogspot.charlie0301.wimple.BankNotificationListener
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device Gemini Nano (ML Kit GenAI Prompt API) availability check, plus a settings-screen
 * dev override for testing the feature flow on devices that aren't actually supported.
 *
 * The real ML Kit call is `GenerativeModel.checkStatus()`, which is suspend (binder IPC into
 * AICore). We don't want to block the UI thread on it, so the public API is split:
 *
 *  - [check] returns the cached status synchronously. UNKNOWN on first call before refresh
 *    has run.
 *  - [refresh] kicks off a background coroutine that calls `checkStatus()` and updates the
 *    cache, then invokes [onComplete] on the main thread. Settings screens call this in
 *    onResume so the toggle reflects the current device state.
 *
 * Cache lives in default SharedPreferences. Status is stable on a given device (model stays
 * installed across runs) so no aggressive TTL — refresh is just driven by user-visible UI
 * entry points.
 *
 * A phone that supports the model but has not fetched it yet answers DOWNLOADABLE, and stays
 * that way until somebody asks for the download: [ensureModel] does, once the feature is on.
 */
object GenAiAvailability {

    enum class Status { UNKNOWN, AVAILABLE, DOWNLOADABLE, DOWNLOADING, UNAVAILABLE }

    /** Hidden prefs flag — flip via adb / debug build to force AVAILABLE for UI testing. */
    const val KEY_DEV_OVERRIDE = "pref_genaiDevOverride"

    private const val LOG_TAG = "GenAiAvailability"

    /** Default-prefs key of the cached status; watch it to follow a download. */
    const val KEY_CACHED_STATUS = "pref_genaiCachedStatus"

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** What a model download reports while it runs. */
    enum class DownloadEvent { STARTED, PROGRESS, COMPLETED, FAILED }

    /** The on-device model service, behind an interface so tests can stand in for it. */
    interface Backend {
        suspend fun checkStatus(): Status
        fun download(): Flow<DownloadEvent>
    }

    private object MlKitBackend : Backend {
        override suspend fun checkStatus(): Status = mapFeatureStatus(Generation.getClient().checkStatus())

        override fun download(): Flow<DownloadEvent> = Generation.getClient().download().map {
            when (it) {
                is DownloadStatus.DownloadStarted -> DownloadEvent.STARTED
                is DownloadStatus.DownloadCompleted -> DownloadEvent.COMPLETED
                is DownloadStatus.DownloadFailed -> DownloadEvent.FAILED
                else -> DownloadEvent.PROGRESS
            }
        }
    }

    @Volatile
    @VisibleForTesting
    var backend: Backend = MlKitBackend

    /** One download at a time in this process, however many screens ask. */
    private val downloading = AtomicBoolean(false)

    @VisibleForTesting
    fun resetForTest() {
        backend = MlKitBackend
        downloading.set(false)
    }

    fun check(ctx: Context): Status {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (prefs.getBoolean(KEY_DEV_OVERRIDE, false)) return Status.AVAILABLE
        val raw = prefs.getString(KEY_CACHED_STATUS, null) ?: return Status.UNKNOWN
        return runCatching { Status.valueOf(raw) }.getOrDefault(Status.UNKNOWN)
    }

    fun isUsable(status: Status): Boolean =
        status == Status.AVAILABLE || status == Status.DOWNLOADABLE || status == Status.DOWNLOADING

    /**
     * Resolve current device support status by querying AICore via ML Kit. Result is cached
     * and [onComplete] fires on the main thread. Safe to call repeatedly — concurrent calls
     * each post their own result; cache is last-write-wins.
     *
     * Errors (no AICore service, library missing on this OS image, etc.) are mapped to
     * [Status.UNAVAILABLE] so callers don't have to handle exceptions.
     */
    fun refresh(ctx: Context, onComplete: ((Status) -> Unit)? = null) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (prefs.getBoolean(KEY_DEV_OVERRIDE, false)) {
            // Override short-circuits — never hit AICore so dev testing works on any device.
            // Dispatch via Main to keep the contract uniform with the real-call path.
            if (onComplete != null) {
                scope.launch(Dispatchers.Main) { onComplete(Status.AVAILABLE) }
            }
            return
        }

        val appContext = ctx.applicationContext
        scope.launch {
            val status = try {
                backend.checkStatus()
            } catch (t: Throwable) {
                // ML Kit throws when the OS image lacks AICore (older builds, non-supported
                // chipset). Treat as UNAVAILABLE rather than propagating — the toggle should
                // just stay off, not crash the settings screen.
                // A phone that has answered before keeps that answer: one failed check (the
                // service busy or restarting) used to turn its AI off until the next one.
                val known = check(appContext)
                val kept = if (known == Status.UNKNOWN) Status.UNAVAILABLE else known
                Log.w(LOG_TAG, "checkStatus failed; keeping $kept", t)
                kept
            }
            prefs.edit().putString(KEY_CACHED_STATUS, status.name).apply()
            ensureModel(appContext)
            if (onComplete != null) {
                withContext(Dispatchers.Main) { onComplete(status) }
            }
        }
    }

    /**
     * Starts the one-time model download when it is wanted and still missing: the feature
     * is on and the phone last answered DOWNLOADABLE. Anything else is a no-op, so this is
     * safe to call from every place that turns the feature on or is about to use the model.
     *
     * The cached status follows the download (DOWNLOADING, then AVAILABLE). A failed
     * download leaves the phone's own answer in the cache, so the next call tries again.
     */
    fun ensureModel(ctx: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (!prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, false)) return
        if (check(ctx) != Status.DOWNLOADABLE) return
        if (!downloading.compareAndSet(false, true)) return

        fun cache(status: Status) {
            if (prefs.getString(KEY_CACHED_STATUS, null) != status.name) {
                prefs.edit().putString(KEY_CACHED_STATUS, status.name).apply()
            }
        }
        scope.launch {
            var finished = false
            try {
                backend.download().collect { event ->
                    when (event) {
                        DownloadEvent.STARTED, DownloadEvent.PROGRESS -> cache(Status.DOWNLOADING)
                        DownloadEvent.COMPLETED -> {
                            finished = true
                            cache(Status.AVAILABLE)
                        }
                        DownloadEvent.FAILED -> Unit
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(LOG_TAG, "model download failed", t)
            } finally {
                downloading.set(false)
            }
            if (finished) return@launch
            // Failed or cut short: ask the phone where it stands, so the cache does not
            // keep saying "downloading" for a download that is no longer running.
            try {
                cache(backend.checkStatus())
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(LOG_TAG, "checkStatus after a failed download failed", t)
                cache(Status.DOWNLOADABLE)
            }
        }
    }

    private fun mapFeatureStatus(@FeatureStatus raw: Int): Status = when (raw) {
        FeatureStatus.AVAILABLE -> Status.AVAILABLE
        FeatureStatus.DOWNLOADABLE -> Status.DOWNLOADABLE
        FeatureStatus.DOWNLOADING -> Status.DOWNLOADING
        FeatureStatus.UNAVAILABLE -> Status.UNAVAILABLE
        // An answer this build doesn't know can't be used: treat it as no AI (issue #26: the
        // device then classifies from confirmed entries) instead of leaving the status
        // "not checked yet", which would keep the AI engine on a phone that can't run it.
        else -> Status.UNAVAILABLE
    }
}
