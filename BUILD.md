# OneUIDepthMask v0.3.2 — diagnostic runtime

Unofficial modification of BlueOutside / Dressroom Advanced: https://github.com/BlueOutside/Dressroom-Advanced/tree/7580179633fb6942f689547d3805fd9241424b08 . Retains the upstream source-available license and attribution. Do not sell or paywall this derivative.

The native engine probe and pack loading worked on S916BXXUAGZIF, but on-device depth rendering is not validated. v0.3.2 adds bounded wake retries, native visibility callbacks, display geometry checks using the real display, process filtering, and transition-based diagnostics for rendering, source identity and clock compatibility. SHA-256 identity remains mandatory. The private video and matte are not embedded. Do not install on another firmware or enable simultaneous copies of the upstream hooks.

Builds use the repository Actions secret ONEUIDEPTH_SIGNING for a stable development certificate. This certificate differs from v0.3.1 (ephemeral key) and official upstream. A direct update from v0.3.1 is impossible; preserve existing settings and plan migration before uninstalling anything. After migration, keep this secret unchanged for updates. No signing material is published with artifacts. The CI job builds against the exact upstream revision and verifies APK signature.

Diagnostics: VIDEO_CLOCK_WATCH, VIDEO_WAIT_*, VIDEO_DISPLAY_MISMATCH, VIDEO_SOURCE_GEOMETRY_MISMATCH, VIDEO_SOURCE_HASH_OK, VIDEO_SOURCE_HASH_MISMATCH, VIDEO_SOURCE_UNREADABLE, VIDEO_MASK_SELECTED, VIDEO_DEPTH_APPLIED. A successful build alone does not establish animated depth or verify alignment.
