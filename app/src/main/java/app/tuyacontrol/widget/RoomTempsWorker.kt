package app.tuyacontrol.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.tuyacontrol.ControlMode
import app.tuyacontrol.DeviceUi
import app.tuyacontrol.cloud.TuyaCloudClient
import app.tuyacontrol.data.AppLog
import app.tuyacontrol.data.CategoryStore
import app.tuyacontrol.data.CredentialsStore
import app.tuyacontrol.data.DeviceCache
import app.tuyacontrol.data.HousePlan
import app.tuyacontrol.data.RoomStore
import app.tuyacontrol.data.WeatherNow
import app.tuyacontrol.heating.HeatingStore
import app.tuyacontrol.rubetek.RubetekClient
import app.tuyacontrol.rubetek.RubetekMapper
import app.tuyacontrol.rubetek.RubetekStore
import app.tuyacontrol.ui.RoomTemp
import app.tuyacontrol.ui.deviceTemperature
import app.tuyacontrol.xiaomi.XiaomiHub
import app.tuyacontrol.xiaomi.XiaomiMapper

/** Фоновое обновление температур для виджета «Температура в доме». */
class RoomTempsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val manager = AppWidgetManager.getInstance(ctx)
        val ids = manager.getAppWidgetIds(ComponentName(ctx, RoomTempsWidget::class.java))
        if (ids.isEmpty()) return Result.success()
        try {
            refreshRoomTemps(ctx)
        } catch (e: Exception) {
            AppLog.e("Виджет: температуры не обновлены", e)
        }
        return Result.success()
    }
}

/**
 * Запрашивает свежие показания только датчиков, привязанных к комнатам (все этажи, включая Летнюю кухню).
 * Если источник недоступен — для его комнат остаются прежние значения, время обновления не меняется.
 */
