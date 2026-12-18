# Changelog

All notable OneUIDepthMask changes are documented here. Versions are experimental unless explicitly stated otherwise.

## 0.6.0 — diagnostic preview (build 2022)

- Preserve v0.5.9 sequential hardware decoding and the existing startup hook order.
- Add guarded subject-contour reuse and translation, with motion-reason telemetry and alpha coverage validation.
- Save coherent checkpoints after every 12 completed frames on all generation paths, allow recovery of interrupted generation markers, and log source duration/rotation before rejection.
- Add opt-in bounded cold-start stack sampling. Freeze diagnosis and on-device performance/quality validation remain pending.

## 0.5.0 — performance, stability & lifecycle overhaul (build 2012)

- **BUG-001 (SystemUI/Keyguard):** Gate `VideoPlaybackBridge.install` strictly on main `com.android.systemui` process; guard `KeyguardLifecycleHandler.handleMessage` with `VideoDepthRuntime.isReady()` and run `chain.proceed()` first on wake/off/finish events.
- **BUG-002 (Editor transitions):** Add `VideoDepthEditorController` to eliminate all synchronous cross-process `ContentResolver.call()` IPC from Dressroom's UI thread.
- **BUG-003 (Depth speed):** Single-pass stream copy with inline SHA-256, schema-2 inference-resolution PNG encoding (backward compatible with schema 1), bulk `getPixels()` coverage scan, reusable thumbnail/row buffers, and elimination of redundant bitmap scaling.
- **BUG-004 (Workflow):** Add `submitEditor`, source-keyed `progress`, `previewFrame`, `cancel`, and `promote` broker APIs with progressive preview rendering in `VideoDepthProgressRow` and atomic promotion on native Apply.
- **BUG-005 (Frame pacing):** In `DepthEffects.applyVideo`, invoke `DepthViewMotion.watch` and `refreshNativeBlur` only on initial video install (not every 80 ms frame swap); reuse `ThreadLocal<Matrix>` / `ThreadLocal<RectF>` scratch objects for video transforms.
- **BUG-006 (Lifecycle/concurrency):** Add deterministic `VideoGenerationState` machine, immutable `SelectionResult` fixing the `staticPack`/`autoPackLoaded` cross-thread race, idempotent listener registration, cooperative `Future.cancel(true)` on source replacement, corrupt ZIP auto-recovery, and thermal throttling.

## 0.5.0 — development build (build 2011)

- Retain one recently submitted, source-guarded automatic matte through short sample gaps.
- Restore an eligible last matte at the verified native sleep start, bounded by its original sample age.
- End outgoing hold at actual native sleep completion/display off, with a 650 ms maximum.
- Reattach a recent verified matte to a newly created compatible clock during pre-draw.
- Preserve the v0.4.7 Fast Path and source/mode invalidation.

Build 2011. Temporal continuity is provisional, not a proof of exact displayed-frame synchronization.

## 0.4.9 — development build

- Observe verified native Samsung KeyguardLifecycleHandler messages before handling.
- Begin the existing bounded exit hold at the native sleep start, before visibility teardown.
- Prevent new video sampling during native sleep and clear at native sleep completion or display-off.
- Preserve the already valid warm startup matte across transient incoming visibility loss.
- Add native lifecycle and hold-skip diagnostics. Keep the existing Fast Path.

Build 2010. Firmware-specific passive hook; runtime validation required.

## 0.4.8 — development build

- Reuse upstream native clock geometry observation for dynamic video matte alignment.
- Hold an already submitted matte for at most 350 ms during outgoing visibility transitions, only on the interactive display surface while keyguard is locked.
- Clear at DOZE/OFF, unlock, source changes or expiration.
- Retain fresh confirmed masks through transient sample failures and avoid clearing new-generation frames from stale callbacks.
- Preserve the v0.4.7 warm wake path.

Build 2009. Experimental transition heuristic; device validation required.

## 0.4.7 — development build

