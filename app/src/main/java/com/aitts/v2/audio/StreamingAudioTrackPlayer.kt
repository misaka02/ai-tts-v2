package com.aitts.v2.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.sqrt

/**
 * Low-latency AudioTrack PCM player supporting concurrent write/pause/resume/stop without
 * use-after-free, unsigned 32-bit playback head wrap handling, and live RMS amplitude.
 */
class StreamingAudioTrackPlayer {

    private class ManagedTrack(
        val audioTrack: AudioTrack,
        @Volatile var stopped: Boolean = false,
        var writers: Int = 0,
        var releaseRequested: Boolean = false
    )

    private val lock = ReentrantLock()
    private val pauseCond = lock.newCondition()
    private var current: ManagedTrack? = null

    @Volatile
    private var paused = false
    @Volatile
    private var framesWritten: Long = 0L
    private var currentSampleRate: Int = 24000

    private val _isPlayingFlow = MutableStateFlow(false)
    val isPlayingFlow: StateFlow<Boolean> = _isPlayingFlow.asStateFlow()

    private val _rmsFlow = MutableStateFlow(0f)
    val rmsFlow: StateFlow<Float> = _rmsFlow.asStateFlow()

    fun ensureStreamOpen(sampleRate: Int = 24000) {
        val ready = lock.withLock {
            val active = current
            val rateMatch = currentSampleRate == sampleRate.coerceAtLeast(8000)
            if (active != null && !active.stopped && rateMatch) {
                val st = active.audioTrack.playState
                if (!paused && st == AudioTrack.PLAYSTATE_PAUSED) {
                    runCatching { active.audioTrack.play() }
                    _isPlayingFlow.value = true
                }
                paused || st == AudioTrack.PLAYSTATE_PLAYING || st == AudioTrack.PLAYSTATE_PAUSED
            } else {
                false
            }
        }
        if (!ready) openStream(sampleRate)
    }

    fun openStream(sampleRate: Int = 24000) {
        stop()
        val safeRate = sampleRate.coerceAtLeast(8000)
        val minBuf = AudioTrack.getMinBufferSize(
            safeRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(safeRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf * 2)
            .build()

        lock.withLock {
            val managed = ManagedTrack(audioTrack)
            current = managed
            paused = false
            framesWritten = 0L
            currentSampleRate = safeRate
            audioTrack.play()
            _isPlayingFlow.value = true
            pauseCond.signalAll()
        }
    }

    fun writeChunk(pcm16Bytes: ByteArray) {
        if (pcm16Bytes.isEmpty()) return
        val managed = lock.withLock { current } ?: return
        updateRms(pcm16Bytes)
        var offset = 0
        while (offset < pcm16Bytes.size) {
            val chunkLen = minOf(WRITE_SLICE_BYTES, pcm16Bytes.size - offset)
            val entered = acquireWriteSlot(managed) ?: return
            var written = 0
            try {
                written = entered.audioTrack.write(pcm16Bytes, offset, chunkLen, AudioTrack.WRITE_BLOCKING)
            } finally {
                releaseWriteSlot(entered, written)
            }
            if (written <= 0) break
            offset += written
        }
    }

    fun pause() {
        lock.withLock {
            val managed = current ?: return
            if (managed.stopped) return
            paused = true
            runCatching { managed.audioTrack.pause() }
            _isPlayingFlow.value = false
            _rmsFlow.value = 0f
        }
    }

    fun resume() {
        lock.withLock {
            val managed = current ?: return
            if (managed.stopped) return
            paused = false
            runCatching { managed.audioTrack.play() }
            _isPlayingFlow.value = true
            pauseCond.signalAll()
        }
    }

    fun flushBuffer() {
        lock.withLock {
            val managed = current ?: return
            if (managed.stopped) return
            runCatching {
                managed.audioTrack.pause()
                managed.audioTrack.flush()
                framesWritten = managed.audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                if (!paused) managed.audioTrack.play()
            }
            _rmsFlow.value = 0f
        }
    }

    fun finishStream() {
        val managed = lock.withLock { current } ?: return
        val targetFrames = framesWritten
        val rate = currentSampleRate.coerceAtLeast(8000)
        val initialHead = runCatching {
            managed.audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        }.getOrDefault(targetFrames)
        val initialRemMs = (((targetFrames - initialHead).coerceAtLeast(0L)) * 1000L) / rate
        val deadline = System.currentTimeMillis() + (initialRemMs + 1500L).coerceIn(3000L, 15_000L)

        while (System.currentTimeMillis() < deadline) {
            val alive = lock.withLock { current === managed && !managed.stopped && !paused }
            if (!alive) break
            val head = runCatching {
                managed.audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            }.getOrDefault(targetFrames)
            val remainingFrames = targetFrames - head
            if (remainingFrames <= 0L) break
            val stepMs = ((remainingFrames * 1000L) / rate).coerceIn(15L, 60L)
            runCatching { Thread.sleep(stepMs) }
        }
        stopIfCurrent(managed)
    }

    fun stop() {
        stopInternal(expected = null)
    }

    private fun stopIfCurrent(expected: ManagedTrack) {
        stopInternal(expected = expected)
    }

    private fun stopInternal(expected: ManagedTrack?) {
        lock.withLock {
            val managed = current ?: return
            if (expected != null && managed !== expected) return
            current = null
            paused = false
            framesWritten = 0L
            pauseCond.signalAll()
            _isPlayingFlow.value = false
            _rmsFlow.value = 0f
            managed.stopped = true
            managed.releaseRequested = true
            runCatching {
                managed.audioTrack.pause()
                managed.audioTrack.flush()
                managed.audioTrack.stop()
            }
            if (managed.writers == 0) {
                runCatching { managed.audioTrack.release() }
            }
        }
    }

    private fun acquireWriteSlot(managed: ManagedTrack): ManagedTrack? = lock.withLock {
        while (paused && current === managed && !managed.stopped) {
            runCatching { pauseCond.await(100L, TimeUnit.MILLISECONDS) }
        }
        if (current !== managed || managed.stopped) return null
        managed.writers++
        managed
    }

    private fun releaseWriteSlot(managed: ManagedTrack, written: Int) = lock.withLock {
        if (written > 0 && current === managed && !managed.stopped) {
            framesWritten += written / 2L
        }
        managed.writers = (managed.writers - 1).coerceAtLeast(0)
        if (managed.releaseRequested && managed.writers == 0) {
            runCatching { managed.audioTrack.release() }
        }
    }

    private fun updateRms(pcm16Bytes: ByteArray) {
        val sampleCount = pcm16Bytes.size / 2
        if (sampleCount <= 0) return
        val step = maxOf(1, sampleCount / 64)
        val bb = ByteBuffer.wrap(pcm16Bytes).order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        var count = 0
        var idx = 0
        while (idx < sampleCount) {
            val sample = bb.getShort(idx * 2) / 32768.0
            sumSq += sample * sample
            count++
            idx += step
        }
        val rms = if (count > 0) sqrt(sumSq / count).toFloat().coerceIn(0f, 1f) else 0f
        _rmsFlow.value = _rmsFlow.value * 0.35f + rms * 0.65f
    }

    companion object {
        private const val WRITE_SLICE_BYTES = 2048
    }
}
