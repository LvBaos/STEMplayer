use crate::config::{new_id, projects_dir};
use anyhow::{anyhow, bail, Result};
use serde::{Deserialize, Serialize};
use std::fs::{self, File};
use std::io::{BufReader, BufWriter, Write};
use std::path::{Path, PathBuf};
use zip::write::SimpleFileOptions;

/// Cùng định dạng project.json với app Android.
#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct Meta {
    #[serde(default)]
    pub format: String,
    #[serde(default)]
    pub version: u32,
    pub title: String,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default, rename = "sampleRate")]
    pub sample_rate: u32,
    pub stems: Vec<String>,
    #[serde(default)]
    pub gains: Vec<f32>,
    #[serde(default)]
    pub created: String,
}

impl Meta {
    pub fn new(title: &str, model: Option<String>, stems: Vec<String>) -> Meta {
        let n = stems.len();
        Meta {
            format: "stemstudio-project".into(), version: 1, title: title.into(), model,
            sample_rate: 44100, stems, gains: vec![1.0; n], created: iso_now(),
        }
    }
}

#[derive(Clone, Debug)]
pub struct Project {
    pub id: String,
    pub dir: PathBuf,
    pub meta: Meta,
}

fn iso_now() -> String {
    let secs = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0) as i64;
    let days = secs.div_euclid(86400);
    let rem = secs.rem_euclid(86400);
    // civil_from_days (Howard Hinnant)
    let z = days + 719468;
    let era = z.div_euclid(146097);
    let doe = z.rem_euclid(146097);
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!("{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}Z", rem / 3600, rem % 3600 / 60, rem % 60)
}

pub fn valid_stem(s: &str) -> bool {
    !s.is_empty() && s.len() <= 40 && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-' || c == ' ')
}

pub fn safe_name(s: &str) -> String {
    let t: String = s.chars().map(|c| if "\\/:*?\"<>|".contains(c) { '_' } else { c }).collect();
    let t = t.trim().to_string();
    if t.is_empty() { "stem".into() } else { t }
}

// ---------- WAV ----------
pub fn wav_header(data_bytes: u32) -> [u8; 44] {
    let mut h = [0u8; 44];
    h[0..4].copy_from_slice(b"RIFF");
    h[4..8].copy_from_slice(&(36 + data_bytes).to_le_bytes());
    h[8..12].copy_from_slice(b"WAVE");
    h[12..16].copy_from_slice(b"fmt ");
    h[16..20].copy_from_slice(&16u32.to_le_bytes());
    h[20..22].copy_from_slice(&1u16.to_le_bytes());
    h[22..24].copy_from_slice(&2u16.to_le_bytes());
    h[24..28].copy_from_slice(&44100u32.to_le_bytes());
    h[28..32].copy_from_slice(&(44100u32 * 4).to_le_bytes());
    h[32..34].copy_from_slice(&4u16.to_le_bytes());
    h[34..36].copy_from_slice(&16u16.to_le_bytes());
    h[36..40].copy_from_slice(b"data");
    h[40..44].copy_from_slice(&data_bytes.to_le_bytes());
    h
}

/// Ghi WAV 16-bit stereo 44.1k (data xen kẽ L,R) ra bất kỳ Write nào (kể cả zip).
pub fn write_wav(w: &mut dyn Write, data: &[i16]) -> Result<()> {
    w.write_all(&wav_header((data.len() * 2) as u32))?;
    let mut buf = Vec::with_capacity(1 << 16);
    for chunk in data.chunks(1 << 15) {
        buf.clear();
        for s in chunk { buf.extend_from_slice(&s.to_le_bytes()); }
        w.write_all(&buf)?;
    }
    Ok(())
}

