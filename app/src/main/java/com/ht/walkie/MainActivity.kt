package com.ht.walkie

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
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

class MainActivity : ComponentActivity() {

    private val viewModel: WalkieViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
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

                val micPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { isGranted ->
                    if (isGranted) {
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
                        if (ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED
                        ) {
                            viewModel.initSkyWay()
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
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

    override fun onPause() {
            super.onPause()
            viewModel.onAppPaused()
        }
    
        override fun onResume() {
            super.onResume()
            viewModel.onAppResumed()
        }
}
