<div align="center">
  <img src="assets/ProxiTapIcon.png" width="200" height="200" alt="ProxiTap Icon"/>
  <h1>ProxiTap</h1>
</div>

<p align="center">
  <a href="https://github.com/TylerHats/ProxiTap/releases/latest"><img src="https://img.shields.io/github/v/release/TylerHats/ProxiTap?style=flat-square&labelColor=11161F&label=Release&color=10B981&logo=github" alt="Latest release" /></a>
  <a href="https://github.com/TylerHats/ProxiTap/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/TylerHats/ProxiTap/ci.yml?branch=main&style=flat-square&labelColor=11161F&label=Build&logo=github" alt="Build status" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/TylerHats/ProxiTap?style=flat-square&labelColor=11161F&label=License&color=F59E0B" alt="License" /></a>
</p>

ProxiTap is a decentralized peer-to-peer communication and media-sharing app for Android. Designed specifically for off-grid or high-congestion environments (such as group scootering/cycling, hiking, travel, or crowded festivals), ProxiTap runs completely locally over direct device-to-device Wi-Fi. It requires no cellular service, access points, or internet connectivity to keep you and your team in sync.

---

## 🚀 Features

* **Decentralized Peer-to-Peer Networking**: Connect directly using Android **Wi-Fi Aware (NAN)** with Instant Communication Mode, or **Local Hotspot Mode** for maximum device compatibility.
* **Resilient Handshake & Seamless Session Lifecycle**: Automatically retries Wi-Fi Aware discovery, NDP data-path negotiation (`RESET_NDP`), WebSocket signaling, and WebRTC ICE handshakes with live status toasts—and cleanly tears down calls so you can leave and join new lobbies without restarting the app.
* **High-Range 1-on-1 WebRTC Voice**: Ultra-low-latency bidirectional voice calls tunneled over direct UDP (`port 8086`, DSCP EF) with ordered WebSocket fallback, Opus in-band FEC (**8–128 kbps** auto-scaling), optional **10 ms low-latency frames**, active full-size silent **DTX recovery probes**, hardware Acoustic Echo Cancellation (AEC), Noise Suppression (NS), and Discontinuous Transmission (DTX).
* **Group Voice Multi-Speaker Mixer**: **48 kHz Opus VoIP** (`16–48 kbps`) with built-in in-band FEC, per-speaker audio tagging & speaking indicators, simultaneous multi-speaker mixing, Direct UDP (`port 8085`) with WebSocket fallback, AGC, and full mute control.
* **Imperceptible-Delay Stereo Media Sharing**: Listen or watch together over **1-on-1 Mono**, **1-on-1 Bi-Directional**, or **Group Broadcast** lobbies with **48 kHz Stereo Opus `RESTRICTED_LOWDELAY` (CELT)** over Direct UDP (`port 8085`), live zero-resync switching between **10 ms (default)** and **5 ms (ultra-low)** frames, **adaptive 1-frame piggybacked RED** when loss > 1%, **Google Oboe (AAudio MMAP)** + **ADPF** playback, Opus native PLC, and idle silence suppression.
* **Smart Headphone & Earbud Routing**: Automatically detects Bluetooth (Classic SCO/A2DP & LE Audio), USB-C, and 3.5mm wired earbuds/headphones with mid-call hot-plug support, routing playback and mic capture appropriately and allowing one-tap cycling between **Earbuds**, **Speaker**, and **Earpiece**.
* **Bluetooth / Earbud Push-To-Talk (PTT)**: Scoped cleanly to active voice calls; intercepts headset/earbud media buttons (`MediaSession`) to toggle mute without accessibility services or interfering with media playback.
* **Hardened Local Security**: Protects lobbies with PBKDF2-HMAC-SHA256 NAN Pairwise Master Keys (PMKs), SHA-256 PIN verification across both NAN and Hotspot signaling, Wi-Fi Aware link-local address isolation, and authenticated UDP headers.
* **Dynamic Bitrate Scaling & Diagnostics**: Smoothly scales WebRTC Opus encoding between **8 kbps** and **128 kbps** using EMA-smoothed RTT and packet loss with active silent DTX recovery probes and color-coded signal bars.
* **Integrated Web Player & Share Sheet Support**: Open media links via **Share → ProxiTap Web Player** from apps like TikTok, YouTube, or SoundCloud (or browse directly with desktop UA spoofing and persistent cookies) to ensure clean system audio capture even when native third-party apps restrict recording.

