package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Surface
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.camera.CameraViewModel
import com.example.camera.CapturedMediaItem
import com.example.ui.CameraScreen
import com.example.ui.PermissionScreen
import com.example.ui.theme.OptixRawTheme

class MainActivity : ComponentActivity() {

    private val cameraViewModel: CameraViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        syncDisplayRotation()
        syncPermissionsState()

        setContent {
            OptixRawTheme {
                val uiState by cameraViewModel.uiState.collectAsStateWithLifecycle()
                val peakingFrame by cameraViewModel.peakingFrame.collectAsStateWithLifecycle()

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) { results ->
                    val camGranted = results[Manifest.permission.CAMERA] == true || hasPermission(Manifest.permission.CAMERA)
                    val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasPermission(Manifest.permission.RECORD_AUDIO)
                    cameraViewModel.updatePermissions(hasCamera = camGranted, hasAudio = micGranted)
                }

                LaunchedEffect(Unit) {
                    if (!uiState.hasCameraPermission) {
                        permissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.CAMERA,
                                Manifest.permission.RECORD_AUDIO
                            )
                        )
                    }
                }

                if (!uiState.hasCameraPermission) {
                    PermissionScreen(
                        onRequestPermissions = {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.CAMERA,
                                    Manifest.permission.RECORD_AUDIO
                                )
                            )
                        }
                    )
                } else {
                    CameraScreen(
                        uiState = uiState,
                        peakingFrame = peakingFrame,
                        tiltDegreesFlow = cameraViewModel.tiltDegrees,
                        onSurfaceTextureAvailable = cameraViewModel::onSurfaceTextureAvailable,
                        onSurfaceTextureDestroyed = cameraViewModel::onSurfaceTextureDestroyed,
                        onTapToFocus = cameraViewModel::onTapToFocus,
                        onSelectMode = cameraViewModel::selectCaptureMode,
                        onToggleOis = cameraViewModel::toggleOis,
                        onSelectPhotoFormat = cameraViewModel::selectPhotoFormat,
                        onTogglePhotoDenoise = cameraViewModel::togglePhotoDenoise,
                        onToggleFlatLog = cameraViewModel::toggleFlatLogProfile,
                        onToggleVideoDenoise = cameraViewModel::toggleVideoDenoise,
                        onToggleVideoResolution = cameraViewModel::toggleVideoResolution,
                        onToggleVideoFrameRate = cameraViewModel::toggleVideoFrameRate,
                        onToggleVideoAudioFormat = cameraViewModel::toggleVideoAudioFormat,
                        onToggleFocusPeaking = cameraViewModel::toggleFocusPeaking,
                        onCyclePeakingColor = cameraViewModel::cyclePeakingColor,
                        onToggleGrid = cameraViewModel::toggleGrid,
                        onToggleAudioMute = cameraViewModel::toggleAudioMute,
                        onSelectManualTab = cameraViewModel::selectManualTab,
                        onSetShutterAuto = cameraViewModel::setShutterAuto,
                        onSetShutterNs = cameraViewModel::setShutterSpeedNs,
                        onSetIsoAuto = cameraViewModel::setIsoAuto,
                        onSetIso = cameraViewModel::setIso,
                        onSetFocusAuto = cameraViewModel::setFocusAuto,
                        onSetFocusDistance = cameraViewModel::setFocusDistance,
                        onSetWbAuto = cameraViewModel::setWbAuto,
                        onSetKelvinWb = cameraViewModel::setKelvinWb,
                        onResetAllAuto = cameraViewModel::resetAllManualToAuto,
                        onShutterPressed = cameraViewModel::onPrimaryShutterPressed,
                        onCycleLens = cameraViewModel::cycleCameraLens,
                        onSelectLens = cameraViewModel::selectCameraLens,
                        onOpenInspector = { cameraViewModel.setInspectorSheetVisible(true) },
                        onDismissInspector = { cameraViewModel.setInspectorSheetVisible(false) },
                        onOpenMedia = ::openCapturedMediaInGallery,
                        onClearError = cameraViewModel::clearError
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncDisplayRotation()
        syncPermissionsState()
        cameraViewModel.onHostResume()
    }

    /**
     * Strict CameraDevice & CameraCaptureSession teardown on onPause() so hardware is
     * immediately returned to Android / stock camera app without locks or stalls.
     */
    override fun onPause() {
        cameraViewModel.onHostPauseOrStop()
        super.onPause()
    }

    /**
     * Double-guarded hardware cleanup on onStop() to ensure complete resource release.
     */
    override fun onStop() {
        cameraViewModel.onHostPauseOrStop()
        super.onStop()
    }

    private fun syncPermissionsState() {
        cameraViewModel.updatePermissions(
            hasCamera = hasPermission(Manifest.permission.CAMERA),
            hasAudio = hasPermission(Manifest.permission.RECORD_AUDIO)
        )
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun syncDisplayRotation() {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
        }
        cameraViewModel.setDisplayRotation(rotation)
    }

    private fun openCapturedMediaInGallery(item: CapturedMediaItem) {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(item.uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(viewIntent)
        } catch (_: Exception) {
            // Fallback to generic media viewer if no DNG-specific viewer is installed
            val fallback = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(item.uri, if (item.mimeType.startsWith("video/")) "video/*" else "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(fallback)
            } catch (_: Exception) {
            }
        }
    }
}
