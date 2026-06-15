package net.yuiseki.hs156util.drone

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * HS156 平文 WiFi プロトコルの定数とエンコード/デコード。
 *
 * プロトコルの解析記録は https://github.com/yuiseki/re-hs156 を参照。
 *
 * 安全制約: ここに含めるのは keepalive / 時刻同期(cmd=4) / 撮影(cmd=0x13) のみ。
 * マニューバー系 (0x6801 stick / takeoff / モーター) は一切実装しない。
 */
object Hs156Protocol {
    const val DRONE_IP = "192.168.0.1"
    const val UDP_PORT = 50000
    const val CMD_PORT = 8060 // lewei_cmd コマンドポート (撮影/時刻同期)

    // UDP keepalive (host -> drone)。これが切れると数十秒でスリープする。
    val KA_680B: ByteArray = hex("680b08000000000000000003")        // ~18Hz
    val KA_680A: ByteArray = hex("680a0f00000000000000000000000000000005") // ~3Hz, GPS/status 誘発

    // lewei_cmd ヘッダは "lewei_cmd" + NUL の 10B。先頭 9 文字だけ持ち、
    // 10 バイト目のヌルは送信バッファの 0 初期化で埋める。
    private val HEAD: ByteArray = "lewei_cmd".toByteArray(Charsets.US_ASCII) // 9B
    private const val CMD_T_LEN = 0x2e // 46B
    const val CMD_TAKE_PHOTO = 0x13
    const val CMD_TIME_SYNC = 4
    const val PHOTO_CMD_T_LEN = CMD_T_LEN

    /** GPS テレメトリの最新値 (0x588c 座標 + 0x588b 衛星数/fix)。 */
    data class GpsSample(
        val lat: Double? = null,
        val lon: Double? = null,
        val sats: Int = 0,
        val fix: Boolean = false,
    ) {
        fun hasFix(minSats: Int): Boolean = fix && sats >= minSats && lat != null && lon != null
    }

    /** 撮影/時刻同期コマンド本体 cmd_t(46B) を生成 (HEAD + LE32 cmd@0x0a)。 */
    fun buildCmdT(cmd: Int): ByteArray {
        val buf = ByteArray(CMD_T_LEN)
        System.arraycopy(HEAD, 0, buf, 0, HEAD.size)
        putLe32(buf, 0x0a, cmd)
        return buf
    }

    /**
     * 時刻同期 cmd=4 (54B)。
     * ドローンは受信値に内部で +28800(8h) して EXIF に書くため
     *   ts = unix_utc + tzOffset - 28800  (tzOffset=32400=JST)。
     */
    fun buildTimeSync(nowEpochSec: Long, tzOffset: Int = 32400): ByteArray {
        val ts = nowEpochSec + tzOffset - 28800
        val buf = ByteArray(0x36) // 54B
        System.arraycopy(HEAD, 0, buf, 0, HEAD.size)
        putLe32(buf, 0x0a, CMD_TIME_SYNC)
        putLe32(buf, 0x16, 8) // data_len = 8
        ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).putLong(0x2e, ts) // int64 timestamp
        return buf
    }

    /** 撮影応答ヘッダ(46B)を解釈して (cmd, dataLen) を返す。妥当でなければ null。 */
    fun parsePhotoResponse(resp: ByteArray): Pair<Int, Long>? {
        if (resp.size < CMD_T_LEN) return null
        // 先頭 "lewei_cmd" (9B) 一致を確認
        for (i in 0 until 9) if (resp[i] != HEAD[i]) return null
        val cmd = le32(resp, 0x0a)
        val dataLen = le32(resp, 0x16).toLong() and 0xFFFFFFFFL
        return cmd to dataLen
    }

    /** UDP テレメトリ 1 フレームをデコードし、前回値を更新した GpsSample を返す。対象外なら prev。 */
    fun decodeTelemetry(d: ByteArray, len: Int, prev: GpsSample): GpsSample {
        if (len < 4 || (d[0].toInt() and 0xFF) != 0x58) return prev
        return when (d[1].toInt() and 0xFF) {
            0x8c -> if (len >= 11) {
                val lon = le32(d, 3) / 1e7
                val lat = le32(d, 7) / 1e7
                if (lat != 0.0 && lon != 0.0) prev.copy(lat = lat, lon = lon) else prev
            } else prev

            0x8b -> if (len >= 18) {
                val b14 = d[14].toInt() and 0xFF
                prev.copy(sats = (b14 shr 2) and 0x1f, fix = ((b14 shr 7) and 1) == 1)
            } else prev

            else -> prev
        }
    }

    private fun putLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v shr 8) and 0xFF).toByte()
        buf[off + 2] = ((v shr 16) and 0xFF).toByte()
        buf[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }
}
