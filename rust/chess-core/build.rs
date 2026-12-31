use sha1::{Digest, Sha1};
use std::fs;
use std::path::PathBuf;
use std::process::Command;

const MODEL_SIZE: u64 = 4_580_402;
const MODEL_GIT_BLOB_SHA1: &str = "c9162a27acba22494c32038a68c18a40b5b968aa";
const MODEL_URL: &str = "https://raw.githubusercontent.com/tuliovianna-lab/chesstal-rs/268aaa4ab33b3ce8a31db9daef7b406c6dace833/models/modelo_cnn.onnx";

fn valid_model(path: &PathBuf) -> bool {
    let Ok(bytes) = fs::read(path) else {
        return false;
    };
    if bytes.len() as u64 != MODEL_SIZE {
        return false;
    }
    let mut hash = Sha1::new();
    hash.update(format!("blob {}\0", bytes.len()).as_bytes());
    hash.update(&bytes);
    format!("{:x}", hash.finalize()) == MODEL_GIT_BLOB_SHA1
}

fn main() {
    let root = PathBuf::from(std::env::var_os("CARGO_MANIFEST_DIR").expect("manifest directory"));
    let model = root.join("models/modelo_cnn.onnx");
    println!("cargo:rerun-if-changed={}", model.display());
    if valid_model(&model) {
        return;
    }

    fs::create_dir_all(model.parent().expect("model directory")).expect("create model directory");
    let temporary = model.with_extension("onnx.download");
    let _ = fs::remove_file(&temporary);
    let status = Command::new("curl")
        .args([
            "--fail",
            "--location",
            "--silent",
            "--show-error",
            "--retry",
            "3",
            "--connect-timeout",
            "20",
            "--max-time",
            "180",
            "--output",
        ])
        .arg(&temporary)
        .arg(MODEL_URL)
        .status()
        .expect("curl is required to download the pinned ChessTal model");
    if !status.success() || !valid_model(&temporary) {
        let _ = fs::remove_file(&temporary);
        panic!("ChessTal model download failed pinned Git blob SHA-1 or size verification");
    }
    let _ = fs::remove_file(&model);
    fs::rename(&temporary, &model).expect("install verified ChessTal model");
}
