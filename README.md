<p align="center"><img src="docs/icon.png" width="128" alt="STEMStudio"></p>

# STEMStudio

Trình phát nhạc local cho Android, tách stem bằng AI (ONNX Runtime) ngay trên máy, mix realtime để hát karaoke, và xuất/nhập stem dưới dạng file project `.stemproj`.

- Package release: `com.LvBaos.STEMStudio` · debug: `com.LvBaos.STEMStudio.debug` (cài song song được)
- Chọn folder nhạc (SAF), quét đệ quy MP3/FLAC/WAV/M4A/OGG/OPUS/AAC
- Hàng đợi tách stem hàng loạt (WorkManager): chỉ khi sạc / sạc + rảnh / bất cứ lúc nào, có checkpoint theo chunk
- **Studio**: các bài đã tách — mở mixer, xuất/nhập `.stemproj`, xuất stem rời WAV, xuất bản mix, nhập stem rời (WAV/FLAC/MP3…), tách lại bằng model khác
- Model: tải trực tiếp (link Hugging Face dựng sẵn trong `models.json`), dán link tuỳ ý, hoặc nhập file `.onnx` từ máy

## File `.stemproj`
Là file zip: `project.json` (tên bài, model, thứ tự stem, gain các slider) + `<stem>.wav`. Đổi đuôi thành `.zip` để mở xem được.

## Model
Mặc định dùng các bản ONNX của [StemSplitio](https://huggingface.co/StemSplitio) (MIT): input `mix [1,2,343980]`, output `stems [1,S,2,343980]`. Thứ tự stem trong `models.json` phải khớp output của model. Model nhận thêm input spectrogram (nhiều repo khác) **không** dùng được với code hiện tại.

## Build & ký
Push → tab **Actions** → artifact `STEMStudio-debug`. Push tag `v*` → job `release` build APK ký bằng key của cậu và tạo GitHub Release.
Secrets cần có: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. Không có keystore thì release ký bằng debug key (vẫn cài được nhưng không dùng để phát hành).

## Việc tiếp theo
Overlap giữa các chunk (bỏ vết nối), pitch/tempo, lyrics LRC/Whisper, MediaSession + thông báo phát nhạc.
