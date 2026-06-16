package net.yuiseki.hs156util.drone

import android.util.Log
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.isActive
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.coroutineContext

/**
 * HS156 との実通信 (GPS テレメトリ受信 / 時刻同期 / 撮影 / EXIF GPS 焼き)。
 *
 * - [runGpsLoop]: UDP 50000 に keepalive を送りつつテレメトリを受信し、[onSample] で最新値を通知。
 * - [timeSync]:   TCP 8060 cmd=4 で時刻同期 (EXIF 時刻補正)。撮影前に 1 回。
 * - [takePhoto]:  TCP 8060 cmd=0x13 で撮影し JPEG を保存。fix があれば EXIF GPS を焼く。
 *
 * 送信するのは keepalive / 時刻同期 / 撮影のみ。マニューバー系は一切扱わない。
 * プロセスは事前に [net.yuiseki.hs156util.net.WifiBinder] でドローン Wi-Fi に bind 済みの想定。
 */
class DroneClient {

    /**
     * GPS 受信ループ。コルーチンがキャンセルされるまで回り続ける。
     * @param onSample テレメトリ更新ごとに最新 [Hs156Protocol.GpsSample] を渡す。
     * @param onRaw588b 0x588b 姿勢フレームの生バイト(18B)を毎回渡す (姿勢 RE 用、null可)。
     */
    suspend fun runGpsLoop(
        onSample: (Hs156Protocol.GpsSample) -> Unit,
        onRaw588b: ((ByteArray) -> Unit)? = null,
    ) {
        val dest = InetSocketAddress(Hs156Protocol.DRONE_IP, Hs156Protocol.UDP_PORT)
        DatagramSocket().use { sock ->
            sock.soTimeout = 56 // ~1/18s。recv で待ちすぎず keepalive 送信を回す
            val rxBuf = ByteArray(4096)
            val rx = DatagramPacket(rxBuf, rxBuf.size)
            var sample = Hs156Protocol.GpsSample()
            var lastB = 0L
            var lastA = 0L
            var rxCount = 0L
            var lastHeartbeat = 0L
            Log.i(TAG, "runGpsLoop: UDP ${Hs156Protocol.UDP_PORT} へ keepalive 送信開始")
            while (coroutineContext.isActive) {
                val now = System.currentTimeMillis()
                if (now - lastB >= 55) {
                    sock.send(DatagramPacket(Hs156Protocol.KA_680B, Hs156Protocol.KA_680B.size, dest))
                    lastB = now
                }
                if (now - lastA >= 350) {
                    sock.send(DatagramPacket(Hs156Protocol.KA_680A, Hs156Protocol.KA_680A.size, dest))
                    lastA = now
                }
                try {
                    rx.length = rxBuf.size
                    sock.receive(rx)
                    rxCount++
                } catch (_: java.net.SocketTimeoutException) {
                    // テレメトリが全く来ないとき (機体スリープ等) は 3 秒ごとに知らせる
                    if (now - lastHeartbeat >= 3000) {
                        Log.d(TAG, "runGpsLoop: 受信待ち... (recv 累計=$rxCount)")
                        lastHeartbeat = now
                    }
                    continue
                }
                // 0x588b 姿勢フレームの生バイトを RE 用に通知
                if (onRaw588b != null && rx.length >= 18 &&
                    (rx.data[0].toInt() and 0xFF) == 0x58 && (rx.data[1].toInt() and 0xFF) == 0x8b
                ) {
                    onRaw588b(rx.data.copyOf(18))
                }
                val next = Hs156Protocol.decodeTelemetry(rx.data, rx.length, sample)
                if (next != sample) {
                    sample = next
                    onSample(sample)
                }
                // 受信が来ている間も 3 秒ごとに最新値をログ
                if (now - lastHeartbeat >= 3000) {
                    Log.d(
                        TAG,
                        "GPS: lat=${sample.lat} lon=${sample.lon} sats=${sample.sats} fix=${sample.fix} (recv=$rxCount)",
                    )
                    lastHeartbeat = now
                }
            }
        }
    }

