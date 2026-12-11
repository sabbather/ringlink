package io.github.ringlink.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.ringlink.R
import io.github.ringlink.data.Metric
import io.github.ringlink.data.WearState
import io.github.ringlink.health.HealthExporter
import io.github.ringlink.ble.RingService
import io.github.ringlink.backup.BackupJobs
import io.github.ringlink.backup.BackupRotation
import io.github.ringlink.backup.PendingRestore
import io.github.ringlink.protocol.LiveMeasurement
import io.github.ringlink.protocol.LiveMode
import io.github.ringlink.upload.CoffeeLog
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            // Motyw podąża za systemem: ciemny system = ciemna aplikacja.
            val dark = isSystemInDarkTheme()
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme() else lightColorScheme(),
            ) { RingLinkApp() }
        }
    }

    /** Someone has just looked: what they see should be current. */
    override fun onResume() {
        super.onResume()
        RingService.refresh(this, "app opened")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RingLinkApp(vm: MainViewModel = viewModel()) {
    val ui by vm.ui.collectAsState()
    val service by vm.service.collectAsState()

    val runtimePermissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { vm.refresh() }

    // Storage Access Framework: the user picks where the file goes, so the app needs no storage
    // permission and the export lands somewhere they chose rather than in private app storage.
    val backupTo = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> uri?.let { vm.backupTo(it) } }
    // Some providers report a zip as octet-stream, so offer everything and let the check decide.
    val restoreFrom = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let { vm.openRestore(it) } }
    val backupFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri -> uri?.let { vm.chooseBackupFolder(it) } }

    val exportCsv = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri -> uri?.let { vm.exportCsv(it) } }

    val healthPermissions = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { vm.refresh() }

    var tab by remember { mutableIntStateOf(0) }
    val tabs = listOf(
        R.string.tab_status, R.string.tab_heart_rate, R.string.tab_hrv, R.string.tab_spo2,
        R.string.tab_load, R.string.tab_sleep, R.string.tab_steps, R.string.tab_history,
    )

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            ScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
                tabs.forEachIndexed { i, label ->
                    androidx.compose.material3.Tab(
                        selected = tab == i,
                        onClick = { tab = i },
                        text = { Text(stringResource(label)) },
                    )
                }
            }
            Column(
                Modifier
                    .padding(16.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (tab) {
                    1 -> { MetricScreen(vm, Metric.HR); return@Column }
                    2 -> { MetricScreen(vm, Metric.HRV); return@Column }
                    3 -> { MetricScreen(vm, Metric.SPO2); return@Column }
                    4 -> { LoadScreen(vm); return@Column }
                    5 -> { SleepScreen(vm); return@Column }
                    6 -> { StepsScreen(vm); return@Column }
                    7 -> { HistoryScreen(vm); return@Column }
                }

                TodayCard(vm)

                BatteryHintCard(onOptOut = vm::requestBatteryExemption)

                SectionCard(stringResource(R.string.rings_title)) {
                    if (ui.rings.isEmpty()) {
                        Text(stringResource(R.string.rings_none))
                        Text(stringResource(R.string.rings_none_help), style = MaterialTheme.typography.bodySmall)
                    } else {
                        ui.rings.forEach { ring ->
                            val live = service.rings.firstOrNull { it.address == ring.address }
                            RingRow(
                                title = ui.ringAlias.takeIf { it.isNotBlank() } ?: ring.shortName,
                                connected = live?.connected == true,
                                battery = live?.battery,
                                onCharger = live?.onCharger == true,
                                canVibrate = ring.canVibrate,
                                skinTemp = live?.skinTemp,
                                info = live?.info?.summary(),
                                caseLine = live?.let { caseLine(it) },
                                wear = live?.wear ?: WearState.UNKNOWN,
                                onRemove = { vm.removeRing(ring.address) },
                            )
                        }
                        Text(service.status, style = MaterialTheme.typography.bodySmall)
                        // Dwa rzędy po dwa przyciski: przy trzech w jednym rzędzie polskie
                        // słowa łamały się w pionie („Połą / cz").
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(onClick = { vm.connect() }, Modifier.weight(1f)) { Text(stringResource(R.string.action_connect)) }
                            Button(
                                onClick = { vm.syncNow() },
                                enabled = !service.syncing,
                                modifier = Modifier.weight(1f),
                            ) { Text(stringResource(R.string.action_sync)) }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(onClick = { vm.testBuzz() }, Modifier.weight(1f)) { Text(stringResource(R.string.action_buzz)) }
                            OutlinedButton(onClick = { vm.findRing() }, Modifier.weight(1f)) { Text(stringResource(R.string.action_find)) }
                        }
                    }

                    Text(stringResource(R.string.ring_add), style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(
                        value = ui.ringAlias,
                        onValueChange = { vm.setRingAlias(null, it) },
                        label = { Text(stringResource(R.string.ring_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    ui.candidates.forEach { candidate ->
                        OutlinedButton(onClick = { vm.addRing(candidate) }, Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.ring_paired, candidate.name))
                        }
                    }
                    ui.discovered.forEach { found ->
                        OutlinedButton(onClick = { vm.addDiscovered(found) }, Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.ring_found, found.name, found.rssi.toString()))
                        }
                    }
                    if (ui.scanning) {
                        Text(stringResource(R.string.scan_searching), style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { vm.stopScan() }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_stop)) }
                    } else {
                        OutlinedButton(onClick = { vm.startScan() }, Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.scan_start))
                        }
                    }
                }

                SectionCard(stringResource(R.string.measure_title)) {
                    val live = service.measuring
                    if (live != null) {
                        Text(
                            live.latest?.let { "$it${if (live.mode == LiveMode.SPO2) " %" else " bpm"}" } ?: "…",
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        Text(
                            stringResource(
                                R.string.measure_progress,
                                modeName(live.mode), live.ringName, live.elapsedSeconds.toString(),
                                LiveMeasurement.DEFAULT_DURATION_SECONDS.toString(),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        LinearProgressIndicator(
                            progress = { live.elapsedSeconds.toFloat() / LiveMeasurement.DEFAULT_DURATION_SECONDS },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        service.lastMeasurement?.let { last ->
                            val unit = if (last.mode == LiveMode.SPO2) "%" else " bpm"
                            Text(stringResource(R.string.measure_last, modeName(last.mode), last.value.toString(), unit))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { vm.measureHeartRate() }) { Text(stringResource(R.string.measure_heart_rate)) }
                            Button(onClick = { vm.measureSpo2() }) { Text(stringResource(R.string.measure_spo2)) }
                        }
                        Text(
                            stringResource(R.string.measure_note, LiveMeasurement.DEFAULT_DURATION_SECONDS.toString()),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    OutlinedButton(onClick = { vm.findRing() }, Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.find_ring))
                    }
                    Text(stringResource(R.string.find_note), style = MaterialTheme.typography.bodySmall)
                }

                SectionCard(stringResource(R.string.coffee_title)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CoffeeLog.DOSES_MG.forEach { dose ->
                            val label = "$dose mg"
                            if (dose == CoffeeLog.DEFAULT_DOSE_MG) {
                                Button(onClick = { vm.logCoffee(dose) }, Modifier.weight(1f)) { Text(label) }
                            } else {
                                OutlinedButton(onClick = { vm.logCoffee(dose) }, Modifier.weight(1f)) { Text(label) }
                            }
                        }
                    }
                    Text(stringResource(R.string.coffee_note), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = { vm.undoCoffee() },
                        enabled = ui.lastCoffeeAt > 0,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.coffee_undo)) }
                }

                SectionCard(stringResource(R.string.data_title)) {
                    Text(pluralStringResource(R.plurals.data_stored, ui.storedEpochs, ui.storedEpochs))
                    Text(pluralStringResource(R.plurals.data_pending, ui.pendingExport, ui.pendingExport))
                    if (service.lastSyncAt > 0) {
                        Text(
                            stringResource(
                                R.string.data_last_sync,
                                DateFormat.getDateTimeInstance().format(Date(service.lastSyncAt)),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(stringResource(R.string.data_note), style = MaterialTheme.typography.bodySmall)
                }

                SectionCard(stringResource(R.string.server_title)) {
                    OutlinedTextField(
                        value = ui.uploadEndpoint,
                        onValueChange = vm::setUploadEndpoint,
                        label = { Text(stringResource(R.string.server_endpoint_label)) },
                        placeholder = { Text("http://192.168.1.10:8100") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = ui.uploadToken,
                        onValueChange = vm::setUploadToken,
                        label = { Text(stringResource(R.string.server_token_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(onClick = { vm.testConnection() }) { Text(stringResource(R.string.server_test)) }
                        OutlinedButton(onClick = { vm.uploadNow() }) { Text(stringResource(R.string.server_upload_now)) }
                    }
                    ui.serverStatus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    Text(stringResource(R.string.server_note), style = MaterialTheme.typography.bodySmall)
                }

                SectionCard(stringResource(R.string.live_hr_title)) {
                    ToggleRow(stringResource(R.string.live_hr_background), ui.autoHrEnabled, vm::setAutoHr)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.live_hr_interval, intervalLabel(ui.autoHrSeconds)), Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { vm.setAutoHrSeconds(ui.autoHrSeconds - 30) },
                            enabled = ui.autoHrSeconds > 30,
                        ) { Text("−") }
                        OutlinedButton(
                            onClick = { vm.setAutoHrSeconds(ui.autoHrSeconds + 30) },
                            enabled = ui.autoHrSeconds < 7200,
                        ) { Text("+") }
                    }
                    Text(stringResource(R.string.live_hr_note), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.live_mode_title), style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.startLive(5) }) { Text("5 min") }
                        OutlinedButton(onClick = { vm.startLive(15) }) { Text("15 min") }
                        OutlinedButton(onClick = { vm.stopLive() }) { Text(stringResource(R.string.action_stop)) }
                    }
                    Text(stringResource(R.string.live_mode_note), style = MaterialTheme.typography.bodySmall)
                }

                SectionCard(stringResource(R.string.hc_title)) {
                    when {
                        !ui.healthConnectAvailable -> Text(stringResource(R.string.hc_unavailable))
                        ui.healthConnectGranted -> Text(stringResource(R.string.hc_connected))
                        else -> {
                            Text(stringResource(R.string.hc_permission_needed))
                            Button(onClick = { healthPermissions.launch(vm.exporter.permissions) }) {
                                Text(stringResource(R.string.hc_grant))
                            }
                        }
                    }
                    ToggleRow(stringResource(R.string.hc_export), ui.exportToHealthConnect, vm::setExport)
                    ToggleRow(stringResource(R.string.hc_estimate_sleep), ui.estimateSleep, vm::setEstimateSleep)
                    Text(stringResource(R.string.hc_note), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { vm.reExport() }, Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.hc_reexport))
                    }
                    OutlinedButton(
                        onClick = { exportCsv.launch("ringlink-${System.currentTimeMillis() / 1000}.csv") },
                        Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.hc_export_csv)) }
                    ui.exportMessage?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    Text(stringResource(R.string.hc_csv_note_1), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.hc_csv_note_2), style = MaterialTheme.typography.bodySmall)
                }

                SectionCard(stringResource(R.string.backup_title)) {
                    val b = ui.backup
                    val job by vm.backupJob.collectAsState()
                    Text(stringResource(R.string.backup_note), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { backupTo.launch(BackupRotation.manualNameFor(System.currentTimeMillis())) },
                            enabled = !job.busy,
                        ) { Text(stringResource(R.string.backup_now)) }
                        OutlinedButton(
                            onClick = { restoreFrom.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                            enabled = !job.busy,
                        ) { Text(stringResource(R.string.backup_restore)) }
                    }
                    Text(stringResource(R.string.backup_merge_note), style = MaterialTheme.typography.bodySmall)

                    ToggleRow(stringResource(R.string.backup_auto), b.autoEnabled, vm::setAutoBackup)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            when {
                                b.folderName == null -> stringResource(R.string.backup_no_folder)
                                !b.folderReachable -> stringResource(R.string.backup_folder_unreachable, b.folderName ?: "")
                                else -> stringResource(R.string.backup_folder, b.folderName ?: "")
                            },
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedButton(onClick = { backupFolder.launch(null) }) { Text(stringResource(R.string.backup_choose)) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.backup_keep, b.keep.toString()), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = { vm.setBackupKeep(b.keep - 1) }, enabled = b.keep > 1) { Text("−") }
                        OutlinedButton(onClick = { vm.setBackupKeep(b.keep + 1) }) { Text("+") }
                    }
                    when {
                        b.autoEnabled && b.folderName == null ->
                            Text(stringResource(R.string.backup_choose_hint), style = MaterialTheme.typography.bodySmall)
                        b.lastAt > 0 ->
                            Text(
                                stringResource(R.string.backup_last, ago(b.lastAt), b.lastResult ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                            )
                    }
                    OutlinedButton(
                        onClick = { vm.backupToFolderNow() },
                        enabled = !job.busy && b.folderName != null,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.backup_to_folder_now)) }
                    Text(stringResource(R.string.backup_folder_note), style = MaterialTheme.typography.bodySmall)
                    job.message?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodyMedium)
                        if (msg == stringResource(R.string.job_restore_interrupted)) {
                            TextButton(onClick = vm::dismissBackupNotice) { Text(stringResource(R.string.got_it)) }
                        }
                    }
                    job.pending?.let { p ->
                        RestoreDialog(p, onConfirm = vm::confirmRestore, onCancel = vm::cancelRestore)
                    }
                }

                SectionCard(stringResource(R.string.buzz_title)) {
                    ToggleRow(stringResource(R.string.buzz_notifications), ui.buzzOnNotifications, vm::setBuzzOnNotifications)
                    ToggleRow(stringResource(R.string.buzz_calls), ui.buzzOnCalls, vm::setBuzzOnCalls)
                    if (!ui.notificationAccess) {
                        Text(stringResource(R.string.buzz_access_note), style = MaterialTheme.typography.bodySmall)
                        val context = LocalContext.current
                        OutlinedButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        }) { Text(stringResource(R.string.buzz_access_button)) }
                    }
                }

                SectionCard(stringResource(R.string.weather_title)) {
                    ToggleRow(stringResource(R.string.weather_toggle), ui.weatherEnabled, vm::setWeatherEnabled)
                    Text(stringResource(R.string.weather_note), style = MaterialTheme.typography.bodySmall)
                    if (ui.weatherEnabled) {
                        val setup = stringResource(R.string.weather_setup)
                        if (ui.weatherReceivedAt == 0L) {
                            Text(stringResource(R.string.weather_nothing, setup), style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text(
                                stringResource(
                                    R.string.weather_last,
                                    ui.weatherLocation ?: stringResource(R.string.weather_unnamed_place),
                                    java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault())
                                        .format(java.util.Date(ui.weatherReceivedAt)),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (System.currentTimeMillis() - ui.weatherReceivedAt > 6 * 3_600_000L) {
                                Text(stringResource(R.string.weather_stale, setup), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }

                SectionCard(stringResource(R.string.watch_title)) {
                    ToggleRow(stringResource(R.string.watch_toggle), ui.watchEnabled, vm::setWatchEnabled)
                    Text(stringResource(R.string.watch_note), style = MaterialTheme.typography.bodySmall)
                    ui.daysSinceExposure?.let { Text(stringResource(R.string.watch_day, it.toString())) }
                    if (ui.checkInPending) {
                        Button(onClick = { vm.acknowledgeCheckIn() }, Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.watch_im_fine))
                        }
                    }
                    OutlinedButton(onClick = { vm.testAlarm() }, Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.watch_test_alarm))
                    }
                    Text(stringResource(R.string.watch_not_safety_net), style = MaterialTheme.typography.bodySmall)
                }

                SectionCard(stringResource(R.string.permissions_title)) {
                    Button(onClick = { runtimePermissions.launch(requiredPermissions()) }, Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.permissions_button))
                    }
                    OutlinedButton(onClick = { vm.refresh() }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_refresh)) }
                }
            }
        }
    }
}

