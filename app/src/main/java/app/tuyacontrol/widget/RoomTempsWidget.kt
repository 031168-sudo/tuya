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
import app.tuyacontrol.ui.RoomTemp
import app.tuyacontrol.ui.deviceTemperature
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

internal data class WidgetRoom(
    val id: String,
    val name: String,
    val value: Double?,
    val stale: Boolean,
)

internal data class WidgetFloor(
    val id: String,
    val title: String,
    val rooms: List<WidgetRoom>,
)

internal data class WidgetSnapshot(
    val updatedAt: Long,
    val floors: List<WidgetFloor>,
)

/**
 * Комнаты 1-го и 2-го этажа для виджета: только те, у которых в настройках комнаты выбран датчик
 * температуры. Название — из настроек комнаты, иначе из плана.
 */
internal fun buildWidgetFloors(
    floors: List<PlanFloor>,
    settings: Map<String, RoomSetting>,
    tempOf: (String) -> RoomTemp?,
): List<WidgetFloor> {
    val chosen = floors.filter { it.id == "floor1" || it.id == "floor2" }
        .ifEmpty { floors.take(2) }
    return chosen.map { floor ->
        WidgetFloor(
            id = floor.id,
            title = floor.title,
            rooms = floor.rooms.mapNotNull { room ->
                val setting = settings[room.id] ?: return@mapNotNull null
                val deviceId = setting.deviceId ?: return@mapNotNull null
                val temp = tempOf(deviceId)
                WidgetRoom(
                    id = room.id,
                    name = setting.name ?: room.name,
                    value = temp?.value,
                    stale = temp?.stale ?: false,
                )
            },
        )
    }
}

private const val PREFS = "room_temps_widget"
private const val KEY_SNAPSHOT = "snapshot"

internal fun loadWidgetSnapshot(context: Context): WidgetSnapshot? = try {
    val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val text = prefs.getString(KEY_SNAPSHOT, null)
    if (text == null) null else {
        val root = JSONObject(text)
        val floorsArr = root.optJSONArray("floors") ?: JSONArray()
        val floors = (0 until floorsArr.length()).mapNotNull { i ->
            val f = floorsArr.optJSONObject(i) ?: return@mapNotNull null
            val roomsArr = f.optJSONArray("rooms") ?: JSONArray()
            WidgetFloor(
                id = f.optString("id"),
                title = f.optString("title"),
                rooms = (0 until roomsArr.length()).mapNotNull { j ->
                    val r = roomsArr.optJSONObject(j) ?: return@mapNotNull null
                    val raw = r.opt("value")
                    WidgetRoom(
                        id = r.optString("id"),
                        name = r.optString("name"),
                        value = (raw as? Number)?.toDouble(),
                        stale = r.optBoolean("stale", false),
                    )
                },
            )
        }
        WidgetSnapshot(root.optLong("updatedAt", 0L), floors)
    }
} catch (e: Exception) {
    AppLog.e("Виджет: не удалось прочитать сохранённые температуры", e)
    null
}

internal fun saveWidgetSnapshot(context: Context, snapshot: WidgetSnapshot) {
    val floors = JSONArray()
    snapshot.floors.forEach { f ->
        val rooms = JSONArray()
        f.rooms.forEach { r ->
            rooms.put(
                JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("value", r.value ?: JSONObject.NULL)
                    .put("stale", r.stale),
            )
        }
        floors.put(JSONObject().put("id", f.id).put("title", f.title).put("rooms", rooms))
    }
    val root = JSONObject().put("updatedAt", snapshot.updatedAt).put("floors", floors)
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_SNAPSHOT, root.toString()).apply()
}

