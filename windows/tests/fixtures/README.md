These are synthetic loopback profiles encrypted by a test copy of the supplied Rust backend. They hold no operational credentials. The normal Go tests read the fixtures without a database, Rust or network access.

* `api.json` and `git.json` are written by the backend's existing `desktop::tests::desktop_roundtrip` test when `VRAY_TEST_OUT` is set.
* `private.json` uses the current Windows key header parser and the top-level response serializer. To regenerate it, add the following test to a temporary copy of `backend-rust/src/main.rs`, set `VRAY_TEST_OUT` to an absolute output directory and run `cargo test --locked -- desktop::tests::desktop_roundtrip export_private_windows`.

```rust
#[test]
fn export_private_windows() {
    let payload = r#"{"configs":[{"id":"one","data":"socks://localhost:8001"}],"ads":{"promo_enabled":true,"promo_text":"Hello"}}"#;
    let key=windows_keys::parse_key_header(&axum::http::HeaderValue::from_static("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")).unwrap();
    let env=encrypt_payload_aes256(&key,payload).unwrap();
    std::fs::write(std::path::Path::new(&std::env::var("VRAY_TEST_OUT").unwrap()).join("private.json"),serde_json::to_string(&env).unwrap()).unwrap();
}
```
