# Changelog

All notable changes to **PixelCineRaw** are documented in this file.

---

## [v3.1.5] — 2026-12-13

### `BT.2408` `203-Nit` Diffuse White Scaling & Deep-Sky Highlight Compression (`HdrToSdrExporter.kt`)
- **Calibrated `0.34` `BT.2408` Exposure & Deep-Sky Shoulder:**
  - Scaled linear `Rec.709` light by `0.34` (instead of `0.50`) so `203-nit` sunlit skies and walls sit cleanly in the rich `0.55–0.72` mid-highlight zone rather than washing out toward `0.95`.
  - Added a `pow(yScaled, 1.14)` shadow/midtone contrast anchor with a `smoothstep(0.0, 0.025, yScaled)` ink-black toe, followed by `yContrast / (1.0 + yContrast * 1.65)` + gentle specular extension (`1000-nit` peaks rolling off cleanly without clipping), proportional RGB scaling with `+10%` linear vibrancy, and `v3.1.4`'s halo-free per-pixel decoding (`COLOR_RANGE_LIMITED`, zero `LTM`).

---

## [v3.1.4] — 2026-12-13

### Halo-Free Pure Per-Pixel `BT.2446` Global Tone-Mapping & Exact `PQ` Pedestal (`HdrToSdrExporter.kt`)
- **Eliminated Hardware `LTM` White Edge Halos:**
  - Removed `MediaFormat.KEY_COLOR_TRANSFER_REQUEST = COLOR_TRANSFER_SDR_VIDEO` from the `MediaCodec` decoder so raw 10-bit `PQ / HLG` streams decode directly into OpenGL ES 3.0 without hardware local tone-mapping (`LTM`) white halos along high-contrast tree-to-sky boundaries.
- **Pure Per-Pixel Global Luminance Tone-Mapping & Ink-Black Pedestal:**
  - Applied `DataSpace`-aware 10-bit limited-range `PQ` pedestal normalization (`[64/1023 .. 940/1023]` → `[0.0 .. 1.0]`) prior to `ST.2084` / `HLG` EOTF decoding to linear `Rec.2020`, converted via exact `Rec.2020 -> Rec.709` (`max(rgb709, 0.0)`), and applied pure per-pixel global luminance compression (`Y_sdr = Y / (1.0 + Y * 0.22)` with a smooth highlight knee above `0.75`, proportional RGB scaling, and `+6%` natural color vibrancy) followed by `Rec.709` OETF and `COLOR_RANGE_LIMITED` encoding.

---

## [v3.1.3] — 2026-12-13

### Hardware `COLOR_TRANSFER_SDR_VIDEO` Tone-Mapping & PQ Limited-Range Black Pedestal Fix (`HdrToSdrExporter.kt`)
- **Native Hardware HDR-to-SDR Tone-Mapping on Pixel/Tensor (`KEY_COLOR_TRANSFER_REQUEST`):**
  - Configured the `MediaCodec` 10-bit HEVC decoder with `MediaFormat.KEY_COLOR_TRANSFER_REQUEST = MediaFormat.COLOR_TRANSFER_SDR_VIDEO` (API 31+), activating hardware `HDR10+ PQ / HLG Rec.2020 -> Rec.709 SDR` tone-mapping onto `SurfaceTexture` with a clean OpenGL ES 3.0 pass-through blit when reported by the decoder/DataSpace.
  - Added automatic `DataSpace.getRange()`-aware fallback tone-mapping when a device leaves `ST.2084` / `HLG` active: normalizes `64/1023` (`0.06256..0.9188`) pedestal only on `RANGE_LIMITED` streams (preserving true `0.0..1.0` range on `RANGE_FULL` streams), decodes to ITU-R `BT.2408` (`203 nits = 1.0`), and applies an ink-black shadow toe + calibrated filmic SDR S-curve.
- **Exact `COLOR_RANGE_LIMITED` Encoder Alignment:**
  - Standardized the 8-bit `H.264/HEVC` SDR encoder (`35 Mbps`, `COLOR_STANDARD_BT709`, `COLOR_TRANSFER_SDR_VIDEO`) on `MediaFormat.COLOR_RANGE_LIMITED` to match Android EGL `Surface` → hardware YUV range conversion cleanly, eliminating `v3.1.2` full/limited range washout.

---

## [v3.1.2] — 2026-12-13

### Deep Ink Blacks (`COLOR_RANGE_FULL`), Shadow Toe & Punchy ACES Filmic S-Curve (`HdrToSdrExporter.kt`)
- **Fixed Lifted Gray Blacks & Flat Contrast in `IG SDR` Exports:**
  - Configured the hardware `H.264` SDR encoder and `MediaMuxer` with `MediaFormat.KEY_COLOR_RANGE = MediaFormat.COLOR_RANGE_FULL` (matching full-range `0.0..1.0` OpenGL ES output so `0` black is never lifted to `16/255` gray).
  - Added a crisp shadow toe (`mix(0.28, 1.0, smoothstep(0.0, 0.035, y))`) so dark clothing and shadows anchor cleanly to `0.000` ink black.
  - Upgraded the luminance tone-mapper to an ACES-inspired filmic SDR S-curve (`(y * (2.51 * y + 0.03)) / (y * (2.43 * y + 0.59) + 0.14)` for `100-nit = 1.0` reference white) with `+10%` chroma vibrancy boost and proportional primary soft-knee above `0.85`.

---

## [v3.1.1] — 2026-12-13

### Luminance-Preserving `PQ/HLG -> Rec.2020 -> Rec.709` Tone Mapping (`HdrToSdrExporter.kt`)
- **Fixed Saturated Red Washout & Highlight Blowout in `IG SDR` Exports:**
  - Decoded `ST.2084 PQ` and `HLG` directly to Linear `Rec.2020` normalized so `100 nits` diffuse white = `1.0` (`1000 nits = 10.0`).
  - Applied the exact `Rec.2020 -> Rec.709` linear matrix with clean non-negative soft-clamp (`max(rgb709, 0.0)`), removing the previous gray-axis desaturation that washed vibrant reds into pastel pink.
  - Replaced per-channel / lifted curve mapping with luminance-preserving Reinhard-Extended roll-off (`y = 0.65 * Y_709 + 0.35 * max(R,G,B)`, `ySdr = y * (1.0 + y / 100.0) / (1.0 + y)`, proportional `R:G:B` scaling + soft primary knee above `0.85`) and standard `BT.709` OETF encoding (`4.5 * v` below `0.018`, `1.099 * pow(v, 0.45) - 0.099` above).

---

## [v3.1.0] — 2026-12-13

### Anytime 1-Tap `IG SDR` (Instagram-Safe Cinema Rec.709 SDR Exporter) & In-App Playback Gallery
- **Hardware-Accelerated `HDR10+ -> Cinema Rec.709 SDR` Transcoder (`HdrToSdrExporter.kt`):**
  - Added `HdrToSdrExporter.kt` using `MediaExtractor` + `MediaCodec` hardware 10-bit HEVC decoder (`Surface` → `SurfaceTexture`) + OpenGL ES 3.0 `PQ / HLG → Linear Rec.2020 → Filmic Highlight-Roll-Off Shoulder → Rec.709 SDR` shader + `MediaCodec` 8-bit `H.264` High Profile (`35 Mbps` VBR, `BT.709` / `SDR_VIDEO` / `LIMITED` color tags) + `MediaMuxer` with lossless original audio track passthrough and preserved orientation metadata.
  - Compresses `100..1000 nits` (`0.10..1.00` linear Rec.2020) smoothly into `0.78..1.00` `Rec.709` SDR with an anchored `0.000` black toe, hue-selective skin-tone protection, soft Rec.2020 → Rec.709 gamut compression, and triangular 8-bit IGN dither so skies and windows never clip on Instagram Stories.
  - Saves `<OriginalName>_IG_SDR.mp4` into `/sdcard/Movies/PixelCineRaw` via `MediaStore` while keeping the `1000-nit HDR10+` / `HLG10` recording pipeline and original master clip 100% pure and untouched.
