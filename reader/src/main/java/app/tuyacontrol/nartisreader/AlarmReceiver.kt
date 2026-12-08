package app.tuyacontrol.nartisreader

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Будильник «пора читать»: поднимает службу, даже если её выгрузили из памяти. */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        ReaderLog.init(context)
        ReaderLog.i("Будильник: пора читать")
        ReaderService.start(context, ReaderService.ACTION_READ)
    }

    companion object {
        private const val REQUEST_CODE = 4101

        fun schedule(context: Context, at: Long) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pending = pending(context)
            try {
                when {
                    Build.VERSION.SDK_INT >= 31 -> {
                        if (am.canScheduleExactAlarms()) {
                            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
                        } else {
                            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
                        }
                    }

                    Build.VERSION.SDK_INT >= 23 ->
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)

                    else ->
                        am.setExact(AlarmManager.RTC_WAKEUP, at, pending)
                }
                ReaderLog.i("Следующее чтение: ${format(at)}")
            } catch (e: Exception) {
                ReaderLog.e("Не удалось поставить будильник", e)
            }
        }

        fun cancel(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            runCatching { am.cancel(pending(context)) }
        }

        private fun pending(context: Context): PendingIntent {
            val intent = Intent(context, AlarmReceiver::class.java)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
        }

        private fun format(time: Long): String =
            SimpleDateFormat("dd.MM HH:mm", Locale.ROOT).format(Date(time))
    }
}