- Arm the verified warm snapshot before wake and refresh on screen-off.
- Use an event-invalidated provisional permit for immediate first pre-draw, with a 30-minute maximum age.
- Recheck identity on a separate worker without waiting behind mask decoding.
- Verify that the actual clock view contains a depth entry in the first pre-draw diagnostic.
- Preserve the bounded provisional window and native playback synchronization.

Build 2008. Experimental; first-frame alignment and actual device behavior remain unverified.

## 0.4.6 — development build

- Retain a bounded prepared startup matte associated with the verified video and Android lock-wallpaper ID.
- Recheck wallpaper identity before native playback readiness on subsequent wakes.
- Attach the warm matte to compatible clock views during pre-draw without cancelling native rendering.
- Record first pre-draw and warm-application timing.
- Keep the existing synchronized pipeline and expire the approximation after 1.5 seconds.

Build 2007. Experimental; device validation required.

## 0.4.5 — development build

- Apply a bounded, source-verified cached first-sample matte before playback position is ready, when early metadata is available.
- Transition to position-synchronized masks without intentionally hiding the clock.
- Expire provisional occlusion on stale metadata, incompatible source/geometry, visibility loss or unsupported resumed playback.
- Log provisional startup separately from synchronized application.

Build 2006. The startup matte is an approximation and requires visual verification.

## 0.4.4 — development build

- Observe Samsung's native surface/player readiness callback and expedite normal validated sampling.
- Ignore irrelevant and duplicate wallpaper-engine visibility events.
- Preserve physical wake timing across transient native visibility changes.
- Immediately resample stale prepared frames and add native-event/staleness diagnostics.
- Retain the existing polling fallback, signature and mask cache.

Build 2005. Device validation required.

## 0.4.3 — development build

- Prime the local mask archive index before the first native playback sample.
- Allow metadata-only preparation of a matching cached first mask before player readiness, without speculative rendering.
- Cancel completed sample request timeout callbacks.
- Log native readiness, prewarm time and mask preparation latency separately.

Build 2004. Device validation required.

## 0.4.2 — development build

- Remove fixed 100–150 ms wake delays and prevent later scheduling events from postponing an earlier sample.
- Retry more quickly for the first 1.5 seconds of a wake, then return to the existing steady cadence.
- Prepare the mask as soon as the interactive lock screen can supply a valid native playback sample, even before the clock becomes visible.
- Reopen a matching local mask cache and preferentially retain its first mask in the bounded memory cache.
- Validate sample freshness before applying, and log wake-to-mask-submission latency.
- Preserve the native clock and wallpaper engine, automatic generation, source validation and the persistent signing key.

Build 2003. On-device wake latency and visible glass clipping still need validation.

## [0.4.1] — 2026-11-30

- Decode video samples directly at inference resolution with a full-size fallback.
- Reuse masks for nearly unchanged frames under conservative time and image-difference limits.
- Select the nearest timestamped automatic mask to reduce systematic temporal lag.
- Keep a bounded cache of prepared masks and contours.
- Show actual processing progress for the last applied video in the Depth editor.
- Preserve the existing automatic cache and manually calibrated fallback.
- Fix UTF-8 patch handling on Windows CI runners.
- Add tests for timestamp grid selection, frame reuse and nearest-sample lookup.

Build 2002. CI passed. On-device performance and the new UI still require verification.

## 0.4.0 — 2026-11-30

- Add automatic local Samsung Object Capture segmentation in a dedicated process.
- Generate timestamp-indexed mask packs, validate source hashes and cache results.
- Add a native editor switch for video depth and a retry action.
- Introduce automatic centered crop validation.
- Validate automatic generation and glass-clock occlusion on the target Galaxy S23+.

## 0.3.2 — 2026-11-30

- Correct native visibility callbacks, lock-screen lifecycle and display geometry checks.
- Add source identity and rendering diagnostics.
- Introduce persistent development signing for compatible upgrades.
- Validate native clock occlusion with a manually generated mask.

## 0.3.1 — 2026-11-30

- Initial compiled diagnostic probe for the Samsung video engine.
- Add timestamp-indexed manual mask runtime and guarded upstream patch.

[0.4.1]: https://github.com/Vadinyt/OneUIDepthMask/releases/tag/v0.4.1
