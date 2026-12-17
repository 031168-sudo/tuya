package app.tuyacontrol.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import app.tuyacontrol.DeviceUi
import app.tuyacontrol.MainActivity
import app.tuyacontrol.R
import app.tuyacontrol.data.AppLog
import app.tuyacontrol.data.HousePlan
import app.tuyacontrol.data.PlanFloor
import app.tuyacontrol.data.RoomSetting
import app.tuyacontrol.data.RoomStore
import app.tuyacontrol.data.WeatherNow
import app.tuyacontrol.heating.HeatingStore
import app.tuyacontrol.ui.RoomTemp
import app.tuyacontrol.ui.deviceTemperature
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal data class WidgetReading(
    val temp: RoomTemp?,
    val setpoint: Double?,
)

internal data class WidgetRoom(
    val id: String,
    val name: String,
    val value: Double?,
    val stale: Boolean,
    val setpoint: Double?,
)

internal data class WidgetSnapshot(
    val updatedAt: Long,
    val rooms: List<WidgetRoom>,
    val outdoorTemp: Double? = null,
    val weatherCode: Int? = null,
    val weatherIsDay: Boolean = true,
)

/** Максимум строк в каждой колонке (10 комнат в двух колонках по 5). */
internal const val MAX_COLUMN_ROWS = 5

/**
 * Комнаты всех этажей (включая Летнюю кухню) в порядке плана:
 * только комнаты с назначенным датчиком температуры и с названием из настроек комнаты.
 */
internal fun buildWidgetRooms(
    floors: List<PlanFloor>,
    settings: Map<String, RoomSetting>,
    readingOf: (String) -> WidgetReading?,
): List<WidgetRoom> = floors.flatMap { floor ->
    floor.rooms.mapNotNull { room ->
        val setting = settings[room.id] ?: return@mapNotNull null
        val deviceId = setting.deviceId ?: return@mapNotNull null
        val reading = readingOf(deviceId)
        WidgetRoom(
            id = room.id,
            name = setting.name ?: room.name,
            value = reading?.temp?.value,
            stale = reading?.temp?.stale ?: false,
            setpoint = reading?.setpoint,
        )
    }
}

/** Две колонки по 5 строк: левая чуть больше или равна правой. */
internal fun splitWidgetColumns(rooms: List<WidgetRoom>): Pair<List<WidgetRoom>, List<WidgetRoom>> {
    val shown = rooms.take(MAX_COLUMN_ROWS * 2)
    val left = ((shown.size + 1) / 2).coerceAtMost(MAX_COLUMN_ROWS)
    return shown.take(left) to shown.drop(left)
}

/** Иконка комнаты по названию: у пользовательских комнат — универсальная «комната». */
internal enum class RoomIcon { LIVING, BED, KITCHEN, BATH, DOOR, SUMMER, ROOM }

internal fun roomIcon(name: String): RoomIcon {
    val n = name.lowercase(Locale("ru"))
    return when {
        "гостин" in n -> RoomIcon.LIVING
        "спальн" in n -> RoomIcon.BED
        "летн" in n -> RoomIcon.SUMMER
        "кухн" in n -> RoomIcon.KITCHEN
        "ванн" in n || "сануз" in n || "туалет" in n -> RoomIcon.BATH
        "коридор" in n || "прихож" in n || "тамбур" in n || "холл" in n -> RoomIcon.DOOR
        else -> RoomIcon.ROOM
    }
}

internal fun roomIconRes(icon: RoomIcon): Int = when (icon) {
    RoomIcon.LIVING -> R.drawable.widget_ic_living
    RoomIcon.BED -> R.drawable.widget_ic_bed
    RoomIcon.KITCHEN -> R.drawable.widget_ic_kitchen
    RoomIcon.BATH -> R.drawable.widget_ic_bath
    RoomIcon.DOOR -> R.drawable.widget_ic_door
    RoomIcon.SUMMER -> R.drawable.widget_ic_summer
    RoomIcon.ROOM -> R.drawable.widget_ic_room
}

/** Иконка состояния погоды из прогноза (WMO-код WeatherNow). */
internal enum class WeatherIcon { SUN, MOON, PARTLY, CLOUD, FOG, RAIN, SNOW, THUNDER }