/** Name of what a measurement reads, in the language of the phone. */
@Composable
private fun modeName(mode: LiveMode): String =
    stringResource(if (mode == LiveMode.SPO2) R.string.measure_spo2 else R.string.measure_heart_rate)

/**
 * Huawei/EMUI lubi zamrażać aplikację w tle. Wtedy nie ma ani auto-pomiaru, ani syncu historii,
 * a widżet pokazuje dziury — nie dlatego, że wykres jest zepsuty, tylko dlatego, że dane nie
 * dotarły. Karta znika po wyłączeniu optymalizacji baterii, ale na Huaweiu zostaje z przypomnieniem
 * o „Uruchamianiu aplikacji”, którego stanu nie da się sprawdzić z kodu.
 */
@Composable
private fun BatteryHintCard(onOptOut: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    fun isIgnoring() = power?.isIgnoringBatteryOptimizations(context.packageName) == true
    var ignoring by remember { mutableStateOf(isIgnoring()) }

    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) ignoring = isIgnoring()
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    val huawei = Build.MANUFACTURER.equals("HUAWEI", ignoreCase = true) ||
        Build.MANUFACTURER.equals("HONOR", ignoreCase = true)
    // Na innych telefonach wyłączona optymalizacja kończy temat. Na Huaweiu EMUI ma jeszcze
    // własne „Uruchamianie aplikacji”, którego nie da się sprawdzić z kodu — dlatego tam
    // przypominamy o nim nawet wtedy, gdy Doze już nie ogranicza RingLinka.
    if (ignoring && !huawei) return

    SectionCard(stringResource(R.string.battery_title)) {
        Text(
            stringResource(if (ignoring) R.string.battery_note_huawei else R.string.battery_note),
            style = MaterialTheme.typography.bodySmall,
        )
        if (!ignoring) {
            Button(onClick = onOptOut, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.battery_opt_out))
            }
        }
    }
}

