use crate::config::{self, Config, MODELS};
use crate::player::Player;
use crate::project::{self, Project};
use crate::{audio, ortinit, separate, server};
use eframe::egui;
use std::net::Ipv4Addr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::Arc;
use std::time::Duration;

#[derive(PartialEq, Clone, Copy)]
enum Tab { Library, Server, Settings }

enum Msg {
    Progress(String, f32),
    Added(Project),
    BatchEnd(Option<String>),
    Download(String, f32),
    DownloadEnd(Result<String, String>),
    Log(String),
}

struct Busy { label: String, progress: f32, cancel: Arc<AtomicBool> }

pub struct App {
    ctx: egui::Context,
    cfg: Config,
    tab: Tab,
    projects: Vec<Project>,
    sel: Option<usize>,
    player: Option<Player>,
    gains: Vec<f32>,
    tx: Sender<Msg>,
    rx: Receiver<Msg>,
    status: String,
    busy: Option<Busy>,
    download: Option<(String, f32)>,
    server: Option<server::ServerHandle>,
    log: Vec<String>,
    ort_status: Option<String>,
    ifaces: Vec<server::NetIf>,
}

fn audio_filter(d: rfd::FileDialog) -> rfd::FileDialog {
    d.add_filter("Nhạc", &["mp3", "wav", "flac", "m4a", "ogg", "opus", "aac", "wma"])
}

impl App {
    pub fn new(cc: &eframe::CreationContext<'_>, autostart: bool) -> App {
        cc.egui_ctx.set_fonts(crate::fonts::definitions());
        cc.egui_ctx.set_visuals(egui::Visuals::dark());
        let (tx, rx) = channel();
        let mut app = App {
            ctx: cc.egui_ctx.clone(), cfg: Config::load(), tab: Tab::Library,
            projects: project::list_projects(), sel: None, player: None, gains: vec![],
            tx, rx, status: String::new(), busy: None, download: None,
            server: None, log: vec![], ort_status: None, ifaces: server::list_interfaces(),
        };
        if autostart || app.cfg.autostart_server { app.start_server(); }
        app
    }

    fn say(&mut self, s: impl Into<String>) { self.status = s.into(); }

    fn refresh(&mut self, select_id: Option<&str>) {
        self.projects = project::list_projects();
        if let Some(id) = select_id {
            if let Some(i) = self.projects.iter().position(|p| p.id == id) { self.select(Some(i)); return; }
        }
        self.sel = None; self.player = None;
    }

    fn select(&mut self, idx: Option<usize>) {
        if let (Some(i), Some(_)) = (self.sel, &self.player) { self.save_gains(i); }
        self.sel = idx;
        self.player = None;
        let Some(i) = idx else { return };
        let p = self.projects[i].clone();
        match project::load_stems(&p).and_then(|st| {
            let g: Vec<f32> = (0..p.meta.stems.len()).map(|k| p.meta.gains.get(k).copied().unwrap_or(1.0)).collect();
            Player::new(st.into_iter().map(Arc::new).collect(), &g).map(|pl| (pl, g))
        }) {
            Ok((pl, g)) => { self.player = Some(pl); self.gains = g; }
            Err(e) => self.say(format!("Không mở được project: {e:#}")),
        }
    }

    fn save_gains(&mut self, i: usize) {
        if let Some(p) = self.projects.get(i) { project::save_gains(p, &self.gains); }
    }

    fn start_separate(&mut self, files: Vec<PathBuf>) {
        let Some(model) = self.cfg.model_file() else {
            self.say("Chưa có model. Vào tab Cài đặt để tải hoặc chọn file .onnx.");
            return;
        };
        let cancel = Arc::new(AtomicBool::new(false));
        self.busy = Some(Busy { label: "Đang chuẩn bị…".into(), progress: 0.0, cancel: cancel.clone() });
        let (tx, ctx, threads) = (self.tx.clone(), self.ctx.clone(), self.cfg.threads);
        std::thread::spawn(move || {
            let send = |m: Msg| { let _ = tx.send(m); ctx.request_repaint(); };
            let res = (|| -> anyhow::Result<()> {
                let mut sep = separate::Separator::load(&model, threads)?;
                let model_id = model.file_stem().map(|s| s.to_string_lossy().to_string());
                let total = files.len();
                for (n, f) in files.iter().enumerate() {
                    let name = f.file_stem().map(|s| s.to_string_lossy().to_string()).unwrap_or_else(|| "track".into());
                    let label = format!("({}/{}) {name}", n + 1, total);
                    send(Msg::Progress(format!("{label}: giải mã…"), n as f32 / total as f32));
                    let mix = audio::decode_stereo_44k(f)?;
                    let stems = separate::separate(&mut sep, &mix, &mut |p| {
                        send(Msg::Progress(format!("{label}: tách stem"), (n as f32 + p) / total as f32));
                    }, &cancel)?;
                    let p = project::save_project(&name, model_id.clone(), &config::stem_names(stems.len()), &stems)?;
                    send(Msg::Added(p));
                }
                Ok(())
            })();
            send(Msg::BatchEnd(res.err().map(|e| format!("{e:#}"))));
        });
    }