    /** 時刻同期 cmd=4。失敗しても撮影自体は可能なので例外は投げず Boolean で返す。 */
    fun timeSync(tzOffset: Int = 32400, timeoutMs: Int = 10_000): Boolean = runCatching {
        val payload = Hs156Protocol.buildTimeSync(System.currentTimeMillis() / 1000, tzOffset)
        Socket().use { s ->
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(Hs156Protocol.DRONE_IP, Hs156Protocol.CMD_PORT), timeoutMs)
            s.getOutputStream().write(payload)
            s.getOutputStream().flush()
            runCatching { recvN(s, Hs156Protocol.PHOTO_CMD_T_LEN) } // ack は読めれば読む
        }
        Log.i(TAG, "timeSync: cmd=4 送信 OK")
        true
    }.getOrElse { e ->
        Log.w(TAG, "timeSync 失敗: ${e.message}")
        false
    }

    sealed interface PhotoResult {
        data class Saved(val file: File, val tagged: Boolean) : PhotoResult
        data class Failed(val reason: String) : PhotoResult
    }

    /**
     * 撮影 cmd=0x13。JPEG を [outDir] に保存し、[gps] に fix があれば EXIF GPS を焼く。
     * data_len=0 (SD 保存のみで JPEG が返らない構成) の場合は Failed を返す。
     */
    fun takePhoto(
        outDir: File,
        gps: Hs156Protocol.GpsSample,
        minSats: Int,
        timeoutMs: Int = 10_000,
    ): PhotoResult {
        val jpeg = try {
            Socket().use { s ->
                s.soTimeout = timeoutMs
                s.connect(InetSocketAddress(Hs156Protocol.DRONE_IP, Hs156Protocol.CMD_PORT), timeoutMs)
                val out = s.getOutputStream()
                out.write(Hs156Protocol.buildCmdT(Hs156Protocol.CMD_TAKE_PHOTO))
                out.flush()
                Log.i(TAG, "takePhoto: cmd=0x13 送信、応答待ち")

                val resp = recvN(s, Hs156Protocol.PHOTO_CMD_T_LEN)
                val parsed = Hs156Protocol.parsePhotoResponse(resp)
                    ?: return PhotoResult.Failed("応答ヘッダ不正 (${resp.size}B)")
                        .also { Log.w(TAG, "takePhoto: 応答ヘッダ不正 (${resp.size}B)") }
                val (cmd, dataLen) = parsed
                Log.i(TAG, "takePhoto: 応答 cmd=0x%x data_len=%d".format(cmd, dataLen))
                if (cmd != Hs156Protocol.CMD_TAKE_PHOTO) {
                    return PhotoResult.Failed("応答 cmd=0x%x (期待 0x13)".format(cmd))
                }
                if (dataLen == 0L) {
                    return PhotoResult.Failed("data_len=0 (JPEG 非返却。SD 側に保存されている可能性)")
                }
                if (dataLen !in 1 until 50_000_000L) {
                    return PhotoResult.Failed("data_len 異常 ($dataLen)")
                }
                recvN(s, dataLen.toInt())
            }
        } catch (e: Exception) {
            Log.w(TAG, "takePhoto 失敗: ${e.message}")
            return PhotoResult.Failed(e.message ?: e.javaClass.simpleName)
        }

        // 先頭ヘッダを捨てて SOI から切り出す
        val soi = indexOfSoi(jpeg)
        val body = if (soi > 0) jpeg.copyOfRange(soi, jpeg.size) else jpeg

        val stamp = fileStampFmt.format(Date())
        val file = File(outDir, "hs156_photo_$stamp.jpg")
        file.writeBytes(body)

        val tagged = if (gps.hasFix(minSats)) writeExifGps(file, gps) else false
        return PhotoResult.Saved(file, tagged)
    }

    private fun writeExifGps(file: File, gps: Hs156Protocol.GpsSample): Boolean = runCatching {
        val exif = ExifInterface(file.absolutePath)
        exif.setLatLong(gps.lat!!, gps.lon!!) // 緯度経度 + N/S・E/W Ref を自動設定
        exif.setAttribute(ExifInterface.TAG_GPS_MAP_DATUM, "WGS-84")
        // GPS 日時は UTC。androidx ExifInterface は TIMESTAMP をゼロ埋め "HH:MM:SS" で受け取り、
        // 内部で rational 配列に変換する (rational 文字列を渡すと無視される)。
        val utc = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, gpsDateFmt.format(utc.time))
        exif.setAttribute(
            ExifInterface.TAG_GPS_TIMESTAMP,
            "%02d:%02d:%02d".format(
                utc.get(java.util.Calendar.HOUR_OF_DAY),
                utc.get(java.util.Calendar.MINUTE),
                utc.get(java.util.Calendar.SECOND),
            ),
        )
        exif.setAttribute(
            ExifInterface.TAG_USER_COMMENT,
            "HS156 reconstructed capture; GPS sats=${gps.sats}",
        )
        exif.saveAttributes()
        true
    }.getOrDefault(false)

    private fun recvN(sock: Socket, n: Int): ByteArray {
        val input = sock.getInputStream()
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val c = input.read(buf, read, n - read)
            if (c < 0) break
            read += c
        }
        return if (read == n) buf else buf.copyOf(read)
    }

    private fun indexOfSoi(b: ByteArray): Int {
        var i = 0
        while (i + 2 < b.size) {
            if (b[i] == 0xFF.toByte() && b[i + 1] == 0xD8.toByte() && b[i + 2] == 0xFF.toByte()) return i
            i++
        }
        return -1
    }

    companion object {
        private const val TAG = "HS156"
        private val fileStampFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        private val gpsDateFmt = SimpleDateFormat("yyyy:MM:dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }
}
