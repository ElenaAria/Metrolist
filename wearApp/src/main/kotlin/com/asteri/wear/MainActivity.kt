package com.asteri.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.ambient.AmbientLifecycleObserver
import com.asteri.wear.ui.WearApp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val link by lazy { PhoneLink.get(this) }
    private val settings by lazy { WatchSettings.get(this) }
    private val ambient = mutableStateOf(false)
    private var closing = false

    // With the always-on option, the remote dims on the always-on display instead of returning to the watch face.
    private val ambientObserver by lazy {
        AmbientLifecycleObserver(
            this,
            object : AmbientLifecycleObserver.AmbientLifecycleCallback {
                override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
                    ambient.value = true
                }

                override fun onExitAmbient() {
                    ambient.value = false
                }
            },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (settings.options.value.alwaysOn) lifecycle.addObserver(ambientObserver)
        // The phone only sends updates while the remote is visible, which includes the always-on display.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                coroutineScope {
                    launch { link.run(this) }
                    launch { closeWhenIdle() }
                    launch { closeOffWrist() }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        setContent {
            WearApp(link = link, settings = settings, ambient = ambient, onAlwaysOnChanged = ::setAlwaysOn)
        }
    }

    private fun setAlwaysOn(enabled: Boolean) {
        if (enabled) lifecycle.addObserver(ambientObserver) else lifecycle.removeObserver(ambientObserver)
    }

    private suspend fun closeWhenIdle() {
        combine(settings.options.map { it.closeWhenIdle }, link.nowPlaying.map { it?.state?.playing == true }) { enabled, playing ->
            enabled && !playing
        }.distinctUntilChanged()
            .collectLatest { idle ->
                if (!idle) return@collectLatest
                delay(IDLE_CLOSE_MS)
                close()
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun closeOffWrist() {
        settings.options
            .map { it.closeOffWrist }
            .distinctUntilChanged()
            // Opened by hand while the watch is off, the remote stays until the watch was worn and is taken off again.
            .flatMapLatest { enabled -> if (enabled) WristState.onWrist(this).dropWhile { !it } else flowOf(true) }
            .collectLatest { onWrist -> if (!onWrist) close() }
    }

    private fun close() {
        closing = true
        PlaybackChip.hide(this)
        finishAndRemoveTask()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        closing = false
        PlaybackChip.hide(this)
    }

    override fun onStop() {
        super.onStop()
        visible = false
        val state = link.nowPlaying.value?.state
        if (!closing && !isChangingConfigurations && state?.playing == true) PlaybackChip.show(this, state.title)
    }

    companion object {
        private const val IDLE_CLOSE_MS = 5 * 60 * 1_000L

        /** True while the remote is on screen, so a wake from the phone does not open it twice. */
        @Volatile
        var visible = false
            private set
    }
}
