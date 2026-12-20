use anyhow::{anyhow, bail, Result};
use ort::session::Session;
use ort::value::{Tensor, ValueType};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};

pub struct Separator {
    session: Session,
    in_name: String,
    pub segment: usize,
}

impl Separator {
    pub fn load(model: &Path, threads: usize) -> Result<Self> {
        crate::ortinit::ensure()?;
        let session = Session::builder()?
            .with_intra_threads(threads.max(1))?
            .commit_from_file(model)?;
        let first = session.inputs.first().ok_or_else(|| anyhow!("Model không có input"))?;
        let in_name = first.name.clone();
        let segment = match &first.input_type {
            ValueType::Tensor { shape, .. } => shape.iter().last().copied().filter(|d| *d > 0).map(|d| d as usize),
            _ => None,
        }
        .unwrap_or(343980);
        Ok(Separator { session, in_name, segment })
    }

    /// planar = [kênh trái (seg)] + [kênh phải (seg)]. Trả về (số stem, dữ liệu [S][2][seg]).
    pub fn run(&mut self, planar: Vec<f32>) -> Result<(usize, Vec<f32>)> {
        let seg = self.segment;
        let tensor = Tensor::from_array((vec![1i64, 2, seg as i64], planar))?;
        let outputs = self.session.run(ort::inputs![self.in_name.as_str() => tensor])?;
        let (shape, data) = outputs[0].try_extract_tensor::<f32>()?;
        let dims: Vec<i64> = shape.iter().copied().collect();
        if dims.len() != 4 || dims[2] != 2 || dims[3] as usize != seg {
            bail!("Output của model có dạng {:?}, cần [1, stem, 2, {}]", dims, seg);
        }
        Ok((dims[1] as usize, data.to_vec()))
    }
}

fn to_i16(x: f32) -> i16 { (x.clamp(-1.0, 1.0) * 32767.0) as i16 }

/// Tách stem theo từng đoạn có chồng lấp 25% và cộng mờ dần (overlap-add) để không nghe vết nối.
/// `mix` là stereo xen kẽ 44.1kHz. Trả về mỗi stem là i16 stereo xen kẽ, đúng độ dài bài.
pub fn separate(
    sep: &mut Separator,
    mix: &[f32],
    progress: &mut dyn FnMut(f32),
    cancel: &AtomicBool,
) -> Result<Vec<Vec<i16>>> {
    let total = mix.len() / 2;
    if total == 0 { bail!("Không có dữ liệu âm thanh"); }
    let seg = sep.segment;
    let ov = seg / 4;
    let hop = seg - ov;
    let chunks = if total <= seg { 1 } else { (total - seg + hop - 1) / hop + 1 };

    let mut outs: Vec<Vec<i16>> = Vec::new();
    let mut tail: Vec<Vec<f32>> = Vec::new();

    for k in 0..chunks {
        if cancel.load(Ordering::Relaxed) { bail!("Đã huỷ"); }
        let start = k * hop;
        let frames = (total - start).min(seg);
        let mut planar = vec![0f32; 2 * seg];
        for i in 0..frames {
            planar[i] = mix[2 * (start + i)];
            planar[seg + i] = mix[2 * (start + i) + 1];
        }
        let (s_count, out) = sep.run(planar)?;
        if k == 0 {
            outs = (0..s_count).map(|_| Vec::with_capacity((total + seg) * 2)).collect();
            tail = vec![vec![0f32; ov * 2]; s_count];
        }
        let last = k == chunks - 1;
        let emit = if last { seg } else { hop };
        for s in 0..s_count {
            let l = &out[(s * 2) * seg..(s * 2 + 1) * seg];
            let r = &out[(s * 2 + 1) * seg..(s * 2 + 2) * seg];
            for i in 0..emit {
                let (mut vl, mut vr) = (l[i], r[i]);
                if k > 0 && i < ov {
                    let f = i as f32 / ov as f32;
                    vl = vl * f + tail[s][2 * i];
                    vr = vr * f + tail[s][2 * i + 1];
                }
                outs[s].push(to_i16(vl));
                outs[s].push(to_i16(vr));
            }
            if !last {
                for i in 0..ov {
                    let f = 1.0 - i as f32 / ov as f32;
                    tail[s][2 * i] = l[hop + i] * f;
                    tail[s][2 * i + 1] = r[hop + i] * f;
                }
            }
        }
        progress((k + 1) as f32 / chunks as f32);
    }
    for o in outs.iter_mut() { o.truncate(total * 2); }
    Ok(outs)
}
