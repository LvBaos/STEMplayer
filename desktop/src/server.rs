//! Chế độ server: điện thoại gửi file nhạc qua mạng LAN, PC tách stem rồi trả về file .stemproj.
//!   GET    /api/info                  -> thông tin PC, model đã sẵn sàng chưa
//!   POST   /api/jobs                  -> body = file nhạc, header X-Filename (percent-encoded) -> {"id": "..."}
//!   GET    /api/jobs/{id}             -> {"status","progress","message"}
//!   GET    /api/jobs/{id}/result      -> file .stemproj (khi status = done)
//!   DELETE /api/jobs/{id}             -> huỷ / xoá
//! Mọi request cần header `Authorization: Bearer <mã ghép đôi>` và phải đến từ địa chỉ mạng nội bộ.
use crate::config::{new_id, server_dir, stem_names};
use crate::project::{pack_stemproj, write_wav, Meta};
use crate::separate::{separate, Separator};
use anyhow::{anyhow, Result};
use serde_json::json;
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::Read;
use std::net::{IpAddr, Ipv4Addr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, SystemTime};
use tiny_http::{Header, Method, Request, Response, Server};

pub struct ServerCfg {
    pub port: u16,
    pub token: String,
    pub model: PathBuf,
    pub threads: usize,
    /// Chỉ lắng nghe trên card mạng có IP này; None = mọi card.
    pub bind: Option<Ipv4Addr>,
}

pub type Logger = Arc<dyn Fn(String) + Send + Sync>;

struct Job {
    status: String, // queued | decoding | separating | packing | done | error
    progress: f32,
    message: String,
    title: String,
    dir: PathBuf,
    input: PathBuf,
    result: Option<PathBuf>,
    cancel: Arc<AtomicBool>,
}

struct State {
    token: String,
    model: PathBuf,
    threads: usize,
    jobs: Mutex<HashMap<String, Job>>,
    tx: Mutex<Sender<String>>,
    stopped: AtomicBool,
    log: Logger,
}

pub struct ServerHandle {
    server: Arc<Server>,
    state: Arc<State>,
}

impl ServerHandle {
    pub fn stop(&self) {
        self.state.stopped.store(true, Ordering::Relaxed);
        self.server.unblock();
    }
}

const MAX_UPLOAD: u64 = 2 * 1024 * 1024 * 1024;

pub fn is_lan(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_private() || v4.is_loopback() || v4.is_link_local(),
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() { return is_lan(IpAddr::V4(v4)); }
            let s = v6.segments();
            v6.is_loopback() || (s[0] & 0xfe00) == 0xfc00 || (s[0] & 0xffc0) == 0xfe80
        }
    }
}

/// Một card mạng có địa chỉ IPv4 (không tính loopback).
#[derive(Clone, Debug)]
pub struct NetIf {
    pub name: String,
    pub ip: Ipv4Addr,
}

impl NetIf {
    pub fn label(&self) -> String { format!("{} — {}", self.name, self.ip) }
}

/// Liệt kê các card mạng IPv4. Địa chỉ mạng riêng (192.168.x.x, 10.x.x.x, 172.16-31.x.x) xếp trước,
/// địa chỉ tự cấp (169.254.x.x) xếp cuối.
pub fn list_interfaces() -> Vec<NetIf> {
    let mut v: Vec<NetIf> = if_addrs::get_if_addrs()
        .unwrap_or_default()
        .into_iter()
        .filter(|i| !i.is_loopback())
        .filter_map(|i| match i.ip() {
            IpAddr::V4(ip) => Some(NetIf { name: i.name.clone(), ip }),
            _ => None,
        })
        .collect();
    v.sort_by_key(|i| if i.ip.is_link_local() { 2 } else if i.ip.is_private() { 0 } else { 1 });
    v.dedup_by(|a, b| a.ip == b.ip);
    v
}

pub fn start(cfg: ServerCfg, log: Logger) -> Result<ServerHandle> {
    crate::ortinit::ensure()?;
    let host = IpAddr::V4(cfg.bind.unwrap_or(Ipv4Addr::UNSPECIFIED));
    let server = Arc::new(
        Server::http((host, cfg.port)).map_err(|e| anyhow!("Không mở được {}:{}: {e}", host, cfg.port))?,
    );
    let root = server_dir();
    fs::create_dir_all(&root)?;
    cleanup_old(&root);
    let (tx, rx) = mpsc::channel::<String>();
    let state = Arc::new(State {
        token: cfg.token, model: cfg.model, threads: cfg.threads,
        jobs: Mutex::new(HashMap::new()), tx: Mutex::new(tx),
        stopped: AtomicBool::new(false), log,
    });
    { let st = state.clone(); thread::spawn(move || worker(st, rx)); }
    {
        let st = state.clone();
        let srv = server.clone();
        thread::spawn(move || {
            for rq in srv.incoming_requests() {
                let st = st.clone();
                thread::spawn(move || handle(&st, rq));
            }
        });
    }
    (state.log)(format!("Server đã chạy ở {}:{}", host, cfg.port));
    Ok(ServerHandle { server, state })
}

