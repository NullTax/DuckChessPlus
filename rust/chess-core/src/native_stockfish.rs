use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::HashMap;
use std::io::{BufReader, Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::Duration;

const MAX_UCI_LINE_BYTES: usize = 4096;
const MAX_UCI_COMMAND_BYTES: usize = 8192;

enum ReadEvent { Line(String), Eof, Error(String) }

struct NativeProcess {
    child: Child,
    stdin: ChildStdin,
    receiver: Arc<Mutex<Receiver<ReadEvent>>>,
}

static PROCESSES: OnceLock<Mutex<HashMap<u64, Arc<Mutex<NativeProcess>>>>> = OnceLock::new();

fn processes() -> &'static Mutex<HashMap<u64, Arc<Mutex<NativeProcess>>>> {
    PROCESSES.get_or_init(|| Mutex::new(HashMap::new()))
}

fn read_java_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<String> {
    env.get_string(value).ok().map(|value| value.into())
}

fn return_java_string(env: &mut JNIEnv<'_>, value: &str) -> jstring {
    env.new_string(value).map(|value| value.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn start_process(path: &str) -> Option<(Child, ChildStdin, Receiver<ReadEvent>)> {
    if path.is_empty() || path.len() > 4096 || path.chars().any(char::is_control) { return None; }
    let mut child = Command::new(path)
        .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::null()).spawn().ok()?;
    let stdin = child.stdin.take()?;
    let stdout = child.stdout.take()?;
    let (sender, receiver) = mpsc::sync_channel(256);
    thread::Builder::new().name("duckchess-uci-reader".to_owned()).spawn(move || {
        let mut reader = BufReader::new(stdout);
        loop {
            let mut line = Vec::with_capacity(256);
            let mut overflow = false;
            let mut saw_data = false;
            loop {
                let mut byte = [0u8; 1];
                match reader.read(&mut byte) {
                    Ok(0) => {
                        let _ = sender.send(if saw_data {
                            ReadEvent::Line(String::from_utf8_lossy(&line).into_owned())
                        } else { ReadEvent::Eof });
                        return;
                    }
                    Ok(_) => {
                        saw_data = true;
                        if byte[0] == b'\n' { break; }
                        if byte[0] != b'\r' {
                            if line.len() < MAX_UCI_LINE_BYTES && !overflow { line.push(byte[0]); }
                            else { overflow = true; line.clear(); }
                        }
                    }
                    Err(error) => { let _ = sender.send(ReadEvent::Error(error.to_string())); return; }
                }
            }
            let value = if overflow { String::new() } else { String::from_utf8_lossy(&line).into_owned() };
            if sender.send(ReadEvent::Line(value)).is_err() { return; }
        }
    }).ok()?;
    Some((child, stdin, receiver))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeStart(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong, path: JString<'_>
) -> jboolean {
    if handle <= 0 { return JNI_FALSE; }
    let Some(path) = read_java_string(&mut env, &path) else { return JNI_FALSE; };
    let Some((child, stdin, receiver)) = start_process(&path) else { return JNI_FALSE; };
    let entry = Arc::new(Mutex::new(NativeProcess { child, stdin, receiver: Arc::new(Mutex::new(receiver)) }));
    let Ok(mut map) = processes().lock() else { return JNI_FALSE; };
    if let Some(old) = map.remove(&(handle as u64)) {
        if let Ok(mut old) = old.lock() {
            let _ = old.stdin.write_all(b"quit\n");
            let _ = old.child.kill();
            let _ = old.child.wait();
        }
    }
    map.insert(handle as u64, entry);
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeIsAlive(
    _env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong
) -> jboolean {
    if handle <= 0 { return JNI_FALSE; }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return JNI_FALSE; };
    let Ok(mut process) = entry.lock() else { return JNI_FALSE; };
    if matches!(process.child.try_wait(), Ok(None)) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeWrite(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong, command: JString<'_>
) -> jboolean {
    if handle <= 0 { return JNI_FALSE; }
    let Some(command) = read_java_string(&mut env, &command) else { return JNI_FALSE; };
    if command.is_empty() || command.len() > MAX_UCI_COMMAND_BYTES ||
        !command.bytes().all(|byte| (0x20..=0x7e).contains(&byte)) { return JNI_FALSE; }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return JNI_FALSE; };
    let Ok(mut process) = entry.lock() else { return JNI_FALSE; };
    if !matches!(process.child.try_wait(), Ok(None)) { return JNI_FALSE; }
    if process.stdin.write_all(command.as_bytes()).is_err() ||
        process.stdin.write_all(b"\n").is_err() || process.stdin.flush().is_err() { return JNI_FALSE; }
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeReadLine(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong, timeout_ms: jlong
) -> jstring {
    if handle <= 0 || timeout_ms <= 0 { return std::ptr::null_mut(); }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return return_java_string(&mut env, "\0ERROR:Native Stockfish process handle is unavailable"); };
    let receiver = match entry.lock() {
        Ok(process) => process.receiver.clone(),
        Err(_) => return return_java_string(&mut env, "\0ERROR:Native Stockfish process lock failed"),
    };
    let event = match receiver.lock() {
        Ok(receiver) => receiver.recv_timeout(Duration::from_millis(timeout_ms.min(120_000) as u64)),
        Err(_) => return return_java_string(&mut env, "\0ERROR:Native Stockfish reader lock failed"),
    };
    match event {
        Ok(ReadEvent::Line(line)) => return_java_string(&mut env, &line),
        Ok(ReadEvent::Eof) => return_java_string(&mut env, "\0EOF"),
        Ok(ReadEvent::Error(error)) => return_java_string(&mut env, &format!("\0ERROR:{error}")),
        Err(RecvTimeoutError::Timeout) => std::ptr::null_mut(),
        Err(RecvTimeoutError::Disconnected) => return_java_string(&mut env, "\0EOF"),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeDestroy(
    _env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong
) {
    if handle <= 0 { return; }
    let entry = processes().lock().ok().and_then(|mut map| map.remove(&(handle as u64)));
    if let Some(entry) = entry {
        if let Ok(mut process) = entry.lock() {
            let _ = process.stdin.write_all(b"quit\n");
            let _ = process.stdin.flush();
            if !matches!(process.child.try_wait(), Ok(Some(_))) { let _ = process.child.kill(); }
            let _ = process.child.wait();
        }
    }
}
