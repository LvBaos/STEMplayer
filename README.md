<p align="center"><img src="docs/icon.png" width="128" alt="STEMplayer"></p>

# STEMplayer

Trình phát nhạc local cho Android, tách stem bằng AI (ONNX Runtime) ngay trên máy và mix realtime để hát karaoke.

- Chọn folder nhạc (SAF), quét đệ quy MP3/FLAC/WAV/M4A/OGG/OPUS/AAC
- Chọn model tách stem (2 / 4 / 6 stem) — cấu hình trong `app/src/main/assets/models.json`
- Hàng đợi xử lý hàng loạt bằng WorkManager: chỉ khi sạc / sạc + rảnh / bất cứ lúc nào
- Checkpoint theo chunk (rút sạc rồi cắm lại là chạy tiếp), tự dừng khi máy quá nóng
- Mixer: slider từng stem, nút Karaoke (tắt vocals)

## Build
Push lên GitHub → tab **Actions** → tải artifact `STEMplayer-debug` (APK).
Tag `v*` (vd `git tag v0.1.0 && git push --tags`) sẽ tạo GitHub Release. Muốn ký release: thêm secrets
`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

## Model ONNX
Repo **không kèm model**. Vào Cài đặt → "Nhập .onnx" chọn file từ máy, hoặc điền `url` vào `models.json` rồi bấm "Tải".

Code giả định model có **1 input waveform** `[1, 2, N]` (float, 44.1kHz) và **output** `[1, S, 2, N]`.
Model htdemucs xuất ONNX nhận thêm input spectrogram sẽ cần chỉnh `OnnxSeparator.run()` (`Audio.kt`).
Thứ tự stem trong `models.json` phải khớp thứ tự output của model.

## Việc tiếp theo
Pitch/tempo (SoundTouch NDK), lyrics LRC/Whisper, overlap giữa các chunk để bớt vết nối, MediaSession + thông báo phát nhạc.
