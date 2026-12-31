package com.dergoogler.mmrl.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.app.utils.NotificationUtils
import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.database.entity.Repo.Companion.toRepo
import dev.dergoogler.mmrl.compat.worker.MMRLLifecycleService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.MissingFormatArgumentException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RepositoryService : MMRLLifecycleService() {
    override val title = R.string.notification_name_repository
    override val notificationId = NotificationUtils.NOTIFICATION_ID_REPOSITORY
    override val channelId = NotificationUtils.CHANNEL_ID_REPOSITORY
    override val groupKey = "REPOSITORY_SERVICE_GROUP_KEY"

    private var syncJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        isSyncing = true
    }

    override fun onDestroy() {
        cleanupSync()
        super.onDestroy()
    }

    private fun cleanupSync() {
        syncJob?.cancel()
        syncJob = null
        isSyncing = false
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        super.onStartCommand(intent, flags, startId)

        if (intent == null) {
            Timber.w("onStartCommand: intent is null")
            cleanupSync()
            return START_NOT_STICKY
        }

        val intervalHours = intent.getLongExtra(INTERVAL_KEY, DEFAULT_INTERVAL_HOURS).coerceAtLeast(1L)
        val fromBoot = intent.getBooleanExtra(EXTRA_FROM_BOOT, false)

        if (fromBoot) {
            Timber.i("Boot sync requested; deferring to WorkManager instead of dataSync FGS")
            activate(applicationContext, intervalHours, runImmediately = true)
            cleanupSync()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!tryStartForeground()) {
            Timber.w("Foreground service start not allowed; falling back to WorkManager")
            enqueueOneTimeSync(applicationContext, intervalHours)
            cleanupSync()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        syncJob?.cancel()
        syncJob =
            lifecycleScope.launch {
                try {
                    val repos = database.repoDao().getAll()
                    processRepos(repos)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Repository sync failed")
                    sendFailureNotification()
                } finally {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    cleanupSync()
                    stopSelf(startId)
                }
            }

        return START_NOT_STICKY
    }

    private fun tryStartForeground(): Boolean =
        try {
            setForeground()
            true
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Timber.w(e, "ForegroundServiceStartNotAllowedException caught in RepositoryService")
                false
            } else {
                throw e
            }
        }

    private suspend fun processRepos(repos: List<Repo>) {
        if (repos.isEmpty()) {
            Timber.d("No repositories to sync")
            return
        }

        coroutineScope {
            val successCount = AtomicInteger(0)
            val failureCount = AtomicInteger(0)

            repos
                .map { repo ->
                    async {
                        try {
                            modulesRepository
                                .getRepo(repo.url.toRepo())
                                .onSuccess { successCount.incrementAndGet() }
                                .onFailure { failureCount.incrementAndGet() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.e(e, "Failed to sync repo: %s", repo.url)
                            failureCount.incrementAndGet()
                        }
                    }
                }.awaitAll()

            val messages =
                applicationContext.resources
                    .getStringArray(R.array.repositories_update_message)
                    .filter { it.isNotBlank() }

            val ok = successCount.get()
            val fail = failureCount.get()

            val formattedMessage =
                if (messages.isNotEmpty()) {
                    val template = messages.random()
                    try {
                        template.format(ok, fail)
                    } catch (e: MissingFormatArgumentException) {
                        Timber.w(e, "Invalid format template in repositories_update_message: %s", template)
                        "$ok updated, $fail failed"
                    }
                } else {
                    "$ok updated, $fail failed"
                }

            pushNotification(
                icon = R.drawable.cloud,
                title = applicationContext.getString(R.string.repo_update_service),
                message = formattedMessage,
            )
        }
    }

    private fun sendFailureNotification() {
        pushNotification(
            icon = R.drawable.cloud,
            title = applicationContext.getString(R.string.repo_update_service_failed),
            message = applicationContext.getString(R.string.repo_update_service_failed_desc),
        )
    }

    companion object {
        /** True while auto-update scheduling is active (stays true after sync finishes). */
        var isActive by mutableStateOf(false)
            private set

        /** True only while a foreground sync pass is actively running. */
        var isSyncing by mutableStateOf(false)
            private set

        const val INTERVAL_KEY = "INTERVAL_HOURS"
        private const val EXTRA_FROM_BOOT = "FROM_BOOT"
        private const val DEFAULT_INTERVAL_HOURS = 6L

        const val UNIQUE_ONE_TIME_WORK = "mmrl_repo_sync_once"
        const val UNIQUE_PERIODIC_WORK = "mmrl_repo_sync_periodic"

        private fun workManagerOrNull(context: Context): WorkManager? =
            try {
                WorkManager.getInstance(context.applicationContext)
            } catch (e: IllegalStateException) {
                Timber.w(e, "WorkManager is not initialized")
                null
            }

        fun setEnabledState(enabled: Boolean) {
            isActive = enabled
            if (!enabled) {
                isSyncing = false
            }
        }

        fun activate(
            context: Context,
            intervalHours: Long = DEFAULT_INTERVAL_HOURS,
            runImmediately: Boolean = true,
        ) {
            val safeInterval = intervalHours.coerceAtLeast(1L)
            isActive = true
            enqueuePeriodicSync(context.applicationContext, safeInterval)
            if (runImmediately) {
                enqueueOneTimeSync(context.applicationContext, safeInterval)
            }
        }

        fun updateInterval(
            context: Context,
            intervalHours: Long,
        ) {
            if (!isActive) return
            enqueuePeriodicSync(context.applicationContext, intervalHours.coerceAtLeast(1L))
        }

        fun start(
            context: Context,
            intervalHours: Long = DEFAULT_INTERVAL_HOURS,
            fromBoot: Boolean = false,
        ) {
            val safeInterval = intervalHours.coerceAtLeast(1L)
            isActive = true

            if (fromBoot) {
                activate(context.applicationContext, safeInterval, runImmediately = true)
                return
            }

            enqueuePeriodicSync(context.applicationContext, safeInterval)

            val intent =
                Intent().apply {
                    component =
                        ComponentName(
                            context.packageName,
                            RepositoryService::class.java.name,
                        )
                    putExtra(INTERVAL_KEY, safeInterval)
                    putExtra(EXTRA_FROM_BOOT, false)
                }

            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    Timber.w(e, "startForegroundService blocked; enqueuing WorkManager fallback")
                    enqueueOneTimeSync(context.applicationContext, safeInterval)
                } else {
                    throw e
                }
            }
        }

        fun enqueueOneTimeSync(
            context: Context,
            intervalHours: Long = DEFAULT_INTERVAL_HOURS,
        ) {
            val wm = workManagerOrNull(context) ?: return
            val constraints =
                Constraints
                    .Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

            val request =
                OneTimeWorkRequestBuilder<RepositorySyncWorker>()
                    .setConstraints(constraints)
                    .setInputData(workDataOf(INTERVAL_KEY to intervalHours.coerceAtLeast(1L)))
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                    .build()

            wm.enqueueUniqueWork(UNIQUE_ONE_TIME_WORK, ExistingWorkPolicy.REPLACE, request)
        }

        fun enqueuePeriodicSync(
            context: Context,
            intervalHours: Long = DEFAULT_INTERVAL_HOURS,
        ) {
            val wm = workManagerOrNull(context) ?: return
            val clampedHours = intervalHours.coerceAtLeast(1L)
            val constraints =
                Constraints
                    .Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

            val request =
                PeriodicWorkRequestBuilder<RepositorySyncWorker>(clampedHours, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .setInputData(workDataOf(INTERVAL_KEY to clampedHours))
                    .build()

            wm.enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        fun stop(context: Context) {
            isActive = false
            isSyncing = false

            val intent = Intent(context, RepositoryService::class.java)
            context.stopService(intent)

            workManagerOrNull(context)?.apply {
                cancelUniqueWork(UNIQUE_ONE_TIME_WORK)
                cancelUniqueWork(UNIQUE_PERIODIC_WORK)
            }
        }
    }
}