    fn start_download(&mut self, idx: usize) {
        let m = &MODELS[idx];
        let (tx, ctx) = (self.tx.clone(), self.ctx.clone());
        let (url, id) = (m.url.to_string(), m.id.to_string());
        self.download = Some((id.clone(), 0.0));
        std::thread::spawn(move || {
            let send = |m: Msg| { let _ = tx.send(m); ctx.request_repaint(); };
            let res = (|| -> anyhow::Result<String> {
                use std::io::{Read, Write};
                std::fs::create_dir_all(config::models_dir())?;
                let dest = config::models_dir().join(format!("{id}.onnx"));
                let part = dest.with_extension("part");
                let resp = ureq::get(&url).call().map_err(|e| anyhow::anyhow!("Tải lỗi: {e}"))?;
                let total: u64 = resp.header("Content-Length").and_then(|v| v.parse().ok()).unwrap_or(0);
                let mut r = resp.into_reader();
                let mut f = std::fs::File::create(&part)?;
                let (mut buf, mut done) = (vec![0u8; 1 << 16], 0u64);
                loop {
                    let n = r.read(&mut buf)?;
                    if n == 0 { break; }
                    f.write_all(&buf[..n])?;
                    done += n as u64;
                    if total > 0 { send(Msg::Download(id.clone(), done as f32 / total as f32)); }
                }
                drop(f);
                if done < 1_000_000 { anyhow::bail!("File tải về quá nhỏ"); }
                let _ = std::fs::remove_file(&dest);
                std::fs::rename(&part, &dest)?;
                Ok(id.clone())
            })();
            send(Msg::DownloadEnd(res.map_err(|e| format!("{e:#}"))));
        });
    }

    fn start_server(&mut self) {
        if self.server.is_some() { return; }
        let Some(model) = self.cfg.model_file() else {
            self.say("Chưa có model — cần tải hoặc chọn model trước khi bật server.");
            return;
        };
        let (tx, ctx) = (self.tx.clone(), self.ctx.clone());
        let log: server::Logger = Arc::new(move |m| { let _ = tx.send(Msg::Log(m)); ctx.request_repaint(); });
        let bind = self.selected_bind();
        if !self.cfg.bind_ip.is_empty() && bind.is_none() {
            self.log.push("Card mạng đã chọn không còn, chuyển sang tự động".into());
        }
        let cfg = server::ServerCfg { port: self.cfg.port, token: self.cfg.token.clone(), model, threads: self.cfg.threads, bind };
        match server::start(cfg, log) {
            Ok(h) => self.server = Some(h),
            Err(e) => self.say(format!("Không bật được server: {e:#}")),
        }
    }

    fn stop_server(&mut self) {
        if let Some(h) = self.server.take() { h.stop(); self.log.push("Server đã dừng".into()); }
    }

    fn poll(&mut self) {
        while let Ok(m) = self.rx.try_recv() {
            match m {
                Msg::Progress(l, p) => if let Some(b) = &mut self.busy { b.label = l; b.progress = p; },
                Msg::Added(p) => { let id = p.id.clone(); self.refresh(Some(&id)); }
                Msg::BatchEnd(err) => {
                    self.busy = None;
                    self.say(match err { None => "Đã tách xong.".to_string(), Some(e) => format!("Lỗi: {e}") });
                }
                Msg::Download(id, p) => self.download = Some((id, p)),
                Msg::DownloadEnd(r) => {
                    self.download = None;
                    match r { Ok(id) => { self.cfg.model_id = id; self.cfg.model_path.clear(); self.cfg.save(); self.say("Đã tải model."); }
                              Err(e) => self.say(e) }
                }
                Msg::Log(s) => { self.log.push(s); if self.log.len() > 200 { self.log.remove(0); } }
            }
        }
    }

