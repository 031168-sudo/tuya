package app.tuyacontrol.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tuyacontrol.energy.EnergyDevice
import app.tuyacontrol.energy.EnergyReports
import app.tuyacontrol.nartis.CompareRegister
import app.tuyacontrol.nartis.NartisCompare
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

private val SHORT_TIME = DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale("ru"))
private val FULL_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", Locale("ru"))

private fun compareTime(ms: Long, full: Boolean = false): String =
    (if (full) FULL_TIME else SHORT_TIME).format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

private fun plainKwh(v: Double): String =
    String.format(Locale("ru"), "%.2f", v)

private fun signedPlainKwh(v: Double): String {
    val sign = if (v >= 0) "+" else "−"
    return sign + plainKwh(abs(v))
}

private fun signedRub(v: Double): String {
    val sign = if (v >= 0) "+" else "−"
    return sign + EnergyReports.rub(abs(v))
}

private fun diffText(c: NartisCompare): String {
    if (abs(c.diffKwh) < 0.005) return "Расход совпадает"
    val word = if (c.diffKwh > 0) "Официальный больше на" else "Мои счётчики больше на"
    val pct = c.diffPercent?.let { String.format(Locale("ru"), " (%.1f%%)", abs(it)) }.orEmpty()
    return "$word ${EnergyReports.kwh(abs(c.diffKwh))}$pct"
}

/** Карточка сверки на экране «Энергия». */
@Composable
fun NartisCompareCard(
    compare: NartisCompare,
    hoursFiltered: Boolean,
    onOpen: () -> Unit,
) {
    if (!compare.available) {
        Text(
            "Сверка с НАРТИС: ${compare.reason ?: "пока нет данных"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        return
    }
    Card(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Сверка с НАРТИС",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "${compareTime(compare.fromTime)} — ${compareTime(compare.toTime)} · по показаниям",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            CompareValueRow("НАРТИС (оплата)", EnergyReports.kwh(compare.officialKwh), bold = true)
            CompareValueRow("Мои счётчики", EnergyReports.kwh(compare.mineKwh), bold = true)
            Spacer(Modifier.height(4.dp))
            Text(
                diffText(compare),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (compare.registers.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                CompareRegisterTable(compare.registers)
            }
            compare.officialCost?.let { official ->
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(6.dp))
                Text(
                    "По тарифам",
                    style = MaterialTheme.typography.bodyMedium,
                )
                CompareValueRow("НАРТИС", EnergyReports.rub(official), bold = true)
                CompareValueRow("Мои счётчики", EnergyReports.rub(compare.mineCost), bold = true)
                Text(
                    "разница ${signedRub(official - compare.mineCost)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (hoursFiltered) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Сверка — по показаниям счётчика, фильтр часов не учитывается.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            compare.notes.firstOrNull()?.let { note ->
                Spacer(Modifier.height(4.dp))
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Подробный экран сверки. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NartisCompareScreen(
    compare: NartisCompare?,
    devices: List<EnergyDevice>,
    onBack: () -> Unit,
    onReload: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Сверка с НАРТИС", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    IconButton(onClick = onReload) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Обновить")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (compare == null || !compare.available) {
                item {
                    Text(
                        compare?.reason ?: "Сверка ещё не рассчитана. Откройте «Энергию».",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                item {
                    Text(
                        "Показания счётчика НАРТИС читаются в Настройках → «Счётчик НАРТИС».",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@LazyColumn
            }

            item { CompareSummaryCard(compare) }

            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Окно сверки", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(6.dp))
                        CompareValueRow("Первое показание", compareTime(compare.fromTime, full = true))
                        CompareValueRow("Последнее показание", compareTime(compare.toTime, full = true))
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "НАРТИС — накопительный счётчик: расход считается по разнице этих показаний. " +
                                "Мои счётчики приводятся к тому же интервалу.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item { CompareSection("По зонам тарифа") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        if (compare.registers.isEmpty()) {
                            Text(
                                "Разбивки по Т1–Т3 нет: на счётчике не прочитаны регистры или в тарифе одна зона.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            CompareRegisterTable(compare.registers)
                        }
                    }
                }
            }

            item { CompareSection("По тарифам приложения") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        val official = compare.officialCost
                        if (official == null) {
                            Text(
                                "Стоимость НАРТИС не посчитана: не хватает тарифа или цен зон.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            CompareValueRow("НАРТИС", EnergyReports.rub(official), bold = true)
                            CompareValueRow("Мои счётчики", EnergyReports.rub(compare.mineCost), bold = true)
                            Text(
                                "Разница: ${signedRub(official - compare.mineCost)}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            if (compare.costEstimated) {
                                Text(
                                    "Тариф менялся внутри окна — стоимость НАРТИС приблизительна.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            item { CompareSection("Мои счётчики") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        if (devices.isEmpty()) {
                            Text(
                                "Счётчики не найдены.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            devices.forEach { d ->
                                Text(d.name, style = MaterialTheme.typography.bodyMedium)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "В сверке участвует сумма всех счётчиков Tuya.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item { CompareSection("Как считается") }
            item {
                Text(
                    "НАРТИС — накопительный счётчик, поэтому расход берётся по разнице двух показаний. " +
                        "Мои счётчики считаются за этот же интервал по часовым данным Tuya; если почасовых " +
                        "данных нет, суточная сумма раскладывается по среднему профилю — такие цифры помечены «≈». " +
                        "Разница может быть нагрузкой, не проходящей через мои счётчики, погрешностью или потерями.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (compare.notes.isNotEmpty()) {
                item { CompareSection("Замечания") }
                items(compare.notes) { note ->
                    Text(
                        note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompareSummaryCard(compare: NartisCompare) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("За период", style = MaterialTheme.typography.bodySmall)
            Text(
                "${compareTime(compare.fromTime)} — ${compareTime(compare.toTime)}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text("НАРТИС (оплата)", style = MaterialTheme.typography.bodySmall)
                    Text(
                        plainKwh(compare.officialKwh),
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        "кВт·ч",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                    Text("Мои счётчики", style = MaterialTheme.typography.bodySmall)
                    Text(
                        plainKwh(compare.mineKwh),
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        "кВт·ч",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                diffText(compare),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
            if (compare.estimated) {
                Text(
                    "≈ Часть данных приблизительна",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CompareValueRow(name: String, value: String, bold: Boolean = false) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            name,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (bold) FontWeight.SemiBold else null,
        )
    }
}

@Composable
private fun CompareRegisterTable(registers: List<CompareRegister>) {
    val small = MaterialTheme.typography.bodySmall
    val label = MaterialTheme.typography.labelSmall
    Text(
        "Все значения — кВт·ч",
        style = label,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 2.dp),
    )
    Row(Modifier.fillMaxWidth()) {
        Text(
            "Зона",
            style = label,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.weight(0.5f),
        )
        Text(
            "НАРТИС",
            style = label,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1.15f),
        )
        Text(
            "мои",
            style = label,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
        Text(
            "разница",
            style = label,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1.25f),
        )
    }
    registers.forEach { r ->
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
        ) {
            Text(
                "Т${r.index + 1}",
                style = small,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.weight(0.5f),
            )
            Text(
                r.officialKwh?.let { plainKwh(it) } ?: "—",
                style = small,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1.15f),
            )
            Text(
                plainKwh(r.mineKwh),
                style = small,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f),
            )
            val d = r.officialKwh?.minus(r.mineKwh)
            Text(
                d?.let { signedPlainKwh(it) } ?: "—",
                style = small,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.End,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1.25f),
            )
        }
    }
}

@Composable
private fun CompareSection(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 6.dp))
}
