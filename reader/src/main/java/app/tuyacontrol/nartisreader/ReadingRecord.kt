package app.tuyacontrol.nartisreader

import org.json.JSONObject

/** Одно показание, сохранённое на телефоне. */
data class ReadingRecord(
    val time: Long,
    val total: Double?,
    val t1: Double?,
    val t2: Double?,
    val t3: Double?,
    val power: Double?,
    val voltageA: Double?,
    val voltageB: Double?,
    val voltageC: Double?,
    val currentA: Double?,
    val currentB: Double?,
    val currentC: Double?,
    val neutralCurrent: Double?,
    val frequency: Double?,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("time", time)
        putOpt("total", total)
        putOpt("t1", t1)
        putOpt("t2", t2)
        putOpt("t3", t3)
        putOpt("power", power)
        putOpt("voltageA", voltageA)
        putOpt("voltageB", voltageB)
        putOpt("voltageC", voltageC)
        putOpt("currentA", currentA)
        putOpt("currentB", currentB)
        putOpt("currentC", currentC)
        putOpt("neutralCurrent", neutralCurrent)
        putOpt("frequency", frequency)
    }

    companion object {
        fun fromJson(o: JSONObject): ReadingRecord = ReadingRecord(
            time = o.optLong("time"),
            total = o.optDouble("total").takeUnless { it.isNaN() },
            t1 = o.optDouble("t1").takeUnless { it.isNaN() },
            t2 = o.optDouble("t2").takeUnless { it.isNaN() },
            t3 = o.optDouble("t3").takeUnless { it.isNaN() },
            power = o.optDouble("power").takeUnless { it.isNaN() },
            voltageA = o.optDouble("voltageA").takeUnless { it.isNaN() },
            voltageB = o.optDouble("voltageB").takeUnless { it.isNaN() },
            voltageC = o.optDouble("voltageC").takeUnless { it.isNaN() },
            currentA = o.optDouble("currentA").takeUnless { it.isNaN() },
            currentB = o.optDouble("currentB").takeUnless { it.isNaN() },
            currentC = o.optDouble("currentC").takeUnless { it.isNaN() },
            neutralCurrent = o.optDouble("neutralCurrent").takeUnless { it.isNaN() },
            frequency = o.optDouble("frequency").takeUnless { it.isNaN() },
        )
    }
}
