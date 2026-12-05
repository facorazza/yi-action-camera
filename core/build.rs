//! Generates the JNI scaffolding that `src/lib.rs` includes.
fn main() {
    uniffi_bindgen_kotlin_jni::generate_scaffolding();
}
