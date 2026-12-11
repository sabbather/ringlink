package io.github.ringlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.ringlink.R
import io.github.ringlink.data.AutonomicLoad
import io.github.ringlink.data.EpochEntity
import io.github.ringlink.data.LoadBaseline
import io.github.ringlink.data.LoadEpoch
import io.github.ringlink.data.LoadSample

private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS

/**
 * Zakładka obciążenia autonomicznego: HRV w spoczynku względem własnej normy z 14 dni.
 *
 * Nie ma tu jednej „liczby stresu”. Pokazujemy iloraz (1,00× = norma) i osobno tętno, bo oba
 * sygnały są sprzężone — sumowanie ich w skali 0–100 podwójnie liczyłoby to samo.
 */
@Composable
fun LoadScreen(vm: MainViewModel) {
    val rows by vm.loadHistory.collectAsState()
    val anchor = vm.epochAnchor()
    val primary = vm.primaryAddress()
    val view = remember(rows, anchor, primary) {
        buildLoadView(rows, anchor, primary, System.currentTimeMillis())
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionCard(stringResource(R.string.load_title)) {
            val last = view.last
            if (last == null) {
                Text(stringResource(R.string.load_no_data), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    stringResource(R.string.load_value, format(last.load)),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(stringResource(R.string.load_last), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.load_norm_note), style = MaterialTheme.typography.bodySmall)
                view.baseline?.let { baseline ->
                    Text(
                        stringResource(R.string.load_hrv_line, last.rmssd, baseline.hrvMedian.toInt()),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    baseline.hrMedian?.let { norm ->
                        last.hr?.let { hr ->
                            Text(
                                stringResource(R.string.load_hr_line, hr, norm.toInt()),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
            }
        }

        if (view.samples.size >= 2) {
            SectionCard(stringResource(R.string.load_chart_week)) {
                Sparkline(
                    title = stringResource(R.string.tab_load),
                    points = view.samples.map { Point(it.at / 1000, it.load.toFloat()) },
                    unit = "×",
                    color = ChartColors.load,
                    gapSeconds = 6 * 3600L,
                    decimals = 2,
                )
            }
        }

        SectionCard(stringResource(R.string.load_method_title)) {
            Text(stringResource(R.string.load_method), style = MaterialTheme.typography.bodySmall)
            Text(
                stringResource(R.string.load_samples, view.samples.size.toString()),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Everything the screen shows, computed once per data change. */
private data class LoadView(
    val baseline: LoadBaseline?,
    val samples: List<LoadSample>,
) {
    val last: LoadSample? get() = samples.lastOrNull()
}

private fun buildLoadView(
    rows: List<EpochEntity>,
    anchor: Long,
    primary: String?,
    now: Long,
): LoadView {
    val epochs = rows.asSequence()
        .filter { primary == null || it.ringId.equals(primary, ignoreCase = true) }
        .map { it.toLoadEpoch(anchor) }
        .toList()

    val baselineFrom = now - AutonomicLoad.BASELINE_DAYS * DAY_MS
    val baselineTo = now - AutonomicLoad.BASELINE_END_HOURS * HOUR_MS
    val baseline = AutonomicLoad.baseline(epochs.filter { it.at in baselineFrom until baselineTo })

    // The chart keeps to a week; the baseline needs the full fourteen days above.
    val chartFrom = now - 7 * DAY_MS
    val samples = baseline?.let { b ->
        AutonomicLoad.samples(epochs.filter { it.at >= chartFrom }, b)
    } ?: emptyList()

    return LoadView(baseline = baseline, samples = samples)
}

private fun EpochEntity.toLoadEpoch(anchor: Long) =
    LoadEpoch(
        at = (counter + anchor) * 1000L,
        heartRate = heartRate,
        rmssd = hrvRmssd,
        confidence = confidence,
        motion = motionSum,
    )

private fun format(value: Double): String = "%.2f".format(value)
