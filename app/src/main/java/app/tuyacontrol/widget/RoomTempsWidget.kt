package app.tuyacontrol.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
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
import app.tuyacontrol.ui.RoomTemp
import app.tuyacontrol.ui.deviceTemperature
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal data class WidgetRoom(
    val id: String,
    val name: String,
    val value: Double?,
    val stale: Boolean,
)

internal data class WidgetSnapshot(
    val updatedAt: Long,
    val rooms: List<WidgetRoom>,
)

/** Максимум строк в каждой колонке (12 комнат в двух колонках). */
internal const val MAX_COLUMN_ROWS = 6

/**
 * Плоский список комнат всех этажей (включая Летнюю кухню) в порядке плана:
 * только комнаты с назначенным датчиком температуры и с названием из настроек комнаты.
 */
internal fun buildWidgetRooms(
    floors: List<PlanFloor>,
    settings: Map<String, RoomSetting>,
    tempOf: (String) -> RoomTemp?,
): List<WidgetRoom> = floors.flatMap { floor ->
    floor.rooms.mapNotNull { room ->
        val setting = settings[room.id] ?: return@mapNotNull null
        val deviceId = setting.deviceId ?: return@mapNotNull null
        val temp = tempOf(deviceId)
        WidgetRoom(
            id = room.id,
            name = setting.name ?: room.name,
            value = temp?.value,
            stale = temp?.stale ?: false,
        )
    }
}

/** Две колонки: левая чуть больше или равна правой, не больше 6 строк в каждой. */
internal fun splitWidgetColumns(rooms: List<WidgetRoom>): Pair<List<WidgetRoom>, List<WidgetRoom>> {
    val shown = rooms.take(MAX_COLUMN_ROWS * 2)
    val left = ((shown.size + 1) / 2).coerceAtMost(MAX_COLUMN_ROWS)
    return shown.take(left) to shown.drop(left)
}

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
                WidgetRoom(
                    id = r.optString("id"),
                    name = r.optString("name"),
                    value = (raw as? Number)?.toDouble(),
                    stale = r.optBoolean("stale", false),
                )
            }
            WidgetSnapshot(root.optLong("updatedAt", 0L), rooms)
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
                .put("stale", r.stale),
        )
    }
    val root = JSONObject().put("updatedAt", snapshot.updatedAt).put("rooms", arr)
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
                byId[deviceId]?.let { deviceTemperature(it) ?: RoomTemp(null, false) }
            }
            saveWidgetSnapshot(ctx, WidgetSnapshot(System.currentTimeMillis(), rooms))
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
                bindColumn(ctx, rv, left, LEFT_ROWS, LEFT_NAMES, LEFT_TEMPS)
                bindColumn(ctx, rv, right, RIGHT_ROWS, RIGHT_NAMES, RIGHT_TEMPS)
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
            names: IntArray,
            temps: IntArray,
        ) {
            val subColor = ContextCompat.getColor(ctx, R.color.widget_text_sub)
            for (i in rows.indices) {
                val room = rooms.getOrNull(i)
                val rowId = rows[i]
                if (room == null) {
                    rv.setViewVisibility(rowId, View.GONE)
                    continue
                }
                rv.setViewVisibility(rowId, View.VISIBLE)
                rv.setTextViewText(names[i], room.name)
                val value = room.value
                val tempText: String
                val tempColor: Int
                when {
                    value != null && !room.stale -> {
                        tempText = formatTemp(value)
                        tempColor = tempTextColor(ctx, value)
                    }
                    value != null -> {
                        // Датчик не в сети или выключен — показываем серым
                        tempText = formatTemp(value)
                        tempColor = subColor
                    }
                    else -> {
                        tempText = "—"
                        tempColor = subColor
                    }
                }
                rv.setTextViewText(temps[i], tempText)
                rv.setTextColor(temps[i], tempColor)
                rv.setOnClickPendingIntent(rowId, roomIntent(ctx, room.id))
            }
        }

        private fun formatTemp(value: Double): String =
            String.format(Locale("ru"), "%.1f°", value)

        // Цвет текста температуры: та же логика холодно → комфорт → жарко, но насыщеннее,
        // чтобы читалось на светлой подложке. Для тёмной темы — светлее.
        private val LIGHT_TEMP_STOPS = listOf(
            14.0 to Color.rgb(0x3F, 0x6F, 0xD8), // синий
            18.0 to Color.rgb(0x2C, 0x94, 0xA8), // бирюзовый
            21.0 to Color.rgb(0x2E, 0x9A, 0x57), // зелёный
            23.5 to Color.rgb(0xD6, 0x8A, 0x00), // янтарный
            26.0 to Color.rgb(0xD9, 0x4B, 0x38), // коралловый
        )
        private val NIGHT_TEMP_STOPS = listOf(
            14.0 to Color.rgb(0x7F, 0xA7, 0xFF),
            18.0 to Color.rgb(0x55, 0xC6, 0xDC),
            21.0 to Color.rgb(0x5F, 0xD0, 0x8D),
            23.5 to Color.rgb(0xF0, 0xB4, 0x4C),
            26.0 to Color.rgb(0xF4, 0x7C, 0x68),
        )

        private fun tempTextColor(ctx: Context, value: Double): Int {
            val night = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val stops = if (night) NIGHT_TEMP_STOPS else LIGHT_TEMP_STOPS
            val v = value.coerceIn(stops.first().first, stops.last().first)
            var i = 0
            while (i < stops.size - 2 && v >= stops[i + 1].first) i++
            val (t0, c0) = stops[i]
            val (t1, c1) = stops[i + 1]
            val f = ((v - t0) / (t1 - t0)).toFloat().coerceIn(0f, 1f)
            fun channel(a: Int, b: Int, shift: Int): Int {
                val x = (a shr shift) and 0xFF
                val y = (b shr shift) and 0xFF
                return (x + (y - x) * f).roundToInt().coerceIn(0, 255)
            }
            return Color.rgb(channel(c0, c1, 16), channel(c0, c1, 8), channel(c0, c1, 0))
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

        private val LEFT_ROWS = intArrayOf(
            R.id.left_row1, R.id.left_row2, R.id.left_row3, R.id.left_row4, R.id.left_row5, R.id.left_row6,
        )
        private val LEFT_NAMES = intArrayOf(
            R.id.left_name1, R.id.left_name2, R.id.left_name3, R.id.left_name4, R.id.left_name5, R.id.left_name6,
        )
        private val LEFT_TEMPS = intArrayOf(
            R.id.left_temp1, R.id.left_temp2, R.id.left_temp3, R.id.left_temp4, R.id.left_temp5, R.id.left_temp6,
        )
        private val RIGHT_ROWS = intArrayOf(
            R.id.right_row1, R.id.right_row2, R.id.right_row3, R.id.right_row4, R.id.right_row5, R.id.right_row6,
        )
        private val RIGHT_NAMES = intArrayOf(
            R.id.right_name1, R.id.right_name2, R.id.right_name3, R.id.right_name4, R.id.right_name5, R.id.right_name6,
        )
        private val RIGHT_TEMPS = intArrayOf(
            R.id.right_temp1, R.id.right_temp2, R.id.right_temp3, R.id.right_temp4, R.id.right_temp5, R.id.right_temp6,
        )
    }
}