    // ---------------- giao diện ----------------
    fn ui_library(&mut self, ui: &mut egui::Ui) {
        egui::SidePanel::left("lib").default_width(260.0).show_inside(ui, |ui| {
            ui.add_space(6.0);
            if ui.add_enabled(self.busy.is_none(), egui::Button::new("➕ Tách file nhạc…")).clicked() {
                if let Some(f) = audio_filter(rfd::FileDialog::new()).pick_files() { self.start_separate(f); }
            }
            if ui.button("📥 Nhập project (.stemproj)…").clicked() {
                if let Some(f) = rfd::FileDialog::new().add_filter("STEMStudio project", &["stemproj", "zip"]).pick_files() {
                    let mut last = None; let mut errs = vec![];
                    for p in f { match project::import_stemproj(&p) { Ok(pr) => last = Some(pr.id), Err(e) => errs.push(format!("{e:#}")) } }
                    self.refresh(last.as_deref());
                    if !errs.is_empty() { self.say(format!("Lỗi nhập: {}", errs[0])); }
                }
            }
            ui.separator();
            egui::ScrollArea::vertical().show(ui, |ui| {
                let mut pick = None;
                for (i, p) in self.projects.iter().enumerate() {
                    let label = format!("{}  ·  {} stem", p.meta.title, p.meta.stems.len());
                    if ui.selectable_label(self.sel == Some(i), label).clicked() { pick = Some(i); }
                }
                if let Some(i) = pick { if self.sel != Some(i) { self.select(Some(i)); } }
                if self.projects.is_empty() { ui.label("Chưa có project nào."); }
            });
        });
        egui::CentralPanel::default().show_inside(ui, |ui| self.ui_mixer(ui));
    }

    fn ui_mixer(&mut self, ui: &mut egui::Ui) {
        let Some(i) = self.sel else { ui.label("Chọn một project bên trái, hoặc tách một bài mới."); return };
        let p = self.projects[i].clone();
        ui.heading(&p.meta.title);
        ui.label(format!("Model: {}", p.meta.model.clone().unwrap_or_else(|| "không rõ".into())));
        ui.add_space(8.0);
        if let Some(pl) = &self.player {
            let sh = pl.shared.clone();
            ui.horizontal(|ui| {
                let playing = sh.playing.load(Ordering::Relaxed);
                if ui.button(if playing { "⏸ Tạm dừng" } else { "▶ Phát" }).clicked() { sh.playing.store(!playing, Ordering::Relaxed); }
                if ui.button("⏹").clicked() { sh.playing.store(false, Ordering::Relaxed); sh.seek_to(0); }
            });
            let total = sh.frames as f64 / 44100.0;
            let mut cur = sh.position() / 44100.0;
            let r = ui.add(egui::Slider::new(&mut cur, 0.0..=total.max(0.1)).show_value(false));
            if r.changed() { sh.seek_to((cur * 44100.0) as usize); }
            ui.label(format!("{} / {}", fmt_time(cur), fmt_time(total)));
            ui.add_space(8.0);
            ui.separator();
            let mut changed = false;
            for (k, name) in p.meta.stems.iter().enumerate() {
                if k >= self.gains.len() { break; }
                let r = ui.add(egui::Slider::new(&mut self.gains[k], 0.0..=1.5).text(name));
                if r.changed() { sh.set_gain(k, self.gains[k]); }
                if r.drag_stopped() { changed = true; }
            }
            ui.horizontal(|ui| {
                if ui.button("🎤 Karaoke (tắt vocals)").clicked() {
                    if let Some(k) = p.meta.stems.iter().position(|s| s == "vocals") { self.gains[k] = 0.0; sh.set_gain(k, 0.0); changed = true; }
                }
                if ui.button("Reset").clicked() {
                    for (k, g) in self.gains.iter_mut().enumerate() { *g = 1.0; sh.set_gain(k, 1.0); }
                    changed = true;
                }
            });
            if changed { self.save_gains(i); }
        } else {
            ui.colored_label(egui::Color32::LIGHT_RED, "Không phát được (thiếu thiết bị âm thanh hoặc file stem lỗi).");
        }
        ui.add_space(10.0);
        ui.separator();
        ui.horizontal_wrapped(|ui| {
            if ui.button("Xuất .stemproj…").clicked() {
                if let Some(o) = rfd::FileDialog::new().set_file_name(format!("{}.stemproj", project::safe_name(&p.meta.title))).save_file() {
                    let r = project::export_stemproj(&p, &o); self.say(match r { Ok(_) => "Đã xuất project".into(), Err(e) => format!("Lỗi: {e:#}") });
                }
            }
            if ui.button("Xuất stem rời (WAV)…").clicked() {
                if let Some(d) = rfd::FileDialog::new().pick_folder() {
                    let r = project::export_stems_to(&p, &d); self.say(match r { Ok(_) => "Đã xuất stem".into(), Err(e) => format!("Lỗi: {e:#}") });
                }
            }
            if ui.button("Xuất bản mix…").clicked() {
                if let Some(o) = rfd::FileDialog::new().set_file_name(format!("{} (mix).wav", project::safe_name(&p.meta.title))).save_file() {
                    let r = project::export_mix(&p, &self.gains, &o); self.say(match r { Ok(_) => "Đã xuất bản mix".into(), Err(e) => format!("Lỗi: {e:#}") });
                }
            }
            if ui.button("🗑 Xoá project").clicked() {
                self.player = None;
                project::delete_project(&p);
                self.refresh(None);
            }
        });
    }

