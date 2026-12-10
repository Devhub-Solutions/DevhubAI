//! Dò ISA runtime (kỹ thuật kế thừa từ openset-llm: chọn kernel theo tập lệnh CPU).
//!
//! Bitmask trả về qua `qrs_detect_isa()`:
//! | Bit | Ý nghĩa            |
//! |-----|--------------------|
//! | 1   | SCALAR (baseline)  |
//! | 2   | AVX2               |
//! | 4   | AVX-512F           |
//! | 8   | AVX-512 VNNI       |
//! | 16  | AVX-512 BF16       |
//! | 32  | NEON (AArch64)     |
//! | 64  | F16C               |

pub const ISA_SCALAR: u32 = 1;
pub const ISA_AVX2: u32 = 1 << 1;
pub const ISA_AVX512F: u32 = 1 << 2;
pub const ISA_AVX512_VNNI: u32 = 1 << 3;
pub const ISA_AVX512_BF16: u32 = 1 << 4;
pub const ISA_NEON: u32 = 1 << 5;
pub const ISA_F16C: u32 = 1 << 6;

#[cfg(target_arch = "x86_64")]
pub fn detect() -> u32 {
    let mut mask = ISA_SCALAR;
    if std::arch::is_x86_feature_detected!("f16c") {
        mask |= ISA_F16C;
    }
    if std::arch::is_x86_feature_detected!("avx2") {
        mask |= ISA_AVX2;
    }
    if std::arch::is_x86_feature_detected!("avx512f") {
        mask |= ISA_AVX512F;
    }
    if std::arch::is_x86_feature_detected!("avx512vnni") {
        mask |= ISA_AVX512_VNNI;
    }
    if std::arch::is_x86_feature_detected!("avx512bf16") {
        mask |= ISA_AVX512_BF16;
    }
    mask
}

#[cfg(target_arch = "aarch64")]
pub fn detect() -> u32 {
    // NEON là baseline trên AArch64 hiện đại.
    ISA_SCALAR | ISA_NEON
}

#[cfg(not(any(target_arch = "x86_64", target_arch = "aarch64")))]
pub fn detect() -> u32 {
    ISA_SCALAR
}

/// Mô tả ngắn ISA hiệu lực cao nhất (dùng trong stats JSON và log).
pub fn describe(mask: u32) -> String {
    if mask & ISA_AVX512F != 0 {
        let mut s = String::from("AVX-512");
        if mask & ISA_AVX512_VNNI != 0 {
            s.push_str("+VNNI");
        }
        if mask & ISA_AVX512_BF16 != 0 {
            s.push_str("+BF16");
        }
        s
    } else if mask & ISA_AVX2 != 0 {
        "AVX2".to_string()
    } else if mask & ISA_NEON != 0 {
        "NEON".to_string()
    } else {
        "SCALAR".to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mask_is_never_zero() {
        assert!(detect() & ISA_SCALAR != 0);
    }

    #[test]
    fn describe_matches_mask() {
        assert_eq!(describe(ISA_SCALAR), "SCALAR");
        assert_eq!(describe(ISA_AVX2), "AVX2");
        assert_eq!(describe(ISA_AVX512F | ISA_AVX512_VNNI), "AVX-512+VNNI");
    }
}
