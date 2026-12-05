//! Kotlin bindings generator (UniFFI JNI backend).
//!
//! Regenerate with:
//!
//! ```text
//! cargo run -p bindgen -- bindings src:yi_cam_core app/build/generated/uniffi
//! ```
fn main() {
    if let Err(err) = uniffi_bindgen_kotlin_jni::main() {
        eprintln!("bindgen failed: {err}");
        std::process::exit(1);
    }
}
