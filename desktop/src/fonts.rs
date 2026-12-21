//! Font tiếng Việt: font mặc định của egui thiếu nhiều chữ có dấu (ạ, ọ, ệ, ặ, ầ…) nên hiện ô vuông.
//! Nhúng sẵn Be Vietnam Pro (SIL OFL 1.1, xem assets/OFL.txt) và đặt làm font chính; các ký hiệu/emoji
//! vẫn lấy từ bộ font có sẵn của egui.
use eframe::egui::{FontData, FontDefinitions, FontFamily};

const VI_FONT: &[u8] = include_bytes!("../assets/BeVietnamPro-Regular.ttf");

pub fn definitions() -> FontDefinitions {
    let mut fonts = FontDefinitions::default();
    fonts.font_data.insert("be-vietnam-pro".to_owned(), FontData::from_static(VI_FONT));
    fonts.families.entry(FontFamily::Proportional).or_default().insert(0, "be-vietnam-pro".to_owned());
    // Monospace giữ Hack cho chữ ASCII; chữ Việt có dấu rơi xuống Be Vietnam Pro
    fonts.families.entry(FontFamily::Monospace).or_default().push("be-vietnam-pro".to_owned());
    fonts
}

#[cfg(test)]
mod tests {
    use super::*;
    use ab_glyph::{Font, FontRef};
    use std::collections::BTreeSet;

    fn has_glyph(defs: &FontDefinitions, c: char) -> bool {
        defs.font_data.values().any(|d| {
            FontRef::try_from_slice(&d.font).map(|f| f.glyph_id(c).0 != 0).unwrap_or(false)
        })
    }

    /// Bỏ phần chú thích `// ...` (nếu `//` nằm ngoài chuỗi) để chỉ kiểm tra chữ thật sự hiển thị.
    fn code_only(src: &str) -> String {
        src.lines()
            .map(|l| {
                let mut in_str = false;
                let b = l.as_bytes();
                let mut i = 0;
                while i + 1 < b.len() {
                    if b[i] == b'"' && (i == 0 || b[i - 1] != b'\\') { in_str = !in_str; }
                    if !in_str && b[i] == b'/' && b[i + 1] == b'/' { return &l[..i]; }
                    i += 1;
                }
                l
            })
            .collect::<Vec<_>>()
            .join("\n")
    }

    #[test]
    fn every_char_in_ui_text_has_a_glyph() {
        let defs = definitions();
        let sources = [
            include_str!("app.rs"), include_str!("server.rs"), include_str!("main.rs"),
            include_str!("separate.rs"), include_str!("audio.rs"), include_str!("project.rs"),
            include_str!("config.rs"), include_str!("ortinit.rs"), include_str!("player.rs"),
        ];
        let mut missing = BTreeSet::new();
        for s in sources {
            for c in code_only(s).chars() {
                if !c.is_ascii() && !has_glyph(&defs, c) { missing.insert(c); }
            }
        }
        assert!(missing.is_empty(), "Các ký tự này sẽ hiện thành ô vuông: {missing:?}");
    }
}