pub fn read_wav(path: &Path) -> Result<Vec<i16>> {
    let mut r = hound::WavReader::open(path)?;
    let spec = r.spec();
    if spec.channels != 2 || spec.bits_per_sample != 16 || spec.sample_format != hound::SampleFormat::Int {
        bail!("{}: cần WAV 16-bit stereo", path.display());
    }
    if spec.sample_rate != 44100 { bail!("{}: cần 44.1kHz (đang là {})", path.display(), spec.sample_rate); }
    Ok(r.samples::<i16>().collect::<std::result::Result<Vec<_>, _>>()?)
}

// ---------- project trong thư viện ----------
pub fn list_projects() -> Vec<Project> {
    let mut v = Vec::new();
    if let Ok(rd) = fs::read_dir(projects_dir()) {
        for e in rd.flatten() {
            let dir = e.path();
            if let Ok(s) = fs::read_to_string(dir.join("project.json")) {
                if let Ok(meta) = serde_json::from_str::<Meta>(&s) {
                    let id = e.file_name().to_string_lossy().to_string();
                    v.push(Project { id, dir, meta });
                }
            }
        }
    }
    v.sort_by(|a, b| a.meta.title.to_lowercase().cmp(&b.meta.title.to_lowercase()));
    v
}

pub fn save_project(title: &str, model: Option<String>, stems: &[String], data: &[Vec<i16>]) -> Result<Project> {
    let id = new_id();
    let dir = projects_dir().join(&id);
    fs::create_dir_all(&dir)?;
    let res = (|| -> Result<Meta> {
        let meta = Meta::new(title, model, stems.to_vec());
        for (name, d) in stems.iter().zip(data) {
            let mut w = BufWriter::new(File::create(dir.join(format!("{name}.wav")))?);
            write_wav(&mut w, d)?;
            w.flush()?;
        }
        fs::write(dir.join("project.json"), serde_json::to_string_pretty(&meta)?)?;
        Ok(meta)
    })();
    match res {
        Ok(meta) => Ok(Project { id, dir, meta }),
        Err(e) => { let _ = fs::remove_dir_all(&dir); Err(e) }
    }
}

pub fn save_gains(p: &Project, gains: &[f32]) {
    let mut meta = p.meta.clone();
    meta.gains = gains.to_vec();
    if let Ok(s) = serde_json::to_string_pretty(&meta) { let _ = fs::write(p.dir.join("project.json"), s); }
}

pub fn delete_project(p: &Project) { let _ = fs::remove_dir_all(&p.dir); }

pub fn load_stems(p: &Project) -> Result<Vec<Vec<i16>>> {
    let mut out = Vec::new();
    for s in &p.meta.stems { out.push(read_wav(&p.dir.join(format!("{s}.wav")))?); }
    let max = out.iter().map(|v| v.len()).max().unwrap_or(0);
    for v in out.iter_mut() { v.resize(max, 0); }
    Ok(out)
}

// ---------- .stemproj (zip: project.json + <stem>.wav) ----------
pub fn pack_stemproj(
    out: &Path,
    meta: &Meta,
    mut write_stem: impl FnMut(usize, &mut dyn Write) -> Result<()>,
) -> Result<()> {
    let f = File::create(out)?;
    let mut z = zip::ZipWriter::new(BufWriter::new(f));
    let opts = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated).compression_level(Some(1));
    z.start_file("project.json", opts)?;
    z.write_all(serde_json::to_string_pretty(meta)?.as_bytes())?;
    for (i, name) in meta.stems.iter().enumerate() {
        z.start_file(format!("{name}.wav"), opts)?;
        write_stem(i, &mut z)?;
    }
    z.finish()?.flush()?;
    Ok(())
}

pub fn export_stemproj(p: &Project, out: &Path) -> Result<()> {
    pack_stemproj(out, &p.meta, |i, w| {
        let mut f = File::open(p.dir.join(format!("{}.wav", p.meta.stems[i])))?;
        std::io::copy(&mut f, w)?;
        Ok(())
    })
}