/**
 * One ring: whether it is reachable, its charge, and whether it is sitting in a charger.
 *
 * The charging marker matters — a charging ring is deliberately not buzzed, so showing it here
 * explains why a notification went to the other one.
 */
@Composable
private fun RingRow(
    title: String,
    connected: Boolean,
    battery: Int?,
    onCharger: Boolean,
    canVibrate: Boolean,
    skinTemp: Double?,
    info: String?,
    caseLine: String?,
    wear: WearState,
    onRemove: () -> Unit,
) {
    val res = LocalContext.current.resources
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            val charge = battery?.let { "$it%" } ?: "—"
            // Nie zgadujemy w żadną stronę: połączony pierścień może leżeć na biurku,
            // a chłodny palec czyta się tak samo — wtedy mówimy tylko „połączony".
            val where = RingWhereText.of(
                connected = connected,
                onCharger = onCharger,
                wear = wear,
                words = RingWhereText.Words(
                    noConnection = res.getString(R.string.ring_no_connection),
                    charging = res.getString(R.string.ring_charging),
                    connected = res.getString(R.string.ring_connected),
                    worn = res.getString(R.string.ring_worn),
                    offFinger = res.getString(R.string.ring_off_finger),
                ),
            )
            val motor = if (canVibrate) "" else res.getString(R.string.ring_no_motor)
            val temp = skinTemp?.let { res.getString(R.string.ring_skin_temp, "%.1f".format(it)) } ?: ""
            Text(
                "$charge · $where$temp$motor",
                style = MaterialTheme.typography.bodySmall,
            )
            caseLine?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            info?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        OutlinedButton(onClick = onRemove) { Text(stringResource(R.string.ring_forget)) }
    }
}

