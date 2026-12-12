package app.tuyacontrol.background

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.tuyacontrol.data.AppLog
import app.tuyacontrol.data.NtfyStore
import app.tuyacontrol.nartis.NartisStore
import app.tuyacontrol.nartis.NtfyNartis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Забирает показания счётчика из ntfy, куда их отправляет читалка на даче.
 * Раз в 6 часов: бесплатный ntfy хранит сообщения 12 часов, поэтому
 * пропусков не будет.
 */
class NtfyNartisWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val topic = NtfyStore(context).dataTopic.trim()
        if (topic.isBlank()) return Result.success()
        return try {
            val snapshots = withContext(Dispatchers.IO) { NtfyNartis.fetch(topic) }
            val history = withContext(Dispatchers.IO) { NartisStore(context).merge(snapshots) }
            AppLog.i("НАРТИС ntfy: получено ${snapshots.size} показаний, в истории ${history.size}")
            Result.success()
        } catch (e: Exception) {
            AppLog.e("НАРТИС ntfy: не удалось забрать показания", e)
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "nartis_ntfy"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<NtfyNartisWorker>(6, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