- **In-App Clip Gallery & Video Playback Viewer (`PlaybackScreen.kt`, `CinemaViewModel.kt`, `CinemaScreen.kt`):**
  - Wired the gallery thumbnail button (`LastClipGalleryButton`) to an in-app `PlaybackScreen` powered by `TextureView` + `MediaPlayer` with HDR/SDR window color-mode matching, seekbar transport, color profile telemetry badge (`HDR10+ PQ` / `HLG10` / `REC.709 SDR`), horizontal clip strip for browsing any clip in `Movies/PixelCineRaw`, and a 1-tap **`IG SDR`** export pill with `0%–100%` progress indicator, completion Toast, and instant `Intent.ACTION_SEND` share sheet.

---

## [v3.0.2] — 2026-12-08

### Calibrated `-0.7 EV` Highlight-Safe Metering Bias & Deep Haze-Free Filmic Contrast
- **Calibrated `EV +0.0` Hardware Exposure Bias (`Camera2Controller.kt`):**
  - Added a **`-0.7f` EV hardware bias** (`baseCinemaEvBias = -0.7f`) on top of the user's HUD `evCompensation` slider whenever `IspMode.CINEMA`, `HDR10+`, or `HLG10` is active (clamped cleanly to `CONTROL_AE_COMPENSATION_RANGE`), keeping the HUD indicator centered at **`+0.0`** so bright walls, skies, and windows expose cleanly without highlight blowout.
- **Deep Haze-Free Filmic Contrast Curve (`HlgGlRenderer.kt` — `0` Extra Texture Fetches):**
  - Strengthened `applyTonemapFilmicHdrSCurve` and `applyTonemapFilmicHdrSCurveScalar` (`uHardwareFlatTonemap == 1`) with a deeper `0.000` true black toe (`0.0..0.08` smoothstep + `0.010` floor subtraction) and a richer lower-midtone filmic power curve (`pow(x, 1.18)` across `0.01..0.42` linear) before the `4.0 -> 1.0` logarithmic highlight shoulder, eliminating milky haze in dark walls and stairs while keeping bright highlights unclipped.

---

## [v3.0.1] — 2026-12-08

### Cold-Launch `LUT: OFF` Black Viewfinder Fix (`HlgGlRenderer.kt`)
- **Dedicated `GL_TEXTURE2` `GL_TEXTURE_3D` Initialization & Unconditional Binding (`HlgGlRenderer.kt`):**
  - Initialized the `33×33×33` `GL_RGB10_A2` `GL_TEXTURE_3D` object (`CinemaLutPreset.OFF` identity LUT when `OFF`, or persisted active LUT) on dedicated texture unit **`GL_TEXTURE2`** (`GL_LINEAR` + `GL_CLAMP_TO_EDGE`) during GL shader/texture setup and preview surface creation (`syncLutBindingsOnActiveContext`), and bound `glUniform1i(uLut3DLoc, 2)` unconditionally on every `drawQuad()` draw call—even when `LUT` starts in `OFF`.
  - Prevents Mali-G715 OpenGL ES 3.0 `sampler3D uLut3D` from defaulting to unit `0` and colliding with `samplerExternalOES sTexture` on `GL_TEXTURE0`, guaranteeing an immediate live camera preview on frame #1 at cold launch with `LUT: OFF`.

---

## [v3.0.0] — 2026-12-08

### Cinema-Grade `33×33×33` `GL_TEXTURE_3D` Engine & 7 Built-In Cinema LUTs
- **Procedural `33×33×33` `GL_TEXTURE_3D` LUT Engine (`CinemaLutEngine.kt` & `HlgGlRenderer.kt`):**
  - Added `CinemaLutPreset` enum (`OFF` + **7 built-in cinema-grade 3D LUTs** packed into 10-bit `GL_RGB10_A2` `33×33×33` `GL_TEXTURE_3D` with `GL_LINEAR` hardware trilinear filtering and `GL_CLAMP_TO_EDGE`):
    1. `MODERN CINE` (`MODERN` — Default Flagship Look): Alexa 35 / Venice 2 inspired lush subtractive chromatic density, neutral-slate `0.000` blacks, crisp highlights, and luminous skin tones.
    2. `ARRI K1S1` (`K1S1`): Alexa Classic Rec.709 filmic shoulder roll-off, creamy skin tones, and organic deep foliage greens.
    3. `KODAK 2383` (`2383`): 35mm theatrical print film emulation with warm golden highlights, cyan-teal shadows, and silver-halide S-curve contrast.
    4. `TEAL & ORANGE` (`TEAL`): Hollywood blockbuster split-tone separation with cyan-teal shadows and protected warm skin/amber highlights.
    5. `BLEACH BYPASS` (`BLEACH`): Gritty silver-retention high contrast with desaturated midtones and deep charcoal blacks.
    6. `TOKYO NOIR` (`NOIR`): Night-cinema midnight-blue shadows with controlled cyan/magenta neon highlight roll-off.
    7. `PORTRA 400` (`PORTRA`): Warm indie portrait film with soft pastel highlights, warm honey midtones, and open shadow latitude.
  - Upgraded `HlgGlRenderer.kt` shaders to `#version 300 es` (`GL_OES_EGL_image_external_essl3` + native `sampler3D`) applying the 3D LUT via **1 single hardware `texture(uLut3D, ...)` lookup** in perceptual `Rec.709` space while preserving `> 1.0` HDR specular headroom cleanly across `HDR10+`, `HLG10`, `PIXEL-LOG`, and `REC.709`.
- **Cinema LUT Selector Sheet, Intensity & Burn-In Control (`BottomControlBar.kt`, `CinemaScreen.kt`, `ProToolsDrawer.kt`, `CameraSettingsRepository.kt`):**
  - Wired the bottom `LUT` pill (`OFF` / `MODERN` / `K1S1` / `2383` / `TEAL` / `BLEACH` / `NOIR` / `PORTRA`) to the upgraded `QuickLutSelectorTray` featuring all 7 cinema presets, **`50% / 75% / 100%` LUT Intensity**, and **`BURN-IN / PREVIEW ONLY`** toggle persisted in `CameraSettingsRepository` (with `.cube` 3D LUT upload support in `ProToolsDrawer`).

---

## [v2.9.1] — 2026-12-08

### Haze-Free Filmic HDR Contrast (`TonemapCurve`) & Silky Cinema Auto-Exposure Smoothing
- **Haze-Free True `0.000` Black Toe & Punchier Filmic HDR S-Curve (`HlgGlRenderer.kt` — `0` Extra Texture Fetches):**
  - Updated `applyTonemapFilmicHdrSCurve` and `applyTonemapFilmicHdrSCurveScalar` (when `uHardwareFlatTonemap == 1`) with a smooth `0.0..0.06` black-toe anchor and hardware shadow-lift floor subtraction so dark shadows and stairs anchor cleanly to deep, ink-rich black with zero milky haze.
  - Steepened midtone contrast (`+18%` across `0.08..0.65` linear) and added `+8%` midtone filmic saturation while keeping the `4.0 -> ~1.06` logarithmic highlight shoulder 100% intact for unclipped window highlights.
- **Silky Cinema Auto-Exposure (`AE`) Smoothing (`Camera2Controller.kt` & `HlgGlRenderer.kt`):**
  - Widened default `AeMeteringMode.CENTER` `CONTROL_AE_REGIONS` from `38%` to `65%` central metering weight so bright peripheral windows don't trigger erratic AE jumps during pans.
  - Added an optical AE transition damper in `Camera2Controller.onCaptureCompleted` tracking `ISO * SENSOR_EXPOSURE_TIME` and applying a `~0.45s` exponential low-pass gain (`uExposureSmoothGain` in linear `Rec.2020`, clamped `0.65..1.55`) whenever hardware AE jumps `> 4%` between frames.

