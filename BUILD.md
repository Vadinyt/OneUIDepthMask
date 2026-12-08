# OneUIDepthMask v0.4.3 — early mask preparation

Unofficial modification of BlueOutside / Dressroom Advanced: https://github.com/BlueOutside/Dressroom-Advanced/tree/7580179633fb6942f689547d3805fd9241424b08 . Retains the upstream source-available license and attribution. Do not sell or paywall this derivative.

v0.4.0 automatic generation and native clock occlusion were validated on SM-S916B Android 17 S916BXXUAGZIF for a second video (576x1024, 45 samples). v0.4.1 retains existing packs and native rendering. New generation uses scaled decoding, fixed-grid actual timestamps, conservative reuse of nearly unchanged images (forced fresh inference at least every 750 ms), real progress in the editor for the last applied video, and a bounded prepared-mask cache. Nearest sample selection avoids systematic lag, but does not interpolate or guarantee frame-perfect motion. No performance gains are claimed before device benchmarks.

The editor progress is for the last applied video, not the current uncommitted wallpaper. No animated editor preview or new refraction algorithm in this build. Limits of v0.4.0 remain: exact firmware, centered supported crop, unrotated video <=30s and <=64 MiB, 720px inference, 4 samples/sec approximately, 48MiB pack, 3 packs / 96MiB cache. Manual mask fallback remains intact. Automatic cache is reused across updates, not regenerated just to exercise the new generator. No media leaves the device.

Stable signing secret unchanged; versionCode 2002. Install over v0.4.0 without uninstalling. CI checks the timeline, geometry, mask pack tool and sampling policy. Device verification still required for progress UI, automatic inference changes, performance and motion.

## v0.4.2

Version code 2003. Immediate wake scheduling, earliest-deadline coalescing, a bounded 32 ms retry window (1.5 s), mask preparation before clock visibility on the interactive lock screen, verified local cache reopening and preferential retention of the first mask. A fresh native position and compatible geometry remain required; no speculative mask, AOD rendering or clock hiding. VIDEO_WAKE_DEPTH_READY reports elapsed time from the first observed wake signal to successful mask submission, not measured display presentation. No on-device speed improvement is claimed until tested. The existing public v0.4.1 release remains unchanged pending validation of this build.

## v0.4.3

Version code 2004. The v0.4.2 device logs showed 1575/534/708 ms to mask submission, with a cold cache hit at +961 ms and native samples unavailable earlier in all three wakes. v0.4.3 opens the local ZIP index at runtime initialization and permits one metadata-only prewarm per wake/source before the player reports a valid position. Only a SHA-256 and geometry-verified existing cache may be prepared this way; no detection is submitted by prewarm and no mask is rendered at an invented position. Completed native sample timeouts are cancelled. VIDEO_WAKE_NATIVE_READY, VIDEO_WAKE_PREWARM and VIDEO_WAKE_MASK_PREPARED separate player readiness and worker latency from mask submission. These are diagnostic timestamps, not display presentation measurements. Native Samsung readiness remains a hard gate, so no first-frame or sub-100 ms guarantee. Device verification required; public release remains unchanged.
