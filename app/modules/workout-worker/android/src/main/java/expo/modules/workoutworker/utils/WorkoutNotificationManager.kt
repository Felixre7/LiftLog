package expo.modules.workoutworker.utils

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
import androidx.core.app.NotificationManagerCompat
import expo.modules.workoutworker.R
import expo.modules.workoutworker.WorkoutConstants.getLaunchAppAtWorkoutPagePendingIntent
import expo.modules.workoutworker.WorkoutConstants.getLiveUpdateDeleteIntent
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch


// Which stage of a rest break the timer is in, and the small icon that marks it in the notification
// (both the promoted Live Update chip and the plain notification on pre-Android-16 devices).
enum class RestWindow(@DrawableRes val icon: Int) {
    RESTING(R.drawable.hourglass_empty_24px),   // before the minimum rest is up
    READY(R.drawable.play_arrow_24px),          // between minimum and maximum rest
    DONE(R.drawable.check_24px);                 // past the maximum rest

    companion object {
        fun of(nowSecs: Long, minRestEndSecs: Long, maxRestEndSecs: Long): RestWindow = when {
            nowSecs < minRestEndSecs -> RESTING
            nowSecs < maxRestEndSecs -> READY
            else -> DONE
        }
    }
}


class WorkoutNotificationManager(private val context: Context) {

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val restToneHandler = Handler(Looper.getMainLooper())
    private val restCountdownPlaybacks = mutableMapOf<Long, AudioTrack>()
    private var restToneAudioFocusRequest: AudioFocusRequest? = null
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            cancelRestCountdownTones()
        }
    }

    companion object {
        const val PERSISTENT_NOTIFICATION_ID = 123
        const val REST_NOTIFICATION_ID = 1234

        const val PERSISTENT_CHANNEL_ID = "workout_channel"
        const val REST_CHANNEL_ID = "rest_channel"

        private const val REST_NOTIFICATION_LIFETIME_MS = 10_000L

        private val REST_TONE_AUDIO_ATTRIBUTES = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    private var clearRestJob: Job? = null

    // Set once the user swipes the Live Update away; from then on we stop requesting promotion so
    // Android doesn't revoke our permission for re-posting a dismissed promoted notification.
    @Volatile
    private var promotionDismissed = false

    fun onLiveUpdateDismissed() {
        promotionDismissed = true
    }

    fun resetPromotion() {
        promotionDismissed = false
    }

    private fun canPromote(): Boolean =
        !promotionDismissed && NotificationManagerCompat.from(context).canPostPromotedNotifications()

    fun createWorkoutNotificationBuilder(promote: Boolean = true): NotificationCompat.Builder {
        return NotificationCompat.Builder(context, PERSISTENT_CHANNEL_ID)
            .setContentTitle("LiftLog")
            // Without this the notification defaults to VISIBILITY_PRIVATE and gets redacted to a
            // blank outline on a secure lock screen when "show sensitive content" is off.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(context.getLaunchAppAtWorkoutPagePendingIntent())
            .setDeleteIntent(context.getLiveUpdateDeleteIntent())
            .setSmallIcon(R.drawable.fitness_center_24px)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setRequestPromotedOngoing(promote && canPromote())
    }

    // A promoted progress bar for the active timer. `partialThreshold` splits the bar into a min-rest
    // and max-rest segment with a point at the boundary; an indeterminate bar is used when the end is
    // unknowable (e.g. a distance cardio target) or already passed.
    fun timerProgressStyle(
        progress: Int,
        max: Int,
        partialThreshold: Int? = null,
        indeterminate: Boolean = false,
    ): NotificationCompat.ProgressStyle {
        if (indeterminate || max <= 0) {
            return NotificationCompat.ProgressStyle().setProgressIndeterminate(true)
        }
        val style = NotificationCompat.ProgressStyle().setProgress(progress.coerceIn(0, max))
        if (partialThreshold != null && partialThreshold in 1 until max) {
            style.setProgressSegments(
                listOf(
                    NotificationCompat.ProgressStyle.Segment(partialThreshold),
                    NotificationCompat.ProgressStyle.Segment(max - partialThreshold),
                )
            ).addProgressPoint(NotificationCompat.ProgressStyle.Point(partialThreshold))
        } else {
            style.setProgressSegments(listOf(NotificationCompat.ProgressStyle.Segment(max)))
        }
        return style
    }

    fun createRestNotificationBuilder(): NotificationCompat.Builder {
        return NotificationCompat.Builder(context, REST_CHANNEL_ID)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(context.getLaunchAppAtWorkoutPagePendingIntent())
            .setSmallIcon(R.drawable.fitness_center_24px)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(false)
            .setOnlyAlertOnce(true)
    }


    fun notifyPersistent(notification: android.app.Notification) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(PERSISTENT_NOTIFICATION_ID, notification)
    }

    fun notifyRest(notification: Notification) {
        val manager = context.getSystemService(NotificationManager::class.java)
        clearRestJob?.cancel()
        manager.cancel(REST_NOTIFICATION_ID)
        manager.notify(REST_NOTIFICATION_ID, notification)
        clearRestJob = MainScope().launch {
            delay(REST_NOTIFICATION_LIFETIME_MS)
            manager.cancel(REST_NOTIFICATION_ID)
        }
    }

    fun playRestCountdownTone(remainingSecs: Long, targetEpochMs: Long) {
        if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 ||
            audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        ) {
            cancelRestCountdownTones()
            return
        }
        if (restCountdownPlaybacks.containsKey(targetEpochMs)) {
            return
        }
        var track: AudioTrack? = null
        try {
            if (restCountdownPlaybacks.isEmpty() && !requestRestToneAudioFocus()) {
                return
            }
            val samples = RestTonePcm.createCountdown(remainingSecs.toInt())
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(REST_TONE_AUDIO_ATTRIBUTES)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(RestTonePcm.SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
            track = audioTrack
            check(audioTrack.state != AudioTrack.STATE_UNINITIALIZED) {
                "AudioTrack initialization failed: state=${audioTrack.state}"
            }
            val written = audioTrack.write(samples, 0, samples.size)
            check(written == samples.size) { "Incomplete PCM write: $written/${samples.size}" }
            check(audioTrack.state == AudioTrack.STATE_INITIALIZED) {
                "AudioTrack not ready after write: state=${audioTrack.state}"
            }
            restCountdownPlaybacks[targetEpochMs] = audioTrack
            audioTrack.setPlaybackPositionUpdateListener(
                object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(completedTrack: AudioTrack) {
                        if (restCountdownPlaybacks[targetEpochMs] === audioTrack) {
                            releaseCountdownTone(targetEpochMs)
                        }
                    }

                    override fun onPeriodicNotification(completedTrack: AudioTrack) = Unit
                },
                restToneHandler,
            )
            check(audioTrack.setNotificationMarkerPosition(samples.size - 1) == AudioTrack.SUCCESS)
            audioTrack.play()
            val bufferMs = samples.size * 1_000L / RestTonePcm.SAMPLE_RATE
            restToneHandler.postAtTime(
                {
                    if (restCountdownPlaybacks[targetEpochMs] === audioTrack) {
                        releaseCountdownTone(targetEpochMs)
                    }
                },
                audioTrack,
                SystemClock.uptimeMillis() + bufferMs + 2_000,
            )
        } catch (e: Exception) {
            if (restCountdownPlaybacks.containsKey(targetEpochMs)) {
                releaseCountdownTone(targetEpochMs)
            } else {
                track?.release()
                if (restCountdownPlaybacks.isEmpty()) abandonRestToneAudioFocus()
            }
            Log.e("WorkoutNotificationManager", "Failed to play rest countdown tone", e)
        }
    }

    private fun requestRestToneAudioFocus(): Boolean {
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(REST_TONE_AUDIO_ATTRIBUTES)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
            restToneAudioFocusRequest = request
            audioManager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            )
        }
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!granted) restToneAudioFocusRequest = null
        return granted
    }

    fun cancelRestCountdownTones() {
        restCountdownPlaybacks.keys.toList().forEach(::releaseCountdownTone)
    }

    private fun releaseCountdownTone(key: Long) {
        val playback = restCountdownPlaybacks.remove(key) ?: return
        restToneHandler.removeCallbacksAndMessages(playback)
        try {
            playback.stop()
        } finally {
            playback.release()
            if (restCountdownPlaybacks.isEmpty()) abandonRestToneAudioFocus()
        }
    }

    private fun abandonRestToneAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            restToneAudioFocusRequest?.let(audioManager::abandonAudioFocusRequest)
            restToneAudioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusChangeListener)
        }
    }

    fun clearPersistentNotification() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(PERSISTENT_NOTIFICATION_ID)
    }
}
