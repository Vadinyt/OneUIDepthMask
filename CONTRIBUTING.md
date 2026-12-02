# Contributing to OneUIDepthMask

Thank you for helping improve the module. This is an experimental, firmware-specific derivative of [BlueOutside / Dressroom Advanced](https://github.com/BlueOutside/Dressroom-Advanced).

## Report issues

Use the repository issue templates. Include the exact model and firmware, Android/One UI versions, module and LSPosed versions, wallpaper dimensions, expected behavior, actual behavior, and relevant redacted log lines.

Do not upload proprietary Samsung APKs, personal videos, credentials, signing files or full device dumps. For reproducible visual tests, use original or appropriately licensed sample media.

## Development

- Start from the exact upstream revision documented in [BUILD.md](BUILD.md).
- Preserve native wallpaper playback, still-image behavior and existing settings.
- Keep segmentation, archive validation and bitmap preparation out of SystemUI's main thread.
- Fail closed on incompatible geometry or source identity.
- Add tests for new mask, sampling or geometry behavior.
- Keep private signing material outside the repository.
- Submit focused changes with a clear rationale and verification results.

The build workflow performs unit tests, applies the patch to upstream, compiles the APK and verifies its signature. No build result alone proves device compatibility; document real device testing separately.

## License

Contributions to covered code must follow the [Dressroom Advanced Source-Available License 1.0](LICENSE). Keep original notices and attribution. Distribution must remain free with corresponding source, and modifications must not be presented as official upstream releases.
