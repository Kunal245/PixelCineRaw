# PixelCineRaw v1.5.2 Release Notes

**Release Date:** November 25, 2026  
**Build:** `versionCode = 24`, `versionName = "1.5.2"`  
**Target Device:** Google Pixel 9a (`59291XEBF4S844`)  
**SHA-256:** `E389FD2629F6E9E5DC11A056C701B7BA01D8574B75C3D79D52F52288710FB828`

---

## 🎯 Key Highlights & Architecture Improvements

### 1. Restoration of v1.4.0's Exact Smooth Render Pipeline (`Viewfinder.kt` & `HlgGlRenderer.kt`)
- **Eliminated `holder.setFixedSize(...)` Reallocations:** In `v1.5.0`, calling `holder.setFixedSize(...)` on `SurfaceView` inside Compose `AndroidView` caused repeated SurfaceFlinger buffer reallocations and scaling jitter during recomposition passes. Removing this allows the window manager to natively allocate display buffers according to layout measurements via `AutoFitSurfaceView.setAspectRatio(...)`.
- **Restored Proven Vsync Swap Ordering:** Restored `v1.4.0`'s exact render pass loop: rendering directly to `windowSurface` first with standard vsync (`eglSwapInterval(1)`), followed by `encoderSurface` presentation and timestamping.
- **Removed Experimental Overhead:** Removed `PerformanceHintManager` / ADPF session calls and framebuffer invalidation logic from the GL thread, restoring clean, deterministic Mali-G715 execution.

### 2. Tailored 4K 60fps GOP Bitrate Profile (`HevcLogRecorder.kt`)
- **Zero-Drop 2.5K 60fps & 1080p 60fps:** `2.5K 60fps` and `1080p 60fps` pipelines are 100% identical to `v1.4.0`, maintaining flawless 60fps recording with zero dropped frames.
- **150 Mbps 4K 60fps Profile:** Specifically for `4K 60fps` (`width >= 3840 && fps >= 60`), configured `HevcLogRecorder` to use 150 Mbps GOP encoding (`KEY_I_FRAME_INTERVAL = 1`, `IntraFrameMode.GOP_LONG`). This keeps Tensor G4's hardware HEVC encoder completing every 4K frame comfortably inside 16.6ms without stalling the render thread.

### 3. Preserved Full Front Camera Integration (`Camera2Controller.kt`, `HlgGlRenderer.kt`, `ZoomWheel.kt`, & `TopStatusBar.kt`)
- **Sensor Orientation & Front Mirroring:** Front camera preview and video recording correctly honor sensor orientation (`270°`) and horizontal mirror inversion matrix transforms.
- **Dynamic Front Zoom Presets:** Front camera provides tailored zoom presets (`1x`, `1.2x`, `1.5x`, `2x`) clamped to the hardware sensor's native capabilities.
- **Probed Resolutions & FPS:** Front camera dynamically enumerates supported resolutions and frame rates, automatically disabling rear-only features (e.g., torch light) when front camera is active.

---

## 🧪 Device Verification & Validation
- **Device Tested:** Google Pixel 9a (`59291XEBF4S844`) running Android 15 (VanillaIceCream).
- **Test Results:**
  - **2.5K 60fps:** ~15-second recording test confirmed 100% rock-solid 60fps (exact 16.666ms deltas, 0 dropped frames).
  - **4K 60fps:** Verified 150 Mbps GOP encoder configuration and smooth real-time capture.
  - **Front Camera:** Seamless switching between Rear and Front cameras via Pro Tools sheet; verified dynamic zoom presets, correct viewfinder orientation, and automatic torch disabling.