fn cleanup_old(root: &PathBuf) {
    if let Ok(rd) = fs::read_dir(root) {
        for e in rd.flatten() {
            let old = e.metadata().and_then(|m| m.modified()).ok()
                .and_then(|t| SystemTime::now().duration_since(t).ok())
                .map(|d| d > Duration::from_secs(24 * 3600)).unwrap_or(false);
            if old { let _ = fs::remove_dir_all(e.path()); }
        }
    }
}

fn set_job(st: &State, id: &str, f: impl FnOnce(&mut Job)) {
    if let Some(j) = st.jobs.lock().unwrap().get_mut(id) { f(j); }
}

fn worker(st: Arc<State>, rx: Receiver<String>) {
    let mut sep: Option<Separator> = None;
    while !st.stopped.load(Ordering::Relaxed) {
        let id = match rx.recv_timeout(Duration::from_millis(500)) {
            Ok(id) => id,
            Err(mpsc::RecvTimeoutError::Timeout) => continue,
            Err(_) => break,
        };
        let info = st.jobs.lock().unwrap().get(&id).map(|j| (j.input.clone(), j.title.clone(), j.dir.clone(), j.cancel.clone()));
        let Some((input, title, dir, cancel)) = info else { continue };
        if cancel.load(Ordering::Relaxed) { continue; }
        (st.log)(format!("Bắt đầu xử lý: {title}"));
        set_job(&st, &id, |j| { j.status = "decoding".into(); j.message = "Đang giải mã…".into(); });
        let res = (|| -> Result<PathBuf> {
            let mix = crate::audio::decode_stereo_44k(&input)?;
            set_job(&st, &id, |j| { j.status = "separating".into(); j.message = "Đang tách stem…".into(); });
            if sep.is_none() { sep = Some(Separator::load(&st.model, st.threads)?); }
            let s = sep.as_mut().unwrap();
            let id2 = id.clone();
            let st2 = st.clone();
            let stems = separate(s, &mix, &mut |p| set_job(&st2, &id2, |j| j.progress = p), &cancel)?;
            set_job(&st, &id, |j| { j.status = "packing".into(); j.message = "Đang đóng gói…".into(); });
            let model_id = st.model.file_stem().map(|s| s.to_string_lossy().to_string());
            let meta = Meta::new(&title, model_id, stem_names(stems.len()));
            let out = dir.join("result.stemproj");
            pack_stemproj(&out, &meta, |i, w| write_wav(w, &stems[i]))?;
            let _ = fs::remove_file(&input);
            Ok(out)
        })();
        match res {
            Ok(out) => {
                set_job(&st, &id, |j| { j.status = "done".into(); j.progress = 1.0; j.message = "Xong".into(); j.result = Some(out); });
                (st.log)(format!("Xong: {title}"));
            }
            Err(e) => {
                let msg = e.to_string();
                set_job(&st, &id, |j| { j.status = "error".into(); j.message = msg.clone(); });
                (st.log)(format!("Lỗi ({title}): {msg}"));
            }
        }
    }
}

fn header(rq: &Request, name: &str) -> Option<String> {
    rq.headers().iter().find(|h| h.field.as_str().as_str().eq_ignore_ascii_case(name)).map(|h| h.value.as_str().to_string())
}

fn json_resp(code: u16, v: serde_json::Value) -> Response<std::io::Cursor<Vec<u8>>> {
    Response::from_string(v.to_string())
        .with_status_code(code)
        .with_header(Header::from_bytes(&b"Content-Type"[..], &b"application/json; charset=utf-8"[..]).unwrap())
}

fn percent_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            let hi = (b[i + 1] as char).to_digit(16);
            let lo = (b[i + 2] as char).to_digit(16);
            if let (Some(h), Some(l)) = (hi, lo) { out.push((h * 16 + l) as u8); i += 3; continue; }
        }
        out.push(if b[i] == b'+' { b' ' } else { b[i] });
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

