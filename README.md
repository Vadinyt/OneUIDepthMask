> v0.3.1: see [BUILD.md](BUILD.md) for CI and diagnostic changes. The following v0.3.0 technical notes are historical. The personal mask pack, timeline and MP4 are intentionally not included in this repository-ready bundle.

# OneUIDepthMask v0.3.0 — experimental source patch

Target: Samsung SM-S916B / Android SDK 37 / firmware S916BXXUAGZIF. Exact upstream revision: BlueOutside/Dressroom-Advanced `7580179633fb6942f689547d3805fd9241424b08`. This is a source patch, NOT an APK or a complete ready-to-install module. The runtime defaults to disabled. Do not install on a daily driver until the Android build, native engine and exact geometry have been verified.

## What is new
- `VideoMaskPack.java`: bounded ZIP reader, strict presentation-time indexing, source hash validation, PNG geometry and RGBA checks. `make_pack.py` builds a deduplicated pack from real alpha mattes and an exact source timeline (one mask per frame or an explicit mapping). Requires Pillow; it does not perform general AI segmentation.
- `9725-mask.png` and `9725-maskpack.zip`: manually seeded, GrabCut-refined silhouette from the first frame of the supplied 576×576 MP4. 1,814 timestamps reference the same matte. The character is almost stationary in twelve inspected sample frames; all 1,814 frames have not been independently visually checked. This is a single static matte for that particular video, not proof of correct tracking of a moving person. The pack contains no video/audio.
- `VideoPlaybackBridge.java`: v0.2 bridge extended with exact native `VideoSource$VideoFile.mFilePathName` field resolution (confirmed in supplied DEX), a unique bridge selector and source path. No player controls or player state changes.
- `VideoDepthRuntime.java`: opt-in background pack I/O and bitmap preparation, exact source SHA-256, native video dimensions and surface-rectangle match, runtime display/lock-screen checks, max one sample in flight, clear video overrides on detach, screen-off, user-present or unavailable sample. Static packs sample about every 250ms; animated packs request another sample 33ms after completion, not a guaranteed 30fps. Actual performance not measured.
- `apply.py`: guarded patch to exact upstream source. Adds separate `DepthEffects` video entries and connects their alpha bitmap to the existing DST_OUT canvas masking and contour path to native blur. Static entries are not replaced. Preparation occurs off-main; clock draw and native blur invalidation on main. The blur-binding readiness gate is intentionally strict. The native motion/alignment and unlock behavior still require on-device validation.

## Build integration
With a clean upstream checkout pinned to the exact commit above:

```
python3 /path/to/this/apply.py /path/to/checkout
python3 /path/to/this/apply.py /path/to/checkout --write
```

First command checks patch anchors without writing. Use upstream Gradle/CI build instructions, preserve upstream license and notices, and review the diff. This patch is a replacement for the v0.2 patch; do not stack patches. Upstream code is not redistributed here. No GitHub repository was created or modified.

## Opt-in configuration contract (for development only)
The runtime expects `oneui-depth/config.properties` and `oneui-depth/maskpack.zip` in SystemUI's device-protected files directory. No enabled configuration is supplied. Configuration is read once per SystemUI process. Required properties are `enabled=true`, `crop.left/top/right/bottom` (four integer edges of the source-pixel crop), `surface.left/top/right/bottom` (four edges from the native visible-surface rectangle), `display.width` and `display.height`. Each slash-separated suffix is a distinct property. Crop is mapped to the full display, so any non-full-display surface transform or animation requires additional validation. Geometry must be independently measured and verified; it is not guessed from the wallpaper report. The runtime requires the actual installed video to hash exactly to the supplied source. Samsung transcoding/trimming or a different installed file will disable the effect, even if it looks similar. Resource video sources are intentionally unsupported. Configuration/pack replacement requires SystemUI restart. Do not change filesystem permissions or SELinux policy just to make this work.

## Reproducible tests
```
javac -d /tmp/oneui-test VideoMaskTimeline.java VideoMaskPack.java tests/TimelineTest.java tests/MaskPackTest.java
java -cp /tmp/oneui-test dev.denver.dressroomadvanced.TimelineTest
java -cp /tmp/oneui-test dev.denver.dressroomadvanced.MaskPackTest 9725-maskpack.zip /path/to/original/9725.mp4
python3 tests/test_pack.py
```

Pure Java tests passed on the actual pack and original video. Python tests passed for a two-mask synthetic fixture, deduplication, source mismatch and opaque-mask rejection. Patch anchors verified against the pinned upstream files via GitHub: all eight single anchors occur once, and exactly three draw lookups match. The full upstream checkout and Android SDK/Gradle are not available in the execution environment, so no complete Android compilation, APK signing, installation, or runtime rendering was performed. No claim is made that the native clock or blur currently displays the result on the phone.

## Blocking work before enabling on-device
1. Build the actual upstream plus patch using CI; check libxposed API and Android types. Validate active native VideoEngine (dumpsys alone does not prove which engine executes). Verify `getVisibleRectOfSurface` semantics and actual source crop/mapping, timestamps and installed file identity. Add the Nexus engine adapter if necessary.
2. Validate actual glass clipping, occlusion ordering, preview vs real rendering, lock/unlock motion and clock invalidation; disable on geometry mismatch. AOD dynamic rendering is deliberately disabled.
3. For videos with moving subjects, use offline video segmentation/tracking to generate temporally coherent alpha mattes; verify edges frame-by-frame and test real rendering at speed. The current pack generator accepts these masks but does not generate them automatically.
4. Test CPU/GPU/memory use, frame pacing, thermal and battery behavior. Bound image cache and test HWUI reclamation. Retain the known-good upstream module as rollback.
