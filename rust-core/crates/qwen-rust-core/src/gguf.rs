//! Kiểm tra nhanh header GGUF trước khi đưa vào engine (fast-fail kiểu openset-llm).
//!
//! Lỗi model thường chỉ lộ ra *sau* nhiều giây khởi tạo engine; kiểm tra magic +
//! version ngay từ đầu trả lỗi về Java trong vài millisecond.

use std::fs::File;
use std::io::Read;
use std::path::Path;

/// Đọc 8 byte đầu và kiểm chứng magic "GGUF" + version hợp lệ (1..=4).
pub fn validate_gguf_header(path: &Path) -> Result<(), String> {
    let mut file = File::open(path)
        .map_err(|e| format!("không mở được model {}: {e}", path.display()))?;

    let mut magic = [0u8; 4];
    file.read_exact(&mut magic)
        .map_err(|e| format!("đọc magic GGUF lỗi ({e}): file quá nhỏ hoặc rỗng"))?;

    if &magic != b"GGUF" {
        return Err(format!(
            "file {} không phải GGUF (magic = {:?}) — cần Qwen3 GGUF từ llama.cpp/llamafile",
            path.display(),
            magic
        ));
    }

    let mut version = [0u8; 4];
    file.read_exact(&mut version)
        .map_err(|e| format!("đọc version GGUF lỗi: {e}"))?;
    let version = u32::from_le_bytes(version);
    if version == 0 || version > 4 {
        return Err(format!(
            "version GGUF {version} không hỗ trợ (hỗ trợ 1..=4)"
        ));
    }

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn tmp_file(name: &str, bytes: &[u8]) -> std::path::PathBuf {
        let p = std::env::temp_dir().join(format!("qrs_gguf_{name}"));
        let mut f = File::create(&p).unwrap();
        f.write_all(bytes).unwrap();
        p
    }

    #[test]
    fn accepts_valid_gguf_magic() {
        let p = tmp_file("ok.bin", b"GGUF\x03\x00\x00\x00____rest_of_file____");
        let r = validate_gguf_header(&p);
        std::fs::remove_file(&p).ok();
        assert!(r.is_ok(), "{r:?}");
    }

    #[test]
    fn rejects_bad_magic() {
        let p = tmp_file("bad.bin", b"NOPE\x03\x00\x00\x00");
        let r = validate_gguf_header(&p);
        std::fs::remove_file(&p).ok();
        assert!(r.is_err());
        assert!(r.err().unwrap().contains("không phải GGUF"));
    }

    #[test]
    fn rejects_unsupported_version() {
        let p = tmp_file("ver.bin", b"GGUF\x63\x00\x00\x00");
        let r = validate_gguf_header(&p);
        std::fs::remove_file(&p).ok();
        assert!(r.is_err());
        assert!(r.err().unwrap().contains("không hỗ trợ"));
    }

    #[test]
    fn rejects_missing_file() {
        assert!(validate_gguf_header(Path::new("/nonexistent/qwen.gguf")).is_err());
    }
}
