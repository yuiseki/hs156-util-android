package net.yuiseki.hs156util

import android.content.Context
import android.media.MediaActionSound
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 撮影カウントダウンの触覚・聴覚フィードバック。
 *
 * - [pulses] n: 短い振動を n 回 (3秒前=ブブブッ / 2秒前=ブブッ / 1秒前=ブッ)
 * - [shutter]: ブッ 1 回 + 端末標準のシャッター音 (撮影の瞬間)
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

    private val sound = MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }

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

    /** 撮影の瞬間: ブッ + シャッター音。 */
    fun shutter() {
        pulses(1)
        sound.play(MediaActionSound.SHUTTER_CLICK)
    }

    fun release() {
        runCatching { sound.release() }
    }
}
