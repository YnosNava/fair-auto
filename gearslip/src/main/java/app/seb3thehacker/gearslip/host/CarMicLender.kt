package app.seb3thehacker.gearslip.host

import android.os.ParcelFileDescriptor
import androidx.car.app.media.CarAudioCallback
import androidx.car.app.media.OpenMicrophoneRequest
import androidx.car.app.media.OpenMicrophoneResponse
import androidx.car.app.serialization.Bundleable
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.audio.CarMic
import java.io.IOException

/**
 * Lends the car's microphone to a car app that asked through the Car App Library
 * (`CarAudioRecord`, `AppManager.openMicrophone`), when the driver allowed that app in Apps.
 *
 * The library reads 16 kHz mono 16-bit PCM from a pipe; [CarMic] already hands out exactly that,
 * so the audio goes straight from the car into the pipe. One app at a time: a new request ends the
 * previous one. While lent, fair-auto's own voice can't use the car microphone.
 */
object CarMicLender {

    private class Lend(
        val packageName: String,
        val readEnd: ParcelFileDescriptor,
        val out: ParcelFileDescriptor.AutoCloseOutputStream,
        val tellApp: (() -> Unit)?,
    ) {
        @Volatile var running = true
    }

    private var current: Lend? = null

    /** The response for [CarAppConnection]'s openMicrophone, or null to refuse (no car mic, or none usable). */
    @Synchronized
    fun open(packageName: String, request: Bundleable?): Bundleable? {
        val mic = CarMic.current
        if (mic == null) {
            GearslipLog.w("mic: $packageName asked for the car microphone, but the car has none fair-auto can use")
            return null
        }
        stopLocked(fromApp = true)
        val delegate = runCatching { (request?.get() as? OpenMicrophoneRequest)?.carAudioCallbackDelegate }.getOrNull()
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse {
            GearslipLog.w("mic: no pipe for $packageName: ${it.message}")
            return null
        }
        if (!mic.start()) {
            GearslipLog.w("mic: the car won't record for $packageName")
            pipe.forEach { runCatching { it.close() } }
            return null
        }
        val tellApp: (() -> Unit)? = if (delegate != null) ({ runCatching { delegate.onStopRecording() }; Unit }) else null
        val lend = Lend(packageName, pipe[0], ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]), tellApp)
        current = lend
        Thread({ pump(mic, lend) }, "car-mic-lend").start()
        GearslipLog.i("mic: lent the car microphone to $packageName")
        val response = OpenMicrophoneResponse.Builder(object : CarAudioCallback {
            override fun onStopRecording() {
                GearslipLog.i("mic: $packageName stopped recording")
                stop(lend)
            }
        }).setCarMicrophoneDescriptor(pipe[0]).build()
        return runCatching { Bundleable.create(response) }.getOrElse {
            GearslipLog.w("mic: couldn't bundle the microphone for $packageName: ${it.message}")
            stop(lend)
            null
        }
    }

    /** Car audio into the pipe, little-endian, until the app or fair-auto stops it. */
    private fun pump(mic: CarMic, lend: Lend) {
        try {
            while (lend.running) {
                val chunk = mic.read(500) ?: continue
                val bytes = ByteArray(chunk.size * 2)
                for (i in chunk.indices) {
                    val v = chunk[i].toInt()
                    bytes[2 * i] = (v and 0xFF).toByte()
                    bytes[2 * i + 1] = (v shr 8 and 0xFF).toByte()
                }
                lend.out.write(bytes)
            }
        } catch (_: IOException) {
            // The app closed its end.
        } finally {
            lend.running = false
            mic.stop()
            runCatching { lend.out.close() }
            runCatching { lend.readEnd.close() }
            synchronized(this) { if (current === lend) current = null }
        }
    }

    @Synchronized
    private fun stop(lend: Lend) {
        lend.running = false
        if (current === lend) current = null
    }

    /** [packageName]'s car screen went away: end its lend, if it has one, and tell it it stopped. */
    @Synchronized
    fun stop(packageName: String?) {
        if (packageName != null && current?.packageName == packageName) stopLocked(fromApp = false)
    }

    private fun stopLocked(fromApp: Boolean) {
        val lend = current ?: return
        lend.running = false
        current = null
        if (!fromApp) lend.tellApp?.invoke()
        GearslipLog.i("mic: took the car microphone back from ${lend.packageName}")
    }
}