---

## 📖 User Guide

### 1. Hosting a Lobby
1. Open the app and configure your display name in Settings if desired.
2. Select your desired network mode (**Wi-Fi Aware** is default and preserves mobile internet connectivity; **Local Hotspot** is available as a fallback).
3. Select the lobby style:
   * **Direct Voice (1-on-1)**: Uses WebRTC over direct UDP relay with hardware echo cancellation.
   * **Group Voice**: Multi-peer WebSocket voice call with real-time speaker mixing and no screen capture permissions required.
   * **Media Sharing**: Broadcasts or bi-directionally shares 48 kHz stereo system audio over direct UDP.
4. Set an optional entry **PIN** and tap **Host a Lobby**.
5. Share the generated **QR Code**, URL link, or allow nearby peers to join via **Search Area**.

### 2. Joining a Lobby
* **Via Search Area (Wi-Fi Aware)**: Tap **Search Area** to discover nearby active ProxiTap lobbies automatically.
* **Via QR Code**: Tap **Join via QR Code** and scan the host's QR code (entering the PIN if protected).
* **Via Deep Link**: Tap a shared `https://pt.htsth.app/join?...` link to launch directly into the lobby.

### 3. Audio Routing & Earbud Push-To-Talk (PTT)
* When wired, USB, or Bluetooth earbuds/headphones are connected, ProxiTap automatically routes playback and microphone capture appropriately for the call mode.
* Tap the bottom-left **Audio Route** button (`Earbuds` / `Speaker` / `Earpiece`) at any time during a call to switch outputs.
* Enable **Bluetooth Button Push-To-Talk** in Settings to toggle microphone mute using the play/pause button on your earbuds during voice calls.

### 4. Broadcasting Media & Web Player
* In a **Media Sharing** lobby, grant Android system audio capture permission when prompted (listen-only guests in one-way lobbies do not need capture permission).
* Tap the **🌐 Web Player** button to browse directly, or use Android's **Share → ProxiTap Web Player** sheet from another app (helpful when native apps disable Android playback capture).
* Logins inside the Web Player are persisted across sessions cleanly.

---

## ⚙️ Technical Architecture & Details

### 1. Networking Infrastructure
* **Wi-Fi Aware (NAN)**: Uses Android's Neighbor Awareness Networking APIs with generation-guarded attach/publish/subscribe lifecycles, `Instant Communication Mode` when hardware-supported, automated NDP retry watchdogs (`RESET_NDP`), and live interface/IPv6 rebinding on reconnect.
* **LocalOnlyHotspot**: Initiates a local soft-AP hotspot on the host and connects clients via `WifiNetworkSpecifier` with gateway discovery and automatic recovery.
* **Signaling**: Embedded Ktor CIO WebSocket server on the host (`port 8080`) with replay buffering, SHA-256 PIN verification, zombie session eviction, non-blocking per-peer audio channels, and dynamic host-IP updates on the client.

### 2. Audio Streaming Protocols
* **1-on-1 Voice (`WebRtcClient` + `UdpProxy` + `WebRtcUdpRelay`)**: Audio-only WebRTC Opus (`useinbandfec=1`, CRLF-safe SDP negotiation) bridged through an ephemeral loopback proxy (`127.0.0.1:0`) and carried peer-to-peer over authenticated Direct UDP (`port 8086`, DSCP `EF` `0xB8`) with automatic ordered WebSocket fallback.
* **Media Sharing (`DirectUdpAudioStreamer` + `MediaStreamer`)**: Streams uncompressed **48 kHz 16-bit Stereo PCM** in **5ms (960-byte)** unfragmented UDP packets on `port 8085` across 1:1 mono, 1:1 bidirectional, and group broadcast lobbies with 32-bit token auth, DSCP `EF` (`0xB8`) WMM Voice priority, and idle digital silence suppression.
* **Low-Latency Playout Engine**: Uses dedicated `THREAD_PRIORITY_URGENT_AUDIO` loops with `USAGE_MEDIA` + `PERFORMANCE_MODE_LOW_LATENCY`, tight adaptive ~20ms `AudioTrack.bufferSizeInFrames` sizing tuned dynamically via `underrunCount`, linear micro-resampling drift catch-up, and 0ms attenuated-frame PLC.

