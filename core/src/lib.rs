//! Host-testable protocol core for the YI action camera client.
//!
//! The core owns the TCP/7878 JSON transport, the camera command facade, and
//! media URL/listing logic. It has **no Android dependencies**, so the whole
//! thing runs under `cargo test` on a laptop; the Kotlin shell talks to it
//! through the UniFFI boundary in [`ffi`].
//!
//! Layering:
//!
//! * [`protocol`] — command IDs, mode strings, constants.
//! * [`transport`] — framing, session token, request/response correlation.
//! * [`camera`] — high-level settings/status/capture/file operations.
//! * [`media`] — listing parsing and HTTP URL construction.
//! * [`ffi`] — blocking facade exported to Kotlin.

// Our code stays free of `unsafe`. The generated JNI scaffolding is the one
// exception; see `uniffi_scaffolding` below.
#![deny(unsafe_code)]

pub mod camera;
pub mod error;
pub mod ffi;
pub mod media;
pub mod protocol;
pub mod transport;

pub use camera::Camera;
pub use error::{Error, Result};
pub use ffi::{CameraClient, CameraError, CameraInfo, MediaItem, SdSpace, SettingItem};

/// The generated JNI scaffolding, produced by `build.rs`.
///
/// This is the only place `unsafe` is permitted: the code is machine-generated
/// by `uniffi-bindgen-kotlin-jni`, not written by us. Everything above stays
/// under `deny(unsafe_code)`.
///
/// `unsafe_op_in_unsafe_fn` is allowed because the generated scaffolding is
/// written edition-2021-style (raw-pointer operations inside `unsafe fn`
/// without an inner `unsafe` block), which edition 2024 otherwise rejects.
#[allow(unsafe_code)]
#[allow(unsafe_op_in_unsafe_fn)]
mod uniffi_scaffolding {
    include!(concat!(
        env!("OUT_DIR"),
        "/uniffi_bindgen_kotlin_jni.uniffi.rs"
    ));
}