internal fun weatherIcon(code: Int?, isDay: Boolean): WeatherIcon? {
    if (code == null) return null
    return when (WeatherNow.kind(code)) {
        WeatherNow.Kind.CLEAR -> if (isDay) WeatherIcon.SUN else WeatherIcon.MOON
        WeatherNow.Kind.PARTLY -> WeatherIcon.PARTLY
        WeatherNow.Kind.CLOUDY -> WeatherIcon.CLOUD
        WeatherNow.Kind.FOG -> WeatherIcon.FOG
        WeatherNow.Kind.DRIZZLE, WeatherNow.Kind.RAIN -> WeatherIcon.RAIN
        WeatherNow.Kind.SNOW -> WeatherIcon.SNOW
        WeatherNow.Kind.THUNDER -> WeatherIcon.THUNDER
        WeatherNow.Kind.UNKNOWN -> null
    }
}

internal fun weatherIconRes(icon: WeatherIcon): Int = when (icon) {
    WeatherIcon.SUN -> R.drawable.widget_ic_weather_sun
    WeatherIcon.MOON -> R.drawable.widget_ic_weather_moon
    WeatherIcon.PARTLY -> R.drawable.widget_ic_weather_partly
    WeatherIcon.CLOUD -> R.drawable.widget_ic_weather_cloud
    WeatherIcon.FOG -> R.drawable.widget_ic_weather_fog
    WeatherIcon.RAIN -> R.drawable.widget_ic_weather_rain
    WeatherIcon.SNOW -> R.drawable.widget_ic_weather_snow
    WeatherIcon.THUNDER -> R.drawable.widget_ic_weather_thunder
}

/**
 * Уставка для полоски виджета: только у настоящих термостатов/обогревателей
 * (temp_set, set_temp, пороги нагрева). Датчикам температуры уставка не положена —
 * их пороги тревоги (maxtemp_set и т.п.) не должны включать движок.
 */
internal fun widgetSetpoint(device: DeviceUi): Double? {
    if (device.isSensor) return null
    val code = when {
        "temp_set" in device.status || "temp_set" in device.spec -> "temp_set"
        "set_temp" in device.status || "set_temp" in device.spec -> "set_temp"
        "heating_temp_stop" in device.status && "heating_temp_start" in device.status -> "heating_temp_stop"
        else -> return null
    }
    val raw = device.status[code] as? Number
        ?: device.status[code]?.toString()?.toDoubleOrNull()
        ?: return null
    val scale = device.spec[code]?.scale ?: 0
    return raw.toDouble() / Math.pow(10.0, scale.toDouble())
}

/**
 * Ступень полоски 0..20 (0°..уставка), -1 — движок не показывать (нет уставки или показания).
 * Кружок нарисован внутри готовых drawable-ступеней и всегда виден целиком,
 * в том числе у левого и правого края.
 */
internal fun widgetBarLevel(value: Double?, setpoint: Double?): Int {
    val sp = setpoint?.takeIf { it.isFinite() && it > 0.0 } ?: return -1
    val v = value ?: return -1
    return ((v / sp).coerceIn(0.0, 1.0) * BAR_STEPS).roundToInt().coerceIn(0, BAR_STEPS)
}

internal const val BAR_STEPS = 20

private const val PREFS = "room_temps_widget"
private const val KEY_SNAPSHOT = "snapshot"

internal fun loadWidgetSnapshot(context: Context): WidgetSnapshot? = try {
    val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val text = prefs.getString(KEY_SNAPSHOT, null)
    if (text == null) null else {
        val root = JSONObject(text)
        val arr = root.optJSONArray("rooms")
        if (arr == null) null else {
            val rooms = (0 until arr.length()).mapNotNull { i ->
                val r = arr.optJSONObject(i) ?: return@mapNotNull null
                val raw = r.opt("value")
                val rawSetpoint = r.opt("setpoint")
                WidgetRoom(
                    id = r.optString("id"),
                    name = r.optString("name"),
                    value = (raw as? Number)?.toDouble(),
                    stale = r.optBoolean("stale", false),
                    setpoint = (rawSetpoint as? Number)?.toDouble(),
                )
            }
            WidgetSnapshot(
                updatedAt = root.optLong("updatedAt", 0L),
                rooms = rooms,
                outdoorTemp = (root.opt("outdoorTemp") as? Number)?.toDouble(),
                weatherCode = (root.opt("weatherCode") as? Number)?.toInt(),
                weatherIsDay = root.optBoolean("weatherIsDay", true),
            )
        }
    }
} catch (e: Exception) {
    AppLog.e("Виджет: не удалось прочитать сохранённые температуры", e)
    null
}

