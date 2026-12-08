package app.tuyacontrol.nartisreader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** После перезагрузки или обновления приложения снова поднимает службу, если она включена. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        ReaderLog.init(context)
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val settings = Settings(context)
        if (!settings.serviceEnabled || !settings.isConfigured()) return
        ReaderLog.i("Загрузка/обновление: запускаю службу")
        ReaderService.start(context, ReaderService.ACTION_BOOT)
    }
}
