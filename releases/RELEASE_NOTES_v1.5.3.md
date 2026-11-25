# PixelCineRaw v1.5.3 Release Notes

**Release Date:** November 26, 2026  
**Build:** `versionCode = 25`, `versionName = "1.5.3"`  
**Target Device:** Google Pixel 9a (`59291XEBF4S844`)  
**SHA-256:** `C0BB917C93FD2DD515D600B00EE04EAD234D0BB8E91D3CAE09354D0AE8FC912D`

---

## 🎯 Key Highlights & Architecture Improvements

### 1. 30fps Viewfinder / 60fps Recording Split (`HlgGlRenderer.kt`)
- **GPU Thermal Load Reduction by ~50%:** During video recording at `>= 60fps`, `encoderSurface` continues to render and swap at **100% full 60fps** on every frame, while the phone's OLED viewfinder display presentation (`windowSurface`) renders on **every 2nd frame (`frameCount % 2 == 0`)**.
- This halves display fragment shading and SurfaceFlinger composition overhead during extended takes, preventing Tensor G4 and Mali-G715 from thermal throttling.
- **Histogram Sampling Pause:** Live RGB histogram extraction (`glReadPixels` and 256-bin calculation) is automatically suspended while recording, eliminating bus contention and CPU overhead.

### 2. Zero-Allocation Hot Loops & Recomposition Throttling (`HevcLogRecorder.kt`, `Camera2Controller.kt`, & `AudioEngine.kt`)
- **1Hz Recording Metrics:** Video encoder progress updates (`onMetricsUpdate`) are throttled strictly to **1Hz (once per second)** instead of running on every video frame (60Hz). This eliminates up to 60 StateFlow copies and Jetpack Compose screen recompositions per second.
- **15Hz Audio VU Meter:** Audio peak level calculations in `AudioEngine.kt` and `Camera2Controller.kt` are throttled to **15Hz (`66ms`)**, reducing StateFlow allocations from 100/sec to 15/sec.
- **Zero-Allocation PCM Pool:** Replaced per-callback `buffer.copyOf(...)` allocations with a pre-allocated circular pool of 16 reusable `PcmChunk` buffers, completely eliminating GC pressure during audio recording.
- **Primitive Array Reuse:** Replaced transient array allocations in `HlgGlRenderer` and `TimestampIsoMap` with preallocated primitive arrays (`LongArray` and `IntArray`).

### 3. Pre-Allocated Contiguous Storage (`HevcLogRecorder.kt`)
- **`posix_fallocate` Pre-allocation:** Pre-allocates 512MB of contiguous storage via `Os.posix_fallocate(fd, 0, 512MB)` on startup, preventing UFS filesystem block allocation delays mid-take.
- **Exact Box Truncation:** In `stop()`, parses the top-level ISO-BMFF box sizes (`ftyp`, `mdat`, `moov`) and truncates the file via `Os.ftruncate(fd, exactLen)` to the exact byte where the MP4 ends, reclaiming unused preallocated blocks without truncating the `moov` atom.

---

## 🧪 Device Verification & Validation
- **Device Tested:** Google Pixel 9a (`59291XEBF4S844`) running Android 15 (VanillaIceCream).
- **Test Results:**
  - Sustained continuous take (~66 seconds, 3,901 frames) at `2.5K 60fps REC.709` verified with **0 dropped frames** (every delta exactly 16.666ms).
  - Storage pre-allocated 512MB on start and cleanly truncated to `1,273,799,429` bytes on stop.
  - Viewfinder remained responsive and cool with zero Compose stutter or GC stutter.