/** Виджет «Температура в доме» на домашнем экране: комнаты 1-го и 2-го этажа в двух колонках. */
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
            val floors = buildWidgetFloors(HousePlan.load(ctx), RoomStore(ctx).load()) { deviceId ->
                byId[deviceId]?.let { deviceTemperature(it) ?: RoomTemp(null, false) }
            }
            saveWidgetSnapshot(ctx, WidgetSnapshot(System.currentTimeMillis(), floors))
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
            val loaded = snapshot != null
            bindFloor(
                ctx, rv, loaded,
                snapshot?.floors?.firstOrNull { it.id == "floor1" }?.rooms,
                F1_ROWS, F1_NAMES, F1_TEMPS, R.id.f1_empty,
            )
            bindFloor(
                ctx, rv, loaded,
                snapshot?.floors?.firstOrNull { it.id == "floor2" }?.rooms,
                F2_ROWS, F2_NAMES, F2_TEMPS, R.id.f2_empty,
            )
            val map = mapIntent(ctx)
            rv.setOnClickPendingIntent(R.id.widget_root, map)
            rv.setOnClickPendingIntent(R.id.widget_title, map)
            rv.setOnClickPendingIntent(R.id.widget_updated, map)
            return rv
        }

        private fun bindFloor(
            ctx: Context,
            rv: RemoteViews,
            loaded: Boolean,
            rooms: List<WidgetRoom>?,
            rows: IntArray,
            names: IntArray,
            temps: IntArray,
            emptyId: Int,
        ) {
            val list = rooms.orEmpty()
            rv.setViewVisibility(emptyId, if (list.isEmpty()) View.VISIBLE else View.GONE)
            if (list.isEmpty()) {
                rv.setTextViewText(
                    emptyId,
                    if (loaded) ctx.getString(R.string.widget_no_sensors) else "загрузка…",
                )
            }
            val subColor = ContextCompat.getColor(ctx, R.color.widget_text_sub)
            val chipTextColor = ContextCompat.getColor(ctx, R.color.widget_chip_text)
            for (i in rows.indices) {
                val room = list.getOrNull(i)
                val rowId = rows[i]
                if (room == null) {
                    rv.setViewVisibility(rowId, View.GONE)
                    continue
                }
                rv.setViewVisibility(rowId, View.VISIBLE)
                rv.setTextViewText(names[i], room.name)
                val value = room.value
                when {
                    value != null && !room.stale -> {
                        rv.setTextViewText(temps[i], formatTemp(value))
                        rv.setTextColor(temps[i], chipTextColor)
                        rv.setInt(temps[i], "setBackgroundResource", chipRes(value))
                    }
                    value != null -> {
                        // Датчик не в сети или выключен — показываем серым, без цветной плашки
                        rv.setTextViewText(temps[i], formatTemp(value))
                        rv.setTextColor(temps[i], subColor)
                        rv.setInt(temps[i], "setBackgroundResource", R.drawable.widget_chip_none)
                    }
                    else -> {
                        rv.setTextViewText(temps[i], "—")
                        rv.setTextColor(temps[i], subColor)
                        rv.setInt(temps[i], "setBackgroundResource", R.drawable.widget_chip_none)
                    }
                }
                rv.setOnClickPendingIntent(rowId, roomIntent(ctx, room.id))
            }
        }

        private fun formatTemp(value: Double): String =
            String.format(Locale("ru"), "%.1f°", value)

        /** Ближайшая точка шкалы температур с «Карты» (14°/18°/21°/23.5°/26°). */
        private fun chipRes(value: Double): Int = when {
            value < 16.0 -> R.drawable.widget_chip_cold
            value < 19.5 -> R.drawable.widget_chip_cool
            value < 22.25 -> R.drawable.widget_chip_comfort
            value < 24.75 -> R.drawable.widget_chip_warm
            else -> R.drawable.widget_chip_hot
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

        private val F1_ROWS = intArrayOf(
            R.id.f1_row1, R.id.f1_row2, R.id.f1_row3, R.id.f1_row4, R.id.f1_row5, R.id.f1_row6,
        )
        private val F1_NAMES = intArrayOf(
            R.id.f1_name1, R.id.f1_name2, R.id.f1_name3, R.id.f1_name4, R.id.f1_name5, R.id.f1_name6,
        )
        private val F1_TEMPS = intArrayOf(
            R.id.f1_temp1, R.id.f1_temp2, R.id.f1_temp3, R.id.f1_temp4, R.id.f1_temp5, R.id.f1_temp6,
        )
        private val F2_ROWS = intArrayOf(
            R.id.f2_row1, R.id.f2_row2, R.id.f2_row3, R.id.f2_row4, R.id.f2_row5, R.id.f2_row6,
        )
        private val F2_NAMES = intArrayOf(
            R.id.f2_name1, R.id.f2_name2, R.id.f2_name3, R.id.f2_name4, R.id.f2_name5, R.id.f2_name6,
        )
        private val F2_TEMPS = intArrayOf(
            R.id.f2_temp1, R.id.f2_temp2, R.id.f2_temp3, R.id.f2_temp4, R.id.f2_temp5, R.id.f2_temp6,
        )
    }
}
