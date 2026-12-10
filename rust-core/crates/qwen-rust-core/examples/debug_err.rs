use qwen_rs_core::abi::*;
use std::ffi::CString;

fn last_err() -> String {
    let mut buf = vec![0u8; 4096];
    let n = qrs_last_error(buf.as_mut_ptr(), 4096);
    if n > 0 { String::from_utf8_lossy(&buf[..n as usize]).to_string() } else { "<none>".into() }
}

fn main() {
    let cfg = CString::new("{oops").unwrap();
    let h = qrs_engine_new(cfg.as_ptr());
    println!("engine_new(\"{{oops\") -> {h}, code={} msg={}", qrs_last_error_code(), last_err());

    let ok = CString::new(r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#).unwrap();
    let h2 = qrs_engine_new(ok.as_ptr());
    println!("engine_new(good) -> {h2}, code={} msg={}", qrs_last_error_code(), last_err());
    if h2 > 0 {
        let path = CString::new("stub://dbg").unwrap();
        let rc = qrs_load_model(h2, path.as_ptr(), std::ptr::null());
        println!("load_model -> {rc}, msg={}", last_err());
        let mut out_len: usize = 0;
        let mut buf = vec![0u8; 4096];
        let rc = qrs_generate(h2, "hi".as_ptr(), 2, std::ptr::null(), buf.as_mut_ptr(), 4096, &mut out_len);
        println!("generate -> {rc}, msg={}", last_err());
        
        qrs_engine_free(h2);
    }
}
