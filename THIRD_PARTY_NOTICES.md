# Third-Party Notices

**ProxiTap** includes or links against the following third-party libraries:

## Open-Source Dependencies

| Library | License |
| :--- | :--- |
| `libopus 1.5.2` (vendored under `app/src/main/cpp/opus/`) | BSD-3-Clause |
| `com.google.oboe:oboe` | Apache-2.0 |
| `io.getstream:stream-webrtc-android` | Apache-2.0 (underlying WebRTC: BSD-3-Clause) |
| `androidx.camera:*` (CameraX) | Apache-2.0 (with BSD `libyuv`) |
| `androidx.core:core-ktx`, `androidx.compose.*`, `androidx.navigation:*`, `androidx.lifecycle:*` | Apache-2.0 |
| `io.ktor:ktor-*` (server & client) | Apache-2.0 |
| `com.google.zxing:core` | Apache-2.0 |
| `com.google.android.datatransport:*`, `com.google.firebase:firebase-*` (transitive) | Apache-2.0 |

## Proprietary / Closed-Source Dependencies (Covered by `LICENSE-EXCEPTION`)

- `com.google.mlkit:barcode-scanning`, `barcode-scanning-common`, `vision-common`, `vision-interfaces`, `common`, and `com.google.android.gms:play-services-mlkit-barcode-scanning` — Google ML Kit Terms of Service (`https://developers.google.com/ml-kit/terms`).
- `com.google.android.gms:play-services-base`, `play-services-basement`, `play-services-tasks`, and `com.google.android.odml:image` — Android SDK License (`https://developer.android.com/studio/terms.html`).
