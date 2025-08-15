package plugins.cachet.audio_streamer

import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.NonNull
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.EventChannel.EventSink
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry.RequestPermissionsResultListener
import java.util.*

/** AudioStreamerPlugin */
class AudioStreamerPlugin : FlutterPlugin, RequestPermissionsResultListener, EventChannel.StreamHandler, ActivityAware {

    // / Constants
    private val eventChannelName = "audio_streamer.eventChannel"

    // / Method channel for returning the sample rate.
    private val methodChannelName = "audio_streamer.methodChannel"
    private var sampleRate = 44100 // standard value to initialize
    private var bufferSize = 6400 * 2; // / Magical number!
    private val maxAmplitude = 32767 // same as 2^15
    private val logTag = "AudioStreamerPlugin"

    // / Variables (i.e. will change value)
    private var eventSink: EventSink? = null
    private var recording = false

    private var currentActivity: Activity? = null

    private lateinit var audioRecord: AudioRecord;

    private var requestedBufferSizeBytes: Int? = null;
    private var requestedAudioSource Int = MediaRecorder.AudioSource.DEFAULT;

    override fun onAttachedToEngine(@NonNull flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        val messenger = flutterPluginBinding.binaryMessenger
        val eventChannel = EventChannel(messenger, eventChannelName)
        eventChannel.setStreamHandler(this)
        val methodChannel = MethodChannel(messenger, methodChannelName)
        methodChannel.setMethodCallHandler {
                call, result ->
            if (call.method == "getSampleRate") {
                // Sample rate never changes, so return the given sample rate.
                result.success(audioRecord?.getSampleRate())
            } else {
                result.notImplemented()
            }
        }
    }

