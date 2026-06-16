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
    val reLogging: Boolean = false,
    val rawAttitude: String? = null, // 0x588b 姿勢 RE 用の生バイト表示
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

    /** 姿勢 RE: 0x588b 生フレームの記録先 (null = 記録 OFF)。 */
    private var reLogFile: File? = null
    private var lastRawTs = 0L

    /** 最新の 0x588b 生 18 バイト (撮影ごとに姿勢を記録するためのスナップショット)。 */
    @Volatile
    private var latestRaw588b: ByteArray? = null

    /** GPS fix 状態の前回値 (取得/喪失の遷移を検出して振動で知らせる)。null = 未判定。 */
    private var lastFix: Boolean? = null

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
        lastFix = null // 再入場時に前回の fix 状態で誤って鳴らさない
        gpsJob = viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                droneClient.runGpsLoop(
                    onSample = { sample ->
                        _state.update { it.copy(gps = sample) }
                        onFixChanged(sample.hasFix(MIN_SATS))
                    },
                    onRaw588b = { raw -> onRaw588b(raw) },
                )
            }.onFailure { e ->
                appendLog("GPS 受信エラー: ${e.message}", ok = false)
            }
        }
    }

    /** GPS fix の遷移を振動で知らせる: 取得=ブーッ(長め) / 喪失=ブブブッ(3回)。 */
    private fun onFixChanged(cur: Boolean) {
        val prev = lastFix
        lastFix = cur
        if (prev == null || prev == cur) return // 初回は鳴らさない / 変化なしは無視
        if (cur) {
            feedback.longBuzz()
            Log.i(TAG, "GPS fix 取得 -> ブーッ")
        } else {
            feedback.pulses(3)
            Log.i(TAG, "GPS fix 喪失 -> ブブブッ")
        }
    }

    /** 姿勢 RE: 0x588b 生フレーム。最新値を保持し、記録 ON ならファイルに追記、表示も更新(間引き)。 */
    private fun onRaw588b(raw: ByteArray) {
        latestRaw588b = raw
        reLogFile?.let { f ->
            val hex = raw.joinToString("") { "%02x".format(it) }
            runCatching { f.appendText("${System.currentTimeMillis()} $hex\n") }
        }
        val now = System.currentTimeMillis()
        if (now - lastRawTs >= 200) { // 表示/ログは ~5Hz に間引き
            lastRawTs = now
            fun u(i: Int) = raw[i].toInt() and 0xFF
            // 姿勢候補: b[3]/b[5]=180固定(水平基準?=pitch/roll?), b[8]=コンパス。傾けて観察する
            val s = "b3=${u(3)} b4=${u(4)} b5=${u(5)} b6=${u(6)} b8=${u(8)} b9=${u(9)} b15=${u(15)}"
            _state.update { it.copy(rawAttitude = s) }
            Log.d(TAG, "588b $s  hex=${raw.joinToString("") { "%02x".format(it) }}")
        }
    }

    /** 撮影 1 枚ぶんの姿勢(0x588b 生バイト)を attitude.csv に追記する。 */
    private fun writeAttitudeRow(dir: File, photo: File, gps: Hs156Protocol.GpsSample) {
        val raw = latestRaw588b
        fun b(i: Int) = raw?.let { it[i].toInt() and 0xFF }?.toString() ?: ""
        val hex = raw?.joinToString("") { "%02x".format(it) } ?: ""
        val row = listOf(
            photo.name, System.currentTimeMillis().toString(),
            gps.lat?.toString() ?: "", gps.lon?.toString() ?: "",
            gps.sats.toString(), if (gps.fix) "1" else "0",
            b(3), b(4), b(5), b(6), b(8), b(9), b(15), hex,
        ).joinToString(",")
        runCatching { File(dir, "attitude.csv").appendText("$row\n") }
    }

    fun setReLogging(v: Boolean) {
        reLogFile = if (v) {
            val app = getApplication<Application>()
            val dir = File(app.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: app.filesDir, "_re_telemetry")
            dir.mkdirs()
            File(dir, "588b_${dateFmt.format(Date())}_${sessionTsFmt.format(Date()).substringAfter(' ').replace(":", "")}.log").apply {
                appendText("# ts_ms hex(0x588b 18B)  / 機体を既知の姿勢に傾けて記録\n")
            }
        } else {
            null
        }
        Log.i(TAG, "setReLogging=$v file=${reLogFile?.name}")
        _state.update { it.copy(reLogging = v) }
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
        // 撮影ごとの姿勢を後段で除外できるよう CSV を用意 (全姿勢で撮り、閾値は後で調整する方針)
        runCatching {
            File(dir, "attitude.csv").writeText(
                "file,epoch_ms,lat,lon,sats,fix,b3,b4,b5,b6,b8,b9,b15,raw588b_hex\n",
            )
        }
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
                        writeAttitudeRow(dir, r.file, gps)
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