internal fun saveWidgetSnapshot(context: Context, snapshot: WidgetSnapshot) {
    val arr = JSONArray()
    snapshot.rooms.forEach { r ->
        arr.put(
            JSONObject()
                .put("id", r.id)
                .put("name", r.name)
                .put("value", r.value ?: JSONObject.NULL)
                .put("stale", r.stale)
                .put("setpoint", r.setpoint ?: JSONObject.NULL),
        )
    }
    val root = JSONObject()
        .put("updatedAt", snapshot.updatedAt)
        .put("rooms", arr)
        .put("outdoorTemp", snapshot.outdoorTemp ?: JSONObject.NULL)
        .put("weatherCode", snapshot.weatherCode ?: JSONObject.NULL)
        .put("weatherIsDay", snapshot.weatherIsDay)
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_SNAPSHOT, root.toString()).apply()
}

/** Виджет «Температура в доме» на домашнем экране: все комнаты с датчиками в двух колонках. */
class RoomTempsWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        renderAll(context)
        schedule(context)
        enqueueRefresh(context)
    }

    override fun onEnabled(context: Context) {
        schedule(context)
        enqueueRefresh(context)
    }

    override fun onDisabled(context: Context) {
        val wm = WorkManager.getInstance(context.applicationContext)
        wm.cancelUniqueWork(WORK_PERIODIC)
        wm.cancelUniqueWork(WORK_NOW)
    }

    companion object {
        const val ACTION_OPEN_ROOM = "app.tuyacontrol.action.OPEN_ROOM"
        const val ACTION_OPEN_MAP = "app.tuyacontrol.action.OPEN_MAP"
        const val EXTRA_ROOM = "app.tuyacontrol.extra.ROOM"

        private const val WORK_PERIODIC = "room_temps_widget"
        private const val WORK_NOW = "room_temps_widget_now"

        private val network = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Фоновое обновление температур раз в 15 минут (минимальный шаг WorkManager). */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<RoomTempsWorker>(15, TimeUnit.MINUTES)
                .setConstraints(network)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(WORK_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun enqueueRefresh(context: Context) {
            val request = OneTimeWorkRequestBuilder<RoomTempsWorker>()
                .setConstraints(network)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NOW, ExistingWorkPolicy.REPLACE, request)
        }

        /** Обновить виджет по свежему списку устройств из приложения. */
        fun updateFromDevices(context: Context, devices: List<DeviceUi>) {
            val ctx = context.applicationContext
            val byId = devices.associateBy { it.id }
            val rooms = buildWidgetRooms(HousePlan.load(ctx), RoomStore(ctx).load()) { deviceId ->
                byId[deviceId]?.let { d ->
                    WidgetReading(deviceTemperature(d), widgetSetpoint(d))
                }
            }
            val heating = HeatingStore(ctx).load()
            val old = loadWidgetSnapshot(ctx)
            val outdoorId = heating.outdoorSensorId?.takeIf { it.isNotBlank() && it != "-" }
            val outdoorTemp = if (outdoorId != null) {
                byId[outdoorId]?.let { d -> deviceTemperature(d)?.value } ?: old?.outdoorTemp
            } else {
                null
            }
            val weather = WeatherNow(ctx).last(heating.latitude, heating.longitude)
            saveWidgetSnapshot(
                ctx,
                WidgetSnapshot(
                    updatedAt = System.currentTimeMillis(),
                    rooms = rooms,
                    outdoorTemp = outdoorTemp,
                    weatherCode = weather?.code ?: old?.weatherCode,
                    weatherIsDay = weather?.isDay ?: old?.weatherIsDay ?: true,
                ),
            )
            renderAll(ctx)
        }

        fun renderAll(context: Context) {
            val ctx = context.applicationContext
            val manager = AppWidgetManager.getInstance(ctx)
            val ids = manager.getAppWidgetIds(ComponentName(ctx, RoomTempsWidget::class.java))
            if (ids.isEmpty()) return
            val snapshot = loadWidgetSnapshot(ctx)
            val views = buildWidgetViews(ctx, snapshot)
            for (id in ids) manager.updateAppWidget(id, views)
        }

        private fun buildWidgetViews(ctx: Context, snapshot: WidgetSnapshot?): RemoteViews {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_room_temps)
            val updated = snapshot?.updatedAt ?: 0L
            rv.setTextViewText(
                R.id.widget_updated,
                if (updated > 0) {
                    "обновлено " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(updated))
                } else {
                    "нет данных"
                },
            )
            // Шапка: иконка термометра, иконка погоды из прогноза и температура с уличного датчика
            // (не из прогноза) — тем же белым шрифтом, что и заголовок, без цветовой подсветки.
            rv.setTextViewText(
                R.id.widget_title,
                snapshot?.outdoorTemp?.let { formatTemp(it) } ?: "—",
            )
            val wIcon = weatherIcon(snapshot?.weatherCode, snapshot?.weatherIsDay ?: true)
            if (wIcon != null) {
                rv.setViewVisibility(R.id.widget_weather_icon, View.VISIBLE)
                rv.setImageViewResource(R.id.widget_weather_icon, weatherIconRes(wIcon))
            } else {
                rv.setViewVisibility(R.id.widget_weather_icon, View.GONE)
            }
            val rooms = snapshot?.rooms.orEmpty()
            val loaded = snapshot != null
            if (rooms.isEmpty()) {
                rv.setViewVisibility(R.id.widget_body, View.GONE)
                rv.setViewVisibility(R.id.widget_empty, View.VISIBLE)
                rv.setTextViewText(
                    R.id.widget_empty,
                    if (loaded) ctx.getString(R.string.widget_no_sensors) else "загрузка…",
                )
            } else {
                rv.setViewVisibility(R.id.widget_body, View.VISIBLE)
                rv.setViewVisibility(R.id.widget_empty, View.GONE)
                val (left, right) = splitWidgetColumns(rooms)
                bindColumn(ctx, rv, left, LEFT_ROWS, LEFT_ICONS, LEFT_NAMES, LEFT_TEMPS, LEFT_BARS)
                bindColumn(ctx, rv, right, RIGHT_ROWS, RIGHT_ICONS, RIGHT_NAMES, RIGHT_TEMPS, RIGHT_BARS)
            }
            val map = mapIntent(ctx)
            rv.setOnClickPendingIntent(R.id.widget_root, map)
            rv.setOnClickPendingIntent(R.id.widget_title, map)
            rv.setOnClickPendingIntent(R.id.widget_updated, map)
            return rv
        }

        private fun bindColumn(
            ctx: Context,
            rv: RemoteViews,
            rooms: List<WidgetRoom>,
            rows: IntArray,
            icons: IntArray,
            names: IntArray,
            temps: IntArray,
            bars: IntArray,
        ) {
            val mutedColor = ContextCompat.getColor(ctx, R.color.widget_pill_text_muted)
            val brightColor = ContextCompat.getColor(ctx, R.color.widget_pill_text)
            for (i in rows.indices) {
                val room = rooms.getOrNull(i)
                val rowId = rows[i]
                if (room == null) {
                    rv.setViewVisibility(rowId, View.GONE)
                    continue
                }
                rv.setViewVisibility(rowId, View.VISIBLE)
                rv.setImageViewResource(icons[i], roomIconRes(roomIcon(room.name)))
                rv.setTextViewText(names[i], room.name)
                val value = room.value
                val tempText: String
                val tempColor: Int
                val pillRes: Int
                when {
                    value != null && !room.stale -> {
                        tempText = formatTemp(value)
                        tempColor = brightColor
                        pillRes = pillRes(value)
                    }
                    value != null -> {
                        // Датчик не в сети или выключен — приглушённая плашка
                        tempText = formatTemp(value)
                        tempColor = mutedColor
                        pillRes = R.drawable.widget_pill_none
                    }
                    else -> {
                        tempText = "—"
                        tempColor = mutedColor
                        pillRes = R.drawable.widget_pill_none
                    }
                }
                rv.setTextViewText(temps[i], tempText)
                rv.setTextColor(temps[i], tempColor)
                rv.setInt(temps[i], "setBackgroundResource", pillRes)

                // Полоска: шкала от 0° до уставки, движок — на текущей температуре.
                // Нет уставки (или нет показания) — готовая пустая дорожка без движка.
                val level = widgetBarLevel(value, room.setpoint)
                rv.setImageViewResource(bars[i], BAR_RES[level + 1])
                rv.setOnClickPendingIntent(rowId, roomIntent(ctx, room.id))
            }
        }

        private fun formatTemp(value: Double): String =
            String.format(Locale("ru"), "%.1f°", value)

        private fun pillRes(value: Double): Int = when {
            value < 16.0 -> R.drawable.widget_pill_cold
            value < 19.5 -> R.drawable.widget_pill_cool
            value < 22.25 -> R.drawable.widget_pill_comfort
            value < 24.75 -> R.drawable.widget_pill_warm
            else -> R.drawable.widget_pill_hot
        }

        private fun roomIntent(ctx: Context, roomId: String): PendingIntent {
            val intent = Intent(ctx, MainActivity::class.java).apply {
                action = ACTION_OPEN_ROOM
                putExtra(EXTRA_ROOM, roomId)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            return PendingIntent.getActivity(
                ctx,
                (roomId + "|room").hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun mapIntent(ctx: Context): PendingIntent {
            val intent = Intent(ctx, MainActivity::class.java).apply {
                action = ACTION_OPEN_MAP
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            return PendingIntent.getActivity(
                ctx,
                1,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        // Индекс = уровень + 1: -1 (нет движка) -> widget_bar_empty, 0..20 -> позиция кружка
        private val BAR_RES = intArrayOf(
            R.drawable.widget_bar_empty,
            R.drawable.widget_bar_00, R.drawable.widget_bar_01, R.drawable.widget_bar_02, R.drawable.widget_bar_03,
            R.drawable.widget_bar_04, R.drawable.widget_bar_05, R.drawable.widget_bar_06, R.drawable.widget_bar_07,
            R.drawable.widget_bar_08, R.drawable.widget_bar_09, R.drawable.widget_bar_10, R.drawable.widget_bar_11,
            R.drawable.widget_bar_12, R.drawable.widget_bar_13, R.drawable.widget_bar_14, R.drawable.widget_bar_15,
            R.drawable.widget_bar_16, R.drawable.widget_bar_17, R.drawable.widget_bar_18, R.drawable.widget_bar_19,
            R.drawable.widget_bar_20,
        )

        private val LEFT_ROWS = intArrayOf(
            R.id.left_row1, R.id.left_row2, R.id.left_row3, R.id.left_row4, R.id.left_row5,
        )
        private val LEFT_ICONS = intArrayOf(
            R.id.left_icon1, R.id.left_icon2, R.id.left_icon3, R.id.left_icon4, R.id.left_icon5,
        )
        private val LEFT_NAMES = intArrayOf(
            R.id.left_name1, R.id.left_name2, R.id.left_name3, R.id.left_name4, R.id.left_name5,
        )
        private val LEFT_TEMPS = intArrayOf(
            R.id.left_temp1, R.id.left_temp2, R.id.left_temp3, R.id.left_temp4, R.id.left_temp5,
        )
        private val LEFT_BARS = intArrayOf(
            R.id.left_bar1, R.id.left_bar2, R.id.left_bar3, R.id.left_bar4, R.id.left_bar5,
        )
        private val RIGHT_ROWS = intArrayOf(
            R.id.right_row1, R.id.right_row2, R.id.right_row3, R.id.right_row4, R.id.right_row5,
        )
        private val RIGHT_ICONS = intArrayOf(
            R.id.right_icon1, R.id.right_icon2, R.id.right_icon3, R.id.right_icon4, R.id.right_icon5,
        )
        private val RIGHT_NAMES = intArrayOf(
            R.id.right_name1, R.id.right_name2, R.id.right_name3, R.id.right_name4, R.id.right_name5,
        )
        private val RIGHT_TEMPS = intArrayOf(
            R.id.right_temp1, R.id.right_temp2, R.id.right_temp3, R.id.right_temp4, R.id.right_temp5,
        )
        private val RIGHT_BARS = intArrayOf(
            R.id.right_bar1, R.id.right_bar2, R.id.right_bar3, R.id.right_bar4, R.id.right_bar5,
        )
    }
}