    override fun onDetachedFromEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
        recording = false
    }

    override fun onDetachedFromActivity() {
        currentActivity = null
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        currentActivity = binding.activity
        binding.addRequestPermissionsResultListener(this)
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        currentActivity = binding.activity
        binding.addRequestPermissionsResultListener(this)
    }

    override fun onDetachedFromActivityForConfigChanges() {
        currentActivity = null
    }

    /**
     * Called from Flutter, starts the stream and updates the sample rate using the argument.
     */
    override fun onListen(arguments: Any?, events: EventSink?) {
        this.eventSink = events
        recording = true
        sampleRate = (arguments as Map<*, *>)["sampleRate"] as Int
        requestedBufferSizeBytes = (arguments as Map<*, *>)["bufferSize"] as Int
        requestedAudioSource = (arguments as Map<*, *>)["audioSource"] as Int ?: MediaRecorder.AudioSource.DEFAULT
        if (sampleRate < 4000 || sampleRate > 48000) {
            events!!.error("SampleRateError", "A sample rate of " + sampleRate + "Hz is not supported by Android.", null)
            return
        }
        streamMicData()
    }

    /**
     * Called from Flutter, which cancels the stream.
     */
    override fun onCancel(arguments: Any?) {
        recording = false
    }

    /**
     * Called by the plugin itself whenever it detects that permissions have not been granted.
     */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray): Boolean {
        val requestAudioPermissionCode = 200
        when (requestCode) {
            requestAudioPermissionCode -> if (grantResults[0] == PackageManager.PERMISSION_GRANTED) return true
        }
        return false
    }

    /**
     * Starts recording and streaming audio data from the mic.
     * Uses a buffer array of size 512. Whenever buffer is full, the content is sent to Flutter.
     * Sets the sample rate as defined by [sampleRate].
     *
     * Source:
     * https://www.newventuresoftware.com/blog/record-play-and-visualize-raw-audio-data-in-android
     */
    private fun streamMicData() {
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)

            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT

            // Compute minimum buffer size required by the device
            val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            if (minBuffer == AudioRecord.ERROR || minBuffer == AudioRecord.ERROR_BAD_VALUE) {
                Log.e(logTag, "Invalid min buffer size from AudioRecord")
                postError("BufferSizeError", "Failed to determine a valid min buffer size.")
                return@Thread
            }

            // Resolve final buffer size in bytes
            val finalBufferBytes = (requestedBufferSizeBytes ?: (minBuffer * 2)).coerceAtLeast(minBuffer)

            // Resolve and sanitize audio source
            val src = sanitizeAudioSource(requestedAudioSource)

            // Configure AudioRecord
            try {
                audioRecord = AudioRecord(
                src,
                sampleRate,
                channelConfig,
                audioFormat,
                finalBufferBytes
                )
            } catch (t: Throwable) {
                Log.e(logTag, "AudioRecord constructor failed", t)
                postError("AudioRecordInitError", "AudioRecord failed to initialize: ${t.message}")
                return@Thread
            }

            val localAudioRecord = audioRecord
            if (localAudioRecord == null || localAudioRecord.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(logTag, "AudioRecord is not initialized (state=${localAudioRecord?.state})")
                postError("AudioRecordInitError", "AudioRecord can't initialize with the given parameters.")
                return@Thread
            }

            val shortBuffer = ShortArray(finalBufferBytes / 2)

            // Record loop
            try {
                localAudioRecord.startRecording()
                while (recording) {
                val read = localAudioRecord.read(shortBuffer, 0, shortBuffer.size)
                if (read <= 0) continue

                // Hop back to main thread to emit
                Handler(Looper.getMainLooper()).post {
                    val audioBufferList = ArrayList<Double>(read)
                    for (i in 0 until read) {
                    val normalized = shortBuffer[i].toDouble() / maxAmplitude.toDouble()
                    audioBufferList.add(normalized)
                    }
                    eventSink?.success(audioBufferList)
                }
                }
            } catch (t: Throwable) {
                Log.e(logTag, "Recording loop error", t)
                postError("RecordingError", "Error during recording: ${t.message}")
            } finally {
                try {
                localAudioRecord.stop()
                } catch (_: Throwable) { /* ignore */ }
                try {
                localAudioRecord.release()
                } catch (_: Throwable) { /* ignore */ }
            }
        }.start()
        // Thread(
        //     Runnable {
        //         Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        //         val audioBuffer = ShortArray(bufferSize / 2)
        //         audioRecord = AudioRecord(
        //             MediaRecorder.AudioSource.DEFAULT,
        //             sampleRate,
        //             AudioFormat.CHANNEL_IN_MONO,
        //             AudioFormat.ENCODING_PCM_16BIT,
        //             bufferSize,
        //         )
        //         if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
        //             Log.e(logTag, "Audio Record can't initialize!")
        //             return@Runnable
        //         }
        //         /** Start recording loop  */
        //         audioRecord.startRecording()
        //         while (recording) {
        //             /** Read data into buffer  */
        //             audioRecord.read(audioBuffer, 0, audioBuffer.size)
        //             Handler(Looper.getMainLooper()).post {
        //                 // / Convert to list in order to send via EventChannel.
        //                 val audioBufferList = ArrayList<Double>()
        //                 for (impulse in audioBuffer) {
        //                     val normalizedImpulse = impulse.toDouble() / maxAmplitude.toDouble()
        //                     audioBufferList.add(normalizedImpulse)
        //                 }
        //                 eventSink!!.success(audioBufferList)
        //             }
        //         }
        //         audioRecord.stop()
        //         audioRecord.release()
        //     },
        // ).start()
    }

    /** Map any requested source to a safe/available one, with fallback. */
    private fun sanitizeAudioSource(src: Int): Int {
        // If UNPROCESSED requested but not supported, fallback to DEFAULT.
        if (src == MediaRecorder.AudioSource.UNPROCESSED && !isUnprocessedSupported()) {
        Log.w(logTag, "UNPROCESSED requested but not supported; falling back to DEFAULT")
        return MediaRecorder.AudioSource.DEFAULT
        }

        // Allow common safe sources; fallback if unknown
        return when (src) {
        MediaRecorder.AudioSource.DEFAULT,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.UNPROCESSED -> src
        else -> {
            Log.w(logTag, "Unsupported audioSource=$src; falling back to DEFAULT")
            MediaRecorder.AudioSource.DEFAULT
        }
        }
    }

    /** Check device support for UNPROCESSED. */
    private fun isUnprocessedSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val ctx = currentActivity ?: return false
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val prop = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
        return prop == "true"
    }

    private fun postError(code: String, message: String) {
        Handler(Looper.getMainLooper()).post { eventSink?.error(code, message, null) }
    }
}
