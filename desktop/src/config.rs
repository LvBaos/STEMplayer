use rand::Rng;
use serde::{Deserialize, Serialize};
use std::path::PathBuf;

#[allow(dead_code)]
pub struct ModelInfo {
    pub id: &'static str,
    pub name: &'static str,
    pub url: &'static str,
    pub size_mb: u32,
}

/// Cùng danh sách với app Android (StemSplit — MIT).
pub const MODELS: &[ModelInfo] = &[
    ModelInfo { id: "htdemucs", name: "htdemucs · 4 stem (316 MB)", size_mb: 316,
        url: "https://huggingface.co/StemSplitio/htdemucs-onnx/resolve/main/htdemucs.onnx" },
    ModelInfo { id: "htdemucs_fp16", name: "htdemucs fp16 · 4 stem (166 MB)", size_mb: 166,
        url: "https://huggingface.co/StemSplitio/htdemucs-onnx/resolve/main/htdemucs_fp16weights.onnx" },
    ModelInfo { id: "htdemucs_6s", name: "htdemucs 6s · 6 stem (258 MB)", size_mb: 258,
        url: "https://huggingface.co/StemSplitio/htdemucs-6s-onnx/resolve/main/htdemucs_6s.onnx" },
    ModelInfo { id: "htdemucs_6s_fp16", name: "htdemucs 6s fp16 · 6 stem (136 MB)", size_mb: 136,
        url: "https://huggingface.co/StemSplitio/htdemucs-6s-onnx/resolve/main/htdemucs_6s_fp16weights.onnx" },
];

pub fn stem_names(n: usize) -> Vec<String> {
    let v: Vec<&str> = match n {
        2 => vec!["vocals", "accompaniment"],
        4 => vec!["drums", "bass", "other", "vocals"],
        6 => vec!["drums", "bass", "other", "vocals", "guitar", "piano"],
        _ => return (1..=n).map(|i| format!("stem{i}")).collect(),
    };
    v.into_iter().map(String::from).collect()
}

/// Thư mục dữ liệu. Đặt biến môi trường STEMSTUDIO_DATA_DIR để dùng chỗ khác (bản portable, hoặc khi chạy test).
pub fn data_dir() -> PathBuf {
    if let Some(p) = std::env::var_os("STEMSTUDIO_DATA_DIR") {
        return PathBuf::from(p);
    }
    dirs::data_dir().unwrap_or_else(|| PathBuf::from(".")).join("STEMStudio")
}
pub fn projects_dir() -> PathBuf { data_dir().join("projects") }
pub fn models_dir() -> PathBuf { data_dir().join("models") }
pub fn server_dir() -> PathBuf { data_dir().join("server") }

pub fn new_id() -> String {
    let mut r = rand::thread_rng();
    (0..16).map(|_| format!("{:x}", r.gen_range(0..16))).collect()
}

/// Mã ghép đôi dễ đọc (bỏ các ký tự dễ nhầm như 0/O, 1/I).
pub fn new_token() -> String {
    const A: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    let mut r = rand::thread_rng();
    (0..8).map(|_| A[r.gen_range(0..A.len())] as char).collect()
}

#[derive(Serialize, Deserialize, Clone)]
#[serde(default)]
pub struct Config {
    pub model_id: String,
    /// Đường dẫn model tự chọn (để trống = dùng model tải trong thư mục models).
    pub model_path: String,
    pub port: u16,
    pub token: String,
    pub threads: usize,
    pub autostart_server: bool,
    /// IPv4 của card mạng mà server lắng nghe (để trống = tự động, lắng nghe mọi card).
    pub bind_ip: String,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            model_id: "htdemucs".into(),
            model_path: String::new(),
            port: 8765,
            token: new_token(),
            threads: std::thread::available_parallelism().map(|n| n.get().min(8)).unwrap_or(4),
            autostart_server: false,
            bind_ip: String::new(),
        }
    }
}

impl Config {
    fn path() -> PathBuf { data_dir().join("config.json") }

    pub fn load() -> Config {
        let c: Config = std::fs::read_to_string(Self::path())
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        c.save();
        c
    }

    pub fn save(&self) {
        let _ = std::fs::create_dir_all(data_dir());
        if let Ok(s) = serde_json::to_string_pretty(self) {
            let _ = std::fs::write(Self::path(), s);
        }
    }

    pub fn model_file(&self) -> Option<PathBuf> {
        if !self.model_path.is_empty() {
            let p = PathBuf::from(&self.model_path);
            if p.exists() { return Some(p); }
        }
        let p = models_dir().join(format!("{}.onnx", self.model_id));
        p.exists().then_some(p)
    }
}