---

## [v2.9.0] — 2026-12-08

### Hardware 32-Point Log `TonemapCurve` Wide DR, iPhone-Style Tap-to-Focus Auto-Resume & Front Camera Landscape Fix
- **True Cinema-Grade Hardware `TonemapCurve` Wide Dynamic Range (`CameraSpecs.kt`, `Camera2Controller.kt`, `HlgGlRenderer.kt`):**
  - Probed `TONEMAP_AVAILABLE_TONE_MAP_MODES` and `TONEMAP_MAX_CURVE_POINTS` per sensor (`65` max curve points on Pixel 9a sensors) and added a cached **32-point Log-Encoded Hardware `TonemapCurve`** (`ln(1 + 3.8 * x^0.68) / ln(4.8)`) activated when `IspMode.CINEMA` or `PIXEL-LOG` runs on `STANDARD` streams—lifting linear sensor shadows (`0.001..0.05 -> 0.022..0.257`) and compressing upper highlights (`0.25..1.00 -> 0.580..1.000`) inside the ISP before quantization at `EV 0.0` (eliminating the `-1.0 EV` SDR shadow penalty), while falling back cleanly to `TONEMAP_MODE_FAST` on `STOCK`/`CLEAN`.
  - Passed `uHardwareFlatTonemap = 1` to `HlgGlRenderer.kt` (`0` extra texture fetches) to invert the hardware log curve back to `~4.0x` extended linear `Rec.2020` light and shape it through `applyTonemapFilmicHdrSCurve` (`0.000` black toe, crisp midtone contrast, smooth `4.0 -> 1.0` shoulder into `HDR10+` PQ / `HLG10`).
- **iPhone-Style Tap-to-Focus Auto-Resume vs. Long-Press `AE/AF LOCK` (`Camera2Controller.kt`, `Viewfinder.kt`):**
  - Single tap (`< 450ms`) sets `CONTROL_AF_REGIONS` + `CONTROL_AE_REGIONS`, triggers a fast `CONTROL_AF_TRIGGER_START` pull, and **automatically returns to `CONTROL_AF_MODE_CONTINUOUS_VIDEO` after `2.5 seconds`** (keeping the tapped metering region active) and fades out the amber reticle cleanly with no permanent `AF LOCKED` badge.
  - Long-press (`>= 450ms`) triggers haptic feedback and engages persistent `AE/AF LOCKED` (`CONTROL_AF_MODE_AUTO` + `CONTROL_AE_LOCK = true`) until unlocked.
- **Front Camera Upright & Mirrored Across All 4 Rotations (`HlgGlRenderer.kt`, `Camera2Controller.kt`):**
  - Fixed `LENS_FACING_FRONT` relative GL rotation in `computePreviewMatrix`, `computeBlitPreviewMatrix`, and `computeLandscapeEncoderMatrix` using `(sensorOrientation + displayDegrees) % 360` with screen-space horizontal mirror (`X -> 1.0 - X` after rotation), plus synced `computeVideoOrientationHint()` and `computeTapMeteringRectangle()` across `ROTATION_0`, `ROTATION_90`, `ROTATION_180`, and `ROTATION_270`.

---

## [v2.8.1] — 2026-12-01

### Deterministic Viewfinder Aspect, Rotation Matrix Sync & Portrait/Landscape HUD Layout
- **Surface-Consistent GL Rotation & Sizing (`HlgGlRenderer.kt`, `Camera2Controller.kt`, `MainActivity.kt`):**
  - Added `resolveEffectivePreviewRotation()` inside `HlgGlRenderer.renderFrame()` (for both FBO blit and direct passes) so EGL surface dimensions `(w, h)` strictly enforce orientation polarity (`w < h` -> `ROTATION_0/180`, `w > h` -> `ROTATION_90/270`), preventing narrow strip squishing or sideways frames during orientation transitions.
  - Fixed `Camera2Controller.getDisplayRotation()` to stop calling `applicationContext.display` (which threw `UnsupportedOperationException` on Android 11+) and instead track Activity display rotation (`MainActivity.currentDisplayRotation()`) + `DisplayManager.getDisplay(Display.DEFAULT_DISPLAY)` + `onPreviewSurfaceSizeChanged()`.
- **Synchronous Aspect-Accurate Viewfinder & Bounded Monitoring Overlays (`Viewfinder.kt`, `AutoFitSurfaceView.kt`, `MonitoringOverlays.kt`):**
  - Derived `isPortrait` deterministically from live `BoxWithConstraints` container bounds across `Viewfinder`, `MonitoringOverlays`, and `CinemaScreen` with explicit `matchHeightConstraintsFirst` (`9:16` upright in Portrait matching `orientationHint = 90` 1:1 WYSIWYG, `16:9` in Landscape), synchronized `AutoFitSurfaceView.setAspectRatio` directly in `AndroidView.update`, and added `onSurfaceSizeChangedListener`.
  - Kept `GridOverlay()` and `FrameGuideOverlay()` locked to the exact active video frame boundaries without bleeding into letterbox/pillarbox bars.
- **Responsive Landscape HUD Spacing (`CinemaScreen.kt`, `MonitoringOverlays.kt`, `AndroidManifest.xml`):**
  - Updated Landscape bottom parameter deck (`start = 16.dp, end = 128.dp`), active dial popover, and `MovableHistogramHUD` (`end = 132.dp`) to stay clear of the right shutter/lock/flip side deck and display cutout, and added `smallestScreenSize` to `MainActivity` `configChanges`.

---

## [v2.8.0] — 2026-12-01

### iPhone-Grade Everyday HDR Look (`HlgGlRenderer.kt` — `0` Extra Texture Fetches, `2ms` GPU Safe)
- **Filmic HDR Micro-Contrast S-Curve (`applyAdaptiveShadowHighlightLatitude`):** Refined linear `Rec.2020` tone shaping to anchor deep shadows (`0.004–0.075`) cleanly with zero milky haze while keeping the `0.000` black floor untouched, applying a crisp `+10%` luminous lift to midtones (`0.12–0.50`), and rolling off bright highlights smoothly above `0.65` (with backlit compression above `0.50`).
- **Zero-Fetch `dFdx / dFdy` Hardware Derivative Micro-Clarity (`applyDerivativeMicroClarity`):** Enabled `GL_OES_standard_derivatives` in `FRAGMENT_SHADER_CODE` to compute perceptual `sqrt(yLin)` hardware derivatives (`+0.16` strength, halo soft-clamped, gated below the shadow noise floor `0.018` and smooth sky/wall ramps, and tapered at high ISO) so eyes, hair, foliage, and fine textures stay razor-sharp with `EDGE_MODE = OFF` at `0` extra texture fetches.
- **Selective Color Vibrance (`applyCinemaColorScience`):** Added `+12%` selective saturation vibrance on low/mid-saturation blues, greens, and warm tones while protecting human skin tones (`1.0 - skinWeight`), neutrals, and extreme primaries (`purity > 0.78` soft-knee).

---

## [v2.7.0] — 2026-12-01

### Full Long-Session Recording Optimization (`HlgGlRenderer.kt`, `HevcLogRecorder.kt`, `Camera2Controller.kt`, Compose UI)
- **Zero GL Readback Stalls & Single-Tap `ISP: CINEMA` (`HlgGlRenderer.kt`):**
  - Guarded `extractHistogram()` against active recording (`isRecordingActive || encoderEglSurface != null`) so zero `glReadPixels` / PBO readbacks occur while filming, throttled idle preview readback to `<= 5 Hz` (`200ms`), and removed per-frame `eglQuerySurface` IPC calls and per-frame `checkGlError` stalls in `renderFrame()`.
  - Removed the `RGBA16F` ping-pong temporal FBO pass and 4 diagonal texture fetches in `applyCinemaIspPass`, unifying `STOCK`, `CLEAN`, and `CINEMA` on a **Single-Tap (`0` extra texture fetches)** shader while preserving `v2.6.3` color science, skin-tone protection (`applyCinemaColorScience`), adaptive shadow-highlight latitude (`applyAdaptiveShadowHighlightLatitude`), `0.000` PQ black floor, `800 -> 1000 nit` highlight soft-knee, and `subFloorNeutral < 0.028`.
