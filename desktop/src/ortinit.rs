use anyhow::{anyhow, Result};
use std::path::PathBuf;
use std::sync::OnceLock;

static INIT: OnceLock<std::result::Result<(), String>> = OnceLock::new();

/// Nạp ONNX Runtime động. File thư viện phải nằm cạnh chương trình (bản phát hành đã kèm sẵn)
/// hoặc trỏ bằng biến môi trường ORT_DYLIB_PATH.
pub fn ensure() -> Result<()> {
    INIT.get_or_init(|| {
        let name = if cfg!(windows) { "onnxruntime.dll" }
            else if cfg!(target_os = "macos") { "libonnxruntime.dylib" }
            else { "libonnxruntime.so" };
        let mut cands: Vec<PathBuf> = Vec::new();
        if let Ok(p) = std::env::var("ORT_DYLIB_PATH") { cands.push(PathBuf::from(p)); }
        if let Ok(exe) = std::env::current_exe() {
            if let Some(d) = exe.parent() { cands.push(d.join(name)); }
        }
        cands.push(PathBuf::from(name));
        let Some(path) = cands.into_iter().find(|p| p.exists()) else {
            return Err(format!("Không tìm thấy {name}. Hãy đặt file này cạnh chương trình."));
        };
        let p = path.to_string_lossy().to_string();
        match std::panic::catch_unwind(|| { let _ = ort::init_from(p).commit(); }) {
            Ok(_) => Ok(()),
            Err(_) => Err("Không nạp được ONNX Runtime (sai phiên bản? cần 1.22.x).".to_string()),
        }
    })
    .clone()
    .map_err(|e| anyhow!(e))
}
