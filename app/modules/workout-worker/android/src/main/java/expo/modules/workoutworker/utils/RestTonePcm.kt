package expo.modules.workoutworker.utils

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

internal object RestTonePcm {
    const val SAMPLE_RATE = 48_000
    private const val DURATION_MS = 1_000
    private const val TAIL_MS = 200

    fun create(): ShortArray {
        val samples = ShortArray((DURATION_MS + TAIL_MS) * SAMPLE_RATE / 1_000)
        val frames = DURATION_MS * SAMPLE_RATE / 1_000
        val fadeFrames = SAMPLE_RATE * 5 / 1_000
        for (frame in 0 until frames) {
            val time = frame.toDouble() / SAMPLE_RATE
            val envelope = min(1.0, min(frame, frames - 1 - frame).toDouble() / fadeFrames)
            val wave = sin(2 * PI * 770 * time) + sin(2 * PI * 1477 * time)
            samples[frame] = (wave * envelope * 0.35 * Short.MAX_VALUE).toInt().toShort()
        }
        return samples
    }
}
