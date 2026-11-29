# AI-TTS Android v2 — `v2.9.0-pre.1` Worklog

- **Date**: 2026-11-29
- **Scope**: Bundled Stage 1 (Core Stability, Concurrency, Cache, Persistence, Sync, CI & Repo Hygiene) + Stage 2 (Media-Grade Built-in Audiobook Playback)

## 1. Key Changes

### Stage 1: Core Engine, Native Concurrency, System TTS, Persistence & CI Hygiene
- **Cancellation Safety (`core-engine`)**:
  - Added `SuspendCatching.kt` (`suspendRunCatching`) so `CancellationException` always propagates cleanly across `SynthesisOrchestrator` and all 9 cloud providers (`EdgeTtsProvider`, `AzureTtsProvider`, `CustomHttpProvider`, `DoubaoTtsProvider`, `FishAudioTtsProvider`, `GeminiTtsProvider`, `MimoTtsProvider`, `MiniMaxTtsProvider`, `OpenAiCompatibleProvider`).
- **Edge TTS Precision & Orchestrator Fallback (`core-engine`)**:
  - Fixed `EdgeTtsProvider.computeSecMsGec` to pure `Long` epoch math eliminating 18-digit IEEE-754 `Double` rounding error.
  - Applied `SynthesisHelpers.resolveSpeedAndPitch` to fallback providers in `SynthesisOrchestrator.fetchBatch`.
- **Cache Key & Size Tracking (`AudioDiskCache.kt`)**:
  - Included sorted `config.extraParams` in `generateKey` so parameter tweaks (e.g., `numThreads`, `silenceScale`, `style`) never hit stale cache entries.
  - Replaced per-write disk enumeration with an `AtomicLong` tracker inside `ReentrantReadWriteLock` write lock.
- **Native Lifetime & AudioTrack Concurrency (`app`)**:
  - Guarded Sherpa-ONNX `OfflineTts` in `PlatformOfflineBackend.kt` (`full`) with `ReentrantReadWriteLock` + lock downgrade and `releaseResources()` wired to `AiTtsApplication.onTrimMemory` and provider switches in `AppContainer.kt`.
  - Reworked `StreamingAudioTrackPlayer.kt` with `ManagedTrack` writer-count deferred release, `stopIfCurrent()` stream isolation, 2048-byte write slicing, `pause()/resume()/flushBuffer()`, unsigned 32-bit `playbackHeadPosition` masking, and dynamic drain deadline.
- **System TTS, Persistence & Drive Sync (`app`)**:
  - Replaced buggy `1..30 -> / 10f` branch in `AiTextToSpeechService.kt` with `mapSystemTtsScale` (`raw / 100f`), added `AUDIOFOCUS_LOSS_TRANSIENT` handling, and inferred voice `Locale` from `voiceId`.
  - Serialized `AppPreferencesRepository` DataStore writes via `Mutex` + coalesced dirty map (keeping deterministic startup load so synchronous `AppContainer`/`SettingsFlow` consumers never see uninitialized defaults).
  - Debounced `BookLibraryRepository` progress disk writes (`1500ms`) with explicit `flushPendingWrites()` on pause/stop/ViewModel clear/low memory.
  - Passed matching `existingRemoteId` in `LibrarySyncEngine.transferPush` (`SyncPlan.remoteFileIdsByName`) to overwrite Drive files in place without creating duplicates.
- **CI, Icon, License & Docs**:
  - Updated `.github/workflows/ci.yml` to run `./gradlew qualityGate :app:testFullDebugUnitTest --no-daemon`.
  - Added vector adaptive launcher icon (`mipmap-anydpi-v26/ic_launcher*.xml` + `drawable/ic_launcher_*.xml`), MIT `LICENSE`, updated `README.md`, bumped `versionCode = 202`, `versionName = "2.9.0-pre.1"`.