- **Zero-Copy `MediaMuxer` + Dedicated Background Writer (`HevcLogRecorder.kt`, `CinemaState.kt`, `TopStatusBar.kt`):**
  - Replaced `HandlerThread` with a dedicated single-thread `ExecutorService` (`Process.THREAD_PRIORITY_MORE_FAVORABLE`) and implemented a **zero-copy `MediaCodec` `outputBuffer` -> `MediaMuxer.writeSampleData`** path using pooled `WriteSample` objects (`writeSamplePool`), with automatic ring-buffer fallback under UFS flash backpressure so `MediaCodec.onOutputBufferAvailable` never stalls.
  - Set `2.5K / 4K 60fps` default Auto bitrate to **`100 Mbps`** (`80 Mbps` at `1080p`), updated `FormatColorQuickSheet` bitrate presets to `50M / 80M / 100M / 150M`, and honored manual `50–280 Mbps` selections without overriding upward.
- **Eliminated Compose Recomposition Storms (`Camera2Controller.kt`, `SystemTelemetryMonitor.kt`, `MainActivity.kt`, `CinemaScreen.kt`, `TopStatusBar.kt`, `BottomControlBar.kt`, `MonitoringOverlays.kt`, `Viewfinder.kt`):**
  - Isolated `recordingTimerSeconds` (`1 Hz`), `audioLevels` (`<= 8 Hz`, quantized `1 dB`), and `histogramData` (paused while recording) into dedicated `StateFlow`s collected only by leaf composables (`RecordingTimecodeText`, `CompactStereoVuMeter`, `MovableHistogramHUD`, `LumaWaveformHUD`).
  - Removed `120 Hz` `rememberInfiniteTransition` loops from `CinemaShutterButton` (`RecCorePulse`) and `DynamicIslandTelemetryCapsule` (`CapsuleTallyPulse`), scoped `MainActivity` state observation via `distinctUntilChanged()`, and deduplicated `SystemTelemetryMonitor` / AE / AF readout emissions so `RenderThread` stays quiescent during long recordings.

---

## [v2.6.3] — 2026-12-01

### Sustained `60fps` Thermal Fix: Fast `5-Tap` Zero-`exp()` Diagonal Chroma Filter (`HlgGlRenderer.kt`)
- **Restored Fast `5-Tap` Diagonal Chroma Filter (`applyCinemaIspPass`):** Replaced the 9-tap dual-ring + 8 `exp()` loop with `v2.4.1`'s thermal-friendly **4 diagonal `±4.5 texel` taps (`5` total samples including center)** and fast linear weights (`max(0.0, 1.0 - abs(ySample - yCenter) * 16.0)`) fused with motion-gated temporal chroma history (`alpha <= 0.62`), eliminating Mali-G715 thermal throttling past the 9-second burst limit during sustained `2.5K 60fps HDR10+` recording.
- **Preserved Full `v2.6.2` Color & Latitude Pipeline:** Retains the pitch-black `subFloorNeutral < 0.028` floor (full natural color in all real shadows), `applyAdaptiveShadowHighlightLatitude` (`0` extra texture fetches), and `applyCinemaColorScience` (skin-tone protection + Rec.2020 deep-color gamut soft-compression).

---

## [v2.6.2] — 2026-12-01

### Pitch-Black Sensor Floor (`yPost < 0.028`) & Full Shadow Color Restoration (`HlgGlRenderer.kt`)
- **Lowered `subFloorNeutral` Ceiling to `0.028` (`applyCinemaIspPass`):** Narrowed `subFloorNeutral` from `smoothstep(0.035, 0.095, yPost)` down to `smoothstep(0.008, 0.028, yPost)`, restoring **100% natural color** to all real shadows (`yPost > 0.028`) while keeping pitch-black covered-lens dark current (`yPost < 0.025`) neutral and letting the 9-tap dual-ring + temporal `Cb/Cr` denoiser eliminate low-light RGB color speckles cleanly.

---

## [v2.6.1] — 2026-12-01

### Wide Dual-Ring Edge-Aware `Cb/Cr` Chroma-Only Denoiser (`HlgGlRenderer.kt`)
- **8-Tap Dual-Ring Edge-Aware `Cb/Cr` Denoiser (`applyCinemaIspPass`):** Upgraded `ISP: CINEMA` at `uIso > 200` to sample an **8-tap dual-ring (`±2.5` cardinal + `±5.5` diagonal texels, `9` total samples including center)** `Cb/Cr` neighborhood weighted by exponential luma similarity (`exp(-abs(ySample - yCenter) * 28.0)`), eliminating pixel-to-pixel red/green/blue chroma confetti on dim walls and low-light shadows (`y = 0.095..0.42`) without color bleeding across sharp edges.
- **Low-Light Motion-Gated Temporal Chroma Fusion (`alpha <= 0.68`):** Fused the wide dual-ring spatial `Cb/Cr` average with motion-aligned temporal chroma history (`alpha` up to `0.68` when `abs(yCenter - hist.r) < 0.035`), scaled across low-light shadows (`y < 0.42`) and high `isoNorm` while keeping **100% crisp full-resolution optical luminance `Y`** and **100% true color saturation** above `0.095` (zero desaturation, zero shadow crush).

---

## [v2.6.0] — 2026-11-30

### Cinema Color Science (`Skin-Tone Protection + Deep-Color Gamut Compression`) & Adaptive Shadow-Highlight Latitude (`HlgGlRenderer.kt`)
- **Adaptive Shadow-Highlight Latitude (`0` Extra Texture Fetches):** In `ISP: CINEMA` mode, computes a smooth local luminance estimate (`yLocal`) from the already-sampled center + 4 diagonal taps in linear `Rec.2020` space before `applyHdrPhotographicHighlightRollOff`:
  - Gently lifts deep mid-shadows (`yLin` between `0.015` and `0.18`) by up to `+12%` using a smooth logarithmic toe curve (`applyAdaptiveShadowHighlightLatitude`) that leaves the `0.000` black floor and `subFloorNeutral` completely untouched.
  - Gently compresses bright backlit regions (`yLocal > 0.45`) before the `800 -> 1000 nit` highlight soft-knee so faces in front of bright windows or sunsets stay well-exposed while skies retain rich detail.
- **Cinema Color Science (`applyCinemaColorScience`):** Operates in linear `Rec.2020` space prior to `PQ` / `HLG` / `PIXEL-LOG` OETF encoding:
  - **Hue-Selective Skin-Tone Protection:** Detects warm flesh-tone hues (`atan(b - g, r - g)` in the natural human skin vector) and subtly stabilizes chroma saturation and hue against harsh LED/fluorescent shifts while preserving luminance.
  - **Deep-Color Gamut Soft-Compression:** Applies a smooth `Rec.2020` gamut knee (`purity > 0.78`) on extreme saturated primaries (neon signs, red tail-lights, electric blue LEDs) so intense colors roll off smoothly into `10-bit Rec.2020` without clipping.

---

## [v2.5.0] — 2026-11-30

