# PixelCineRaw v1.5.0 Release Notes

**Release Date:** November 25, 2026  
**Version:** `1.5.0` (`versionCode = 22`)  
**Target Hardware:** Google Pixel 9a (Tensor G4 ISP / Mali-G715) & Modern Android 14+ Devices  
**License:** GPL-3.0  

---

## 🌟 Highlights

PixelCineRaw `v1.5.0` delivers the **Zero-Drop 4K 60fps Performance Optimization** alongside the **Complete Front Camera Orientation & Dynamic Zoom Engine**, ensuring rock-solid frame pacing during intensive 4K 60fps HEVC/Pro recording while making front-facing cinema shooting fully upright, naturally mirrored, and dynamically adapted.

---

### 1. Zero-Drop 4K 60fps Performance Optimization (Zero Video Quality Loss)
- **Capped Viewfinder Surface Buffer at Screen Resolution (`<= 1080p`):**
  - Keeps the `MediaCodec` `encoderSurface` at 100% full native `3840x2160` (4K UHD) while dynamically capping the `AutoFitSurfaceView` buffer (`holder.setFixedSize(previewW, previewH)`) at the smartphone screen's native resolution (`<= 1920x1080` in 16:9 or `<= 1440x1080` in 4:3 Open Gate).
  - Eliminates 75% redundant screen fragment shader work (8.3M pixels -> 2.07M pixels) on the display surface during 4K recording, easily meeting the strict $16.6\,\text{ms}$ frame deadline with zero video recording compression loss.
- **Mali-G715 Tile Memory Invalidation:**
  - Invokes `GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 2, intArrayOf(GL_DEPTH_ATTACHMENT, GL_STENCIL_ATTACHMENT), 0)` directly before `EGL14.eglSwapBuffers` on both the preview and encoder surfaces.
  - Eliminates redundant tile depth/stencil buffer RAM writeback traffic on the Mali-G715 GPU, preserving memory bandwidth for high-bitrate video encoding.
- **Tensor G4 ADPF Clock Lock (`PerformanceHintManager`):**
  - Integrates Android's Application Dynamic Performance Framework (`PerformanceHintManager.createHintSession`) on the GL thread (`PixelCineHlgGl`, `tid = Process.myTid()`) with dynamic target work duration ($16.666\,\text{ms}$ at 60fps, $33.333\,\text{ms}$ at 30fps, $41.666\,\text{ms}$ at 24fps).
  - Reports actual per-frame work duration (`reportActualWorkDuration`) continuously to the Android kernel CPU/GPU frequency governors, preventing governor downclocking or frame-pacing drops during long 4K 60fps takes.
- **SurfaceTexture Sizing & Histogram Throttling:**
  - Guarantees `SurfaceTexture.setDefaultBufferSize` matches the selected hardware stream dimensions.
  - Automatically throttles real-time RGB/luma histogram readbacks (`glReadPixels`) from 10Hz to 8Hz ($125\,\text{ms}$) during 4K 60fps recording, preventing GPU stalls while maintaining responsive exposure telemetry.

---

### 2. Complete Front Camera Orientation, Mirroring, & Dynamic Zoom
- **Fixed Upside-Down Front Camera (180° Inversion Bug):**
  - Replaced inverted front camera rotation with standard upright orientation (`ROTATION_0 -> 0f`, `ROTATION_90 -> -90f`, `ROTATION_270 -> 90f`, `ROTATION_180 -> 180f`), ensuring the front sensor renders right-side up in all orientations.
- **Natural Viewfinder Mirroring (Preview-Only):**
  - Applied horizontal texture scaling (`Matrix.scaleM(previewMatrix, 0, -1.0f, 1.0f, 1.0f)`) exclusively on the preview pass when `isFrontCamera == true`.
  - Kept the encoder pass un-mirrored, ensuring text, logos, and signs in saved MP4 recordings remain natural and readable.
- **Dynamic Zoom Wheel & Presets (`state.zoomPresets`):**
  - Front camera dynamically queries `CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE` and clamps zoom ranges between `1.0f` and `maxZoom` (`2.0f` on Pixel 9a), resetting `zoomRatio = 1.0f` on flip.
  - Zoom pills dynamically adapt from rear quadrant stops (`[0.5, 1x, 2, 5]`) to front sensor presets (`[1x, 1.2, 1.5, 2]`), with tap-hit testing and focal length readouts (`ZoomMath.formatFocalLength(zoom, isFrontCamera)`) calibrated to the 20mm ultra-wide selfie optics.
- **Dynamic Format, Resolution, & FPS Filtering:**
  - On camera flip, queries `StreamConfigurationMap.getOutputSizes` and `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`.
  - Automatically filters format popovers (`supportedResolutions` and `supportedFpsList`), gracefully selecting supported resolutions and frame rates.
  - Automatically disables the hardware torch toggle on front camera since front sensors lack physical flash LEDs.

---

## 📦 Artifact Verification

- **Package File:** `releases/PixelCineRaw-v1.5.0.apk`
- **SHA-256 Checksum:** `d7884543e824fc8ac878e7b1c12f879586a3a5df4504a58d428a8a8b9c4834f4`
