# Font module provenance

This module adds named font sets, ordered Unicode-range fallback faces, and self-contained font-set archives. Its role model and ordered fallback behavior are adapted from SandyYuR/fcitx5-android commit `88a664d46ba82712d5457d86c037629c478b042c`; see the repository's LGPL-2.1-or-later license. The Android settings and storage integration is adapted from the Tigcitr implementation and has been adjusted to use Zhongzhou-Goose's `UserConfigFiles`, `ConfigProviders`, `FontProviders`, theme binding, and Material settings entry points.

No third-party font binary or font sample asset is bundled by this change. Imported fonts remain user-provided files in the app-owned font directory and are included in an archive only when a user explicitly exports or shares a font set.
