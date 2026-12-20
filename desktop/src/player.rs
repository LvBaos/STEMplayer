use anyhow::{anyhow, bail, Result};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{FromSample, SampleFormat, SizedSample};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, AtomicU64, Ordering::Relaxed};
use std::sync::Arc;

pub const MAX_STEMS: usize = 8;

pub struct Shared {
    pub playing: AtomicBool,
    pos: AtomicU64, // f64 bits: vị trí hiện tại, tính bằng khung hình nguồn (44.1kHz)
    seek: AtomicI64,
    gains: Vec<AtomicU32>,
    pub frames: usize,
}

impl Shared {
    pub fn position(&self) -> f64 { f64::from_bits(self.pos.load(Relaxed)) }
    pub fn seek_to(&self, frame: usize) { self.seek.store(frame.min(self.frames) as i64, Relaxed); }
    pub fn set_gain(&self, i: usize, g: f32) { if let Some(a) = self.gains.get(i) { a.store(g.to_bits(), Relaxed); } }
}

/// Mix nhiều stem (i16 stereo xen kẽ, 44.1kHz) ngay trong callback âm thanh; tự nội suy khi thiết bị khác 44.1kHz.
pub struct Player {
    _stream: cpal::Stream,
    pub shared: Arc<Shared>,
}

impl Player {
    pub fn new(stems: Vec<Arc<Vec<i16>>>, gains: &[f32]) -> Result<Player> {
        if stems.is_empty() { bail!("Project không có stem"); }
        if stems.len() > MAX_STEMS { bail!("Tối đa {MAX_STEMS} stem"); }
        let host = cpal::default_host();
        let device = host.default_output_device().ok_or_else(|| anyhow!("Không tìm thấy thiết bị phát âm thanh"))?;
        let supported = device.default_output_config()?;
        let fmt = supported.sample_format();
        let config: cpal::StreamConfig = supported.into();
        let frames = stems.iter().map(|s| s.len() / 2).min().unwrap_or(0);
        let shared = Arc::new(Shared {
            playing: AtomicBool::new(false),
            pos: AtomicU64::new(0f64.to_bits()),
            seek: AtomicI64::new(-1),
            gains: (0..stems.len()).map(|i| AtomicU32::new(gains.get(i).copied().unwrap_or(1.0).to_bits())).collect(),
            frames,
        });
        let stream = match fmt {
            SampleFormat::F32 => build::<f32>(&device, &config, shared.clone(), stems)?,
            SampleFormat::I16 => build::<i16>(&device, &config, shared.clone(), stems)?,
            SampleFormat::U16 => build::<u16>(&device, &config, shared.clone(), stems)?,
            other => bail!("Định dạng âm thanh {other:?} chưa được hỗ trợ"),
        };
        stream.play()?;
        Ok(Player { _stream: stream, shared })
    }
}

fn build<T: SizedSample + FromSample<f32>>(
    device: &cpal::Device,
    config: &cpal::StreamConfig,
    shared: Arc<Shared>,
    stems: Vec<Arc<Vec<i16>>>,
) -> Result<cpal::Stream> {
    let channels = config.channels as usize;
    let ratio = 44100.0 / config.sample_rate.0 as f64;
    let n = stems.len();
    let stream = device.build_output_stream(
        config,
        move |data: &mut [T], _| {
            let mut pos = shared.position();
            let sk = shared.seek.swap(-1, Relaxed);
            if sk >= 0 { pos = sk as f64; }
            let playing = shared.playing.load(Relaxed);
            let mut gains = [0f32; MAX_STEMS];
            for i in 0..n { gains[i] = f32::from_bits(shared.gains[i].load(Relaxed)); }
            for frame in data.chunks_mut(channels) {
                let (mut l, mut r) = (0f32, 0f32);
                if playing {
                    let i = pos as usize;
                    if i + 1 >= shared.frames {
                        shared.playing.store(false, Relaxed);
                        pos = 0.0;
                    } else {
                        let f = (pos - i as f64) as f32;
                        for s in 0..n {
                            let g = gains[s];
                            if g == 0.0 { continue; }
                            let st = &stems[s];
                            l += (st[2 * i] as f32 * (1.0 - f) + st[2 * i + 2] as f32 * f) * g;
                            r += (st[2 * i + 1] as f32 * (1.0 - f) + st[2 * i + 3] as f32 * f) * g;
                        }
                        pos += ratio;
                    }
                }
                let (l, r) = ((l / 32768.0).clamp(-1.0, 1.0), (r / 32768.0).clamp(-1.0, 1.0));
                for (c, out) in frame.iter_mut().enumerate() {
                    *out = match c { 0 => T::from_sample(l), 1 => T::from_sample(r), _ => T::EQUILIBRIUM };
                }
            }
            shared.pos.store(pos.to_bits(), Relaxed);
        },
        |e| eprintln!("audio: {e}"),
        None,
    )?;
    Ok(stream)
}
