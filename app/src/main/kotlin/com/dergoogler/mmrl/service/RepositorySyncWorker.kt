package com.dergoogler.mmrl.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.dergoogler.mmrl.database.entity.Repo.Companion.toRepo
import com.dergoogler.mmrl.repository.RepositoryEntryPoints
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import timber.log.Timber

class RepositorySyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        try {
            val entryPoint =
                EntryPointAccessors.fromApplication(
                    applicationContext,
                    RepositoryEntryPoints::class.java,
                )

            val localRepository = entryPoint.localRepository()
            val modulesRepository = entryPoint.modulesRepository()
            val userPreferencesRepository = entryPoint.userPreferencesRepository()

            val prefs = userPreferencesRepository.data.first()
            val intervalHours =
                inputData
                    .getLong(RepositoryService.INTERVAL_KEY, 6L)
                    .coerceAtLeast(1L)

            val repos = localRepository.getRepoAll()

            var success = 0
            var failed = 0

            for (repo in repos) {
                val res =
                    runCatching { modulesRepository.getRepo(repo.url.toRepo()) }
                        .getOrElse {
                            if (it is CancellationException) throw it
                            Timber.e(it, "Worker sync failed for %s", repo.url)
                            failed++
                            null
                        }
                res?.onSuccess { success++ }?.onFailure { failed++ }
            }

            // Keep periodic cadence aligned with the configured interval
            RepositoryService.enqueuePeriodicSync(applicationContext, intervalHours)

            Timber.i(
                "RepositorySyncWorker finished: %d ok, %d failed (prefs=%s)",
                success,
                failed,
                prefs,
            )
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "RepositorySyncWorker failed")
            Result.retry()
        }
}
