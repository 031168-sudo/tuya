package app.tuyacontrol.nartisreader

import app.tuyacontrol.nartis.MeterReading
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Тексты для ntfy: короткие, по-русски, без null. */
object MessageFormat {

    private val RU = Locale("ru", "RU")

    fun number(value: Double?, digits: Int = 2): String {
        if (value == null) return "—"
        val format = NumberFormat.getNumberInstance(RU)
        format.minimumFractionDigits = digits
        format.maximumFractionDigits = digits
        return format.format(value)
    }

    fun kwh(value: Double?): String = "${number(value)} кВт·ч"

    fun dateTime(time: Long): String =
        SimpleDateFormat("dd.MM, HH:mm", Locale.ROOT).format(Date(time))

    fun time(time: Long): String =
        SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(time))

    fun reading(reading: MeterReading, time: Long, manual: Boolean): Pair<String, String> {
        val title = if (reading.totalKwh != null) {
            "Счётчик: ${kwh(reading.totalKwh)}"
        } else {
            "Счётчик НАРТИС"
        }
        val lines = mutableListOf<String>()
        if (manual) lines += "По запросу"
        if (reading.t1Kwh != null || reading.t2Kwh != null || reading.t3Kwh != null) {
            lines += "Т1 ${number(reading.t1Kwh)} · Т2 ${number(reading.t2Kwh)} · Т3 ${number(reading.t3Kwh)}"
        }
        val power = reading.powerW
        if (power != null) {
            lines += "Сейчас: ${number(power / 1000.0)} кВт"
        }
        val voltages = listOfNotNull(reading.voltageA, reading.voltageB, reading.voltageC)
        if (voltages.isNotEmpty()) {
            lines += "Напряжение: ${voltages.joinToString("/") { number(it, 1) }} В"
        }
        val currents = listOfNotNull(reading.currentA, reading.currentB, reading.currentC)
        if (currents.isNotEmpty()) {
            lines += "Ток: ${currents.joinToString("/") { number(it, 2) }} А"
        }
        if (reading.frequency != null) {
            lines += "Частота: ${number(reading.frequency)} Гц"
        }
        lines += dateTime(time)
        return title to lines.joinToString("\n")
    }

    /** Строка для «статуса» и оповещений: «12 345,67 кВт·ч, 08.12, 14:30». */
    fun readingText(reading: MeterReading, time: Long): String =
        "${kwh(reading.totalKwh)}, ${dateTime(time)}"

    fun daily(totals: DailyTotals): Pair<String, String> {
        // date хранится как yyyy-MM-dd, а в сообщении нужен день.месяц
        val shortDate = if (totals.date.length >= 10) {
            totals.date.substring(8, 10) + "." + totals.date.substring(5, 7)
        } else {
            totals.date
        }
        val title = "Итог за $shortDate"
        val lines = mutableListOf<String>()
        lines += "Расход: ${kwh(totals.total)}"
        if (totals.t1 != null || totals.t2 != null || totals.t3 != null) {
            lines += "Т1 ${number(totals.t1)} · Т2 ${number(totals.t2)} · Т3 ${number(totals.t3)}"
        }
        lines += "Показаний за день: ${totals.readings}"
        if (!totals.complete) {
            lines += "Неполный день: не было данных до начала суток"
        }
        return title to lines.joinToString("\n")
    }
}
