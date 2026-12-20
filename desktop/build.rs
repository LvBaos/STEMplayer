// Nhúng icon vào file .exe trên Windows. Lỗi ở bước này không làm hỏng build (chỉ mất icon).
fn main() {
    #[cfg(windows)]
    {
        let mut res = winres::WindowsResource::new();
        res.set_icon("icon.ico");
        res.set("ProductName", "STEMStudio Desktop");
        res.set("FileDescription", "STEMStudio Desktop");
        if let Err(e) = res.compile() {
            println!("cargo:warning=Không nhúng được icon: {e}");
        }
    }
}
