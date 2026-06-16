package net.yuiseki.hs156util.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.yuiseki.hs156util.CaptureInterval
import net.yuiseki.hs156util.UiState

private val OkGreen = Color(0xFF4CAF50)
private val WarnAmber = Color(0xFFFFB300)
private val ErrRed = Color(0xFFE53935)

/** ① Wi-Fi 接続を人間に促し、SSID をポーリングして HolystoneFPV-* を待つ画面。 */
@Composable
fun WifiScreen(
    modifier: Modifier = Modifier,
    state: UiState,
    onRequestPermission: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("① ドローンの Wi-Fi に接続", style = MaterialTheme.typography.headlineSmall)
        Text(
            "端末の「設定 → Wi-Fi」から HolystoneFPV-… に手動で接続してください" +
                "（オープン / パスワード無し）。接続できると自動で次へ進みます。",
            style = MaterialTheme.typography.bodyMedium,
        )

        if (!state.hasLocationPermission) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("位置情報の権限が必要です", color = WarnAmber, fontWeight = FontWeight.Bold)
                    Text(
                        "接続中の Wi-Fi 名 (SSID) を読み取るために、Android では位置情報権限と" +
                            "端末の位置情報 ON が必要です。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(onClick = onRequestPermission) { Text("権限を許可する") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("現在の Wi-Fi", style = MaterialTheme.typography.labelLarge)
                val ssid = state.currentSsid ?: "(未接続 / 取得できません)"
                Text(
                    ssid,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 18.sp,
                    color = if (state.ssidMatched) OkGreen else MaterialTheme.colorScheme.onSurface,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!state.ssidMatched) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.height(18.dp))
                        Text("HolystoneFPV-… を待っています…", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("✓ ドローンに接続。疎通確認へ進みます", color = OkGreen)
                    }
                }
            }
        }
    }
}

/** ② 192.168.0.1 への疎通を確認する画面。成功すると自動で撮影画面へ。 */
@Composable
fun PingScreen(
    modifier: Modifier = Modifier,
    state: UiState,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("② ドローンへの疎通確認", style = MaterialTheme.typography.headlineSmall)
        Text("192.168.0.1 (TCP 8060) に接続できるか確認します。", style = MaterialTheme.typography.bodyMedium)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    state.pinging -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.height(20.dp))
                        Text("確認中…")
                    }

                    state.pingError != null -> {
                        Text("✗ ${state.pingError}", color = ErrRed)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = onRetry) { Text("再試行") }
                            OutlinedButton(onClick = onBack) { Text("Wi-Fi 画面へ戻る") }
                        }
                    }

                    state.pingOk -> Text("✓ 疎通 OK", color = OkGreen)
                }
            }
        }
    }
}

/** ③ GPS ストリーム + 撮影ログ + カウントダウンの画面。 */
@Composable
fun CaptureScreen(
    modifier: Modifier = Modifier,
    state: UiState,
    onSelectInterval: (CaptureInterval) -> Unit,
    onToggleSkipNoFix: (Boolean) -> Unit,
    onToggleReLog: (Boolean) -> Unit,
    onToggleCapture: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("③ GPS & 撮影", style = MaterialTheme.typography.headlineSmall)

        GpsPanel(state)
        IntervalSelector(state.interval, enabled = !state.capturing, onSelectInterval)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Switch(checked = state.skipWhenNoFix, onCheckedChange = onToggleSkipNoFix)
            Text("fix 無しは撮影をスキップ")
        }
        CaptureControl(state, onToggleCapture)

        // 姿勢 RE (デバッグ) 表示系は一旦コメントアウト。裏側のロガー/attitude.csv は維持。
        // 再開時はこのブロックを有効化する。
        /*
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = state.reLogging, onCheckedChange = onToggleReLog)
            Text("RE: 0x588b 記録")
        }
        if (state.rawAttitude != null) {
            Text(
                state.rawAttitude,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = WarnAmber,
            )
        }
        */

        val sessionText = if (state.capturing && state.sessionLabel != null) {
            "セッション ${state.sessionLabel} : ${state.photoCount} 枚"
        } else {
            "撮影ログ (直近セッション ${state.photoCount} 枚)"
        }
        Text(sessionText, style = MaterialTheme.typography.labelLarge)
        HorizontalDivider()
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(state.log) { entry ->
                Text(
                    "[${entry.time}] ${entry.message}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (entry.ok) MaterialTheme.colorScheme.onSurface else ErrRed,
                )
            }
        }

        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text("Wi-Fi 画面へ戻る (撮影停止)")
        }
    }
}

@Composable
private fun GpsPanel(state: UiState) {
    val gps = state.gps
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val fixColor = if (gps.hasFix(10)) OkGreen else WarnAmber
            Text(
                if (gps.hasFix(10)) "GPS FIX" else "GPS 未確立",
                color = fixColor,
                fontWeight = FontWeight.Bold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Text("衛星: ${gps.sats}", fontFamily = FontFamily.Monospace)
                Text("fix: ${if (gps.fix) "yes" else "no"}", fontFamily = FontFamily.Monospace)
            }
            Text(
                "lat: ${gps.lat?.let { "%.7f".format(it) } ?: "-"}",
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "lon: ${gps.lon?.let { "%.7f".format(it) } ?: "-"}",
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun IntervalSelector(
    selected: CaptureInterval,
    enabled: Boolean,
    onSelect: (CaptureInterval) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("撮影間隔", style = MaterialTheme.typography.labelLarge)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CaptureInterval.entries.forEach { iv ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.selectable(
                        selected = (iv == selected),
                        enabled = enabled,
                        onClick = { onSelect(iv) },
                    ),
                ) {
                    RadioButton(
                        selected = (iv == selected),
                        enabled = enabled,
                        onClick = { onSelect(iv) },
                    )
                    Text(iv.label)
                }
            }
        }
        if (!enabled) {
            Text(
                "撮影中は変更できません（停止してから選択）",
                style = MaterialTheme.typography.bodySmall,
                color = WarnAmber,
            )
        }
    }
}

@Composable
private fun CaptureControl(
    state: UiState,
    onToggleCapture: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Button(onClick = onToggleCapture) {
            Text(if (state.capturing) "撮影停止" else "撮影開始")
        }
        if (state.capturing) {
            Column {
                if (state.countdown > 0) {
                    Text("次の撮影まで", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "${state.countdown} 秒",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = OkGreen,
                    )
                } else {
                    Text("撮影中…", color = OkGreen)
                }
            }
        }
    }
    Spacer(Modifier.height(2.dp))
}
