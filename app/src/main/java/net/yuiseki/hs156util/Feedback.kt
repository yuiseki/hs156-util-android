package net.yuiseki.hs156util

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 撮影カウントダウン等の触覚フィードバック。
 *
 * - [pulses] n: 短い振動を n 回 (3秒前=ブブブッ / 2秒前=ブブッ / 1秒前=ブッ)
 * - [longBuzz]: 長め 1 回 (GPS fix 取得時のブーッ)
 * - [shutter]: 撮影の瞬間のブッ 1 回
 */
class Feedback(context: Context) {

    private val vibrator: Vibrator? = run {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    /** 短い振動を n 回。on/off のタイミングパターンで全機種で安定動作。 */
    fun pulses(n: Int) {
        if (n <= 0) return
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        val onMs = 45L
        val offMs = 70L
        // [初期待ち0, 振動, 待ち, 振動, ...] (timing-only waveform)
        val pattern = ArrayList<Long>(n * 2)
        pattern.add(0L)
        for (i in 0 until n) {
            if (i > 0) pattern.add(offMs)
            pattern.add(onMs)
        }
        v.vibrate(VibrationEffect.createWaveform(pattern.toLongArray(), -1))
    }

    /** 長め 1 回の振動 (例: GPS fix 取得時のブーッ)。 */
    fun longBuzz(durationMs: Long = 500L) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        v.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, durationMs), -1))
    }

    /** 撮影の瞬間: ブッ 1 回 (音は鳴らさない)。 */
    fun shutter() {
        pulses(1)
    }

    fun release() {
        // 解放するリソースは無し (将来用に保持)
    }
}