    /// IP của card mạng đã chọn, nếu nó vẫn còn trên máy.
    fn selected_bind(&self) -> Option<Ipv4Addr> {
        let ip: Ipv4Addr = self.cfg.bind_ip.parse().ok()?;
        self.ifaces.iter().any(|i| i.ip == ip).then_some(ip)
    }

    fn ui_server(&mut self, ui: &mut egui::Ui) {
        ui.heading("Chế độ server (cho điện thoại)");
        ui.label("PC nhận file nhạc từ điện thoại qua mạng nội bộ, tách stem rồi trả về file .stemproj. Chỉ chấp nhận kết nối từ mạng LAN và phải có mã ghép đôi.");
        ui.add_space(8.0);
        let running = self.server.is_some();
        let ifaces = self.ifaces.clone();
        let mut new_bind: Option<String> = None;
        let mut refresh = false;
        ui.add_enabled_ui(!running, |ui| {
            ui.horizontal(|ui| {
                ui.label("Cổng:");
                if ui.add(egui::DragValue::new(&mut self.cfg.port).range(1024..=65535)).changed() { self.cfg.save(); }
            });
            ui.horizontal(|ui| {
                ui.label("Card mạng:");
                let current = ifaces.iter().find(|i| i.ip.to_string() == self.cfg.bind_ip)
                    .map(|i| i.label()).unwrap_or_else(|| "Tự động (mọi card mạng)".to_string());
                egui::ComboBox::from_id_salt("iface").selected_text(current).width(360.0).show_ui(ui, |ui| {
                    if ui.selectable_label(self.cfg.bind_ip.is_empty(), "Tự động (mọi card mạng)").clicked() {
                        new_bind = Some(String::new());
                    }
                    for i in &ifaces {
                        if ui.selectable_label(self.cfg.bind_ip == i.ip.to_string(), i.label()).clicked() {
                            new_bind = Some(i.ip.to_string());
                        }
                    }
                });
                if ui.button("Làm mới").clicked() { refresh = true; }
            });
            ui.horizontal(|ui| {
                ui.label("Mã ghép đôi:");
                if ui.text_edit_singleline(&mut self.cfg.token).changed() { self.cfg.save(); }
                if ui.button("Tạo mã mới").clicked() { self.cfg.token = config::new_token(); self.cfg.save(); }
            });
        });
        if let Some(b) = new_bind { self.cfg.bind_ip = b; self.cfg.save(); }
        if refresh { self.ifaces = server::list_interfaces(); }
        if ui.checkbox(&mut self.cfg.autostart_server, "Tự bật server khi mở chương trình").changed() { self.cfg.save(); }
        ui.add_space(6.0);
        if running {
            if ui.button("Dừng server").clicked() { self.stop_server(); }
            ui.add_space(6.0);
            ui.label("Nhập vào app trên điện thoại (Cài đặt → Máy chủ PC):");
            let port = self.cfg.port;
            if let Some(ip) = self.selected_bind() {
                ui.monospace(format!("Địa chỉ: {ip}:{port}"));
            } else {
                ui.label("Địa chỉ (chọn cái cùng mạng Wi-Fi với điện thoại, thường là 192.168.x.x):");
                for i in &self.ifaces { ui.monospace(format!("  {}:{port}   ({})", i.ip, i.name)); }
                if self.ifaces.len() > 1 {
                    ui.label("Có nhiều card mạng (VPN, máy ảo…). Nếu điện thoại không kết nối được, hãy dừng server và chọn đúng card Wi-Fi/LAN ở trên.");
                }
            }
            ui.monospace(format!("Mã:      {}", self.cfg.token));
            ui.label("Lần đầu chạy, Windows có thể hỏi quyền tường lửa — chọn \"Mạng riêng\" (Private).");
        } else if ui.button("Bật server").clicked() { self.start_server(); }
        ui.add_space(8.0);
        ui.separator();
        ui.label("Nhật ký:");
        egui::ScrollArea::vertical().stick_to_bottom(true).show(ui, |ui| {
            for l in &self.log { ui.monospace(l); }
        });
    }

