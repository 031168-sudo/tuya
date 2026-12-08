package app.tuyacontrol.nartisreader

import android.bluetooth.BluetoothManager
import android.content.Context
import app.tuyacontrol.nartis.MeterReading
import app.tuyacontrol.nartis.NartisBle
import app.tuyacontrol.nartis.NartisDevice
import app.tuyacontrol.nartis.NartisMeter
import app.tuyacontrol.nartis.NusBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Один цикл: включить Bluetooth, найти свой счётчик, подключиться и прочитать DLMS. */
class MeterReader(private val context: Context, private val settings: Settings) {

    suspend fun readOnce(): MeterReading {
        if (!ensureBluetooth()) throw IOException("Bluetooth выключен")
        val ble = NartisBle(context) { ReaderLog.i("BLE: $it") }
        var bridge: NusBridge? = null
        try {
            val device = findMeter(ble) ?: throw IOException("счётчик не найден по Bluetooth")
            ReaderLog.i("Найден ${device.name} (${device.address}), RSSI ${device.rssi} дБм")
            ble.connect(device.address, settings.pin, bondIfNeeded = false)
            // Счётчику нужно немного времени после включения уведомлений
            delay(500)
            bridge = NusBridge(ble) { ReaderLog.i("Мост: $it") }.also { it.start() }
            return NartisMeter.read(bridge.port, settings.password) { ReaderLog.i("Счётчик: $it") }
        } finally {
            runCatching { bridge?.close() }
            runCatching { ble.close() }
        }
    }

    private suspend fun findMeter(ble: NartisBle): NartisDevice? {
        val address = settings.deviceAddress.trim()
        val serial = settings.serial.trim()
        if (address.isBlank() && serial.isBlank()) throw IOException("не задан счётчик")
        val found = CompletableDeferred<NartisDevice>()
        ble.startScan(
            onFound = { device ->
                val byAddress = address.isNotBlank() && device.address.equals(address, ignoreCase = true)
                val byName = serial.isNotBlank() && device.name.contains(serial, ignoreCase = true)
                if (byAddress || byName) {
                    found.complete(device)
                    ble.stopScan()
                }
            },
            onError = { message ->
                ReaderLog.e("Поиск: $message")
                found.completeExceptionally(IOException(message))
            },
        )
        return try {
            withTimeoutOrNull(20_000) { found.await() }
        } finally {
            ble.stopScan()
        }
    }

    private fun ensureBluetooth(): Boolean {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        val adapter = manager.adapter ?: return false
        if (!adapter.isEnabled) {
            @Suppress("DEPRECATION")
            runCatching { adapter.enable() }
            Thread.sleep(2_000)
        }
        return adapter.isEnabled
    }
}
