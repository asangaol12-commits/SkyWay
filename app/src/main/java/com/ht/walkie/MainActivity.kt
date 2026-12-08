package com.ht.walkie

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ht.walkie.ui.screens.WalkieScreen
import com.ht.walkie.ui.theme.WalkieTheme
import android.net.Uri
import android.content.Intent
import android.os.Build

class MainActivity : ComponentActivity() {

    private val viewModel: WalkieViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        setContent {
            WalkieTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val waveform by viewModel.audioWaveform.collectAsStateWithLifecycle(initialValue = ByteArray(0))
                val audioLevel by viewModel.audioLevel.collectAsStateWithLifecycle()
                val isSignedIn by viewModel.isSignedIn.collectAsStateWithLifecycle()

                var isSigningIn by remember { mutableStateOf(false) }

                LaunchedEffect(uiState.uploadError) {
                    uiState.uploadError?.let { error ->
                        Toast.makeText(this@MainActivity, error, Toast.LENGTH_SHORT).show()
                        viewModel.clearUploadError()
                    }
                }

                val permissionsLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) { _ ->
                    val micGranted = ContextCompat.checkSelfPermission(
                        this@MainActivity, Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (micGranted) {
                        startWalkieService()
                        viewModel.initSkyWay()
                    } else {
                        Toast.makeText(this, AppStrings.ERROR_MIC_PERMISSION, Toast.LENGTH_LONG).show()
                        viewModel.updateStatusExplicit(
                            SkyWayManager.ConnectionStatus.ERROR,
                            AppStrings.ERROR_MIC_DENIED
                        )
                    }
                }

                val pickImageLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.GetContent()
                ) { uri: Uri? ->
                    uri?.let {
                        viewModel.uploadPhotoToCloudinary(this@MainActivity, it)
                    }
                }

                LaunchedEffect(isSignedIn) {
                    if (isSignedIn) {
                        val missing = requiredPermissions().filter {
                            ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED
                        }
                        if (missing.isEmpty()) {
                            startWalkieService()
                            viewModel.initSkyWay()
                        } else {
                            permissionsLauncher.launch(missing.toTypedArray())
                        }
                    }
                }

                WalkieScreen(
                    uiState = uiState,
                    waveform = waveform,
                    audioLevel = audioLevel,
                    onPttDown = viewModel::onPttDown,
                    onPttUp = viewModel::onPttUp,
                    onPttReset = viewModel::resetPttLock,
                    onJoinRoom = viewModel::joinRoom,
                    onSignInClick = {
                        isSigningIn = true
                        viewModel.signInWithGoogle(this@MainActivity) { success ->
                            isSigningIn = false
                            if (!success) {
                                Toast.makeText(
                                    this@MainActivity,
                                    AppStrings.ERROR_SIGN_IN_FAILED,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    onAnonymousSignInClick = {
                        isSigningIn = true
                        viewModel.loginAnonymously { success ->
                            isSigningIn = false
                            if (!success) {
                                Toast.makeText(
                                    this@MainActivity,
                                    AppStrings.ERROR_SIGN_IN_FAILED,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    onSaveNickname = viewModel::setNickname,
                    onRetryInit = viewModel::initSkyWay,
                    isSignedIn = isSignedIn,
                    isSigningIn = isSigningIn,
                    onSendChat = viewModel::sendChatMessage,
                    onChatInputChange = viewModel::updateChatInput,
                    onSelectPhoto = {
                        if (!uiState.isUploadingPhoto) {
                            pickImageLauncher.launch("image/*")
                        }
                    }
                )
            }
        }
    }

    private fun requiredPermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        // Dibutuhkan untuk routing headset Bluetooth (SCO/LE Audio) di Android 12+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
        // Agar notifikasi foreground service terlihat di Android 13+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    // [#7] Tanpa foreground service bertipe microphone, mic dibungkam di background (Android 11+).
    private fun startWalkieService() {
        runCatching {
            ContextCompat.startForegroundService(this, Intent(this, WalkieAudioService::class.java))
        }
    }

    override fun onDestroy() {
        if (isFinishing) stopService(Intent(this, WalkieAudioService::class.java))
        super.onDestroy()
    }

    override fun onPause() {
            super.onPause()
            viewModel.onAppPaused()
        }
    
        override fun onResume() {
            super.onResume()
            viewModel.onAppResumed()
        }
}
