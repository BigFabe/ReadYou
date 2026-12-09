package me.ash.reader.infrastructure.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import me.ash.reader.R
import timber.log.Timber

/**
 * Keeps "Read aloud" running while the app is in the background or the screen is off, and shows a
 * media notification to pause, resume and stop it. It runs while [TextToSpeechManager] is reading
 * and stops itself when the reading ends.
 */
@AndroidEntryPoint
class ReadAloudService : Service() {

    @Inject lateinit var textToSpeech: TextToSpeechManager

    private val scope = MainScope()
    private lateinit var session: MediaSession
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var audioManager: AudioManager
    private lateinit var focusRequest: AudioFocusRequest
    private val notificationManager by lazy { getSystemService<NotificationManager>()!! }

    /** ID of the latest start request, so stopping can't swallow one that is still pending. */
    private var lastStartId = 0

    /** Whether to resume once another app gives back the audio focus it took for a short time. */
    private var resumeOnFocusGain = false

    private val becomingNoisyReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // Headphones were unplugged: don't continue on the speaker.
                textToSpeech.pause()
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager.createNotificationChannel(
            NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.read_aloud),
                    NotificationManager.IMPORTANCE_LOW,
                )
                .apply { setShowBadge(false) }
        )

        session =
            MediaSession(this, "ReadAloud").apply {
                setCallback(
                    object : MediaSession.Callback() {
                        override fun onPlay() = textToSpeech.resume()

                        override fun onPause() = textToSpeech.pause()

                        override fun onStop() = textToSpeech.stop()

                        override fun onCustomAction(action: String, extras: Bundle?) {
                            if (action == ACTION_STOP) textToSpeech.stop()
                        }
                    }
                )
                setSessionActivity(contentIntent())
                isActive = true
            }

        wakeLock =
            getSystemService<PowerManager>()!!
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ReadYou:ReadAloud")
                .apply { setReferenceCounted(false) }

        audioManager = getSystemService<AudioManager>()!!
        focusRequest =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                // Speech is hard to follow when ducked, so pause instead.
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(::onAudioFocusChange)
                .build()

        ContextCompat.registerReceiver(
            this,
            becomingNoisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // Must happen right away: the service was started with startForegroundService().
        goForeground(buildNotification(TextToSpeechManager.State.Preparing, paused = false))

        scope.launch {
            combine(textToSpeech.stateFlow, textToSpeech.pausedFlow, textToSpeech.titleFlow) {
                    state,
                    paused,
                    title ->
                    Triple(state, paused, title)
                }
                .collect { (state, paused, title) -> update(state, paused, title) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // Every startForegroundService() call has to be answered with startForeground().
        goForeground(buildNotification(textToSpeech.state, textToSpeech.pausedFlow.value))
        when (intent?.action) {
            ACTION_PLAY -> textToSpeech.resume()
            ACTION_PAUSE -> textToSpeech.pause()
            ACTION_STOP -> textToSpeech.stop()
        }
        return START_NOT_STICKY
    }

    private fun update(state: TextToSpeechManager.State, paused: Boolean, title: String?) {
        val active =
            state is TextToSpeechManager.State.Reading ||
                state == TextToSpeechManager.State.Preparing
        if (!active) {
            stopSelf(lastStartId)
            return
        }

        if (paused) {
            if (wakeLock.isHeld) wakeLock.release()
        } else {
            // Keeps the CPU awake to fetch and play the next parts with the screen off.
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
            audioManager.requestAudioFocus(focusRequest)
        }

        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title ?: getString(R.string.read_aloud))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.read_you))
                .build()
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP
                )
                .setState(
                    when {
                        paused -> PlaybackState.STATE_PAUSED
                        state is TextToSpeechManager.State.Reading && state.current > 0 ->
                            PlaybackState.STATE_PLAYING
                        else -> PlaybackState.STATE_BUFFERING
                    },
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (paused) 0f else 1f,
                )
                // The system media controls on Android 13+ only show a stop button as custom action.
                .addCustomAction(
                    PlaybackState.CustomAction.Builder(
                            ACTION_STOP,
                            getString(R.string.read_aloud_stop),
                            R.drawable.ic_tts_stop,
                        )
                        .build()
                )
                .build()
        )

        notificationManager.notify(NOTIFICATION_ID, buildNotification(state, paused, title))
    }

    private fun buildNotification(
        state: TextToSpeechManager.State,
        paused: Boolean,
        title: String? = textToSpeech.titleFlow.value,
    ): Notification {
        val text =
            when {
                paused -> getString(R.string.read_aloud_paused)
                state is TextToSpeechManager.State.Reading && state.current > 0 ->
                    getString(R.string.read_aloud_progress, state.current, state.total)
                else -> getString(R.string.read_aloud_preparing)
            }
        val playPause =
            if (paused) {
                Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_tts_play),
                        getString(R.string.read_aloud_resume),
                        serviceIntent(ACTION_PLAY),
                    )
                    .build()
            } else {
                Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_tts_pause),
                        getString(R.string.read_aloud_pause),
                        serviceIntent(ACTION_PAUSE),
                    )
                    .build()
            }
        val stop =
            Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_tts_stop),
                    getString(R.string.read_aloud_stop),
                    serviceIntent(ACTION_STOP),
                )
                .build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title ?: getString(R.string.read_aloud))
            .setContentText(text)
            .setContentIntent(contentIntent())
            .setOngoing(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(playPause)
            .addAction(stop)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1)
            )
            .build()
    }

    private fun goForeground(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            },
        )
    }

    private fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Another app started playing: stay paused until the user resumes.
                resumeOnFocusGain = false
                textToSpeech.pause()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // E.g. a call or a navigation prompt: continue once it's over.
                if (!textToSpeech.pausedFlow.value) {
                    resumeOnFocusGain = true
                    textToSpeech.pause()
                }
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    textToSpeech.resume()
                }
            }
        }
    }

    private fun contentIntent(): PendingIntent? =
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }

    private fun serviceIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this,
            action.hashCode(),
            Intent(this, ReadAloudService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE,
        )

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(becomingNoisyReceiver)
        audioManager.abandonAudioFocusRequest(focusRequest)
        if (wakeLock.isHeld) wakeLock.release()
        session.isActive = false
        session.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "read_aloud"
        private const val NOTIFICATION_ID = 0x7EAD
        private const val ACTION_PLAY = "me.ash.reader.READ_ALOUD_PLAY"
        private const val ACTION_PAUSE = "me.ash.reader.READ_ALOUD_PAUSE"
        private const val ACTION_STOP = "me.ash.reader.READ_ALOUD_STOP"

        /** Upper bound in case a reading never ends; renewed on every state change. */
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ReadAloudService::class.java),
                )
            } catch (e: Exception) {
                // E.g. not allowed from the background; reading still works while the app is open.
                Timber.w(e, "Could not start the read-aloud service")
            }
        }
    }
}
