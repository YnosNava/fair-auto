package app.seb3thehacker.gearslip.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.os.Process
import app.seb3thehacker.gearslip.GearslipLog
import kotlin.math.abs

/**
 * Hears one app's audio so it can be played on the car.
 *
 * Playback capture is the one public route to another app's sound, and it hangs off a
 * MediaProjection - so, as with [app.seb3thehacker.gearslip.mirror.MirrorService], the consent
 * result is carried into a foreground service of type mediaProjection before it can be redeemed.
 * Capture is scoped to media playback: notification pings, calls and alarms stay on the phone.
 * The grant lasts as long as this service does, which is as long as the car is connected, so the
 * driver answers the consent dialog once per drive rather than once per app.
 */
class AudioCaptureService : Service() {

    @Volatile private var reading = false
    private var projection: MediaProjection? = null
    private var thread: Thread? = null
    private var mutedPhone = false

    /**
     * Silence the phone's own speaker while the car is being fed.
     *
     * Playback capture copies the stream instead of moving it, so without this the music plays in
     * two places at once. Muting the stream does not affect what is captured - the tap sits before
     * the volume the speaker gets - so the car still receives full-level audio.
     */
    private fun mutePhone() {
        if (mutedPhone) return
        runCatching {
            getSystemService(android.media.AudioManager::class.java)
                .adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, 0)
            mutedPhone = true
            GearslipLog.i("audio: muted the phone's speaker for the drive")
        }.onFailure { GearslipLog.w("audio: could not mute the phone: ${it.message}") }
    }

    private fun unmutePhone() {
        if (!mutedPhone) return
        mutedPhone = false
        runCatching {
            getSystemService(android.media.AudioManager::class.java)
                .adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_UNMUTE, 0)
            GearslipLog.i("audio: gave the phone's speaker back")
        }.onFailure { GearslipLog.w("audio: could not unmute the phone: ${it.message}") }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        if (data == null) {
            GearslipLog.e("audio: started without a consent result")
            CarAudio.denied()
            stopSelf()
            return START_NOT_STICKY
        }

        // Android silences the microphone for apps in the background unless a running service
        // claims it. Claiming it here lets voice replies hear the driver with the phone locked.
        // Without the permission, claiming it would crash, so it's left off.
        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            (if (micGranted) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        startForeground(NOTIFICATION_ID, notification(), type)
        ScreenShareGuard.lift(this)
        projection = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            GearslipLog.e("audio: getMediaProjection failed", t)
            null
        }
        val token = projection
        if (token == null) {
            CarAudio.denied()
            stopSelf()
            return START_NOT_STICKY
        }
        token.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                GearslipLog.w("audio: projection stopped")
                // An older grant being replaced says nothing about the current one.
                if (token === projection) stopSelf()
            }
        }, null)
        beginCapture(token)
        return START_NOT_STICKY
    }

    private fun beginCapture(token: MediaProjection) {
        val alertUids = resolveAlertUids()
        if (alertUids.isNotEmpty() && beginMixedCapture(token, alertUids)) return
        beginSingleCapture(token)
    }

    /** UIDs of the apps marked as alerts, resolved from their packages. */
    private fun resolveAlertUids(): Set<Int> {
        val pkgs = app.seb3thehacker.gearslip.car.CarSettings.alertApps.value
        if (pkgs.isEmpty()) return emptySet()
        return pkgs.mapNotNull { pkg -> runCatching { packageManager.getPackageUid(pkg, 0) }.getOrNull() }.toSet()
    }

    /**
     * Captures the alert apps and the rest of the media as two streams, ducks the music while an
     * alert plays, and mixes them for the car. Returns false (and the caller uses the single
     * stream) if the two captures can't be set up — two playback captures on one projection aren't
     * guaranteed on every system.
     */
    private fun beginMixedCapture(token: MediaProjection, alertUids: Set<Int>): Boolean {
        val rate = CarAudio.sampleRate
        val channels = CarAudio.channels
        val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(mask)
            .build()
        val minimum = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val size = maxOf(minimum, CHUNK_BYTES * BUFFER_CHUNKS)
        val music: AudioRecord
        val alert: AudioRecord
        try {
            val musicConfig = AudioPlaybackCaptureConfiguration.Builder(token)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .apply { alertUids.forEach { excludeUid(it) } }
                .build()
            val alertConfig = AudioPlaybackCaptureConfiguration.Builder(token)
                .apply { alertUids.forEach { addMatchingUid(it) } }
                .build()
            music = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(musicConfig).setAudioFormat(format).setBufferSizeInBytes(size).build()
            alert = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(alertConfig).setAudioFormat(format).setBufferSizeInBytes(size).build()
            if (music.state != AudioRecord.STATE_INITIALIZED || alert.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { music.release() }
                runCatching { alert.release() }
                GearslipLog.w("audio: the mixer's two captures didn't initialise - using a single stream")
                return false
            }
        } catch (t: Throwable) {
            GearslipLog.w("audio: couldn't set up the mixer - using a single stream: ${t.message}")
            return false
        }

        reading = true
        thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val musicBuf = ByteArray(CHUNK_BYTES)
            val alertBuf = ByteArray(CHUNK_BYTES)
            val out = ByteArray(CHUNK_BYTES)
            val duckTarget = app.seb3thehacker.gearslip.car.CarSettings.musicDuckPercent.value / 100f
            val alertGain = app.seb3thehacker.gearslip.car.CarSettings.alertGainPercent.value / 100f
            var duck = 1f
            try {
                music.startRecording()
                alert.startRecording()
                GearslipLog.i(
                    "audio: mixer capturing - alert uids=$alertUids, music down to " +
                        "${(duckTarget * 100).toInt()}% during an alert, alert at ${(alertGain * 100).toInt()}%",
                )
                mutePhone()
                CarAudio.captureStarted()
                while (reading) {
                    val n = music.read(musicBuf, 0, musicBuf.size)
                    if (n <= 0) {
                        GearslipLog.e("audio: music read returned $n - capture has stopped")
                        break
                    }
                    val an = alert.read(alertBuf, 0, n).coerceAtLeast(0)
                    var alertPeak = 0
                    var i = 0
                    while (i < an - 1) {
                        val s = ((alertBuf[i].toInt() and 0xFF) or (alertBuf[i + 1].toInt() shl 8)).toShort().toInt()
                        val v = abs(s); if (v > alertPeak) alertPeak = v
                        i += 2
                    }
                    val goal = if (alertPeak > ALERT_THRESHOLD) duckTarget else 1f
                    duck += (goal - duck) * DUCK_STEP
                    var peak = 0
                    var j = 0
                    while (j < n - 1) {
                        val mus = ((musicBuf[j].toInt() and 0xFF) or (musicBuf[j + 1].toInt() shl 8)).toShort().toInt()
                        val alr = if (j < an - 1) ((alertBuf[j].toInt() and 0xFF) or (alertBuf[j + 1].toInt() shl 8)).toShort().toInt() else 0
                        var mixed = (mus * duck + alr * alertGain).toInt()
                        if (mixed > 32767) mixed = 32767 else if (mixed < -32768) mixed = -32768
                        out[j] = (mixed and 0xFF).toByte()
                        out[j + 1] = ((mixed shr 8) and 0xFF).toByte()
                        val av = abs(mixed); if (av > peak) peak = av
                        j += 2
                    }
                    CarAudio.deliver(out, n, peak / 32768f)
                }
            } catch (t: Throwable) {
                GearslipLog.e("audio: mixer loop ended", t)
            } finally {
                runCatching { music.stop() }
                music.release()
                runCatching { alert.stop() }
                alert.release()
                unmutePhone()
                if (reading) stopSelf()
                CarAudio.captureStopped()
            }
        }, "gearslip-audio-mix").apply { isDaemon = true; start() }
        return true
    }

    private fun beginSingleCapture(token: MediaProjection) {
        val rate = CarAudio.sampleRate
        val channels = CarAudio.channels
        val record = try {
            // Matched by usage, not by app. A uid filter would have to be rebuilt every time the
            // driver changed media app, and rebuilding means a fresh consent dialog - so the
            // filter is what the sound is for, and any app playing media reaches the car.
            val config = AudioPlaybackCaptureConfiguration.Builder(token)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(mask)
                .build()
            val minimum = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minimum, CHUNK_BYTES * BUFFER_CHUNKS))
                .build()
        } catch (t: Throwable) {
            GearslipLog.e("audio: could not set up playback capture", t)
            CarAudio.denied()
            stopSelf()
            return
        }

        reading = true
        thread = Thread({
            // A busy phone (a map app drawing, the video encoder) would otherwise starve this
            // loop, and the car hears every late read as a skip.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(CHUNK_BYTES)
            var peak = 0
            var heardAt = System.currentTimeMillis()
            val startedAt = heardAt
            var everHeard = false
            var warnedSilent = false
            var lastSound = startedAt
            var silenceReported = false
            try {
                record.startRecording()
                GearslipLog.i("audio: capturing media playback at ${rate}Hz x$channels")
                mutePhone()
                CarAudio.captureStarted()
                while (reading) {
                    val n = record.read(buffer, 0, buffer.size)
                    if (n <= 0) {
                        GearslipLog.e("audio: AudioRecord.read returned $n - capture has stopped")
                        break
                    }
                    for (i in 0 until n - 1 step 2) {
                        val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
                        peak = maxOf(peak, abs(sample.toShort().toInt()))
                    }
                    if (peak > 0) everHeard = true
                    val now = System.currentTimeMillis()
                    // A stretch of silence: CarAudio says why on the car if a blocking app is playing.
                    if (peak > 0) {
                        lastSound = now
                        silenceReported = false
                    } else if (!silenceReported && now - lastSound >= SILENCE_MS) {
                        silenceReported = true
                        CarAudio.silent(this@AudioCaptureService)
                    }
                    val level = peak / 32768f
                    if (now - heardAt >= LEVEL_LOG_MS) {
                        GearslipLog.i("audio: peak %.3f".format(level))
                        heardAt = now
                        peak = 0
                    }
                    // Capture never fails for an app that opts out; it just hands back digital
                    // silence. Say so, because the symptom is identical to a broken car link.
                    if (!everHeard && !warnedSilent && now - startedAt >= SILENCE_MS) {
                        warnedSilent = true
                        GearslipLog.w(
                            "audio: ${SILENCE_MS / 1000}s of capture and every sample is zero. " +
                                "Either nothing is playing, or the app does not allow its audio " +
                                "to be captured.",
                        )
                    }
                    CarAudio.deliver(buffer, n, level)
                }
            } catch (t: Throwable) {
                GearslipLog.e("audio: capture loop ended", t)
            } finally {
                runCatching { record.stop() }
                record.release()
                unmutePhone()
                // The loop died on its own: end the service too, before anyone asks again. A
                // fresh grant landing on this instance would stop this projection, and its
                // callback would take the new capture down with it.
                if (reading) stopSelf()
                CarAudio.captureStopped()
            }
        }, "gearslip-audio").apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        super.onDestroy()
        reading = false
        runCatching { thread?.join(500) }
        // Belt and braces: a phone left muted after the drive is a bug the driver blames on their
        // phone, not on fair-auto, so unmute on every way out of here.
        unmutePhone()
        runCatching { projection?.stop() }
        projection = null
        ScreenShareGuard.restore(this)
        running = false
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Car audio", NotificationManager.IMPORTANCE_LOW),
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, AudioCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Playing to the car")
            .setContentText("fair-auto is sending a media app's audio to the car.")
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "gearslip_audio"
        private const val NOTIFICATION_ID = 43
        private const val ACTION_STOP = "app.seb3thehacker.gearslip.STOP_AUDIO"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"

        /** About 21 ms of 48 kHz stereo: small enough for lip-sync, big enough not to flood the link. */
        private const val CHUNK_BYTES = 4096
        /** About half a second: room to wait out a slow ack from the car without losing sound. */
        private const val BUFFER_CHUNKS = 24
        private const val LEVEL_LOG_MS = 3_000L
        private const val SILENCE_MS = 5_000L

        // Mixer: an alert is "playing" above this 16-bit peak, and the music gain moves this
        // fraction of the way to its goal each chunk, so it fades in and out rather than snapping.
        private const val ALERT_THRESHOLD = 300
        private const val DUCK_STEP = 0.25f

        private var appContext: Context? = null

        /** True between onCreate and onDestroy; lets the activity tell a live capture from a crashed one. */
        @Volatile var running = false
            private set

        fun start(context: Context, resultCode: Int, data: Intent) {
            appContext = context.applicationContext
            context.startForegroundService(
                Intent(context, AudioCaptureService::class.java)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_RESULT_DATA, data),
            )
        }

        fun stop() {
            val context = appContext ?: return
            context.startService(Intent(context, AudioCaptureService::class.java).setAction(ACTION_STOP))
        }
    }
}