/**
 * Today at a glance — the view a ring app is expected to open on.
 *
 * Steps come from the ring's own activity log rather than from descriptor deltas, so the count does
 * not depend on how long the phone happened to be connected.
 */
@Composable
private fun TodayCard(vm: MainViewModel) {
    val steps by vm.stepsToday.collectAsState()
    val resting by vm.restingHeartRate.collectAsState()
    val outdoor by vm.outdoorNow.collectAsState()
    val ui by vm.ui.collectAsState()

    LaunchedEffect(Unit) { vm.refreshToday() }

    SectionCard(stringResource(R.string.today_title)) {
        val goal = ui.stepGoal
        // Poprawna odmiana: 1 krok, 2 kroki, 5 kroków.
        Text(pluralStringResource(R.plurals.today_steps, steps, steps), style = MaterialTheme.typography.headlineSmall)
        LinearProgressIndicator(
            progress = { if (goal > 0) (steps.toFloat() / goal).coerceIn(0f, 1f) else 0f },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            if (steps >= goal) stringResource(R.string.today_goal_reached, goal.toString())
            else stringResource(R.string.today_goal_remaining, (goal - steps).toString(), goal.toString()),
            style = MaterialTheme.typography.bodySmall,
        )
        resting?.let {
            Text(stringResource(R.string.today_resting_hr, it.toString()), style = MaterialTheme.typography.bodyMedium)
        }
        if (ui.weatherEnabled) {
            outdoor?.let {
                val temperature = "%.0f".format(it.tempC)
                Text(
                    ui.weatherLocation?.let { place -> stringResource(R.string.today_outside_place, temperature, place) }
                        ?: stringResource(R.string.today_outside, temperature),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        Text(stringResource(R.string.today_steps_note), style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * One line about the ring's charging case.
 *
 * The case is only ever seen through a ring docked in it, so while the ring is out this says what
 * the case was last time rather than going blank — that is exactly when it matters, because the
 * next charge depends on it.
 */
@Composable
private fun caseLine(ring: RingService.RingState): String? {
    val res = LocalContext.current.resources
    val live = ring.caseBattery
    if (live != null) {
        val text = res.getString(R.string.case_live, live.toString())
        return if (ring.caseCharging) res.getString(R.string.case_live_plugged, text) else text
    }
    val last = ring.caseLastPercent ?: return null
    val seen = ring.caseLastSeenAt ?: return res.getString(R.string.case_last_seen_plain, last.toString())
    return res.getString(R.string.case_last_seen, last.toString(), ago(seen))
}

@Composable
private fun ago(millis: Long): String {
    val res = LocalContext.current.resources
    val minutes = (System.currentTimeMillis() - millis) / 60_000
    return when {
        minutes < 1 -> res.getString(R.string.ago_now)
        minutes < 60 -> res.getString(R.string.ago_minutes, minutes.toString())
        minutes < 48 * 60 -> res.getString(R.string.ago_hours, (minutes / 60).toString())
        else -> res.getString(R.string.ago_days, (minutes / (24 * 60)).toString())
    }
}

/** What a backup holds, shown before anything is touched. */
@Composable
private fun RestoreDialog(p: PendingRestore, onConfirm: () -> Unit, onCancel: () -> Unit) {
    val res = LocalContext.current.resources
    val made = remember(p.createdAt) {
        java.text.SimpleDateFormat("d MMM yyyy HH:mm", java.util.Locale.getDefault()).format(java.util.Date(p.createdAt))
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(if (p.problems.isEmpty()) R.string.restore_title else R.string.restore_cannot)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.restore_made, made))
                if (p.rings.isNotEmpty()) Text(stringResource(R.string.restore_rings, p.rings.joinToString(", ")))
                Text(stringResource(R.string.restore_contents, p.epochs.toString(), p.readings.toString()))
                if (p.problems.isEmpty()) {
                    Text(stringResource(R.string.restore_merge_note), style = MaterialTheme.typography.bodySmall)
                } else {
                    p.problems.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        confirmButton = {
            if (p.problems.isEmpty()) {
                TextButton(onClick = onConfirm) { Text(stringResource(R.string.restore_merge_button)) }
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
internal fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun requiredPermissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= 31) {
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.BLUETOOTH_SCAN)
    }
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    add(Manifest.permission.READ_PHONE_STATE)
}.toTypedArray()

/** „150" → „2,5 min", „180" → „3 min" — czytelniej niż sekundy; separator dziesiętny jak w języku telefonu. */
private fun intervalLabel(seconds: Int): String =
    if (seconds % 60 == 0) "${seconds / 60} min"
    else String.format(java.util.Locale.getDefault(), "%.1f min", seconds / 60.0)