### Stage 2: Media-Grade Built-in Audiobook Playback
- Added `ReaderPlaybackService.kt` (`foregroundServiceType="mediaPlayback"`): native `MediaSession`, `Notification.MediaStyle` controls (`上一句` / `暂停|继续` / `下一句` / `停止`), `AudioFocusRequest` (`LOSS_TRANSIENT` pause / `GAIN` resume if focus-paused), `ACTION_AUDIO_BECOMING_NOISY` headphone-unplug pause, and rolling 2-hour `PARTIAL_WAKE_LOCK` renewal.
- Refactored `ReaderTtsController.kt` + extracted `ReaderTtsQueueHelper.kt`: added `pause()`, `resume()`, `togglePauseResume()`, `skipRelative(-1/+1)`, cross-chapter played-queue pruning retaining a 20-chunk rewind window, and atomic `SavedTtsBookmark` persistence (`last_tts_session.json`).
- Extracted `ReaderMiniTtsBar.kt` (keeping all `src/main/*.kt` files <= 350 lines) and wired transport & 1-tap bookmark resume through `ReaderTtsSearchHelper.kt`, `ReaderViewModel.kt`, `ReaderChromeAndToc.kt`, `ReaderScreen.kt`, `ReaderOverlays.kt`, and `ReaderTtsSheet.kt`.

## 2. Verification Summary
- **Static Architecture Guard (`python .\scripts\check_architecture.py`)**: PASSED (`0` violations).
- **Unified Gradle Gate (`.\gradlew.bat qualityGate :app:testFullDebugUnitTest assembleR8Release --no-daemon`)**: PASSED (`Detekt` `0` issues, Android Lint clean, all 5 test suites passing):
  - `:core-model:test`: `6` tests (`0` failed, `0` skipped)
  - `:core-reader:test`: `19` tests (`0` failed, `0` skipped)
  - `:core-engine:test`: `48` tests (`0` failed, `0` skipped; includes `CoreStabilityFixesTest`)
  - `:app:testCloudDebugUnitTest`: `10` tests (`0` failed, `0` skipped; includes `ReaderAndServiceStabilityTest`)
  - `:app:testFullDebugUnitTest`: `10` tests (`0` failed, `0` skipped)
  - **Total**: **`93` unit tests passed, `0` failed, `0` skipped**.
- **R8 Release APKs (`apksigner verify --print-certs`)**:
  - `ai-tts-v2-v2.9.0-pre.1-cloud-r8-signed.apk`: `6,683,564` bytes, SHA-1 `9900203785bffc1c5615e2542c3c498fa9e88ddd`, SHA-256 `f6bca5e0e0b7f31c41dd1bd8a8e0bfd08cbc0fbfc8e400bf4eb3b8f58dca4697`
  - `ai-tts-v2-v2.9.0-pre.1-full-r8-signed.apk`: `30,374,570` bytes, SHA-1 `9900203785bffc1c5615e2542c3c498fa9e88ddd`, SHA-256 `f6bca5e0e0b7f31c41dd1bd8a8e0bfd08cbc0fbfc8e400bf4eb3b8f58dca4697`
- **Qodo Review (2/2 Rounds Cap)**:
  - Round 1 (`4fd9bbba-3977-4457-a1be-6fa36f2b93bf`): Triaged 42 checkpoint items; fixed 2 genuine `action_required` bugs in our diff (`StreamingAudioTrackPlayer.stopIfCurrent` stream ownership + `ReaderPlaybackService.acquireWakeLock` renewal).
  - Round 2 (`6acb6645-76d7-4d18-81d6-4b660d93c8f7`): Scoped to the 2 modified files; confirmed both Round 1 bugs resolved with zero genuine remaining `action_required` regressions. Non-blocking `remediation_recommended` notes on `ReaderPlaybackService` audio focus denial check / releasing audio focus while paused are recorded here for future refinement.
- **Emulator Verification (`pixel_34`)**:
  - Attempted via `flash` subagent; `emulator.exe` (`37.1.11.0`) exited silently ~11s after `WHPX` initialization (`Windows Hypervisor Platform accelerator is operational` / `netsimd` startup) prior to Android boot (`antigravity-records/screenshots/v2.9.0-pre.1/emulator.log`). On-device install/UI/background lockscreen verification remains to be checked on physical hardware.
