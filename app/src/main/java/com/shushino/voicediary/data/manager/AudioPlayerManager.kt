package com.shushino.voicediary.data.manager

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.shushino.voicediary.data.service.AudioPlaybackService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AudioPlayerManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private var controller: MediaController? = null
    private var updateJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs: StateFlow<Long> = _currentPositionMs.asStateFlow()

    private val _speed = MutableStateFlow(1f)
    val speed = _speed.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _currentFilePath = MutableStateFlow<String?>(null)
    val currentFilePath: StateFlow<String?> = _currentFilePath.asStateFlow()

    private val actionQueue = mutableListOf<(MediaController) -> Unit>()

    init {
        initializeController()
    }

    private fun initializeController() {
        val sessionToken = SessionToken(context, ComponentName(context, AudioPlaybackService::class.java))
        val controllerFuture = MediaController.Builder(context, sessionToken).buildAsync()
        controllerFuture.addListener({
            try {
                val mediaController = controllerFuture.get()
                controller = mediaController
                mediaController.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        _isPlaying.value = isPlaying
                        if (isPlaying) startProgressUpdate() else stopProgressUpdate()
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            _durationMs.value = mediaController.duration.coerceAtLeast(0L)
                        } else if (playbackState == Player.STATE_ENDED) {
                            _isPlaying.value = false
                            _currentPositionMs.value = 0
                            stopProgressUpdate()
                            // Seeking here restarts playback while playWhenReady is true.
                            mediaController.pause()
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        _durationMs.value = 0L
                        _currentFilePath.value = mediaItem?.mediaId
                        _currentPositionMs.value = 0
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        _isPlaying.value = false
                        stopProgressUpdate()
                    }
                })
                
                // Process queued actions
                actionQueue.forEach { it(mediaController) }
                actionQueue.clear()
            } catch (e: Exception) {
                // Log error
            }
        }, MoreExecutors.directExecutor())
    }

    private fun runOnController(action: (MediaController) -> Unit) {
        val c = controller
        if (c != null) {
            action(c)
        } else {
            actionQueue.add(action)
        }
    }

    fun play(filePath: String) {
        runOnController { controller ->
            if (_currentFilePath.value == filePath) {
                playOrReplay(controller)
            } else {
                val mediaItem = MediaItem.Builder()
                    .setMediaId(filePath)
                    .setUri(mediaUri(context, filePath))
                    .build()
                _durationMs.value = 0L
                controller.setMediaItem(mediaItem)
                controller.prepare()
                controller.play()
                _currentFilePath.value = filePath
            }
        }
    }

    fun pause() {
        runOnController { it.pause() }
    }

    fun resume() {
        runOnController(::playOrReplay)
    }

    private fun playOrReplay(player: Player) {
        when (player.playbackState) {
            Player.STATE_ENDED -> player.seekTo(0)
            Player.STATE_IDLE -> player.prepare()
        }
        player.play()
    }

    fun seekTo(path: String, positionMs: Long) {
        runOnController { player ->
            seekTarget(path, player.currentMediaItem?.mediaId, positionMs, player.duration)?.let {
                player.seekTo(it)
            }
        }
    }

    fun setSpeed(speed: Float) {
        _speed.value = speed
        runOnController { it.setPlaybackSpeed(speed) }
    }

    /**
     * Stops the current item but keeps the player alive. Use this anywhere in the app
     * (it is a @Singleton — [release] is only for final teardown, and calling it from
     * a screen/ViewModel would kill playback for the rest of the process).
     */
    fun stopPlayback() {
        _isPlaying.value = false
        _currentPositionMs.value = 0
        stopProgressUpdate()
        runOnController { controller ->
            controller.stop()
            controller.seekTo(0)
        }
    }

    fun release() {
        stopProgressUpdate()
        scope.cancel()
        controller?.let {
            it.release()
            controller = null
        }
    }

    private fun startProgressUpdate() {
        updateJob?.cancel()
        updateJob = scope.launch {
            while (isActive) {
                controller?.let {
                    _currentPositionMs.value = it.currentPosition
                }
                delay(100)
            }
        }
    }

    private fun stopProgressUpdate() {
        updateJob?.cancel()
        updateJob = null
    }
}

internal fun seekTarget(path: String, active: String?, position: Long, duration: Long): Long? =
    if (path == active && duration > 0) position.coerceIn(0L, duration) else null
