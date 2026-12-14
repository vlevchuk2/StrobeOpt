# StrobeOpt

Dual-role Android diagnostic app (**Emitter** + **Receiver**) for characterizing LED torch stroboscope latency, jitter, and high-speed camera flare capture across Android hardware.

## Roles
- **EMITTER (`CameraManager.setTorchMode` Direct / `CameraX` Session):** Sweeps `start_hz → end_hz` with configurable step size, dwell time, and duty cycle (`2 ms` minimum phase floor in `v1.0.1`). Exports toggle latency, jitter, and per-step `measured_hz` to JSON.
- **RECEIVER (`Camera2` High-Speed Luma Edge Detector + Optional MP4):** Uses `createConstrainedHighSpeedCaptureSession` (`120 FPS` / `240 FPS` when supported) for real-time center-ROI YUV luma edge detection, or standard `30 FPS` when recording MP4. Exports frame rate, flash events, instantaneous Hz, duty cycle, and jitter to JSON.

## Hardware Test Info & Typical Camera Mode Bugs
See [`docs/HW_TEST_RESULTS.md`](docs/HW_TEST_RESULTS.md) for the `SM-A336B` (`s5e8825`) vs. `SM-A075F` (`mt6789`) test results and documented Camera2 / Torch HAL pitfalls.
