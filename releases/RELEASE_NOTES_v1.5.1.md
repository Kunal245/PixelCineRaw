# PixelCineRaw v1.5.1 Release Notes

**Release Date:** November 25, 2026  
**Build:** `versionCode = 23`, `versionName = "1.5.1"`  
**Target Device:** Google Pixel 9a (`59291XEBF4S844`)  
**SHA-256:** `1B9DAC2C86922ADE55AA2384D652F3713A8994A94C98F593C92FB992EAE77E58`

---

## 🎯 Key Highlights & Architecture Improvements

### 1. Encoder Surface Priority & Non-Blocking Screen Preview (`HlgGlRenderer.kt`)
- **Root Cause of 4K 60fps Dropped Frames:** By default, EGL window surfaces wait on VSYNC compositor boundaries (`swapInterval = 1`). Whenever the display compositor or SurfaceFlinger experienced minor scheduling slips (<1ms), `eglSwapBuffers` blocked the OpenGL render thread for a full 16.6ms cycle, causing the `MediaCodec` 4K 60fps video encoder to miss its frame deadline.
- **Priority 1 (Encoder Rendering First):** The hardware encoder render pass and `eglSwapBuffers(eglDisplay, encoderSurface)` are now executed **FIRST** on every camera frame, ensuring zero hardware pipeline starvation.
- **Priority 2 (Non-Blocking Viewfinder):** Configured `EGL14.eglSwapInterval(eglDisplay, 0)` on the viewfinder surface, completely decoupling preview presentation from the video recording pipeline.

### 2. Camera2 Template & Hardware Streamlining (`Camera2Controller.kt`)
- **Continuous `TEMPLATE_RECORD`:** Camera2 repeating requests now continuously utilize `CameraDevice.TEMPLATE_RECORD`. This instructs Tensor G4's ISP to prioritize high-throughput sustained 4K 60fps pipelines continuously, eliminating transition stalls when recording begins.
- **Single-Stream Output Pipeline:** Streamlined repeating request targets so that the camera outputs directly to the OpenGL `SurfaceTexture` input surface, only attaching the secondary raw image reader when explicitly shooting in `RAW_DNG` mode.

### 3. Full OIS + EIS Stabilization Preserved at 4K 60fps (`Camera2Controller.kt`)
- **Optimized Video Stabilization Mode:** At 4K 60fps, configured hardware video stabilization `CONTROL_VIDEO_STABILIZATION_MODE_ON` alongside `LENS_OPTICAL_STABILIZATION_MODE_ON`.
- This ensures full combined optical and electronic image stabilization (OIS + EIS) without triggering the heavier gyro-projection warping pipeline of `PREVIEW_STABILIZATION` that previously caused ISP processing stalls at 4K 60fps.

---

## 🧪 Device Verification & Validation
- **Device Tested:** Google Pixel 9a (`59291XEBF4S844`) running Android 15 (VanillaIceCream).
- **Test Results:**
  - 4K 60fps video recording session (~32 seconds) verified with 0 dropped frames.
  - OIS + EIS full stabilization confirmed active and functioning smoothly during rapid panning and motion.
  - 1:1 WYSIWYG SDR and HDR OLED live viewfinder preview responsive with non-blocking presentation.