### 3. Connection Health Diagnostics & Congestion Control
* **Ping Polling**: Host and peers exchange periodic `PING` and `PONG` frames every 2 seconds to measure signaling RTT alongside WebRTC RTP and UDP sequence-number packet loss tracking.
* **EMA Smoothing**: Latency and loss metrics are smoothed using an Exponential Moving Average:
  $$\text{SmoothedValue} = (\alpha \times \text{CurrentValue}) + ((1 - \alpha) \times \text{PreviousValue})$$
  *(where $\alpha = 0.35$)*
* **DTX Safeguard**: Detects silence (`hasTraffic = false`) when Discontinuous Transmission (DTX) is active and suspends bitrate adjustments to prevent artificial fluctuations.
* **Dynamic Bitrate Scaling Rules**:
  * **Extreme Strain** (RTT > 220ms or Loss > 8%): Drops Opus encoding bitrate by 2 steps (floor **8 kbps**) to preserve link stability.
  * **Poor Link** (RTT > 120ms or Loss > 4%): Decreases bitrate index by 1 step.
  * **Fair Link** (RTT > 75ms or Loss > 1.5%): Decreases bitrate index by 1 step.
  * **Upscaling**: Requires 2 consecutive excellent intervals (4 seconds of RTT ≤ 45ms and Loss ≤ 0.5%) to step quality back up.

---

## 🛠 Setup & Installation

1. Download the latest APK from the [Releases](https://github.com/TylerHats/ProxiTap/releases) page.
2. Install the APK on your Android device (requires Android 16 / API 36+).
3. **Permissions Required**:
   * **Nearby Wi-Fi Devices & Location**: Required by Android to discover and connect to nearby Wi-Fi Aware / Hotspot peers.
   * **Record Audio**: Required for voice call microphone capture and system media projection audio capture.
   * **Bluetooth Connect**: Required for Bluetooth earbud detection and routing.
   * **Camera**: Required only to scan a host's QR code with **Join via QR Code**.
   * **Notifications**: Required to display the ongoing foreground call control notification.

---

## 📜 Open Source & Licensing

ProxiTap is licensed under the **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)** (`Copyright (C) 2026 Tyler Hatfield`); see [LICENSE](LICENSE). An [additional permission under GPLv3 section 7](LICENSE-EXCEPTION) allows ProxiTap to be linked or combined with Google ML Kit and its transitive Google Play Services / Android ODML client libraries. External contributions to ProxiTap are licensed under `GPL-3.0-or-later` including the `LICENSE-EXCEPTION` section 7 permission.

See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for full dependency license details.

### Open-Source Libraries
- **Opus (`libopus 1.5.2`)** (BSD 3-Clause)
- **Google Oboe** (`com.google.oboe:oboe`, Apache 2.0)
- **WebRTC** (`stream-webrtc-android`, Apache 2.0; underlying WebRTC BSD 3-Clause)
- **Jetpack Compose, AndroidX & Kotlin/Ktor** (Apache 2.0)
- **ZXing & CameraX** (Apache 2.0)

### Proprietary / Closed-Source Dependencies
*(Not open source; covered by the [GPLv3 section 7 exception](LICENSE-EXCEPTION):)*
- **Google ML Kit Barcode Scanning** (`com.google.mlkit:barcode-scanning`, `barcode-scanning-common`, `vision-common`, `vision-interfaces`, `common`, `play-services-mlkit-barcode-scanning`) — closed-source; distributed under the [ML Kit Terms of Service](https://developers.google.com/ml-kit/terms).
- **Google Play Services & Android ODML** (transitive dependencies `play-services-base`, `play-services-basement`, `play-services-tasks`, `odml:image`) — closed-source; distributed under the [Android Software Development Kit License](https://developer.android.com/studio/terms.html).

---

### How this project is built:
_I'm not a classically trained developer. I'm more of a project architect and manager. I work with several AI agents to build out code bases, fix bugs and maintain my projects. I take great care in their design, testing and hardening, though my lack of a traditional software background may show from time to time, so I appreciate all feedback! Everything I post in issues, PRs, emails or chat messages is written directly by me, never an agent._
