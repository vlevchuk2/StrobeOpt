# StrobeOpt Hardware Test Results & Typical Camera Mode Bugs

## Hardware Test Summary (`v1.0.0`, SDK 36)
All three sweeps ran `1.0 → 30.0 Hz` (`0.5 Hz` step, `500 ms` dwell, `80%` duty, `CAMERA_MANAGER_DIRECT`).

| Test | Emitter (`Model` / `SoC`) | Emitter `ON` / `OFF` Avg Lat | Emitter Jitter (Avg / Max) | Emitter `30 Hz` Meas | Receiver (`Model` / `SoC`) | Receiver Actual FPS | Receiver Max `inst_hz` |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Test 1** | `SM-A336B` (`s5e8825`) | `10.15 ms` / `10.99 ms` | `1.66 ms` / `43.00 ms` | `28.054 Hz` | `SM-A075F` (`mt6789`) | `29.95 FPS` (`1,191` frames, `109` flashes) | `15.013 Hz` |
| **Test 2** | `SM-A336B` (`s5e8825`) | `8.33 ms` / `8.36 ms` | `0.62 ms` / `29.00 ms` | `27.670 Hz` | `SM-A075F` (`mt6789`) | `29.93 FPS` (`1,262` frames, `53` flashes) | `15.012 Hz` |
| **Test 3** | `SM-A075F` (`mt6789`) | `8.96 ms` / `3.16 ms` | `0.31 ms` / `6.00 ms` | `27.099 Hz` | `SM-A336B` (`s5e8825`) | `30.02 FPS` (`1,621` frames, `60` flashes) | `10.005 Hz` |

### Key SoC Observations
- **MediaTek `mt6789` (`SM-A075F`):** Very consistent `setTorchMode` timing (`0.31 ms` avg jitter, `6.00 ms` max jitter, `3.16 ms` avg `OFF` latency, `0` skipped toggles across `465` flashes).
- **Exynos `s5e8825` (`SM-A336B`):** Clean up to `18.0–18.5 Hz` (`0.20–0.68 ms` avg jitter), then exhibits `21.9–52.6 ms` command latency spikes from `18.5–19.0 Hz` upward (`29.00–43.00 ms` max jitter), consistent with HAL/PMIC throttling under rapid `setTorchMode` cycling.

---

## Typical Camera Mode & Strobe Bugs Discovered

1. **Silent `30 FPS` Clamp in Camera2 (`createCaptureSession` vs. `createConstrainedHighSpeedCaptureSession`)**
   - **Symptom:** Devices advertising `REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO` (`[120, 120]` on `SM-A075F`, `[240, 240]` on `SM-A336B`) still capture at `~30.0 FPS` (`15 Hz` Nyquist ceiling), causing frequency aliasing above `15 Hz` (e.g., `20 Hz` aliasing to `10 Hz`).
   - **Root Cause:** Calling standard `CameraDevice.createCaptureSession(...)` with `CONTROL_AE_TARGET_FPS_RANGE = [120, 120]` or `[240, 240]` is silently ignored/clamped to `30 FPS` by the HAL.
   - **Fix (`v1.0.1`):** Must call `CameraDevice.createConstrainedHighSpeedCaptureSession(...)` with `bestHighSpeedSize`, `CameraDevice.TEMPLATE_RECORD`, `session.createHighSpeedRequestList(req)`, `session.setRepeatingBurst(...)`, and at most 2 surfaces (`ImageReader` + optional `SurfaceTexture`, with automatic `[HS-NOPREV]` and `[STD-FALLBACK]` fallbacks if a HAL rejects `YUV_420_888` in HS mode).

2. **Minimum Phase Floor Clamping at High Duty Cycles**
   - **Symptom:** Emitter `measured_hz` plateaus around `27.1–28.1 Hz` on a `30 Hz` target when running `80%` duty.
   - **Root Cause:** A `10 ms` minimum phase clamp (`coerceAtLeast(10L)`) forces the `20%` OFF phase (`6.7 ms` at `30 Hz`, `8.0 ms` at `25 Hz`) up to `10 ms`, stretching total period (`27 ms + 10 ms = 37 ms → 27.03 Hz`).
   - **Fix (`v1.0.1`):** Lower minimum phase floor to `2 ms` and default sweeps to `50%` duty.

3. **Short Dwell at `1–2 Hz` (`measured_hz: 0`)**
   - **Symptom:** `1.0–2.0 Hz` steps report `measured_hz: 0` in per-step summaries.
   - **Root Cause:** A `500 ms` dwell only fits 1 flash at `1–2 Hz`, so there is no second rising edge within the step to compute a period.
   - **Fix:** Default dwell to `1500 ms` (`>= 2` full cycles at `1.5+ Hz`).
