# v0.6.12 cold editor startup

Baseline: v0.6.11 CI #58, 627903e51653f01ccb70716ae3ba40088c3d21a1.

The user reported lower perceived smoothness. On the S23+, v0.6.11 first pre-draw was 8009.84 ms (5141.35 ms in onCreate, 2868.26 ms after onCreate); warm pre-draws were 1397.04, 1635.90, 1405.45 ms. The speculative AOD provider acquisition took 1050.85 ms and a deferred provider hook group took 624.92 ms. These timings overlap and must not be added as estimated savings. A main-thread stack sample shows p8.a.d waiting on Thread.join. DEX inspection identifies the native ClockManager worker launched in WallpaperApplication's lifecycle callback at Java priority 10. The native join is required; it remains untouched. Shortcut rasterization and AOD class loading were also sampled.

The preview timeout hook is removed: Samsung owns cancellation. The v0.6.11 7500 ms extension did not prevent an earlier cancellation at approximately 5 seconds. The extra module entry animation remains skipped on the native/no-bouncer path. No authentication or video changes.

The legacy speculative resource/provider/widget prefetch worker is opt-in only (debug.oneuidm.enable_editor_warmup=true; disable_editor_warmup wins). Normal demand-driven provider and widget loads remain intact. This is a controlled removal of avoidable contention, with unknown on-device effect. The early cancellation caller and actual frame-commit callback are traced. The existing first-draw marker is pre-draw, not physical display presentation. First cold pre-draw stalls are sampled only if prolonged; disable_stall_trace disables sampling.

Validation: host suites and pinned patch anchors. Android compilation/signature via CI. Device validation remains required. Test four openings after reboot, then repeat with password. For comparison, enable the legacy speculative warmup property, reboot and retest, then restore it to false. Leave native keyguard state and animation settings intact.
