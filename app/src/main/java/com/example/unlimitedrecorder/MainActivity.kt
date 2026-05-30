package com.example.unlimitedrecorder

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.unlimitedrecorder.databinding.ActivityMainBinding

/**
 * Thin UI shell. The camera and the segmented recording live in [RecordingService] so
 * everything keeps running when the user leaves the app or turns the screen off.
 * The activity only:
 *   1. asks for runtime permissions
 *   2. starts/binds to the service
 *   3. hands its PreviewView surface to the service while visible
 *   4. shows status text and a single Start/Stop button
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var service: RecordingService? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, ib: IBinder) {
            service = (ib as RecordingService.LocalBinder).getService().also { svc ->
                svc.statusListener = { text -> runOnUiThread { binding.statusText.text = text } }
                svc.onCameraReady = { runOnUiThread { svc.attachPreview(binding.previewView.surfaceProvider) } }
                // If the camera was already initialised before we bound, attach immediately.
                if (svc.isCameraReady) svc.attachPreview(binding.previewView.surfaceProvider)
                runOnUiThread { refreshButton() }
            }
            bound = true
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null; bound = false }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) startAndBindService()
        else binding.statusText.text = getString(R.string.perm_required)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.recordButton.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            if (svc.isRecording) svc.stopRecording() else svc.startRecording()
            refreshButton()
        }
    }

    override fun onStart() {
        super.onStart()
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            needed += Manifest.permission.POST_NOTIFICATIONS
        // On Android 9 and below MediaStore writes into Movies/ require legacy storage permission.
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P)
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startAndBindService() else permissionLauncher.launch(missing.toTypedArray())
    }

    override fun onStop() {
        super.onStop()
        // Detach the preview surface — the recording itself keeps running in the service.
        service?.attachPreview(null)
        if (bound) { unbindService(connection); bound = false }
    }

    private fun startAndBindService() {
        val intent = Intent(this, RecordingService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun refreshButton() {
        binding.recordButton.text =
            if (service?.isRecording == true) getString(R.string.stop) else getString(R.string.start)
    }
}