pub fn import_stemproj(zip_path: &Path) -> Result<Project> {
    let id = new_id();
    let dir = projects_dir().join(&id);
    fs::create_dir_all(&dir)?;
    let res = (|| -> Result<Meta> {
        let mut z = zip::ZipArchive::new(BufReader::new(File::open(zip_path)?))?;
        for i in 0..z.len() {
            let mut e = z.by_index(i)?;
            if e.is_dir() { continue; }
            // chỉ lấy tên file, chặn zip-slip
            let name = Path::new(e.name()).file_name().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
            let lower = name.to_lowercase();
            if name == "project.json" || lower.ends_with(".wav") {
                let mut o = File::create(dir.join(&name))?;
                std::io::copy(&mut e, &mut o)?;
            }
        }
        let meta: Meta = serde_json::from_str(&fs::read_to_string(dir.join("project.json")).map_err(|_| anyhow!("Không phải file .stemproj hợp lệ"))?)?;
        if meta.stems.is_empty() || !meta.stems.iter().all(|s| valid_stem(s) && dir.join(format!("{s}.wav")).exists()) {
            bail!("Thiếu hoặc sai tên file stem trong project");
        }
        Ok(meta)
    })();
    match res {
        Ok(meta) => Ok(Project { id, dir, meta }),
        Err(e) => { let _ = fs::remove_dir_all(&dir); Err(e) }
    }
}

pub fn export_stems_to(p: &Project, folder: &Path) -> Result<()> {
    let base = safe_name(&p.meta.title);
    for s in &p.meta.stems {
        fs::copy(p.dir.join(format!("{s}.wav")), folder.join(format!("{base} - {s}.wav")))?;
    }
    Ok(())
}

pub fn export_mix(p: &Project, gains: &[f32], out: &Path) -> Result<()> {
    let stems = load_stems(p)?;
    let n = stems.first().map(|v| v.len()).unwrap_or(0);
    let mut mix = vec![0i16; n];
    for i in 0..n {
        let mut acc = 0f32;
        for (s, st) in stems.iter().enumerate() { acc += st[i] as f32 * gains.get(s).copied().unwrap_or(1.0); }
        mix[i] = acc.clamp(-32768.0, 32767.0) as i16;
    }
    let mut w = BufWriter::new(File::create(out)?);
    write_wav(&mut w, &mix)?;
    w.flush()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_export_import_mix() {
        let tmp = std::env::temp_dir().join(format!("stemstudio-test-{}", new_id()));
        std::fs::create_dir_all(&tmp).unwrap();
        // Chạy được trên mọi hệ điều hành (Windows bỏ qua XDG_DATA_HOME / HOME)
        std::env::set_var("STEMSTUDIO_DATA_DIR", &tmp);
        let n = 44100 * 2 * 2; // 2 giây stereo
        let a: Vec<i16> = (0..n).map(|i| ((i % 200) as i16 - 100) * 50).collect();
        let b: Vec<i16> = a.iter().map(|v| v / 2).collect();
        let names = vec!["vocals".to_string(), "other".to_string()];
        let p = save_project("Bài thử", Some("fake".into()), &names, &[a.clone(), b.clone()]).unwrap();
        assert_eq!(list_projects().len(), 1);

        let zip_path = tmp.join("x.stemproj");
        export_stemproj(&p, &zip_path).unwrap();
        let q = import_stemproj(&zip_path).unwrap();
        assert_eq!(q.meta.title, "Bài thử");
        assert_eq!(q.meta.stems, names);
        let st = load_stems(&q).unwrap();
        assert_eq!(st[0], a);
        assert_eq!(st[1], b);

        // mix với vocals tắt = chỉ còn "other"
        let mix_path = tmp.join("mix.wav");
        export_mix(&q, &[0.0, 1.0], &mix_path).unwrap();
        assert_eq!(read_wav(&mix_path).unwrap(), b);

        // file lạ phải bị từ chối và không để lại rác
        let bad = tmp.join("bad.zip");
        std::fs::write(&bad, b"not a zip").unwrap();
        let before = list_projects().len();
        assert!(import_stemproj(&bad).is_err());
        assert_eq!(list_projects().len(), before);
        let _ = std::fs::remove_dir_all(&tmp);
    }
}
