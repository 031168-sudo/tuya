package app.tuyacontrol.nartisreader

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

object Permissions {

    /** Поиск и подключение к счётчику: на 6–11 нужна геолокация, на 12+ — разрешения Bluetooth. */
    fun bluetooth(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 31 ->
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        Build.VERSION.SDK_INT >= 23 ->
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

        else -> true
    }

    fun notifications(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}
