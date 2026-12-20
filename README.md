<p align="center"><img src="docs/icon.png" width="128" alt="STEMStudio"></p>

# STEMStudio

Tách stem nhạc bằng AI ngay trên máy của bạn, mix realtime để hát karaoke, và chia sẻ stem qua file project `.stemproj`. Có bản **Android** và bản **Windows**, hai bản dùng chung định dạng project và có thể phối hợp với nhau (điện thoại gửi nhạc sang PC xử lý).

## Android
- Package release: `com.LvBaos.STEMStudio` · debug: `com.LvBaos.STEMStudio.debug` (cài song song được)
- Chọn folder nhạc (SAF), quét đệ quy MP3/FLAC/WAV/M4A/OGG/OPUS/AAC
- Hàng đợi tách stem hàng loạt (WorkManager): chỉ khi sạc / sạc + rảnh / bất cứ lúc nào, có checkpoint, tự dừng khi máy quá nóng
- Tách theo từng đoạn **chồng lấp 25% + cộng mờ dần** nên không nghe vết nối
- **Studio**: mở mixer, xuất/nhập `.stemproj`, xuất stem rời WAV, xuất bản mix, nhập stem rời, tách lại bằng model khác
- **Mixer**: slider từng stem, nút Karaoke, **tempo 0.5–1.5×** và **cao độ ±6 bán cung**
- **Thông báo điều khiển nhạc** (MediaSession): phát/tạm dừng/dừng từ màn hình khoá, tai nghe, Bluetooth; nhạc tiếp tục phát khi thoát app
- **Máy chủ PC**: gửi bài sang STEMStudio Desktop xử lý (mạng LAN), tự tải project về
- Model: tải trực tiếp, dán link tuỳ ý, hoặc nhập file `.onnx`
- Tự cập nhật từ GitHub Releases, trang Giới thiệu & credits

## Windows (STEMStudio Desktop)
Xem [desktop/README.md](desktop/README.md). Viết bằng Rust (egui + ONNX Runtime), tách stem, mixer, xuất/nhập `.stemproj`, và **chế độ server** cho điện thoại. Tải `STEMStudio-Desktop-windows-x64.zip` ở trang Releases.

## File `.stemproj`
Là file zip: `project.json` (tên bài, model, thứ tự stem, gain các slider) + `<stem>.wav` (16-bit stereo 44.1kHz). Đổi đuôi thành `.zip` để mở xem được. Android và Windows đọc/ghi cùng định dạng.

## Model
Mặc định dùng các bản ONNX của [StemSplitio](https://huggingface.co/StemSplitio) (MIT): input `mix [1,2,343980]`, output `stems [1,S,2,343980]`. Thứ tự stem trong `models.json` (Android) phải khớp output của model. Model nhận thêm input spectrogram **không** dùng được.

## Build & ký
- Android: push → tab **Actions** → artifact `STEMStudio-debug`. Push tag `v*` → job `release` build APK ký bằng key của bạn và tạo GitHub Release.
  Secrets cần có: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. Không có keystore thì release ký bằng debug key.
- Windows: workflow `Desktop Build (Windows)` build `STEMStudio.exe` + `onnxruntime.dll`, đóng zip, và đính kèm vào Release khi push tag `v*`.
- Phát hành: `git tag v0.3.0 && git push origin v0.3.0` — `versionName` của APK tự theo tag, `versionCode` tự tăng.

## Tự cập nhật (Android)
Bản release kiểm tra `releases/latest` của GitHub (repo phải **public**), so với `versionName` đang cài, tải APK rồi mở trình cài đặt của Android. Android chỉ cho cài đè khi APK ký cùng key. Bản Dev không tự cập nhật.

## Giấy phép
Copyright © 2026 LvBaos. STEMStudio là phần mềm tự do, phát hành theo **GNU General Public License v3.0** (xem [LICENSE](LICENSE)).
Model AI không nằm trong repo và có giấy phép riêng (xem trang Credits trong app).

Lịch sử thay đổi: [CHANGELOG.md](CHANGELOG.md).
