#![cfg_attr(all(not(debug_assertions), target_os = "windows"), windows_subsystem = "windows")]

mod app;
mod audio;
mod config;
mod fonts;
mod ortinit;
mod player;
mod project;
mod separate;
mod server;

use std::path::Path;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.first().map(|s| s.as_str()) {
        // stemstudio-desktop --separate <nhạc> <model.onnx> <ra.stemproj>
        Some("--separate") if args.len() == 4 => {
            if let Err(e) = cli_separate(Path::new(&args[1]), Path::new(&args[2]), Path::new(&args[3])) {
                eprintln!("Lỗi: {e:#}");
                std::process::exit(1);
            }
        }
        // stemstudio-desktop --serve <cổng> <mã> <model.onnx> [IP card mạng]
        Some("--serve") if args.len() >= 4 => {
            let cfg = server::ServerCfg {
                port: args[1].parse().unwrap_or(8765), token: args[2].clone(),
                model: args[3].clone().into(), threads: 4,
                bind: args.get(4).and_then(|s| s.parse().ok()),
            };
            match server::start(cfg, Arc::new(|m| eprintln!("{m}"))) {
                Ok(_h) => loop { std::thread::sleep(std::time::Duration::from_secs(3600)); },
                Err(e) => { eprintln!("Lỗi: {e:#}"); std::process::exit(1); }
            }
        }
        _ => {
            let autostart = args.iter().any(|a| a == "--server");
            let opts = eframe::NativeOptions {
                viewport: eframe::egui::ViewportBuilder::default().with_inner_size([980.0, 640.0]).with_title("STEMStudio"),
                ..Default::default()
            };
            let _ = eframe::run_native("STEMStudio", opts, Box::new(move |cc| Ok(Box::new(app::App::new(cc, autostart)))));
        }
    }
}

fn cli_separate(input: &Path, model: &Path, out: &Path) -> anyhow::Result<()> {
    let mix = audio::decode_stereo_44k(input)?;
    eprintln!("Đã giải mã {} khung hình", mix.len() / 2);
    let mut sep = separate::Separator::load(model, 4)?;
    let cancel = AtomicBool::new(false);
    let stems = separate::separate(&mut sep, &mix, &mut |p| eprintln!("  {:.0}%", p * 100.0), &cancel)?;
    let title = input.file_stem().map(|s| s.to_string_lossy().to_string()).unwrap_or_else(|| "track".into());
    let meta = project::Meta::new(&title, model.file_stem().map(|s| s.to_string_lossy().to_string()), config::stem_names(stems.len()));
    project::pack_stemproj(out, &meta, |i, w| project::write_wav(w, &stems[i]))?;
    eprintln!("Đã ghi {}", out.display());
    Ok(())
}