### `150 Mbps` VBR HEVC Bitrate Headroom, Hardware OIS + Preview EIS Sync & Anti-Breathing Tap-to-Focus Lock (`HevcLogRecorder.kt`, `Camera2Controller.kt`, `Viewfinder.kt`, `CinemaState.kt`)
- **High-Motion `150 Mbps` VBR `HEVC Main10` Headroom (`HevcLogRecorder.kt`, `CinemaState.kt`):** Increased target encoding bitrate for `2.5K` / `4K` `60fps` `10-bit` (`HDR10+`, `HLG10`, `PIXEL-LOG`) to **`150 Mbps`** (and `100 Mbps` at `1080p 60fps`) using `MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR` with automatic fallback to hardware default/`CBR` and `4 MB` zero-GC video ring buffers (`VIDEO_POOL_CAPACITY = 16`), eliminating macro-blocking on fine low-light grain, foliage, and fast motion.
- **Hardware OIS + Cinema Preview EIS Sync (`Camera2Controller.kt`):** Explicitly enabled `CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON` alongside `CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION` (defaulting `StabilizationMode` to `OIS_EIS`) with graceful runtime fallback to `CONTROL_VIDEO_STABILIZATION_MODE_OFF` if unsupported at `60fps`—delivering jitter-free handheld pans without extra FOV crop.
- **Touch-to-Focus + Anti-Breathing Focus Lock (`Camera2Controller.kt`, `Viewfinder.kt`):** Fixed portrait/landscape/zoom coordinate mapping for `CONTROL_AF_REGIONS` and pinned `tapToFocus` into `FocusMode.LOCKED` (`CONTROL_AF_MODE_AUTO` + `CONTROL_AF_TRIGGER_START`) with `CONTROL_AF_STATE` convergence tracking, a subtle corner-bracket reticle + persistent `"AF LOCKED"` lock pill, and one-tap lock badge or double-tap viewfinder return to `CONTROL_AF_MODE_CONTINUOUS_VIDEO`.

---

## [v2.4.1] — 2026-11-30

### Thermal-Optimized `ISP: CINEMA` (`~80%` Fewer Texture Fetches, `1-Tap` Temporal, Daylight Auto-Bypass) (`HlgGlRenderer.kt`)
- **5-Tap Diagonal Chroma Cleaner (`applyCinemaIspPass`):** Replaced the `8+8` (`16`-tap) inner/outer neighbor loop with **4 diagonal `±4.5 texel`** edge-aware `Cb/Cr` samples (`5` total samples including `center`), computing halo-free optical luminance clarity from those same diagonal taps with zero extra texture fetches while preserving full-resolution micro-grain and the post-neighbor `subFloorNeutral` (`R = G = B` dark floor).
- **1-Tap Motion-Gated Temporal History (`HIST_FRAGMENT_SHADER_CODE`):** Replaced the `3×3` (`9`-tap) SAD loop and `4`-tap `yAvg` fetch with a single direct center history tap (`1` fetch instead of `13`) gated by `abs(y0 - prev.r)` and `length(cbcr0 - prev.gb)` (`alpha <= 0.55`), eliminating Mali-G715 thermal throttling during sustained `60fps` recording.
- **Daylight Auto-Bypass (`uIso <= 200`):** Automatically bypasses `updateChromaHistory` and `applyCinemaIspPass` when `uIso <= 200` (`0` extra texture fetches in daylight), matching `CLEAN` and `STOCK` power efficiency while keeping single-pass 10-bit FBO reuse active across preview + encoder.

---

## [v2.4.0] — 2026-11-30

### End-to-End 10-Bit Camera2 `DynamicRangeProfile` & CTA-861.3 HDR Mastering Metadata (`Camera2Controller.kt`, `CameraSpecs.kt`, `HlgGlRenderer.kt`, `HevcLogRecorder.kt`)
- **True 10-Bit Camera2 Sensor Capture & Graceful Fallback (`CameraSpecs.kt`, `Camera2Controller.kt`):**
  - Audited `REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT` and `REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES` per physical/logical sensor in `probeSensors()`.
  - Configured preview `OutputConfiguration.setDynamicRangeProfile(...)` (`HDR10_PLUS` -> `HDR10` -> `HLG10` -> `STANDARD`) when `HDR10+` or `HLG10` is active, with automatic `onConfigureFailed` session retry fallback to `STANDARD`, automatic reconfiguration on `setColorProfile(...)` when the target profile changes, and `-1.0 EV` SDR headroom bias automatically bypassed when true 10-bit hardware capture is active.
- **Native 10-Bit `BT.2020 PQ / HLG` Input Decoding (`HlgGlRenderer.kt`):**
  - Added `uInputRangeMode` (`0 = STANDARD Rec.709`, `1 = BT.2020 HLG10`, `2 = BT.2020 PQ`) driven by `Camera2Controller` and live `SurfaceTexture.getDataSpace()` inspection (`TRANSFER_ST2084` / `TRANSFER_HLG` / `STANDARD_BT2020`), applying exact inverse ST.2084 PQ / BT.2100 HLG decoding in both the half-res chroma history pass and main color pass without double-gamma (`pow(2.2)`) or double `REC709_TO_REC2020` conversion.
- **CTA-861.3 HDR10+ Mastering Display Metadata (`HevcLogRecorder.kt`):**
  - Attached standard 25-byte Little-Endian CTA-861.3 `MediaFormat.KEY_HDR_STATIC_INFO` (`Rec.2020` primaries `R(0.708, 0.292)`, `G(0.170, 0.797)`, `B(0.131, 0.046)`, `D65(0.3127, 0.3290)`, `1000 cd/m²` max / `0.0001 cd/m²` min mastering luminance, `MaxCLL = 1000`, `MaxFALL = 400`) on `HDR10+` and `HLG10` recordings with muxer `onOutputFormatChanged` fallback preservation.

---

## [v2.3.0] — 2026-11-30

