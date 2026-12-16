package app.tuyacontrol

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.tuyacontrol.background.HistorySyncWorker
import app.tuyacontrol.background.SyncTargets
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tuyacontrol.sensor.SensorDevice
import app.tuyacontrol.ui.AppBottomBar
import app.tuyacontrol.ui.CategoriesScreen
import app.tuyacontrol.ui.DeviceSettingsDialog
import app.tuyacontrol.energy.EnergyDevice
import app.tuyacontrol.ui.EnergyScreen
import app.tuyacontrol.ui.TariffsScreen
import app.tuyacontrol.ui.SensorScreen
import app.tuyacontrol.ui.AppTheme
import app.tuyacontrol.ui.DevicesScreen
import app.tuyacontrol.ui.LogScreen
import app.tuyacontrol.ui.SetupScreen
import app.tuyacontrol.ui.LocalScreen
import app.tuyacontrol.nartis.nartisDeviceUi
import app.tuyacontrol.ui.NartisScreen
import app.tuyacontrol.ui.NartisCompareScreen
import app.tuyacontrol.ui.HeatScreen
import app.tuyacontrol.ui.HeatingScreen

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private val energyViewModel: EnergyViewModel by viewModels()
    private val sensorViewModel: SensorViewModel by viewModels()
    private val heatingViewModel: HeatingViewModel by viewModels()
    private val dutyViewModel: DutyViewModel by viewModels()
    private val nartisViewModel: NartisViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Ежедневная фоновая загрузка истории (~3:00)
        HistorySyncWorker.schedule(this)
        app.tuyacontrol.background.NartisReadWorker.schedule(this)
        // Показания счётчика с дачи: читалка на J1 публикует их в ntfy
        app.tuyacontrol.background.NtfyNartisWorker.schedule(this)
        // Замеры температуры конвекторов Rubetek (их облако истории не хранит)
        if (app.tuyacontrol.rubetek.RubetekStore(this).refreshToken != null) {
            app.tuyacontrol.rubetek.RubetekHistory.schedule(this)
        }
        // Замеры температуры устройств Xiaomi (облако Xiaomi истории не отдаёт)
        if (app.tuyacontrol.xiaomi.XiaomiStore(this).connected) {
            app.tuyacontrol.xiaomi.XiaomiHistory.schedule(this)
        }
        // Уведомление «история давно не обновлялась» на Android 13+ требует разрешения
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        // Виджет «Температура в доме»: фоновая задача раз в 15 минут
        app.tuyacontrol.widget.RoomTempsWidget.schedule(this)
        handleWidgetIntent(intent)
        setContent {
            AppTheme {
                App(viewModel, energyViewModel, sensorViewModel, heatingViewModel, dutyViewModel, nartisViewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWidgetIntent(intent)
    }

    /** Нажатие на комнату виджета — открыть её устройства, на фон — «Карту». */
    private fun handleWidgetIntent(intent: Intent?) {
        if (intent == null) return
        val room = intent.getStringExtra(app.tuyacontrol.widget.RoomTempsWidget.EXTRA_ROOM)
        val openMap = intent.action == app.tuyacontrol.widget.RoomTempsWidget.ACTION_OPEN_MAP
        // Убираем метку, чтобы поворот экрана не открывал экран повторно
        intent.removeExtra(app.tuyacontrol.widget.RoomTempsWidget.EXTRA_ROOM)
        if (room != null || openMap) intent.action = null
        if (viewModel.state.value.credentials == null) return
        if (!room.isNullOrBlank()) {
            viewModel.openRoom(room)
        } else if (openMap && viewModel.state.value.screen != Screen.Map) {
            viewModel.open(Screen.Map)
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.setForeground(true)
        // Счётчик НАРТИС: раз в 30 минут, пока приложение открыто
        nartisViewModel.startAutoRead()
        // Будильник переключения конвекторов мог потеряться (обновление приложения) — заводим заново
        app.tuyacontrol.heating.HeatingAlarm.scheduleNext(this)
    }

    override fun onStop() {
        viewModel.setForeground(false)
        nartisViewModel.stopAutoRead()
        super.onStop()
    }
}

@Composable
private fun App(
    viewModel: MainViewModel,
    energyViewModel: EnergyViewModel,
    sensorViewModel: SensorViewModel,
    heatingViewModel: HeatingViewModel,
    dutyViewModel: DutyViewModel,
    nartisViewModel: NartisViewModel,
) {
    val state by viewModel.state.collectAsState()
    val energy by energyViewModel.state.collectAsState()
    val sensor by sensorViewModel.state.collectAsState()
    val heating by heatingViewModel.state.collectAsState()
    val dutyHeating by dutyViewModel.state.collectAsState()
    val nartis by nartisViewModel.state.collectAsState()
    // Счётчик НАРТИС — локальное устройство: показываем его в общем списке и категориях
    val nartisDevice = remember(nartis.serial, nartis.reading, nartis.lastReadAt) {
        nartisDeviceUi(nartis)
    }
    val displayDevices = remember(state.devices, nartisDevice) {
        if (nartisDevice != null) state.devices + nartisDevice else state.devices
    }

    // Устройства со счётчиком энергии передаём на экран «Энергия»
    val energyDevices = remember(state.devices) {
        state.devices.filter { it.hasEnergy }.map { EnergyDevice(it.id, it.name, it.activeTime, it.status.keys + it.spec.keys, it.thingModel) }
    }
    // Для фоновой загрузки запоминаем, какие счётчики и датчики качать
    val context = LocalContext.current
    LaunchedEffect(state.devices) {
        if (state.devices.isNotEmpty()) {
            SyncTargets(context).save(energyDevices, state.devices.mapNotNull { it.sensorDevice })
            // Текущие показания — в свою историю (не у всех устройств облако хранит журнал)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                app.tuyacontrol.sensor.LocalHistory.record(context, state.devices)
            }
        }
    }
    // Термостаты для экрана «Отопление»
    LaunchedEffect(state.devices) {
        if (state.devices.isNotEmpty()) {
            heatingViewModel.setDevices(state.devices)
            dutyViewModel.setDevices(state.devices)
        }
    }
    LaunchedEffect(Unit) { energyViewModel.refreshTariffs() }
    LaunchedEffect(energyDevices, state.screen) {
        if (state.screen == Screen.Energy || state.screen == Screen.Tariffs) {
            energyViewModel.setDevices(energyDevices)
        }
    }
    LaunchedEffect(state.screen) {
        // Новое чтение НАРТИС могло появиться, пока экран был закрыт
        if (state.screen == Screen.Energy || state.screen == Screen.Compare) {
            energyViewModel.reload()
        }
    }

    BackHandler(enabled = state.screen != Screen.Categories && state.credentials != null) {
        viewModel.back()
    }

    var editDevice by remember { mutableStateOf<DeviceUi?>(null) }
    // Прокрутка списков живёт дольше экрана: вернулись из графиков — стоим на том же устройстве
    val devicesListState = remember { androidx.compose.foundation.lazy.LazyListState() }
    val categoryListStates = remember { mutableMapOf<String, androidx.compose.foundation.lazy.LazyListState>() }
    val roomListStates = remember { mutableMapOf<String, androidx.compose.foundation.lazy.LazyListState>() }
    // Комнаты плана дома (названия меняются в «Настройке» комнаты — перечитываем при смене экрана)
    var roomNamesVersion by remember { mutableStateOf(0) }
    val roomNames = remember(state.screen, roomNamesVersion) { app.tuyacontrol.data.roomNames(context) }
    val roomNameMap = remember(roomNames) { roomNames.toMap() }
    // Виджет «Температура в доме» — по свежим данным приложения
    LaunchedEffect(state.devices, roomNamesVersion) {
        if (state.devices.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                app.tuyacontrol.widget.RoomTempsWidget.updateFromDevices(context, state.devices)
            }
        }
    }
    val openEnergy: (String?) -> Unit = { deviceId ->
        energyViewModel.select(deviceId)
        viewModel.open(Screen.Energy)
    }
    val openSensor: (SensorDevice) -> Unit = { device ->
        sensorViewModel.open(device)
        viewModel.open(Screen.Sensor)
    }
    val bottomBar: @Composable (Int) -> Unit = { selected ->
        AppBottomBar(
            selected = selected,
            onDevices = { viewModel.open(Screen.Devices) },
            onCategories = { viewModel.open(Screen.Categories) },
            onHeating = { viewModel.open(Screen.Heating) },
            onMap = { viewModel.open(Screen.Map) },
            onDuty = { viewModel.open(Screen.Duty) },
        )
    }

    when (state.screen) {
        Screen.Setup -> SetupScreen(
            state = state,
            onSave = viewModel::saveCredentials,
            onClear = viewModel::clearCredentials,
            onBack = { viewModel.back() },
            onOpenLog = { viewModel.open(Screen.Log) },
            onOpenLocal = { viewModel.open(Screen.Local) },
            onOpenNartis = { viewModel.open(Screen.Nartis) },
            onOpenBackup = { viewModel.open(Screen.Backup) },
            onRubetekSendCode = viewModel::rubetekSendCode,
            onRubetekSignIn = viewModel::rubetekSignIn,
            onRubetekCancel = viewModel::rubetekCancelCode,
            onRubetekSignOut = viewModel::rubetekSignOut,
            onXiaomiSignIn = viewModel::xiaomiSignIn,
            onXiaomiCaptcha = viewModel::xiaomiCaptcha,
            onXiaomiVerify = viewModel::xiaomiVerify,
            onXiaomiCancel = viewModel::xiaomiCancel,
            onXiaomiSignOut = viewModel::xiaomiSignOut,
            onXiaomiBrowserDone = viewModel::xiaomiBrowserDone,
        )
        Screen.Backup -> app.tuyacontrol.ui.BackupScreen(onBack = { viewModel.back() })
        Screen.Nartis -> NartisScreen(
            state = nartis,
            onBack = { viewModel.back() },
            onSerial = nartisViewModel::setSerial,
            onRead = nartisViewModel::read,
            onAutoRead = nartisViewModel::autoReadIfNeeded,
            onStopScan = nartisViewModel::stopScan,
            onPin = nartisViewModel::setPin,
            onPassword = nartisViewModel::setPassword,
            onNtfyTopic = nartisViewModel::setNtfyTopic,
            onSyncNtfy = nartisViewModel::syncFromNtfy,
            onClearLog = nartisViewModel::clearLog,
        )
        Screen.Local -> LocalScreen(
            state = state,
            onBack = { viewModel.open(Screen.Setup) },
            onScan = viewModel::scanLocal,
        )
        Screen.Devices -> DevicesScreen(
            state = state,
            onRefresh = { viewModel.refresh() },
            onCommand = viewModel::sendCommand,
            onOpenSettings = { viewModel.open(Screen.Setup) },
            onOpenLog = { viewModel.open(Screen.Log) },
            onMessageShown = viewModel::messageShown,
            onOpenEnergy = openEnergy,
            onOpenSensor = openSensor,
            onEditDevice = { editDevice = it },
            bottomBar = { bottomBar(0) },
            onModeChange = viewModel::setMode,
            listState = devicesListState,
            roomNames = roomNameMap,
            devices = displayDevices,
            nartisReading = nartis.reading,
            nartisLastReadAt = nartis.lastReadAt,
        )
        Screen.Categories -> CategoriesScreen(
            categories = state.categories,
            devices = displayDevices,
            prefs = state.devicePrefs,
            onOpen = viewModel::openCategory,
            onSave = viewModel::saveCategory,
            onDelete = viewModel::deleteCategory,
            bottomBar = { bottomBar(1) },
            commands = state.commands,
            onOpenCommands = { viewModel.open(Screen.Commands) },
            onRunCommand = viewModel::runCommand,
        )
        Screen.Commands -> app.tuyacontrol.ui.CommandsScreen(
            commands = state.commands,
            devices = state.devices,
            categories = state.categories,
            prefs = state.devicePrefs,
            zones = heating.settings.zones.map { it.id to it.name },
            dutyZones = dutyHeating.settings.zones.map { it.id to it.name },
            onBack = { viewModel.back() },
            onSave = viewModel::saveCommand,
            onDelete = viewModel::deleteCommand,
        )
        Screen.CategoryDevices -> {
            val category = state.categories.firstOrNull { it.id == state.categoryId }
            DevicesScreen(
                state = state,
                onRefresh = { viewModel.refresh() },
                onCommand = viewModel::sendCommand,
                onOpenSettings = { viewModel.open(Screen.Setup) },
                onOpenLog = { viewModel.open(Screen.Log) },
                onMessageShown = viewModel::messageShown,
                onOpenEnergy = openEnergy,
                onOpenSensor = openSensor,
                onEditDevice = { editDevice = it },
                title = category?.name ?: "Категория",
                devices = displayDevices.filter { state.devicePrefs[it.id]?.categoryId == state.categoryId },
                onBack = { viewModel.back() },
                bottomBar = { bottomBar(1) },
                onModeChange = viewModel::setMode,
                listState = categoryListStates.getOrPut(state.categoryId.orEmpty()) {
                    androidx.compose.foundation.lazy.LazyListState()
                },
                roomNames = roomNameMap,
                nartisReading = nartis.reading,
                nartisLastReadAt = nartis.lastReadAt,
            )
        }
        Screen.Heating -> HeatingScreen(
            state = heating,
            onRecompute = heatingViewModel::recompute,
            onDeploy = heatingViewModel::deploy,
            // Прибор управляется с одной вкладки: включение здесь могло выключить его на «Дежурстве»
            onZoneControl = { id, on -> heatingViewModel.setZoneControl(id, on); dutyViewModel.reloadZones() },
            onProgramMode = heatingViewModel::setProgramMode,
            onTestStudio = heatingViewModel::testStudioTimer,
            onLearn = heatingViewModel::learnNow,
            onSaveZone = heatingViewModel::saveZone,
            onDeleteZone = heatingViewModel::deleteZone,
            onLocation = heatingViewModel::setLocation,
            onAddRubetek = heatingViewModel::addRubetekZones,
            onInTotal = heatingViewModel::setInTotal,
            onMessageShown = heatingViewModel::messageShown,
            bottomBar = { bottomBar(2) },
            onOpenHeat = { viewModel.open(Screen.Heat) },
        )
        // «Дежурство»: тот же экран и расчёт, свои зоны
        Screen.Duty -> HeatingScreen(
            state = dutyHeating,
            onRecompute = dutyViewModel::recompute,
            onDeploy = dutyViewModel::deploy,
            onZoneControl = { id, on -> dutyViewModel.setZoneControl(id, on); heatingViewModel.reloadZones() },
            onProgramMode = dutyViewModel::setProgramMode,
            onTestStudio = dutyViewModel::testStudioTimer,
            onLearn = dutyViewModel::learnNow,
            onSaveZone = dutyViewModel::saveZone,
            onDeleteZone = dutyViewModel::deleteZone,
            onLocation = dutyViewModel::setLocation,
            onAddRubetek = dutyViewModel::addRubetekZones,
            onInTotal = dutyViewModel::setInTotal,
            onMessageShown = dutyViewModel::messageShown,
            bottomBar = { bottomBar(4) },
            onOpenHeat = { viewModel.open(Screen.Heat) },
        )
        Screen.Heat -> HeatScreen(
            state = heating,
            devicePrefs = state.devicePrefs,
            roomNames = roomNames,
            onBack = { viewModel.back() },
        )
        Screen.Map -> app.tuyacontrol.ui.MapScreen(
            devices = state.devices,
            heating = heating,
            onRoom = viewModel::openRoom,
            deviceRooms = state.devicePrefs.mapValues { it.value.roomId },
            bottomBar = { bottomBar(3) },
        )
        Screen.RoomDevices -> {
            val roomId = state.roomId.orEmpty()
            var roomName by remember(roomId) { mutableStateOf(roomNames.firstOrNull { it.first == roomId }?.second ?: "Комната") }
            var editRoom by remember { mutableStateOf(false) }
            DevicesScreen(
                state = state,
                onRefresh = { viewModel.refresh() },
                onCommand = viewModel::sendCommand,
                onOpenSettings = { viewModel.open(Screen.Setup) },
                onOpenLog = { viewModel.open(Screen.Log) },
                onMessageShown = viewModel::messageShown,
                onOpenEnergy = openEnergy,
                onOpenSensor = openSensor,
                onEditDevice = { editDevice = it },
                title = roomName,
                devices = displayDevices.filter { state.devicePrefs[it.id]?.roomId == roomId },
                onBack = { viewModel.back() },
                bottomBar = { bottomBar(3) },
                onModeChange = viewModel::setMode,
                listState = roomListStates.getOrPut(roomId) { androidx.compose.foundation.lazy.LazyListState() },
                roomNames = roomNameMap,
                nartisReading = nartis.reading,
                nartisLastReadAt = nartis.lastReadAt,
                emptyText = "В этой комнате пока нет устройств. Комната выбирается в настройках устройства (⋮ на карточке).",
                belowTopBar = {
                    androidx.compose.material3.TextButton(onClick = { editRoom = true }) {
                        androidx.compose.material3.Text("Настройка")
                    }
                },
            )
            if (editRoom) {
                app.tuyacontrol.ui.RoomSettingsDialog(
                    roomId = roomId,
                    devices = state.devices,
                    onDismiss = { editRoom = false },
                    onSaved = {
                        roomName = it
                        roomNamesVersion++
                        editRoom = false
                    },
                )
            }
        }
        Screen.Sensor -> SensorScreen(
            state = sensor,
            onBack = { viewModel.back() },
            onRefresh = sensorViewModel::refresh,
            onPeriod = { sensorViewModel.setPeriod(it) },
            onShift = sensorViewModel::shift,
            onToday = sensorViewModel::today,
            onMessageShown = sensorViewModel::messageShown,
        )
        Screen.Energy -> EnergyScreen(
            state = energy,
            onBack = { viewModel.back() },
            onSync = energyViewModel::syncAll,
            onOpenTariffs = { viewModel.open(Screen.Tariffs) },
            onSelect = energyViewModel::select,
            onPeriod = { type, date ->
                if (date != null) energyViewModel.setPeriod(type, date) else energyViewModel.setPeriod(type)
            },
            onShift = energyViewModel::shift,
            onToday = energyViewModel::today,
            onHours = energyViewModel::setHours,
            onCustom = energyViewModel::openCustom,
            onCustomRange = energyViewModel::setCustomRange,
            onOpenCompare = { viewModel.open(Screen.Compare) },
            onMessageShown = energyViewModel::messageShown,
        )
        Screen.Compare -> NartisCompareScreen(
            compare = energy.nartisCompare,
            devices = energy.devices,
            onBack = { viewModel.back() },
            onReload = energyViewModel::reload,
        )
        Screen.Tariffs -> TariffsScreen(
            tariffs = energy.tariffs,
            devices = energy.devices,
            onBack = { viewModel.back() },
            onSave = energyViewModel::saveTariff,
            onDelete = energyViewModel::deleteTariff,
        )
        Screen.Log -> LogScreen(
            onBack = {
                if (!viewModel.back()) viewModel.open(Screen.Setup)
            },
        )
    }

    // Окно выполнения команды — поверх любого экрана, закрывается только «ОК»
    state.commandRun?.let { run ->
        app.tuyacontrol.ui.CommandRunDialog(run, onOk = viewModel::closeCommandRun)
    }
    // Команда могла включить/выключить управление зонами — экран «Отопление» перечитывает настройки
    LaunchedEffect(state.commandRun?.done) {
        if (state.commandRun?.done == true) {
            heatingViewModel.reloadSettings()
            dutyViewModel.reloadSettings()
        }
    }

    editDevice?.let { d ->
        DeviceSettingsDialog(
            device = d,
            pref = state.devicePrefs[d.id],
            categories = state.categories,
            rooms = roomNames,
            onDismiss = { editDevice = null },
            onSave = {
                viewModel.setDevicePref(d.id, it)
                editDevice = null
            },
        )
    }
}
