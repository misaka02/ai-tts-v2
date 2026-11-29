package com.aitts.v2.engine

import com.aitts.v2.engine.audio.AudioPipeline
import com.aitts.v2.engine.audio.DecodedPcm
import com.aitts.v2.engine.cache.AudioDiskCache
import com.aitts.v2.engine.logging.EngineLogger
import com.aitts.v2.engine.network.HttpClientManager
import com.aitts.v2.engine.provider.EdgeTtsProvider
import com.aitts.v2.engine.provider.ProviderSynthesisRequest
import com.aitts.v2.engine.provider.SynthesizedAudio
import com.aitts.v2.engine.provider.TtsProvider
import com.aitts.v2.engine.provider.TtsProviderRegistry
import com.aitts.v2.engine.synthesis.SynthesisInput
import com.aitts.v2.engine.synthesis.SynthesisOrchestrator
import com.aitts.v2.engine.synthesis.SynthesisSink
import com.aitts.v2.engine.util.suspendRunCatching
import com.aitts.v2.model.GlobalSettings
import com.aitts.v2.model.ProviderCapabilities
import com.aitts.v2.model.ProviderCredentials
import com.aitts.v2.model.ProviderType
import com.aitts.v2.model.SpeedPolicy
import com.aitts.v2.model.TtsProviderConfig
import com.aitts.v2.model.VoiceModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest

class CoreStabilityFixesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `suspendRunCatching rethrows CancellationException and wraps IOException`() {
        val ioRes = suspendRunCatching<String> { throw IOException("net down") }
        assertTrue(ioRes.isFailure)
        assertTrue(ioRes.exceptionOrNull() is IOException)

        var caughtCancellation = false
        try {
            suspendRunCatching<String> { throw CancellationException("cancelled") }
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
    }

    @Test
    fun `EdgeTtsProvider computeSecMsGec uses exact Long arithmetic`() {
        val unixSec = 1_735_689_617L
        val winSec = unixSec + 11_644_473_600L
        val rounded = winSec - (winSec % 300L)
        val exactTicks = rounded * 10_000_000L
        val expectedHash = MessageDigest.getInstance("SHA-256")
            .digest("${exactTicks}${EdgeTtsProvider.TRUSTED_TOKEN}".toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02X".format(it) }

        val actual = EdgeTtsProvider.computeSecMsGec(unixSec)
        assertEquals(expectedHash, actual)
    }

    @Test
    fun `AudioDiskCache generateKey includes sorted extraParams and tracks put stats`() {
        val cache = AudioDiskCache(tempFolder.newFolder("disk_cache"))
        val base = TtsProviderConfig(
            id = "p1",
            type = ProviderType.AZURE,
            name = "Azure",
            extraParams = linkedMapOf("style" to "cheerful", "styleDegree" to "1.5")
        )
        val reordered = base.copy(extraParams = linkedMapOf("styleDegree" to "1.5", "style" to "cheerful"))
        val modified = base.copy(extraParams = linkedMapOf("style" to "sad", "styleDegree" to "1.5"))

        assertEquals(cache.generateKey(base, "你好"), cache.generateKey(reordered, "你好"))
        assertNotEquals(cache.generateKey(base, "你好"), cache.generateKey(modified, "你好"))

        val payload = ByteArray(1024) { 42 }
        cache.put(base, "你好", payload, maxCacheSizeMb = 5)
        val (count, _) = cache.getStats()
        assertEquals(1, count)
        assertEquals(1024, cache.get(base, "你好")?.size)
    }

    @Test
    fun `SynthesisOrchestrator fallback provider inherits system speed and pitch`() = runTest {
        val http = HttpClientManager()
        val logger = EngineLogger()
        val cache = AudioDiskCache(tempFolder.newFolder("fb_cache"))
        val audioPipeline = AudioPipeline { bytes, rate -> Result.success(DecodedPcm(bytes, rate, 1)) }

        var capturedFallbackSpeed = -1f
        var capturedFallbackPitch = -1f
        val fakeOffline = object : TtsProvider {
            override val type = ProviderType.OFFLINE_SHERPA
            override val capabilities = ProviderCapabilities(supportsNativeSpeedInBatch = true)
            override suspend fun fetchVoices(config: TtsProviderConfig, credentials: ProviderCredentials): List<VoiceModel> = emptyList()
            override suspend fun synthesize(request: ProviderSynthesisRequest): Result<SynthesizedAudio> {
                capturedFallbackSpeed = request.config.speed
                capturedFallbackPitch = request.config.pitch
                return Result.success(SynthesizedAudio(byteArrayOf(0, 1, 0, 1), 24000, isRawPcm = true))
            }
        }
        val registry = TtsProviderRegistry(http, offlineProvider = fakeOffline)
        val orchestrator = SynthesisOrchestrator(registry, audioPipeline, cache, http, logger)

        val primaryCfg = TtsProviderConfig(
            id = "edge1",
            type = ProviderType.EDGE_TTS,
            name = "Edge",
            baseUrl = "ws://127.0.0.1:1/unreachable",
            enabled = true
        )
        val fallbackCfg = TtsProviderConfig(
            id = "offline1",
            type = ProviderType.OFFLINE_SHERPA,
            name = "Offline",
            speed = 1.0f,
            pitch = 1.0f,
            enabled = true
        )
        val input = SynthesisInput(
            rawText = "测试回退语速",
            settings = GlobalSettings(
                activeProviderId = primaryCfg.id,
                fallbackProviderId = fallbackCfg.id,
                autoFallbackOnFailure = true,
                autoRetryOnFailure = false,
                isAudioCacheEnabled = false,
                speedPolicy = SpeedPolicy.MULTIPLY
            ),
            activeConfig = primaryCfg,
            allProviders = listOf(primaryCfg, fallbackCfg),
            rules = emptyList(),
            credentialsLookup = { ProviderCredentials() },
            systemSpeed = 1.6f,
            systemPitch = 1.25f
        )

        var done = false
        val sink = object : SynthesisSink {
            override fun onStart(sampleRate: Int) = true
            override fun onPcmChunk(pcm16Bytes: ByteArray) = Unit
            override fun onDone() { done = true }
            override fun onError(error: Throwable) = Unit
        }
        orchestrator.execute("fb_test", input, sink)

        assertTrue(done)
        assertEquals(1.6f, capturedFallbackSpeed, 0.01f)
        assertEquals(1.25f, capturedFallbackPitch, 0.01f)
    }
}