### Reference-Grade HDR10+ Image Quality, Motion-Aligned Temporal Chroma Denoiser & Highlight Roll-Off (`HlgGlRenderer.kt`, `HevcLogRecorder.kt`, `Camera2Controller.kt`)
- **Pure Optical Hardware ISP & 10-bit HEVC Main10 / Range Parity (`Camera2Controller.kt`, `HevcLogRecorder.kt`):**
  - Kept `IspMode.CINEMA` on un-smeared optical hardware capture (`EDGE_MODE = OFF`, `NOISE_REDUCTION_MODE = OFF`, `SHADING_MODE = HIGH_QUALITY`, `COLOR_CORRECTION_ABERRATION_MODE = HIGH_QUALITY`, `HOT_PIXEL_MODE = HIGH_QUALITY`, `DISTORTION_CORRECTION_MODE = HIGH_QUALITY`) and fixed `HdrPipelineStatus.HDR10_PLUS` reporting in `onConfigured`.
  - Probed and prioritized `HEVCProfileMain10HDR10Plus` / `HEVCProfileMain10HDR10` / `HEVCProfileMain10` (`>= 100 Mbps` at `60fps`) with `COLOR_STANDARD_BT2020`, `COLOR_TRANSFER_ST2084`, and `COLOR_RANGE_FULL` (preserving the encoder's negotiated output `KEY_COLOR_RANGE` in `onOutputFormatChanged` for 100% VUI/MP4 range parity).
- **Zero-Ghosting Half-Res `RGBA16F` Motion-Aligned Chroma-Only Temporal Accumulator (`HlgGlRenderer.kt`):**
  - Added a half-resolution `GL_RGBA16F` ping-pong FBO pass that performs a `3×3` neighbor search (`±2` half-res texels) for minimum multi-feature SAD (`Y + Y_avg + CbCr`) and strict chroma-jump disocclusion gating, blending **only `Cb/Cr` chroma** (`alpha <= 0.60`) while keeping full-resolution optical luminance `Y` micro-grain 100% crisp and un-blurred.
- **Exact PQ Zero-Black Floor, 10-Bit Code-Space Dither & `800 -> 1000 nit` Photographic Highlight Shoulder (`HlgGlRenderer.kt`):**
  - Fixed `encodePq` zero-floor clamping so `0.000` maps cleanly to `0.000` true black, moved triangular `IGN` dither into 10-bit encoded code space (`0.5 / 1023.0`), added a subtle high-ISO linear dark-current pedestal settle (`0.00016`), and implemented `applyHdrPhotographicHighlightRollOff` (`C1`-continuous Soft-Knee from `800 -> 1000 nits` in linear `Rec.2020`) prior to ST.2084 PQ and HLG encoding.

---

## [v2.2.4] — 2026-11-30

### Post-Neighbor Sub-Floor Chroma Neutralizer & Analog ISO Ceiling Fix (`HlgGlRenderer.kt` & `Camera2Controller.kt`)
- **Fixed Shader Execution Order (`HlgGlRenderer.kt`):** Moved the sub-floor chroma neutralizer to the very end of `applyCinemaIspPass` (after all `sTexture` neighbor sampling, `cbcrStripped`, and Sobel clarity) so neighbor dark-current chroma can never be re-injected into neutralized pixels (`subFloorNeutral = (1.0 - smoothstep(0.035, 0.095, yPost)) * isoFactor`, `mix(rgb, vec3(yPost), subFloorNeutral)`).
- **Fixed `uMaxIso` Reference to `SENSOR_MAX_ANALOG_SENSITIVITY` (`Camera2Controller.kt`):** Updated `getActiveSensorMaxAnalogIso()` and `setSensorMaxIso(...)` to pass each physical lens's analog ISO ceiling (`1865` on `1×` main, `804` on `0.5×` ultrawide) rather than digital boost `isoRange.upper` (`7276` / `4824`), ensuring `isoNorm` reaches `1.0` at covered-lens max ISO on both lenses.
- **Verified Visually on Pixel 9a:** Live `screencap` RGB verification confirmed neutral `R == G == B` dark floor on both `1×` (`ISO 1866`: `(16.13, 16.07, 16.24)`) and `0.5×` (`ISO 804`: `(9.86, 9.82, 9.86)`) with zero shadow crushing and `3ms` GPU frame time.

---

## [v2.2.3] — 2026-11-30

### Non-Crushing Sub-`0.014` Linear Chroma Neutralizer (`HlgGlRenderer.kt`)
- **Sub-`0.014` Linear Chroma Neutralizer:** Replaced `applyDarkCurrentBalancer` in `HlgGlRenderer.kt` with a non-crushing linear chroma neutralizer (`subFloorNeutral = (1.0 - smoothstep(0.004, 0.014, yLin)) * isoFactor`, `linearRgb = mix(linearRgb, vec3(yLin), subFloorNeutral)`), scaled by per-lens normalized ISO (`isoNorm = float(uIso) / max(float(uMaxIso), 800.0)`, `isoFactor = smoothstep(0.30, 0.75, isoNorm)`).
- **Zero Shadow Crush & Zero Color Washout:** Eliminates covered-lens `R > B > G` dark-current tint (`yLin < 0.013`) on both `1×` main and `0.5×` ultrawide while preserving 100% of `yLin` shadow brightness and keeping real dim walls/night objects (`yLin > 0.014`) completely untouched.

---

## [v2.2.2] — 2026-11-30

### Per-Lens Normalized ISO (`uMaxIso`) & Sub-Pedestal Dark-Current Floor (`Camera2Controller.kt` & `HlgGlRenderer.kt`)
- **Per-Lens `uMaxIso` Normalization:** Pushed the active physical sensor's `SENSOR_INFO_SENSITIVITY_RANGE.upper` (`uMaxIso`) from `Camera2Controller.kt` into `HlgGlRenderer.kt` across session startup, `0.5×`/`1×`/`2×` lens switching, zoom crossover, camera flips, and live `CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID` telemetry.
- **Full `0.5×` Ultrawide & `1×` Main Protection:** Updated `applyDarkCurrentBalancer` to compute sensor-normalized ISO (`isoNorm = float(iso) / max(float(maxIso), 800.0)`, `isoFactor = smoothstep(0.25, 0.72, isoNorm)`) so `0.5×` ultrawide at its `ISO 804` ceiling (`isoNorm = 1.0`) gets **100% full protection** matching `1×` main at `ISO 1866`.
- **Full Sub-Pedestal Flat Floor (`0.0045–0.0115`):** Updated the dark-current ramp to `smoothstep(0.0045, 0.0115, yLin)` so 100% of dark-current spikes below `0.0045` flatten cleanly to `minC` without crushing night shadow brightness or desaturating dim colors (`yLin >= 0.0115`).

---

## [v2.2.1] — 2026-11-30

### Zero-Ghosting Pipeline & Dark-Current Balancer Ceiling (`0.0085`) (`HlgGlRenderer.kt`)
- **Removed Temporal History FBO:** Removed the ping-pong `RGBA16F` temporal history pass (`ensureHistoryFbos`, `updateTemporalHistoryFbo`, `sHistoryTexture`) from `HlgGlRenderer.kt` to guarantee **0% motion ghosting** and ultra-low `2ms` GPU frame times.
- **Raised Color-Preserving Dark-Current Balancer Ceiling (`0.0085`):** Tuned `applyDarkCurrentBalancer` ceiling from `0.0055` up to `0.0085` (`smoothstep(0.0005, 0.0085, yLin)` scaled by `smoothstep(450.0, 1400.0, fIso)`), completely eliminating covered-lens red/magenta dark-current spikes (`~0.0075`) while keeping night shadow brightness (`minC`) and dim-object colors (`yLin >= 0.0085`) 100% intact.

---

## [v2.2.0] — 2026-11-30

### Motion-Adaptive Temporal History FBO + Color-Preserving Dark-Current Balancer (`HlgGlRenderer.kt`)
- **Half-Res `RGBA16F` Ping-Pong Temporal History FBO:** Added a lightweight half-resolution (`width/2 × height/2`) `RGBA16F` ping-pong FBO pair in `HlgGlRenderer.kt` for `ISP: CINEMA` at `uIso > 200`, accumulating motion-adaptive linear RGB (`diff = length(currLinear - prevLinear) / max(yLin, 0.012)`, `alpha = mix(0.75, 0.0, smoothstep(0.16, 0.50, diff)) * smoothstep(200.0, 850.0, fIso)`) before `Rec.2020` / `HLG10` / `HDR10+` PQ / `PIXEL-LOG` / `REC.709` encoding—auto-resetting on frame 0, camera flip, or resolution switch for zero ghosting.
- **Color-Preserving Dark-Current Pedestal Balancer:** Removed brightness-crushing black toes and monochrome `vec3(yLin)` desaturation; instead, for `yLin < 0.0055` at high ISO (`uIso > 500`), trims only excess single-channel dark-current spikes above `min(r, g, b)` (`vec3(minC) + excessChroma * mix(1.0, smoothstep(0.0005, 0.0055, yLin), isoFactor)`), preserving 100% shadow brightness and 100% dim-object color with zero red/magenta covered-lens tint.

---

## [v2.1.12] — 2026-11-30

### Sweet-Spot Dark-Current Neutralizer + Soft Non-Crushing Toe (`HlgGlRenderer.kt`)
- **Neutral 0.0032 Dark-Current Floor:** Tuned the linear dark-current neutralizer in `applyLinearBlackToe` (`smoothstep(0.0008, 0.0032, yLin)`) to cleanly pull covered-lens sensor noise (`~0.0022` linear) to neutral gray `vec3(yLin)`, eliminating magenta/red static.
- **Gentle 0.35 Soft Toe:** Replaced the hard zero crush with a non-crushing soft floor (`mix(0.35, 1.0, smoothstep(0.0006, 0.0024, yLin))` scaled by high ISO), preserving full night shadow detail while settling covered-lens static cleanly.

---

## [v2.1.11] — 2026-11-30

### True-Floor Linear Black Toe & Night Shadow Restoration (`HlgGlRenderer.kt`)
- **Night Shadow Uncrush:** Lowered the linear black-toe ceiling by ~10× down to the true sensor dark-current floor (`smoothstep(0.0002, 0.0009, yLin)` and `smoothstep(0.0003, 0.0014, yLin)`), keeping real night shadow detail (`yLin > 0.001`) 100% uncrushed while covered-lens dark current clamps cleanly to `0.000`.
- **Removed Post-Curve Black Toe:** Removed the redundant post-curve gamma toe (`smoothstep(0.008, 0.048, yOut)`) from `applyCinemaIspPass` to ensure linear dark current handling is unified in `applyLinearBlackToe` without double-dipping into near-black shadows.

---

## [v2.1.10] — 2026-11-30

### Luminance-Driven Uniform Linear Black Toe (`HlgGlRenderer.kt`)
- **Zero-Sparkle Sub-Pedestal Neutralizer & Uniform Toe:** Replaced per-channel optical-black subtraction (which could leave single-channel Red or Blue dark-current spikes for `ST.2084 PQ` to amplify) with a luminance-driven uniform linear black toe (`applyLinearBlackToe`). Sub-pedestal chroma (`yLin < 0.009`) smoothly converges to neutral `vec3(yLin)` and scales uniformly to `0.000` (`smoothstep(0.0015, 0.0075, yLin)`) scaled by high ISO (`smoothstep(400.0, 1400.0, fIso)`), keeping real dim objects (`yLin > 0.01`) 100% untouched.

---

## [v2.1.9] — 2026-11-30

### Apple-Style Linear Pre-HDR Optical Black Clamp (`HlgGlRenderer.kt`)
- **Linear Dark-Current Pedestal Subtraction:** Removed post-curve chroma desaturation gates so dim walls and fabrics never lose saturation, and instead subtract an ISO-scaled CMOS dark-current pedestal (`mix(0.0, 0.0045, smoothstep(450.0, 1500.0, fIso)) * vec3(1.15, 0.92, 1.08)`) directly in linear RGB space **before** `Rec.2020` conversion and `HLG10` / `HDR10+` PQ encoding.
- **Zero-Black Dither Guard:** Smoothly fades triangular spatial dither to zero at linear `0.000` so clamped covered-lens darkness renders pure black without HDR OETF amplification.

---

## [v2.1.8] — 2026-11-30

### Chroma-Coherence Noise Gate (`HlgGlRenderer.kt`)
- **Color-Aware Pedestal Neutralizer:** Replaced the pure-luma shadow threshold with a Chroma-Coherence Noise Gate (`chromaMag = length(cbcrStripped)`). Real colored objects in dim light (`chromaMag >= 0.038`) keep **100% of their natural color**, while uncolored high-ISO sensor red/magenta pedestal noise (`yCenter < 0.22` and `chromaMag < 0.038`) neutralizes cleanly to pure black/charcoal.

---

## [v2.1.7] — 2026-11-30

### Full Shadow Color Preservation (`HlgGlRenderer.kt`)
- **Pitch-Black Pedestal Neutralizer Only (`luma < 0.065`):** Lowered `neutralCeil` back to `mix(0.035, 0.065, smoothstep(400.0, 1500.0, fIso))` with a softened `0.65` max blend weight so dimly lit walls, fabrics, and mid-shadows (`luma > 0.065`) preserve **100% of their natural color** while the `10`-texel edge-aware chroma stripper cleans color noise.

---

## [v2.1.6] — 2026-11-30

### High-ISO Black-Level Toe & Subtle Shadow Grain (`HlgGlRenderer.kt`)
- **Gentle High-ISO Black-Level Toe:** Added an ISO-scaled sensor pedestal toe (`y * smoothstep(0.008, 0.048, y)` scaled by `smoothstep(500.0, 1400.0, fIso)`) so covered-lens and pitch-black areas settle cleanly into deep, rich black (`0.0`) instead of lifted gray pedestal haze.
- **60% Softer Shadow De-Banding Grain:** Reduced monochrome blue-noise grain amplitude (`0.0012–0.0030`) so shadow de-banding stays completely invisible as speckles in near-black frames.

---

## [v2.1.5] — 2026-11-30

### ISO-Scaled Deep-Shadow Neutralizer Ceiling (`HlgGlRenderer.kt`)
- **Covered-Lens & High-ISO Pedestal Fix:** Scaled the deep-shadow chroma neutralizer threshold smoothly with `uIso` (`neutralCeil = mix(0.08, 0.22, smoothstep(300.0, 1500.0, fIso))`) so daylight dark objects keep full color (`< 0.08`) while high-ISO indoor/covered-lens pedestal noise (`luma < 0.22`) neutralizes to clean charcoal/black with zero purple/red corner tint.

---

## [v2.1.4] — 2026-11-30

### 10-Texel Cinema Chroma Stripper & Deep-Shadow Tint Neutralizer (`HlgGlRenderer.kt`)
- **Wide `10.0-Texel` + Inner `2.0-Texel` Edge-Aware Chroma (`Cb/Cr`) Stripper:** Expanded chroma filtering to sample `±10.0 texels` alongside `±2.0 texels` (weighted by luminance edge similarity so color edges never bleed) to eliminate multi-pixel `8–12px` red, green, and blue sensor color blotches.
- **Deep-Shadow Chroma Neutralizer (`luma < 0.09`):** Smoothly attenuates `Cb/Cr` chroma toward neutral (`mix(cbcr, vec2(0.0), shadowNeutralWeight)`) in near-black shadows (scaled by `uIso`) to remove the reddish/magenta sensor pedestal tint.
- **Edge-Preserving Flat-Shadow Luma Denoise + Crisp Detail:** Gently smooths low-gradient flat-shadow luma grain (`|gradY| < noiseThreshold && yCenter < 0.25`) with bilateral edge protection while boosting mid-frequency clarity on real structural edges (`|gradY| > noiseThreshold`).

---

## [v2.1.3] — 2026-11-30

### Apple/iPad-Style Cinema ISP Shader (`HlgGlRenderer.kt`)
- **Wide 9-Tap Edge-Aware Chroma (`Cb/Cr`) Stripper:** Expanded `ISP: CINEMA` chroma denoising to a `2.5`-texel `3×3` neighborhood in Rec.709 YCbCr space weighted by luminance edge similarity so red, green, and blue sensor color speckles are stripped without bleeding color edges or smearing luma.
- **Monochrome Shadow De-Banding Micro-Texture (`luma < 0.16`):** Added a purely monochrome (zero-chroma) temporal blue-noise micro-texture inside deep shadows scaled smoothly by `uIso` to mask sensor vertical banding lines and replace raw digital blotches with clean film-like grain.
- **Noise-Gated Micro-Contrast Clarity:** Added halo-free mid-frequency contrast enhancement gated on structural edges (`|gradY| > threshold`) and masked out of deep shadows so textures look crisp without amplifying shadow noise.

---

## [v2.1.2] — 2026-11-30

### 100% Optical Luma Sharpness + GPU YCbCr Bilateral Chroma Denoise
- **Zero Hardware Blur in `ISP: CINEMA` (`Camera2Controller.kt`):** Switched `ISP: CINEMA` back to `EDGE_MODE_OFF` + `NOISE_REDUCTION_MODE_OFF` (with `SHADING_MODE_HIGH_QUALITY`, `COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY`, and `HOT_PIXEL_MODE_HIGH_QUALITY`) so Tensor G4's hardware ISP never softens or smears fine optical micro-details.
- **5-Tap Edge-Aware YCbCr Bilateral Chroma Filter (`HlgGlRenderer.kt`):** Converted RGB to Rec.709 YCbCr in OpenGL (`< 0.25ms` GPU cost on Mali-G715), keeping luminance `Y` **100% untouched** for `ISP: CLEAN`-identical edge sharpness while filtering `Cb/Cr` across shadows and midtones with luminance-similarity weighting and `smoothstep(100.0, 800.0, float(uIso))` ISO scaling.

---

## [v2.1.1] — 2026-11-30

### Consistent Hybrid Cinema ISP & Continuous ISO-Scaled Shader Clean
- **Static Hardware Pipeline in `ISP: CINEMA` (`Camera2Controller.kt`):** Eliminated mid-shot `ISO > 250` `NOISE_REDUCTION_MODE` switching and the 500ms cooldown timer so `ISP: CINEMA` maintains a single, rock-solid look across all lighting conditions (`EDGE_MODE_OFF`, `NOISE_REDUCTION_MODE_FAST`, `SHADING_MODE_HIGH_QUALITY`, `COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY`, `HOT_PIXEL_MODE_HIGH_QUALITY`).
- **Continuous ISO-Scaled Shadow Chroma Clean (`HlgGlRenderer.kt`):** Added live `uIso` uniform driven from frame-accurate `SENSOR_SENSITIVITY` and modulated `applyShadowChromaClean` with `smoothstep(150.0, 800.0, float(uIso))` so shadow chroma cleaning blends imperceptibly as ISO rises with zero visual pop.

---

## [v2.1.0] — 2026-11-30

### ISO-Adaptive Hybrid Cinema ISP & GL Shader Pipeline
- **3-Mode Cinema ISP Toggle (`CINEMA` [Default], `RAW/CLEAN`, `STOCK`):**
  - **`ISP: CINEMA`:** Keeps `EDGE_MODE_OFF` at all ISOs (zero artificial sharpening or watercolor smoothing) while dynamically adapting `NOISE_REDUCTION_MODE` to live `SENSOR_SENSITIVITY`: `NOISE_REDUCTION_MODE_MINIMAL` when `ISO ≤ 250` for peak optical micro-detail, transitioning smoothly to `NOISE_REDUCTION_MODE_HIGH_QUALITY` (with `SHADING_MODE_HIGH_QUALITY` and `COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY`) when `ISO > 250` so Tensor G4 cleans high-ISO shadows without softening edges.
  - **`ISP: CLEAN`:** Pure `EDGE_MODE_OFF` + `NOISE_REDUCTION_MODE_OFF` for maximum raw sensor texture.
  - **`ISP: STOCK`:** Standard `EDGE_MODE_FAST` + `NOISE_REDUCTION_MODE_FAST`.
- **Luma-Preserving Shadow Chroma Clean (`HlgGlRenderer.kt`):** Active in `ISP: CINEMA` mode (`< 0.15ms` GPU cost via luma-gated `< 0.18` branch), gently suppressing high-frequency red/blue chroma speckles in deep shadows while preserving 100% of luminance (`Y`) edge sharpness.
- **Filmic Highlight Shoulder Roll-Off (`HlgGlRenderer.kt`):** Smooth `C1`-continuous highlight shoulder above `0.78` luminance in `ISP: CINEMA` mode so bright windows and specular highlights roll off naturally without harsh digital clipping.

---

## [v2.0.3] — 2026-11-30

### Color & Rendering Fixes
- **HDR10+ ↔ HLG10 EGL Colorspace Fix (`HlgGlRenderer.kt`):** Recreate `previewEglSurface` whenever the required `EGL_GL_COLORSPACE_KHR` attribute changes—handling both SDR ↔ HDR transitions **and** direct `HLG10` (`EGL_GL_COLORSPACE_BT2020_HLG_EXT`) ↔ `HDR10+` (`EGL_GL_COLORSPACE_BT2020_PQ_EXT`) switches so Actua OLED preview colorimetry matches instantaneously, while keeping `REC.709 ↔ PIXEL-LOG` instant with zero surface teardown.

### Branding, Showcase & Release Automation
- **Custom Adaptive Cinema Lens Icon:** Added vector foreground, anodized obsidian background, Material You monochrome silhouette, and `mipmap-anydpi-v26` adaptive icon layers with `#FF2D3B` tally dot inside the `66dp` safe zone.
- **Showcase README & Live Pixel 9a Captures:** Added live viewfinder, Format & Color Pipeline sheet, and vernier wheel screenshots to `docs/screenshots/` and upgraded `README.md`.
- **Automated GitHub Release Changelog & CI Fallback:** Updated `.github/workflows/release.yml` to build R8 release APKs (with `debug` keystore fallback in `app/build.gradle.kts` when `app/release.jks` is absent on CI) and populate structured release notes directly in the GitHub Release body.

---

## [v2.0.2] — 2026-11-28

### Camera, Optics & UX Improvements
- **Front Camera (`270°`) Orientation & Mirroring:** Fixed front-facing camera preview so the live viewfinder stays upright and naturally mirrored across Portrait and Landscape rotations while recorded video remains upright and un-mirrored.
- **Dynamic Lens Zoom Bounds & Pills (`ZoomWheel.kt`):** Filtered optical quick-zoom pills (`0.5×`, `1×`, `2×`, `5×`) and ruler bounds to match the active rear/front sensor capabilities.
- **Inertial EV Scrubber & Ruler Clipping Fixes (`RotaryDial.kt`):** Added smooth inertial EV scrubber dial and fixed corner clipping on zoom/dial rulers.

---

## [v2.0.0 – v2.0.1] — 2026-11-28

### Leica / Kino Edge-to-Edge UI Redesign
- **Full-Bleed Edge-to-Edge Viewfinder (`MainActivity.kt`, `CinemaScreen.kt`):** Enabled `enableEdgeToEdge()` with a clean, unobstructed live viewfinder behind transparent system bars.
- **Dynamic Island Telemetry Capsule (`TopStatusBar.kt`):** Replaced cluttered multi-edge rails with a single centered telemetry capsule and expandable `FORMAT & COLOR PIPELINE` sheet (`4K`/`2.5K`/`1080p`, aspect ratios, FPS, color spaces, codec/ISP controls).
- **3-Tier One-Handed Cinema Deck (`BottomControlBar.kt`):** Introduced Leica/Kino-inspired zoom strip, 6-pill parameter bar, and shutter/lock/torch/flip row.
- **Aspect-Accurate Framing (`v2.0.1`):** Fitted `AutoFitSurfaceView` accurately to `16:9`, `4:3 Open Gate`, `2.00:1`, `1:1`, and `3:2` with subtle frame boundary hairlines and one-tap Torch toggle.

---

## [v1.5.0] — 2026-11-28

### Lightweight Cinema Theme & Zero-Jank Animations
- **Matte Obsidian & Tungsten Amber Design System (`Color.kt`, `Type.kt`, `Theme.kt`):** Introduced `#0B0C0E` obsidian surfaces, `#F5A623` active tungsten accents, `#FF2D3B` tally crimson, and tabular numerals (`tnum`).
- **GraphicsLayer-Only Animations:** Moved shutter morph, pill transitions, and focus reticle animations strictly into `Modifier.graphicsLayer` / `drawBehind` to keep UI jank `≤ 0.5%`.

---

## [v1.4.2 – v1.4.3] — 2026-11-26 – 2026-11-27

### 4K 60fps Encoder Alignment, Thermal Efficiency & Audio Sync
- **Native Landscape Encoder Stride (`v1.4.2`):** Configured `c2.exynos.hevc.encoder` (`MediaCodec`), `encoderSurface`, and GL encoder viewport in native landscape sensor dimensions (`3840×2160`) with `MediaMuxer.setOrientationHint` to eliminate `18–26ms` portrait stride stalls at 4K 60fps.
- **Single-Pass `GL_RGB10_A2` FBO:** Rendered color science once into a 10-bit FBO and blitted to both preview and encoder surfaces.
- **ADPF Thermal Efficiency & OLED Pacing (`v1.4.3`):** Matched encoder `KEY_OPERATING_RATE` to `targetFps`, locked `Surface.setFrameRate` to `targetFps` during recording, tapered HDR EDR (`4.0× → 2.0×`), and integrated ADPF `PerformanceHintManager`.
- **Zero-Alloc Muxer Pool & Monotonic A/V Sync:** Pre-allocated muxer `ByteBuffer` ring pool, quantized monotonic video PTS, and monotonic audio synchronization.
