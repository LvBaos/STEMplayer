use anyhow::{anyhow, bail, Result};
use std::fs::File;
use std::path::Path;
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SErr;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;

pub const SR: u32 = 44100;

/// Giải mã MP3/FLAC/WAV/OGG/AAC/M4A... về PCM float stereo xen kẽ 44.1kHz.
pub fn decode_stereo_44k(path: &Path) -> Result<Vec<f32>> {
    let file = File::open(path)?;
    let mss = MediaSourceStream::new(Box::new(file), Default::default());
    let mut hint = Hint::new();
    if let Some(ext) = path.extension().and_then(|e| e.to_str()) { hint.with_extension(ext); }
    let probed = symphonia::default::get_probe()
        .format(&hint, mss, &FormatOptions::default(), &MetadataOptions::default())
        .map_err(|e| anyhow!("Không nhận ra định dạng file: {e}"))?;
    let mut format = probed.format;
    let track = format.tracks().iter().find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
        .ok_or_else(|| anyhow!("Không có audio track"))?;
    let track_id = track.id;
    let mut decoder = symphonia::default::get_codecs()
        .make(&track.codec_params, &DecoderOptions::default())
        .map_err(|e| anyhow!("Không giải mã được: {e}"))?;

    let mut raw: Vec<f32> = Vec::new();
    let mut ch = 2usize;
    let mut rate = SR;
    loop {
        let packet = match format.next_packet() {
            Ok(p) => p,
            Err(SErr::IoError(e)) if e.kind() == std::io::ErrorKind::UnexpectedEof => break,
            Err(SErr::ResetRequired) => break,
            Err(e) => return Err(e.into()),
        };
        if packet.track_id() != track_id { continue; }
        match decoder.decode(&packet) {
            Ok(decoded) => {
                let spec = *decoded.spec();
                ch = spec.channels.count().max(1);
                rate = spec.rate;
                let mut buf = SampleBuffer::<f32>::new(decoded.capacity() as u64, spec);
                buf.copy_interleaved_ref(decoded);
                raw.extend_from_slice(buf.samples());
            }
            Err(SErr::DecodeError(_)) => continue,
            Err(e) => return Err(e.into()),
        }
    }
    if raw.is_empty() { bail!("File không có dữ liệu âm thanh"); }

    let frames = raw.len() / ch;
    let mut stereo = Vec::with_capacity(frames * 2);
    for f in 0..frames {
        let l = raw[f * ch];
        let r = if ch >= 2 { raw[f * ch + 1] } else { l };
        stereo.push(l);
        stereo.push(r);
    }
    Ok(resample_stereo(&stereo, rate, SR))
}

pub fn resample_stereo(inp: &[f32], from: u32, to: u32) -> Vec<f32> {
    if from == to { return inp.to_vec(); }
    let n = inp.len() / 2;
    let step = from as f64 / to as f64;
    let out_n = (n as f64 / step) as usize;
    let mut out = Vec::with_capacity(out_n * 2);
    let mut pos = 0.0f64;
    for _ in 0..out_n {
        let i = pos as usize;
        if i + 1 >= n { break; }
        let f = (pos - i as f64) as f32;
        out.push(inp[2 * i] * (1.0 - f) + inp[2 * i + 2] * f);
        out.push(inp[2 * i + 1] * (1.0 - f) + inp[2 * i + 3] * f);
        pos += step;
    }
    out
}
