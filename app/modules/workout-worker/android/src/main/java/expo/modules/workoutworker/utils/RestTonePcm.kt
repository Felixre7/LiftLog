package expo.modules.workoutworker.utils

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

internal object RestTonePcm {
    const val SAMPLE_RATE = 48_000
    private const val COUNTDOWN_TONE_MS = 500
    private const val TAIL_MS = 200

    fun createCountdown(remainingSecs: Int): ShortArray {
        require(remainingSecs in 1..3)
        val totalMs = (remainingSecs - 1) * 1_000 + COUNTDOWN_TONE_MS + TAIL_MS
        val samples = ShortArray(totalMs * SAMPLE_RATE / 1_000)
        val frames = COUNTDOWN_TONE_MS * SAMPLE_RATE / 1_000
        val fadeFrames = SAMPLE_RATE * 5 / 1_000
        for (second in 0 until remainingSecs) {
            val offset = second * SAMPLE_RATE
            for (frame in 0 until frames) {
                val time = frame.toDouble() / SAMPLE_RATE
                val envelope = min(1.0, min(frame, frames - 1 - frame).toDouble() / fadeFrames)
                val wave = sin(2 * PI * 770 * time) + sin(2 * PI * 1209 * time)
                samples[offset + frame] = (wave * envelope * 0.35 * Short.MAX_VALUE).toInt().toShort()
            }
        }
        return samples
    }
}
