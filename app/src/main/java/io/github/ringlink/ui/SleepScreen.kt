package io.github.ringlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.ringlink.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Zakładka snu: lista nocy z podstawowymi parametrami (jak Kroki, ale dla snu). */
@Composable
fun SleepScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val nights by vm.nights.collectAsState()
    val zone = ZoneId.systemDefault()
    val fmt = DateTimeFormatter.ofPattern("dd.MM")

    val all = nights
    val avg = if (all.isEmpty()) 0.0 else all.map { it.hours }.average()
    val target = vm.sleepTargetHours()

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {

        SectionCard(stringResource(R.string.sleep_summary_title)) {
            if (all.isEmpty()) {
                Text(stringResource(R.string.sleep_no_nights))
                return@SectionCard
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.sleep_average), style = MaterialTheme.typography.labelSmall)
                    Text("%.1f h".format(avg), style = MaterialTheme.typography.titleMedium)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.sleep_target), style = MaterialTheme.typography.labelSmall)
                    Text("%.0f h".format(target), style = MaterialTheme.typography.titleMedium)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.sleep_deficit), style = MaterialTheme.typography.labelSmall)
                    Text(
                        "%.1f h".format((target - avg).coerceAtLeast(0.0)),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.sleep_nights), style = MaterialTheme.typography.labelSmall)
                    Text("${all.size}", style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        SectionCard(stringResource(R.string.sleep_nights_title)) {
            if (all.isEmpty()) {
                Text(stringResource(R.string.sleep_no_data))
                return@SectionCard
            }
            all.forEach { n ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text(
                            Instant.ofEpochMilli(n.endUnix * 1000).atZone(zone).toLocalDate().format(fmt) +
                                "  ·  " + "%.1f h".format(n.hours),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(
                                R.string.night_vitals,
                                n.averageHeartRate?.toString() ?: "—",
                                n.lowestHeartRate?.toString() ?: "—",
                                n.averageSpo2?.toString() ?: "—",
                                n.averageHrv?.toString() ?: "—",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        if (n.hours >= target) "✓" else "-%.1f".format(target - n.hours),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

/** Cel snu w godzinach — do podsumowania zakładki. */
fun MainViewModel.sleepTargetHours(): Double = sleepTargetMinutes() / 60.0