internal suspend fun refreshRoomTemps(context: Context): Boolean {
    val ctx = context.applicationContext
    val settings = RoomStore(ctx).load()
    val floors = HousePlan.load(ctx)
    val roomDevices = floors
        .flatMap { it.rooms }
        .mapNotNull { r -> settings[r.id]?.deviceId }
        .distinct()
    val heating = HeatingStore(ctx).load()
    val outdoorId = heating.outdoorSensorId?.takeIf { it.isNotBlank() && it != "-" }
    val neededDevices = (roomDevices + listOfNotNull(outdoorId)).distinct()
    val old = loadWidgetSnapshot(ctx)
    val weather = runCatching { WeatherNow(ctx).get(heating.latitude, heating.longitude) }
        .onFailure { AppLog.e("Виджет: погода не получена", it) }
        .getOrNull()
    val weatherCode = weather?.code ?: old?.weatherCode
    val weatherIsDay = weather?.isDay ?: old?.weatherIsDay ?: true

    if (neededDevices.isEmpty()) {
        saveWidgetSnapshot(
            ctx,
            WidgetSnapshot(
                updatedAt = System.currentTimeMillis(),
                rooms = buildWidgetRooms(floors, settings) { null },
                outdoorTemp = null,
                weatherCode = weatherCode,
                weatherIsDay = weatherIsDay,
            ),
        )
        RoomTempsWidget.renderAll(ctx)
        return true
    }

    val prefs = CategoryStore(ctx).devicePrefs()
    val oldRooms = old?.rooms?.associateBy { it.id }.orEmpty()
    val oldByDevice = LinkedHashMap<String, WidgetReading>()
    for ((roomId, setting) in settings) {
        val dev = setting.deviceId ?: continue
        val oldRoom = oldRooms[roomId] ?: continue
        oldByDevice[dev] = WidgetReading(RoomTemp(oldRoom.value, oldRoom.stale), oldRoom.setpoint)
    }

    val attempted = mutableSetOf<String>()
    val fresh = mutableMapOf<String, DeviceUi>()

    // Tuya: один listDevices на всё, чтобы не тратить лимит запросов
    val tuyaIds = neededDevices.filterNot { RubetekMapper.isRubetek(it) || XiaomiMapper.isXiaomi(it) }
    if (tuyaIds.isNotEmpty()) {
        val creds = CredentialsStore(ctx).load()
        if (creds != null) {
            val cache = DeviceCache(ctx).load().associateBy { it.id }
            val client = TuyaCloudClient(creds)
            val cloudDevices = runCatching { client.listDevices() }
                .onFailure { AppLog.e("Виджет: список Tuya не получен", it) }
                .getOrNull()
            if (cloudDevices != null) {
                val byId = cloudDevices.associateBy { it.id }
                for (id in tuyaIds) {
                    val cd = byId[id]
                    if (cd == null) {
                        // Устройства больше нет в облаке — комната покажет «—»
                        attempted += id
                        continue
                    }
                    val cached = cache[id]
                    var status = cd.status?.takeIf { it.isNotEmpty() }
                        ?: runCatching { client.getStatus(id) }
                            .onFailure { AppLog.e("Виджет: статус $id не получен", it) }
                            .getOrNull()
                    if (status == null) continue
                    // Термостаты: температура лежит в shadow (Things Data Model)
                    val cachedStatus = cached?.status.orEmpty()
                    val looksThermostat = "real_temp" in cachedStatus || "set_temp" in cachedStatus ||
                        cd.productName.contains("thermostat", ignoreCase = true) ||
                        cd.productName.contains("TC02W", ignoreCase = true)
                    if (looksThermostat && ("real_temp" !in status || "set_temp" !in status)) {
                        val shadow = runCatching { client.getShadowProperties(id) }.getOrNull().orEmpty()
                        if (shadow.isNotEmpty()) {
                            status = status + shadow.filterKeys { it !in status }
                        }
                    }
                    val spec = cached?.spec ?: runCatching { client.getSpecification(id) }.getOrDefault(emptyMap())
                    val base = cached ?: DeviceUi(
                        id = id,
                        name = cd.name,
                        online = cd.online,
                        productName = cd.productName,
                        category = cd.category,
                        status = emptyMap(),
                        spec = spec,
                    )
                    val withData = base.copy(
                        status = status,
                        online = cd.online,
                        spec = if (base.spec.isEmpty()) spec else base.spec,
                    )
                    fresh[id] = withData.copy(
                        tempOnlyWhenOn = prefs[id]?.tempWhenOn ?: withData.defaultTempOnlyWhenOn,
                    )
                    attempted += id
                }
            }
        }
    }

    // Rubetek
    val rbIds = neededDevices.filter { RubetekMapper.isRubetek(it) }
    if (rbIds.isNotEmpty()) {
        val store = RubetekStore(ctx)
        if (store.refreshToken != null) {
            runCatching {
                val list = RubetekClient(store).allDevices().associateBy { it.id }
                for (id in rbIds) {
                    val d = list[id]
                    if (d != null) {
                        fresh[id] = d.copy(tempOnlyWhenOn = prefs[id]?.tempWhenOn ?: d.defaultTempOnlyWhenOn)
                    }
                    attempted += id
                }
            }.onFailure { AppLog.e("Виджет: Rubetek не обновлён", it) }
        }
    }

    // Xiaomi: Wi-Fi, если не вышло — облако Mi Home
    val miIds = neededDevices.filter { XiaomiMapper.isXiaomi(it) }
    if (miIds.isNotEmpty()) {
        val hub = XiaomiHub(ctx)
        if (hub.connected || hub.store.devices.isNotEmpty()) {
            runCatching {
                val list = hub.poll(ControlMode.AUTO, reloadList = false, allowListRefresh = false).associateBy { it.id }
                for (id in miIds) {
                    val d = list[id]
                    if (d != null) {
                        fresh[id] = d.copy(tempOnlyWhenOn = prefs[id]?.tempWhenOn ?: d.defaultTempOnlyWhenOn)
                    }
                    attempted += id
                }
            }.onFailure { AppLog.e("Виджет: Xiaomi не обновлён", it) }
        }
    }

    if (attempted.isEmpty()) return false

    val newRooms = buildWidgetRooms(floors, settings) { devId ->
        if (devId in attempted) {
            fresh[devId]?.let { d -> WidgetReading(deviceTemperature(d), widgetSetpoint(d)) }
        } else {
            oldByDevice[devId]
        }
    }
    val outdoorTemp = if (outdoorId == null) {
        null
    } else if (outdoorId in attempted) {
        fresh[outdoorId]?.let { d -> deviceTemperature(d)?.value }
    } else {
        old?.outdoorTemp
    }
    saveWidgetSnapshot(
        ctx,
        WidgetSnapshot(
            updatedAt = System.currentTimeMillis(),
            rooms = newRooms,
            outdoorTemp = outdoorTemp,
            weatherCode = weatherCode,
            weatherIsDay = weatherIsDay,
        ),
    )
    RoomTempsWidget.renderAll(ctx)
    return true
}
