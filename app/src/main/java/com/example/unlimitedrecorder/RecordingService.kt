package com.example.unlimitedrecorder

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service that owns the camera and writes the recording as a chain of MP4
 * segments. Why segments: a single MP4 above ~4 GB hits the FAT32 file-size cap on many
 * SD cards / external storages and the 32-bit `stco` offset limit in MP4. By rolling over
 * to a new file at [MAX_SEGMENT_BYTES] (or [MAX_SEGMENT_DURATION_NANOS], whichever first)
 * the *session* is effectively unlimited: it just becomes N consecutive files inside one
 * session folder.
 *
 * Trade-off the user should know about: between two segments there is a small gap
 * (a few hundred ms) while CameraX finalises one file and starts the next. With a
 * single VideoCapture instance this is unavoidable.
 *
 * Audio is intentionally not enabled (no `withAudioEnabled()` call, no RECORD_AUDIO
 * permission requested), per the requirement "solo video".
 */
class RecordingService : LifecycleService() {

    companion object {
        private const val TAG = "RecordingService"
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1

        // Rotate before hitting the 4 GB FAT32 ceiling and well below the MP4 32-bit limits.
        private const val MAX_SEGMENT_BYTES: Long = 3L * 1024 * 1024 * 1024     // ~3 GB
        private const val MAX_SEGMENT_DURATION_NANOS: Long = 10L * 60 * 1_000_000_000 // 10 min
    }

    inner class LocalBinder : Binder() { fun getService(): RecordingService = this@RecordingService }
    private val binder = LocalBinder()

    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    @Suppress("unused") private var camera: Camera? = null

    private var activeRecording: Recording? = null
    private var sessionId: String = ""               // timestamp identifying the current session
    private var segmentIndex = 0
    private var rotating = false      // true while we are waiting for Finalize before starting next segment
    private var stopRequested = false // true when the user pressed Stop; prevents auto-rotate

    private var wakeLock: PowerManager.WakeLock? = null

    var statusListener: ((String) -> Unit)? = null
    var onCameraReady: (() -> Unit)? = null

    @Volatile var isCameraReady: Boolean = false
        private set

    val isRecording: Boolean get() = activeRecording != null || rotating

    // ------------------------------------------------------------------ lifecycle

    override fun onBind(intent: Intent): IBinder { super.onBind(intent); return binder }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startInForeground(buildNotification("Inizializzazione fotocamera…"))
        initCameraX()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    override fun onDestroy() {
        stopRecording()
        releaseWakeLock()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ camera setup

    private fun initCameraX() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                preview = Preview.Builder().build()
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.from(
                            Quality.HD,
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                        )
                    )
                    .build()
                videoCapture = VideoCapture.withOutput(recorder)

                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, videoCapture
                )
                isCameraReady = true
                onCameraReady?.invoke()
                updateStatus("Pronto")
            } catch (e: Exception) {
                Log.e(TAG, "CameraX bind failed", e)
                updateStatus("Errore fotocamera: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Called by the activity to hook/unhook its PreviewView. `null` detaches it. */
    fun attachPreview(provider: Preview.SurfaceProvider?) {
        preview?.setSurfaceProvider(provider)
    }

    // ------------------------------------------------------------------ recording control

    @SuppressLint("MissingPermission") // CAMERA already checked by the activity before binding.
    fun startRecording() {
        if (isRecording) return
        sessionId = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        segmentIndex = 0
        stopRequested = false
        acquireWakeLock()
        startNextSegment()
    }

    fun stopRecording() {
        stopRequested = true
        rotating = false
        activeRecording?.stop()
        activeRecording = null
        releaseWakeLock()
        updateStatus("Stop")
    }

    @SuppressLint("MissingPermission")
    private fun startNextSegment() {
        val vc = videoCapture ?: return
        segmentIndex += 1

        // Use MediaStore so the file lands in the public Movies/ tree and is picked up by
        // the gallery / MediaStore-aware apps automatically. Each segment becomes its own
        // entry in the gallery; group them by session via the file name and (on Q+) a
        // dedicated subfolder under Movies/.
        val displayName = "UnlimitedRec_${sessionId}_seg_%03d.mp4".format(segmentIndex)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // RELATIVE_PATH is Android 10+. Creates Movies/UnlimitedRecorder/<sessionId>/.
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/UnlimitedRecorder/" + sessionId
                )
                // IS_PENDING is managed by CameraX itself across the recording lifecycle.
            }
        }

        val options = MediaStoreOutputOptions
            .Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values)
            .build()

        // Note: deliberately no `.withAudioEnabled()` — video only.
        activeRecording = vc.output
            .prepareRecording(this, options)
            .start(ContextCompat.getMainExecutor(this)) { event -> handleEvent(event) }

        updateStatus("Segmento $segmentIndex avviato")
    }

    private fun handleEvent(event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Start -> {
                updateStatus("Segmento $segmentIndex in corso")
            }
            is VideoRecordEvent.Status -> {
                if (stopRequested) return
                val stats = event.recordingStats
                if (stats.numBytesRecorded >= MAX_SEGMENT_BYTES ||
                    stats.recordedDurationNanos >= MAX_SEGMENT_DURATION_NANOS
                ) {
                    if (!rotating) {
                        rotating = true
                        activeRecording?.stop()
                        activeRecording = null
                        // The next segment is queued in the Finalize handler below.
                    }
                } else {
                    val mb = stats.numBytesRecorded / 1024 / 1024
                    val sec = stats.recordedDurationNanos / 1_000_000_000
                    updateStatus("Seg $segmentIndex · ${sec}s · ${mb} MB")
                }
            }
            is VideoRecordEvent.Finalize -> {
                if (event.hasError()) {
                    Log.w(TAG, "Segment finalized with error ${event.error}", event.cause)
                }
                if (rotating && !stopRequested) {
                    rotating = false
                    startNextSegment()
                }
            }
            else -> Unit
        }
    }

    // ------------------------------------------------------------------ housekeeping

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UnlimitedRecorder:rec").apply {
            setReferenceCounted(false); acquire()
        }
    }
    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, getString(R.string.channel_name),
                        NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val tap = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(tap)
            .build()
    }

    private fun startInForeground(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateStatus(text: String) {
        statusListener?.invoke(text)
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(text))
    }
}