    fn ui_settings(&mut self, ui: &mut egui::Ui) {
        ui.heading("Model tách stem");
        let mut changed = false;
        for (i, m) in MODELS.iter().enumerate() {
            let installed = config::models_dir().join(format!("{}.onnx", m.id)).exists();
            ui.horizontal(|ui| {
                if ui.radio_value(&mut self.cfg.model_id, m.id.to_string(), m.name).changed() { self.cfg.model_path.clear(); changed = true; }
                if installed { ui.colored_label(egui::Color32::LIGHT_GREEN, "đã cài"); } else { ui.label("chưa cài"); }
                match &self.download {
                    Some((id, p)) if id == m.id => { ui.add(egui::ProgressBar::new(*p).desired_width(120.0).show_percentage()); }
                    _ => if !installed && self.download.is_none() && ui.button("Tải về").clicked() { self.start_download(i); },
                }
            });
        }
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            if ui.button("Chọn file .onnx từ máy…").clicked() {
                if let Some(f) = rfd::FileDialog::new().add_filter("ONNX", &["onnx"]).pick_file() {
                    self.cfg.model_path = f.to_string_lossy().to_string(); changed = true;
                }
            }
            if !self.cfg.model_path.is_empty() {
                ui.label(&self.cfg.model_path);
                if ui.button("Bỏ chọn").clicked() { self.cfg.model_path.clear(); changed = true; }
            }
        });
        ui.horizontal(|ui| {
            ui.label("Số luồng CPU:");
            if ui.add(egui::DragValue::new(&mut self.cfg.threads).range(1..=32)).changed() { changed = true; }
        });
        if changed { self.cfg.save(); }
        ui.add_space(8.0);
        ui.separator();
        ui.heading("ONNX Runtime");
        if ui.button("Kiểm tra").clicked() {
            self.ort_status = Some(match ortinit::ensure() { Ok(_) => "OK: đã nạp được ONNX Runtime".into(), Err(e) => format!("Lỗi: {e}") });
        }
        if let Some(s) = &self.ort_status { ui.label(s); }
        ui.add_space(8.0);
        ui.separator();
        ui.heading("Giới thiệu");
        ui.label(format!("STEMStudio Desktop {} — phần mềm tự do theo GNU GPL v3.0.", env!("CARGO_PKG_VERSION")));
        ui.label("Font: Be Vietnam Pro (SIL Open Font License 1.1).");
        ui.label("Model: HT-Demucs (Meta AI, MIT) · bản ONNX của StemSplit (MIT) · ONNX Runtime (Microsoft, MIT).");
        ui.hyperlink_to("Mã nguồn & bản phát hành", "https://github.com/LvBaos/STEMplayer");
        ui.label(format!("Dữ liệu: {}", config::data_dir().display()));
    }
}

fn fmt_time(s: f64) -> String { let s = s as u64; format!("{}:{:02}", s / 60, s % 60) }

impl eframe::App for App {
    fn update(&mut self, ctx: &egui::Context, _f: &mut eframe::Frame) {
        self.poll();
        if self.player.as_ref().map(|p| p.shared.playing.load(Ordering::Relaxed)).unwrap_or(false) {
            ctx.request_repaint_after(Duration::from_millis(100));
        }
        egui::TopBottomPanel::top("top").show(ctx, |ui| {
            ui.horizontal(|ui| {
                ui.selectable_value(&mut self.tab, Tab::Library, "🎵 Thư viện");
                ui.selectable_value(&mut self.tab, Tab::Server, if self.server.is_some() { "📡 Server (đang chạy)" } else { "📡 Server" });
                ui.selectable_value(&mut self.tab, Tab::Settings, "⚙ Cài đặt");
            });
        });
        egui::TopBottomPanel::bottom("bottom").show(ctx, |ui| {
            if let Some(b) = &self.busy {
                ui.horizontal(|ui| {
                    ui.add(egui::ProgressBar::new(b.progress).desired_width(260.0).show_percentage());
                    ui.label(&b.label);
                    if ui.button("Huỷ").clicked() { b.cancel.store(true, Ordering::Relaxed); }
                });
            }
            if let Some((_, p)) = &self.download { ui.add(egui::ProgressBar::new(*p).text("Đang tải model…")); }
            ui.label(&self.status);
        });
        egui::CentralPanel::default().show(ctx, |ui| match self.tab {
            Tab::Library => self.ui_library(ui),
            Tab::Server => self.ui_server(ui),
            Tab::Settings => self.ui_settings(ui),
        });
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        if let (Some(i), Some(_)) = (self.sel, &self.player) { self.save_gains(i); }
        self.stop_server();
    }
}
