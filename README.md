<div align="center">

# PixelCineRaw

**Hardware-tuned, open-source Android Cinema Camera engineered for pure 10-bit imaging.**  
*Edge-to-edge live OLED monitoring, manual Camera2 sensor control, and zero-jank OpenGL ES 3.0 pipelines.*

[![Release](https://img.shields.io/badge/Release-v2.0.3-F5A623?style=flat-square)](https://github.com/Kunal245/PixelCineRaw/releases)
[![Platform](https://img.shields.io/badge/Platform-Android%2015%2B%20(API%2035)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com)
[![Language](https://img.shields.io/badge/Kotlin-2.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![UI](https://img.shields.io/badge/Jetpack%20Compose-Edge--to--Edge-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white)](https://developer.android.com/compose)
[![Camera](https://img.shields.io/badge/API-Camera2%20%7C%20OpenGL%20ES%203.0-1F2937?style=flat-square)]()
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue?style=flat-square)](https://www.gnu.org/licenses/gpl-3.0)

**[⬇ Download Latest Signed APK (GitHub Releases)](https://github.com/Kunal245/PixelCineRaw/releases)**

</div>

---

## 📸 Interface Showcase (Live Capture on Pixel 9a)

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/viewfinder-hud.png" alt="Edge-to-Edge Viewfinder and 3-Tier Cinema Deck" width="100%" /><br />
      <strong>1. Edge-to-Edge Viewfinder &amp; 3-Tier Deck</strong><br />
      <sub>Dynamic Island telemetry pill, aspect-accurate framing, lens zoom ruler, and one-handed cinema deck.</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/format-popover.png" alt="Format and Color Pipeline Capsule Sheet" width="100%" /><br />
      <strong>2. Format &amp; Color Pipeline Sheet</strong><br />
      <sub>Instant resolution, aspect ratio (<code>16:9</code> / <code>4:3</code> / <code>2.00:1</code> / <code>1:1</code> / <code>3:2</code>), FPS, color space, and codec control.</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/manual-wheels.png" alt="Inertial Vernier Wheels and Live Scopes" width="100%" /><br />
      <strong>3. Vernier Wheels &amp; Live Scopes</strong><br />
      <sub>Precision inertial scrubber dials for EV, ISO, Shutter, WB, and Focus paired with live RGB/Luma histogram.</sub>
    </td>
  </tr>
</table>

---

## ✨ Key Features

### 🎨 Cinema Color Pipelines & Monitoring
- **PIXEL-LOG, HLG10 & HDR10+ (`BT.2020`):** 10-bit `HEVC` capture up to `240–280 Mbps` (ALL-Intra & Long-GOP) with native `HLG10` (`BT.2020 / HLG`) and `HDR10+` (`BT.2020 / ST2084 PQ`) metadata plus flat **PIXEL-LOG** and broadcast **REC.709**.
- **True Live OLED HDR & SDR Viewfinder:** Uses native `RGBA_1010102` EGL surfaces (`EGL_GL_COLORSPACE_BT2020_HLG_EXT` / `PQ_EXT`) with `SurfaceControl` extended range brightness for HDR, and calibrated `sRGB` 1:1 matching for `REC.709` & `PIXEL-LOG`.
- **3D LUT Preview & Bake:** Import `.cube` LUTs for live monitoring or optionally bake them directly into recorded MP4s (automatically bypassed when monitoring HDR).
- **Broadcast Scopes & Assists:** Real-time **RGB / Luma Histogram**, **Luma Waveform**, **Arri-style False Color**, **Focus Peaking**, configurable **Exposure Zebras**, **Rule-of-Thirds**, and electronic horizon leveler.

### 🎛️ Tactile Pro Controls & Optics
- **Aspect-Accurate Framing:** True aspect preview and recording for **`16:9`**, **`4:3 Open Gate`**, **`2.00:1`**, **`1:1`**, and **`3:2`**, plus **`1.33×` / `1.55×` / `2.0×`** anamorphic de-squeeze.
- **180° Cinema Shutter & Clean ISP:** Locked `180°` optical motion blur (`1/48s`, `1/60s`, `1/120s`), `50Hz/60Hz` indoor anti-banding, `EDGE_MODE_OFF` clean ISP (no synthetic oversharpening), and `OFF / OIS / OIS+EIS` stabilization.
- **Inertial Vernier Wheels:** Smooth haptic scrubber dials for **ISO** (with sub-stop `POST_RAW_SENSITIVITY_BOOST`), **Shutter**, **EV Bias**, **WB (Kelvin + Tint)**, and **Manual Focus** with **A → B Rack Focus**.
- **Dynamic Multi-Lens Zoom:** Logarithmic zoom wheel and filtered optical preset pills (`0.5×`, `1×`, `2×`, `5×`) matching the active front or rear sensor.

### ⚡ Hardware-Tuned Thermal & Encoding Engine
- **Single-Pass `GL_RGB10_A2` FBO:** Renders viewfinder, scopes, and encoder frames in `3–4.5ms` on Tensor G4 GPU with optional diagonal sky debanding.
- **Zero-Stall Landscape Encoder Alignment:** Configures `MediaCodec` (`video/hevc`) in native landscape sensor dimensions and applies orientation via `MediaMuxer.setOrientationHint` to avoid Exynos stride stalls.
- **Zero-Allocation Muxing & Quantized A/V Sync:** Pre-allocated `ByteBuffer` pool, monotonic quantized frame timestamps, `60Hz` OLED pacing during recording, and ADPF thermal efficiency.
- **Pro Audio & IMU Sidecars:** Embedded `48kHz` AAC audio, optional buffered `24-bit` uncompressed `.wav` sidecar, USB-C mic detection, and **Gyroflow `.gcsv`** IMU gyro/accel logging.

---

## 🎞️ DaVinci Resolve & Premiere Pro Grading Notes

| Capture Profile | Color Space / Gamma | Recommended NLE Workflow |
| :--- | :--- | :--- |
| **`PIXEL-LOG`** | `Rec.709` gamut · Log curve | Apply a **Color Space Transform (CST)** or custom `.cube` LUT (`Input Gamma: Cineon / Custom Log` → `Timeline: DaVinci Wide Gamut` → `Output: Rec.709`). Grade exposure/contrast first, then saturation. |
| **`HLG10`** | `Rec.2020` gamut · `ARIB STD-B67` (`HLG`) | Set project Color Management to **DaVinci YRGB Color Managed** (`HDR HLG`) or CST `Input: Rec.2020 / Rec.2100 HLG` → `Output: Rec.709 Gamma 2.4` for SDR delivery. |
| **`HDR10+`** | `Rec.2020` gamut · `SMPTE ST 2084` (`PQ`) | Use CST `Input: Rec.2020 / ST 2084` (peak `1000 nits` reference) → `HDR10` mastering timeline, or tone-map down to `Rec.709` with luminance mapping enabled. |
| **`REC.709`** | `Rec.709` gamut · `Gamma 2.4` | Ready for direct editorial cut in Premiere Pro / DaVinci Resolve with zero transform required. |

> [!TIP]
> For **Gyroflow** stabilization, copy the `.mp4` and matching `.gcsv` sidecar together into Gyroflow and ensure `OIS+EIS` is set to `OFF` or `OIS` for cleanest optical lens profiles.

---

## 📱 Hardware Compatibility

| Tier | Devices | Supported Pipeline |
| :--- | :--- | :--- |
| **Target Hardware** | **Google Pixel 9a / 9 / 9 Pro** (`Tensor G4`) | `4K 60fps` 10-bit `HEVC`, `HLG10` / `HDR10+`, `PIXEL-LOG`, Clean ISP, `OIS+EIS` |
| **Supported** | **Pixel 8 / 7 series**, flagship Snapdragon (`Android 15+`) | 10-bit `HEVC`, `HLG10`, manual Camera2 exposure & focus |
| **Fallback** | Generic `Android 15+` (`API 35`) Camera2 devices | Automatic 8-bit `REC.709` fallback when 10-bit HEVC hardware is unavailable |

---

## 🛠️ Build from Source

### Prerequisites
- **Android Studio** (Ladybug / Meerkat or newer)
- **Android SDK 37** (`compileSdk = 37`, `minSdk = 35`)
- **JDK 17**
- Physical Android device with USB Debugging enabled

### Commands
```bash
git clone https://github.com/Kunal245/PixelCineRaw.git
cd PixelCineRaw

# Build signed release or debug APK
./gradlew assembleRelease
# or on Windows PowerShell:
.\gradlew.bat assembleRelease

# Install onto connected device
adb install -r app/build/outputs/apk/release/app-release.apk
```

---

## 🔒 Privacy & Security

- **100% Offline:** Zero `INTERNET` permission — PixelCineRaw never connects to the network.
- **Zero Telemetry:** No analytics, crash reporters, ads, or third-party tracking SDKs.
- **Local-Only Media:** Video clips, `.wav` sidecars, `.gcsv` gyro logs, and imported `.cube` LUTs never leave your device.

---

## 📜 License

Licensed under the **[GNU General Public License v3.0 (GPLv3)](LICENSE)**.  
Any public fork or derivative distribution (including app store binaries) must release complete corresponding source code under GPLv3 and must not misrepresent official **PixelCineRaw** branding.

<div align="center">
<sub>Crafted with ❤️ for mobile cinematographers · <a href="CONTRIBUTING.md">Contributing</a> · <a href="SECURITY.md">Security Policy</a></sub>
</div>