fn handle(st: &Arc<State>, mut rq: Request) {
    let lan = rq.remote_addr().map(|a| is_lan(a.ip())).unwrap_or(false);
    if !lan {
        let _ = rq.respond(json_resp(403, json!({"error": "Chỉ chấp nhận kết nối từ mạng nội bộ"})));
        return;
    }
    let auth_ok = header(&rq, "Authorization").map(|v| v.trim() == format!("Bearer {}", st.token)).unwrap_or(false);
    if !auth_ok {
        let _ = rq.respond(json_resp(401, json!({"error": "Sai mã ghép đôi"})));
        return;
    }
    let method = rq.method().clone();
    let url = rq.url().split('?').next().unwrap_or("").to_string();
    let parts: Vec<&str> = url.trim_matches('/').split('/').collect();

    match (&method, parts.as_slice()) {
        (Method::Get, ["api", "info"]) => {
            let busy = st.jobs.lock().unwrap().values().filter(|j| matches!(j.status.as_str(), "queued" | "decoding" | "separating" | "packing")).count();
            let _ = rq.respond(json_resp(200, json!({
                "app": "STEMStudio Desktop", "version": env!("CARGO_PKG_VERSION"),
                "modelReady": st.model.exists(), "model": st.model.file_stem().map(|s| s.to_string_lossy().to_string()),
                "busyJobs": busy,
            })));
        }
        (Method::Post, ["api", "jobs"]) => {
            let name = percent_decode(&header(&rq, "X-Filename").unwrap_or_else(|| "track".into()));
            let ext: String = name.rsplit('.').next().filter(|e| e.len() <= 5 && e.chars().all(|c| c.is_ascii_alphanumeric())).unwrap_or("bin").to_lowercase();
            let title = name.rsplit_once('.').map(|(a, _)| a.to_string()).unwrap_or(name.clone());
            let id = new_id();
            let dir = server_dir().join(&id);
            let input = dir.join(format!("input.{ext}"));
            let saved = (|| -> Result<u64> {
                fs::create_dir_all(&dir)?;
                let mut f = File::create(&input)?;
                let mut limited = rq.as_reader().take(MAX_UPLOAD);
                Ok(std::io::copy(&mut limited, &mut f)?)
            })();
            match saved {
                Ok(n) if n > 0 => {
                    st.jobs.lock().unwrap().insert(id.clone(), Job {
                        status: "queued".into(), progress: 0.0, message: "Đang chờ".into(), title: title.clone(),
                        dir, input, result: None, cancel: Arc::new(AtomicBool::new(false)),
                    });
                    let _ = st.tx.lock().unwrap().send(id.clone());
                    (st.log)(format!("Nhận file: {title} ({} MB)", n / 1_000_000));
                    let _ = rq.respond(json_resp(202, json!({"id": id})));
                }
                Ok(_) => { let _ = fs::remove_dir_all(&dir); let _ = rq.respond(json_resp(400, json!({"error": "File rỗng"}))); }
                Err(e) => { let _ = fs::remove_dir_all(&dir); let _ = rq.respond(json_resp(500, json!({"error": e.to_string()}))); }
            }
        }
        (Method::Get, ["api", "jobs", id]) => {
            let v = st.jobs.lock().unwrap().get(*id).map(|j| json!({"id": id, "status": j.status, "progress": j.progress, "message": j.message, "title": j.title}));
            let _ = rq.respond(match v { Some(v) => json_resp(200, v), None => json_resp(404, json!({"error": "Không có job này"})) });
        }
        (Method::Get, ["api", "jobs", id, "result"]) => {
            let path = st.jobs.lock().unwrap().get(*id).and_then(|j| if j.status == "done" { j.result.clone() } else { None });
            match path.and_then(|p| File::open(p).ok()) {
                Some(f) => {
                    let _ = rq.respond(Response::from_file(f).with_header(
                        Header::from_bytes(&b"Content-Type"[..], &b"application/octet-stream"[..]).unwrap()));
                }
                None => { let _ = rq.respond(json_resp(409, json!({"error": "Chưa xong hoặc không có kết quả"}))); }
            }
        }
        (Method::Delete, ["api", "jobs", id]) => {
            let job = st.jobs.lock().unwrap().remove(*id);
            if let Some(j) = job { j.cancel.store(true, Ordering::Relaxed); let _ = fs::remove_dir_all(&j.dir); }
            let _ = rq.respond(json_resp(200, json!({"ok": true})));
        }
        _ => { let _ = rq.respond(json_resp(404, json!({"error": "Không tồn tại"}))); }
    }
}
