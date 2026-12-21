# STEMStudio Desktop (Windows)

Bản PC của STEMStudio: tách stem bằng AI ngay trên máy, mixer, xuất/nhập `.stemproj` (cùng định dạng với app Android) và **chế độ server** để điện thoại gửi nhạc sang PC xử lý.

## Chạy
1. Giải nén cả thư mục (giữ `STEMStudio.exe` cạnh `onnxruntime.dll`).
2. Mở `STEMStudio.exe` → tab **Cài đặt** → chọn model → **Tải về** (hoặc **Chọn file .onnx từ máy**).
3. Tab **Thư viện** → **Tách file nhạc…** (chọn được nhiều file). Xong thì chọn project bên trái để nghe và mix.

Nếu báo thiếu `VCRUNTIME140.dll`, cài *Microsoft Visual C++ Redistributable (x64)*.

## Chế độ server (điện thoại → PC)
1. Tab **Server** → **Bật server**. Windows có thể hỏi quyền tường lửa: chọn **Mạng riêng (Private)**.
2. Chọn **Card mạng** đúng với mạng Wi-Fi/LAN mà điện thoại đang dùng (nếu máy có VPN hoặc máy ảo, địa chỉ tự động có thể là của VPN). PC hiển thị `Địa chỉ` (IP:cổng) và `Mã ghép đôi`.
3. Trên điện thoại (app STEMStudio ≥ 0.3.0): **Cài đặt → Máy chủ PC**, nhập địa chỉ và mã, bấm *Kiểm tra kết nối*.
4. Ở Thư viện chọn bài → **Gửi sang PC**. PC tách xong, điện thoại tự tải project về Studio.

Bảo mật: server chỉ nhận kết nối từ địa chỉ mạng nội bộ (192.168.x.x, 10.x.x.x, 172.16–31.x.x, link-local) và mọi request cần mã ghép đôi. Dữ liệu đi qua HTTP thường (không mã hoá), nên chỉ dùng trên mạng nhà/mạng tin cậy và đừng mở cổng ra Internet.

## Dòng lệnh
```
STEMStudio.exe --server                                   # mở giao diện và tự bật server
STEMStudio.exe --separate bai.mp3 model.onnx ra.stemproj  # tách không cần giao diện
STEMStudio.exe --serve 8765 MACGHEPDOI model.onnx [IP]    # chỉ chạy server, không giao diện (IP = card mạng, tuỳ chọn)
```
(Bản phát hành Windows không mở cửa sổ console, nên hai lệnh sau chủ yếu dùng khi tự build.)

## Thư mục dữ liệu
Mặc định ở `%APPDATA%\STEMStudio` (project, model, cấu hình). Đặt biến môi trường `STEMSTUDIO_DATA_DIR` để dùng chỗ khác, ví dụ để chạy bản portable trên USB.

## Tự build
Cần Rust (stable). `cd desktop && cargo build --release`. Đặt `onnxruntime.dll` (v1.22.x) cạnh file exe hoặc trỏ biến môi trường `ORT_DYLIB_PATH`.

## Giấy phép
GNU GPL v3.0 (xem `LICENSE`). Font Be Vietnam Pro nhúng trong chương trình theo SIL Open Font License 1.1 (`OFL-BeVietnamPro.txt`). Model có giấy phép riêng: HT-Demucs (Meta AI, MIT), bản ONNX của StemSplit (MIT), ONNX Runtime (Microsoft, MIT).
