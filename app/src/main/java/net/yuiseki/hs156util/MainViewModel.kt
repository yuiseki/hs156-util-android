package net.yuiseki.hs156util

import android.app.Application
import android.os.Environment
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.yuiseki.hs156util.drone.DroneClient
import net.yuiseki.hs156util.drone.Hs156Protocol
import net.yuiseki.hs156util.net.WifiBinder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext

enum class Stage { WIFI, PING, CAPTURE }

enum class CaptureInterval(val seconds: Int, val label: String) {
    S5(5, "5秒"), S15(15, "15秒")
}

data class LogEntry(val time: String, val message: String, val ok: Boolean)

data class UiState(
    val stage: Stage = Stage.WIFI,
    val hasLocationPermission: Boolean = false,
    val currentSsid: String? = null,
    val ssidMatched: Boolean = false,
    val pinging: Boolean = false,
    val pingOk: Boolean = false,
    val pingError: String? = null,
    val gps: Hs156Protocol.GpsSample = Hs156Protocol.GpsSample(),
    val interval: CaptureInterval = CaptureInterval.S5,
    val skipWhenNoFix: Boolean = true,
    val capturing: Boolean = false,
    val countdown: Int = 0,
    val photoCount: Int = 0,
    val sessionLabel: String? = null,
    val log: List<LogEntry> = emptyList(),
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val wifiBinder = WifiBinder(app)
    private val droneClient = DroneClient()
    private val feedback = Feedback(app)

    private val _state = MutableStateFlow(UiState())
    val state = _state.asStateFlow()

    private var ssidPollJob: Job? = null
    private var gpsJob: Job? = null
    private var captureJob: Job? = null

    /** 現在の撮影セッションのディレクトリ (Pictures/yyyy-MM-dd/NNN)。null = 撮影していない。 */
    private var sessionDir: File? = null

    init {
        wifiBinder.startMonitoring()
        // 撮影/疎通中にドローン Wi-Fi が切れたら最初の画面へ戻す
        wifiBinder.onWifiLost = {
            viewModelScope.launch {
                val stage = _state.value.stage
                if (stage == Stage.CAPTURE || stage == Stage.PING) {
                    Log.w(TAG, "Wi-Fi 切断 -> Wi-Fi 画面へ戻る (stage=$stage)")
                    if (_state.value.capturing) stopCapture("Wi-Fi切断")
                    appendLog("Wi-Fi が切断されました。最初の画面へ戻ります", ok = false)
                    backToWifi()
                }
            }
        }
    }

    fun onPermissionResult(granted: Boolean) {
        _state.update { it.copy(hasLocationPermission = granted) }
        if (granted) startSsidPolling()
    }

    /** WIFI 画面: 2 秒ごとに SSID をポーリングし、HolystoneFPV-* に一致したら PING へ進む。 */
    fun startSsidPolling() {
        if (ssidPollJob?.isActive == true) return
        ssidPollJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive && _state.value.stage == Stage.WIFI) {
                val ssid = wifiBinder.currentSsid()
                val matched = WifiBinder.isDroneSsid(ssid)
                _state.update { it.copy(currentSsid = ssid, ssidMatched = matched) }
                if (matched) {
                    Log.i(TAG, "SSID 一致: $ssid -> 疎通確認へ")
                    goToPing()
                    break
                }
                delay(2000)
            }
        }
    }

    private fun goToPing() {
        _state.update { it.copy(stage = Stage.PING) }
        runPing()
    }

    /**
     * PING 画面: Wi-Fi へ bind してから 192.168.0.1:8060 に疎通確認。成功で CAPTURE へ。
     *
     * 接続直後は bind 用の Network 取得や L3 経路がまだ整わず 1 回目が失敗しがちなので、
     * 短間隔で自動リトライし、全部ダメな時だけエラーを出す。
     */
    fun runPing() {
        Log.i(TAG, "runPing: 疎通確認開始")
        _state.update { it.copy(pinging = true, pingOk = false, pingError = null) }
        viewModelScope.launch(Dispatchers.IO) {
            var lastErr = "Wi-Fi 接続を確認中…"
            repeat(PING_ATTEMPTS) { attempt ->
                if (!coroutineContext.isActive) return@launch
                if (!wifiBinder.bindProcessToWifi()) {
                    lastErr = "Wi-Fi への bind 待ち (接続直後で準備中)"
                    Log.d(TAG, "runPing[${attempt + 1}/$PING_ATTEMPTS]: bind 未完了、待機")
                } else if (wifiBinder.probe(Hs156Protocol.DRONE_IP, Hs156Protocol.CMD_PORT, timeoutMs = 2000)) {
                    Log.i(TAG, "runPing: 疎通 OK (${attempt + 1} 回目) -> 撮影画面へ、GPS 受信開始")
                    _state.update { it.copy(pinging = false, pingOk = true, stage = Stage.CAPTURE) }
                    startGpsLoop()
                    return@launch
                } else {
                    lastErr = "192.168.0.1:${Hs156Protocol.CMD_PORT} に到達できません"
                    Log.d(TAG, "runPing[${attempt + 1}/$PING_ATTEMPTS]: probe 失敗")
                }
                delay(1500)
            }
            Log.w(TAG, "runPing: $PING_ATTEMPTS 回試行しても疎通せず")
            _state.update {
                it.copy(pinging = false, pingError = "$lastErr (自動リトライ ${PING_ATTEMPTS} 回失敗)")
            }
        }
    }

    /** SSID 不一致に戻ってしまった場合や手動で WIFI 画面へ戻す。撮影中ならセッションを閉じる。 */
    fun backToWifi() {
        if (_state.value.capturing) stopCapture("画面離脱")
        captureJob?.cancel()
        gpsJob?.cancel()
        wifiBinder.unbind()
        _state.update {
            it.copy(
                stage = Stage.WIFI,
                pingOk = false,
                pingError = null,
                capturing = false,
                countdown = 0,
                gps = Hs156Protocol.GpsSample(),
            )
        }
        startSsidPolling()
    }

    private fun startGpsLoop() {
        if (gpsJob?.isActive == true) return
        gpsJob = viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                droneClient.runGpsLoop { sample ->
                    _state.update { it.copy(gps = sample) }
                }
            }.onFailure { e ->
                appendLog("GPS 受信エラー: ${e.message}", ok = false)
            }
        }
    }

    fun setInterval(interval: CaptureInterval) {
        _state.update { it.copy(interval = interval) }
    }

    fun setSkipWhenNoFix(v: Boolean) {
        _state.update { it.copy(skipWhenNoFix = v) }
    }

    fun toggleCapture() {
        if (_state.value.capturing) stopCapture("撮影停止") else startCapture()
    }

    /** 撮影開始 = 新規セッション。Pictures/yyyy-MM-dd/NNN を作り session.log を開く。 */
    private fun startCapture() {
        if (captureJob?.isActive == true) return
        val dir = newSessionDir()
        sessionDir = dir
        val label = "${dir.parentFile?.name}/${dir.name}"
        val interval = _state.value.interval
        sessionLine("=== セッション開始 === interval=${interval.label} dir=$label")
        _state.update { it.copy(capturing = true, photoCount = 0, sessionLabel = label) }
        captureJob = viewModelScope.launch(Dispatchers.IO) {
            val synced = droneClient.timeSync()
            event(if (synced) "時刻同期 OK (EXIF 時刻補正)" else "時刻同期に失敗 (時刻ずれの可能性)", synced)
            while (isActive) {
                val gps = _state.value.gps
                if (_state.value.skipWhenNoFix && !gps.hasFix(MIN_SATS)) {
                    // fix が無い間は撮影せずスキップ (次の間隔で再判定)
                    event("fix 未確立のためスキップ (sats=${gps.sats})", ok = false)
                    countdownToNext()
                    continue
                }
                feedback.shutter() // 撮影の瞬間: ブッ + シャッター音
                when (val r = droneClient.takePhoto(dir, gps, MIN_SATS)) {
                    is DroneClient.PhotoResult.Saved -> {
                        _state.update { it.copy(photoCount = it.photoCount + 1) }
                        val tag = if (r.tagged) {
                            "GPS タグ付き (lat=${fmt(gps.lat)} lon=${fmt(gps.lon)} sats=${gps.sats})"
                        } else {
                            "GPS タグ無し (fix 未確立)"
                        }
                        event("撮影 #${_state.value.photoCount}: ${r.file.name} / $tag", ok = true)
                    }

                    is DroneClient.PhotoResult.Failed ->
                        event("撮影失敗: ${r.reason}", ok = false)
                }
                countdownToNext()
            }
        }
    }

    /**
     * 次の撮影までカウントダウン。3/2/1 秒前に振動キュー
     * (3秒前=ブブブッ, 2秒前=ブブッ, 1秒前=ブッ)。
     */
    private suspend fun countdownToNext() {
        val secs = _state.value.interval.seconds
        for (remaining in secs downTo 1) {
            if (!coroutineContext.isActive) break
            _state.update { it.copy(countdown = remaining) }
            if (remaining in 1..3) feedback.pulses(remaining)
            delay(1000)
        }
        _state.update { it.copy(countdown = 0) }
    }

    /** 撮影停止 = セッション終了。理由と枚数を session.log に残す。 */
    private fun stopCapture(reason: String) {
        captureJob?.cancel()
        captureJob = null
        if (sessionDir != null) {
            sessionLine("=== セッション終了: $reason (撮影 ${_state.value.photoCount} 枚) ===")
            Log.i(TAG, "セッション終了: $reason / ${_state.value.photoCount} 枚 / ${sessionDir?.name}")
            sessionDir = null
        }
        _state.update { it.copy(capturing = false, countdown = 0) }
    }

    /** Pictures/yyyy-MM-dd/NNN を作成して返す (NNN は日付ごとの連番)。 */
    private fun newSessionDir(): File {
        val app = getApplication<Application>()
        val pics = app.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: app.filesDir
        val dayDir = File(pics, dateFmt.format(Date()))
        dayDir.mkdirs()
        val next = (dayDir.listFiles { f -> f.isDirectory && f.name.matches(Regex("\\d{3}")) }
            ?.mapNotNull { it.name.toIntOrNull() }?.maxOrNull() ?: 0) + 1
        return File(dayDir, "%03d".format(next)).apply { mkdirs() }
    }

    /** session.log に 1 行追記する (タイムスタンプ付き)。撮影中以外は無視。 */
    private fun sessionLine(line: String) {
        val dir = sessionDir ?: return
        runCatching {
            File(dir, "session.log").appendText("[${sessionTsFmt.format(Date())}] $line\n")
        }
    }

    /** 画面ログ + logcat + session.log の 3 箇所へ同時に記録する。 */
    private suspend fun event(message: String, ok: Boolean) {
        sessionLine(message)
        appendLog(message, ok)
    }

    private suspend fun appendLog(message: String, ok: Boolean) = withContext(Dispatchers.Main) {
        if (ok) Log.i(TAG, message) else Log.w(TAG, message)
        val entry = LogEntry(time = logTimeFmt.format(Date()), message = message, ok = ok)
        _state.update { it.copy(log = (listOf(entry) + it.log).take(MAX_LOG)) }
    }

    private fun fmt(v: Double?): String = v?.let { "%.6f".format(it) } ?: "-"

    override fun onCleared() {
        super.onCleared()
        captureJob?.cancel()
        gpsJob?.cancel()
        ssidPollJob?.cancel()
        wifiBinder.unbind()
        wifiBinder.stopMonitoring()
        feedback.release()
    }

    companion object {
        private const val TAG = "HS156"
        private const val MIN_SATS = 10
        private const val PING_ATTEMPTS = 12 // 約 1.5s 間隔 → 最大 ~18s 自動リトライ
        private const val MAX_LOG = 100
        private val logTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US) // 端末ローカル(JST)
        private val sessionTsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }
}
