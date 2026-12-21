# Changelog

Định dạng theo [Keep a Changelog](https://keepachangelog.com/vi/1.1.0/). Phiên bản theo [SemVer](https://semver.org/lang/vi/).

## [0.3.1] — 2026-12-21

### Sửa
- **Bản PC: chữ tiếng Việt bị ô vuông** (ạ, ọ, ệ, ặ, ầ, ử…): font mặc định của egui thiếu nhiều chữ có dấu. Nhúng sẵn font Be Vietnam Pro (SIL OFL 1.1) làm font chính.
- Bản PC: thay các ký hiệu không có trong font (✓ ✕ ✗ 🎛) bằng chữ hoặc biểu tượng khác. Thêm bài test tự kiểm tra mọi ký tự trong giao diện đều có glyph, để lỗi này không quay lại.

### Thêm
- **Bản PC: chọn card mạng cho server** (tab Server → *Card mạng*): *Tự động* hoặc một card cụ thể, hiển thị tên card + IP (Wi-Fi, Ethernet, VPN…). Khi chọn một card, server chỉ lắng nghe trên card đó. Ở chế độ tự động, app liệt kê mọi địa chỉ để chọn đúng cái cùng mạng với điện thoại, thay vì chỉ đoán một IP mặc định (hay ra IP của VPN/WARP).
- Lệnh `--serve` nhận thêm tham số IP card mạng: `--serve <cổng> <mã> <model.onnx> [IP]`.

## [0.3.0] — 2026-12-20

### Thêm
- **Bản Windows (STEMStudio Desktop)**, viết bằng Rust: tách stem bằng ONNX Runtime, mixer, xuất/nhập `.stemproj`, xuất stem rời và bản mix, tải model trong app. Có GitHub Action build `STEMStudio.exe` kèm `onnxruntime.dll` và đính kèm vào Release.
- **Chế độ server trên PC**: điện thoại gửi nhạc qua mạng LAN, PC tách stem rồi trả về file `.stemproj`. Chỉ nhận kết nối từ mạng nội bộ, có mã ghép đôi. Giao diện bật/tắt trong tab *Server*; có lệnh `--server` (tự bật server) và `--serve` (chỉ chạy server).
- **Android — Gửi sang PC**: cấu hình ở *Cài đặt → Máy chủ PC*, chọn bài ở Thư viện rồi bấm *Gửi sang PC*. Chạy nền bằng WorkManager, hiện tiến độ trong tab Hàng đợi, tự tải project về và đưa vào Studio; tự thử lại khi mất kết nối ngắn.
- **Android — Tempo và cao độ** trong Mixer: tempo 0.5–1.5×, cao độ ±6 bán cung (WSOLA + nội suy, viết bằng Kotlin, không cần NDK).
- **Android — Thông báo điều khiển nhạc** (MediaSession): phát/tạm dừng/dừng ở thông báo, màn hình khoá, tai nghe, Bluetooth; nhạc tiếp tục phát khi thoát app; xin audio focus và tự dừng khi rút tai nghe.
- Lệnh `--separate` cho bản PC: tách một file nhạc ra `.stemproj` không cần giao diện.
- Bản PC: biến môi trường `STEMSTUDIO_DATA_DIR` để đổi thư mục dữ liệu (dùng cho bản portable hoặc khi chạy test).

### Thay đổi
- **Tách stem theo đoạn chồng lấp 25% và cộng mờ dần (overlap-add)** trên cả Android và PC, loại bỏ vết nối nghe được ở mỗi ~7.8 giây. Đổi cách chia đoạn nên tiến độ dở dang của bản cũ sẽ chạy lại từ đầu; thời gian tách tăng khoảng 33%.
- Cơ sở dữ liệu lên phiên bản 2 (thêm cột `remoteJob`), có migration tự động, không mất dữ liệu.
- Android cho phép kết nối HTTP thường (cleartext) để nói chuyện với PC trong mạng nội bộ; các kết nối khác (Hugging Face, GitHub) vẫn dùng HTTPS.
- README viết lại; bỏ mục "Việc tiếp theo".

### Đã bỏ khỏi kế hoạch
- Lời bài hát (LRC/Whisper).

### Lưu ý
- Server dùng HTTP không mã hoá: chỉ dùng trên mạng nhà/mạng tin cậy, đừng mở cổng ra Internet.
- Windows có thể hỏi quyền tường lửa lần đầu bật server — chọn *Mạng riêng (Private)*.
- Tempo/cao độ chưa áp dụng cho "Xuất bản mix" (bản mix xuất ra chỉ theo gain từng stem). Bản PC chưa có tempo/cao độ.

## [0.2.1] — 2026-12-18

### Thêm
- Tự cập nhật từ GitHub Releases (kiểm tra khi mở app, tải APK, mở trình cài đặt; có "Bỏ qua bản này").
- Trang Giới thiệu & credits: Demucs, bản ONNX của StemSplit, ONNX Runtime, AndroidX, Kotlin; lưu ý về model và bản quyền nhạc.
- Giấy phép GPL-3.0: file `LICENSE` và màn hình đọc toàn văn trong app.
- `versionName`/`versionCode` tự theo tag khi build release trên CI.

### Sửa
- Lỗi build do hàm `setAutoCheck` trùng với setter tự sinh của biến `autoCheck`.

## [0.2.0] — 2026-12-17

### Thêm
- Package `com.LvBaos.STEMStudio` (debug thêm hậu tố `.debug`); đổi tên app thành STEMStudio.
- Tab **Studio**: danh sách bài đã tách, xuất/nhập `.stemproj`, xuất stem rời WAV, xuất bản mix, nhập stem rời (WAV/FLAC/MP3…), tách lại bằng model khác, xoá stem.
- Tải model trực tiếp từ Hugging Face (htdemucs 4 stem, 6 stem, bản fp16), ô dán link tuỳ ý, nút mở trang model.
- Mục chuyển dữ liệu giữa bản debug và release (xuất tất cả / nhập nhiều project).
- Ký APK release bằng keystore riêng qua GitHub Actions.

### Sửa
- Lỗi build do hàm `setProvider` trùng với setter tự sinh của biến `provider`.

## [0.1.0] — 2026-12-17

### Thêm
- Bản đầu tiên (STEMplayer): chọn folder nhạc, hàng đợi tách stem bằng ONNX Runtime với WorkManager (chỉ khi sạc, checkpoint theo đoạn, dừng khi máy nóng), mixer nhiều stem, nút Karaoke.
- GitHub Actions build APK debug.
