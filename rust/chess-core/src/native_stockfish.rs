use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::HashMap;
use std::io::{BufReader, Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicUsize, Ordering};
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
    pending_bestmoves: Arc<AtomicUsize>,
    stop_requested: Arc<std::sync::atomic::AtomicBool>,
    search_active: Arc<std::sync::atomic::AtomicBool>,
    go_sent: Arc<std::sync::atomic::AtomicBool>,
    configured_elo: Option<i32>,
    configured_multipv: i32,
    configured_threads: i32,
    configured_hash_mb: i32,
}

static PROCESSES: OnceLock<Mutex<HashMap<u64, Arc<Mutex<NativeProcess>>>>> = OnceLock::new();

fn processes() -> &'static Mutex<HashMap<u64, Arc<Mutex<NativeProcess>>>> {
    PROCESSES.get_or_init(|| Mutex::new(HashMap::new()))
}

fn uci_options_changed(
    configured_elo: Option<i32>, configured_multipv: i32,
    desired_elo: i32, desired_multipv: i32
) -> bool {
    configured_elo != Some(desired_elo) || configured_multipv != desired_multipv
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
    let Some(stdin) = child.stdin.take() else {
        let _ = child.kill();
        let _ = child.wait();
        return None;
    };
    let Some(stdout) = child.stdout.take() else {
        let _ = child.kill();
        let _ = child.wait();
        return None;
    };
    let (sender, receiver) = mpsc::sync_channel(256);
    let reader_thread = thread::Builder::new().name("duckchess-uci-reader".to_owned()).spawn(move || {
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
    });
    if reader_thread.is_err() {
        let _ = child.kill();
        let _ = child.wait();
        return None;
    }
    Some((child, stdin, receiver))
}

fn write_process(entry: &Arc<Mutex<NativeProcess>>, command: &str) -> Result<(), String> {
    if command.is_empty() || command.len() > MAX_UCI_COMMAND_BYTES ||
        !command.bytes().all(|byte| (0x20..=0x7e).contains(&byte)) {
        return Err("Invalid UCI command".to_owned());
    }
    let mut process = entry.lock().map_err(|_| "Native process lock failed".to_owned())?;
    if !matches!(process.child.try_wait(), Ok(None)) {
        return Err("Native Stockfish process exited".to_owned());
    }
    process.stdin.write_all(command.as_bytes()).map_err(|error| error.to_string())?;
    process.stdin.write_all(b"\n").map_err(|error| error.to_string())?;
    process.stdin.flush().map_err(|error| error.to_string())
}

fn read_process_line(
    receiver: &Arc<Mutex<Receiver<ReadEvent>>>, timeout: Duration
) -> Result<Option<String>, String> {
    let receiver = receiver.lock().map_err(|_| "Native UCI reader lock failed".to_owned())?;
    match receiver.recv_timeout(timeout) {
        Ok(ReadEvent::Line(line)) => Ok(Some(line)),
        Ok(ReadEvent::Eof) => Err("Native Stockfish output closed".to_owned()),
        Ok(ReadEvent::Error(error)) => Err(error),
        Err(RecvTimeoutError::Timeout) => Ok(None),
        Err(RecvTimeoutError::Disconnected) => Err("Native Stockfish output disconnected".to_owned()),
    }
}

fn terminate_entry(entry: &Arc<Mutex<NativeProcess>>) {
    if let Ok(mut process) = entry.lock() {
        let _ = process.stdin.write_all(b"quit\n");
        let _ = process.stdin.flush();
        if !matches!(process.child.try_wait(), Ok(Some(_))) {
            let _ = process.child.kill();
        }
        let _ = process.child.wait();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeStart(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong, path: JString<'_>,
    threads: jint, hash_mb: jint
) -> jstring {
    if handle <= 0 || !(1..=16).contains(&threads) || !(32..=8192).contains(&hash_mb) {
        return return_java_string(&mut env, "\0ERROR:Invalid native Stockfish startup profile");
    }
    let Some(path) = read_java_string(&mut env, &path) else {
        return return_java_string(&mut env, "\0ERROR:Invalid native Stockfish executable path");
    };
    let Some((child, stdin, receiver)) = start_process(&path) else {
        return return_java_string(&mut env, "\0ERROR:Could not spawn native Stockfish executable");
    };
    let entry = Arc::new(Mutex::new(NativeProcess {
        child, stdin, receiver: Arc::new(Mutex::new(receiver)),
        pending_bestmoves: Arc::new(AtomicUsize::new(0)),
        stop_requested: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        search_active: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        go_sent: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        configured_elo: Some(-1), configured_multipv: 1, configured_threads: 0, configured_hash_mb: 0
    }));
    let receiver = match entry.lock() {
        Ok(process) => process.receiver.clone(),
        Err(_) => {
            terminate_entry(&entry);
            return return_java_string(&mut env, "\0ERROR:Native process lock failed");
        }
    };
    let startup = (|| -> Result<(String, String, String), String> {
        write_process(&entry, "uci")?;
        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        let mut engine_name = String::new();
        let mut eval_file = String::new();
        let mut eval_file_small = String::new();
        let mut uci_ok = false;
        while std::time::Instant::now() < deadline {
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            if let Some(line) = read_process_line(&receiver, remaining.min(Duration::from_millis(250)))? {
                if let Some(value) = line.strip_prefix("id name ") { engine_name = value.trim().chars().take(100).collect(); }
                if line.starts_with("option name EvalFile ") {
                    eval_file = line.split(" default ").nth(1).unwrap_or("").trim().chars().take(160).collect();
                }
                if line.starts_with("option name EvalFileSmall ") {
                    eval_file_small = line.split(" default ").nth(1).unwrap_or("").trim().chars().take(160).collect();
                }
                if line.trim() == "uciok" { uci_ok = true; break; }
            }
        }
        if !uci_ok { return Err("Native Stockfish UCI handshake timed out".to_owned()); }
        for command in [
            format!("setoption name Threads value {threads}"),
            format!("setoption name Hash value {hash_mb}"),
            "setoption name Skill Level value 20".to_owned(),
            "setoption name UCI_LimitStrength value false".to_owned(),
            "setoption name MultiPV value 1".to_owned(),
            "setoption name UCI_ShowWDL value true".to_owned(),
            "setoption name Ponder value false".to_owned(),
            "isready".to_owned(),
        ] {
            write_process(&entry, &command)?;
        }
        let ready_deadline = std::time::Instant::now() + Duration::from_secs(12);
        let mut ready = false;
        while std::time::Instant::now() < ready_deadline {
            let remaining = ready_deadline.saturating_duration_since(std::time::Instant::now());
            if let Some(line) = read_process_line(&receiver, remaining.min(Duration::from_millis(500)))? {
                if line.trim() == "readyok" { ready = true; break; }
            }
        }
        if !ready { return Err("Native Stockfish resource allocation/isready handshake timed out".to_owned()); }
        Ok((engine_name, eval_file, eval_file_small))
    })();
    let (engine_name, eval_file, eval_file_small) = match startup {
        Ok(details) => details,
        Err(error) => {
            terminate_entry(&entry);
            return return_java_string(&mut env, &format!("\0ERROR:{error}"));
        }
    };
    if let Ok(mut process) = entry.lock() {
        process.configured_threads = threads;
        process.configured_hash_mb = hash_mb;
    }
    let Ok(mut map) = processes().lock() else {
        terminate_entry(&entry);
        return return_java_string(&mut env, "\0ERROR:Native process registry lock failed");
    };
    if let Some(old) = map.remove(&(handle as u64)) { terminate_entry(&old); }
    map.insert(handle as u64, entry);
    let result = serde_json::json!({
        "engine_name": engine_name,
        "eval_file": eval_file,
        "eval_file_small": eval_file_small,
        "threads": threads,
        "hash_mb": hash_mb
    }).to_string();
    return_java_string(&mut env, &result)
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
    if command == "stop" {
        if !process.search_active.load(Ordering::Acquire) { return JNI_FALSE; }
        if process.go_sent.load(Ordering::Acquire) {
            if process.stdin.write_all(b"stop\n").is_err() || process.stdin.flush().is_err() {
                return JNI_FALSE;
            }
        } else {
            process.stop_requested.store(true, Ordering::Release);
        }
        return JNI_TRUE;
    }
    if process.stdin.write_all(command.as_bytes()).is_err() ||
        process.stdin.write_all(b"\n").is_err() || process.stdin.flush().is_err() { return JNI_FALSE; }
    JNI_TRUE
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

 
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeBeginSearch(
    _env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong
) -> jboolean {
    if handle <= 0 { return JNI_FALSE; }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return JNI_FALSE; };
    let Ok(process) = entry.lock() else { return JNI_FALSE; };
    if !matches!(process.child.try_wait(), Ok(None)) { return JNI_FALSE; }
    process.stop_requested.store(false, Ordering::Release);
    process.go_sent.store(false, Ordering::Release);
    process.search_active.store(true, Ordering::Release);
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeEndSearch(
    _env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong
) {
    if handle <= 0 { return; }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    if let Some(entry) = entry {
        if let Ok(process) = entry.lock() {
            process.stop_requested.store(false, Ordering::Release);
            process.go_sent.store(false, Ordering::Release);
            process.search_active.store(false, Ordering::Release);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeSearch(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong,
    position_command: JString<'_>, movetime_ms: jlong, multipv: jint,
    elo: jint, continuous: jboolean, callback: JObject<'_>
) -> jstring {
    if handle <= 0 || movetime_ms < 0 { return return_java_string(&mut env, "\0ERROR:Invalid native search arguments"); }
    let Some(position_command) = read_java_string(&mut env, &position_command) else {
        return return_java_string(&mut env, "\0ERROR:Invalid UCI position command");
    };
    if !position_command.starts_with("position fen ") || position_command.len() > MAX_UCI_COMMAND_BYTES ||
        !position_command.bytes().all(|byte| (0x20..=0x7e).contains(&byte)) {
        return return_java_string(&mut env, "\0ERROR:Unsafe UCI position command");
    }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return return_java_string(&mut env, "\0ERROR:Native Stockfish process unavailable"); };
    let (receiver, pending, stop_requested, search_active, go_sent) = match entry.lock() {
        Ok(process) => (process.receiver.clone(), process.pending_bestmoves.clone(), process.stop_requested.clone(), process.search_active.clone(), process.go_sent.clone()),
        Err(_) => return return_java_string(&mut env, "\0ERROR:Native Stockfish process lock failed"),
    };
    let write = |command: &str| -> Result<(), String> {
        if command.is_empty() || command.len() > MAX_UCI_COMMAND_BYTES ||
            !command.bytes().all(|byte| (0x20..=0x7e).contains(&byte)) {
            return Err("Invalid UCI command".to_owned());
        }
        let mut process = entry.lock().map_err(|_| "Native process lock failed".to_owned())?;
        if !matches!(process.child.try_wait(), Ok(None)) {
            return Err("Native Stockfish process exited".to_owned());
        }
        process.stdin.write_all(command.as_bytes()).map_err(|e| e.to_string())?;
        process.stdin.write_all(b"\n").map_err(|e| e.to_string())?;
        process.stdin.flush().map_err(|e| e.to_string())
    };
    let read = |timeout: Duration| -> Result<Option<String>, String> {
        let receiver = receiver.lock().map_err(|_| "Native UCI reader lock failed".to_owned())?;
        match receiver.recv_timeout(timeout) {
            Ok(ReadEvent::Line(line)) => Ok(Some(line)),
            Ok(ReadEvent::Eof) => Err("Native Stockfish output closed".to_owned()),
            Ok(ReadEvent::Error(error)) => Err(error),
            Err(RecvTimeoutError::Timeout) => Ok(None),
            Err(RecvTimeoutError::Disconnected) => Err("Native Stockfish output disconnected".to_owned()),
        }
    };
    let fail = |env: &mut JNIEnv<'_>, message: String| {
        return_java_string(env, &format!("\0ERROR:{message}"))
    };
    // The previous search returns only after its bestmove has been consumed, so the
    // engine is already idle. Avoid an isready round-trip on every position. A barrier
    // is needed only when UCI options actually change.
    let pv = multipv.clamp(1, 6);
    let desired_elo = if elo < 0 { -1 } else { elo.clamp(1320, 3190) };
    let (configured_elo, configured_multipv) = match entry.lock() {
        Ok(process) => (process.configured_elo, process.configured_multipv),
        Err(_) => return fail(&mut env, "Native process lock failed".to_owned()),
    };
    let options_changed = uci_options_changed(configured_elo, configured_multipv, desired_elo, pv);
    let elo_changed = configured_elo != Some(desired_elo);
    let multipv_changed = configured_multipv != pv;
    if elo_changed {
        let option_result = if desired_elo < 0 {
            write("setoption name UCI_LimitStrength value false")
                .and_then(|_| write("setoption name Skill Level value 20"))
        } else {
            write("setoption name UCI_LimitStrength value true")
                .and_then(|_| write(&format!("setoption name UCI_Elo value {desired_elo}")))
        };
        if let Err(error) = option_result { return fail(&mut env, error); }
    }
    if multipv_changed {
        if let Err(error) = write(&format!("setoption name MultiPV value {pv}")) {
            return fail(&mut env, error);
        }
    }
    if options_changed {
        if let Err(error) = write("isready") { return fail(&mut env, error); }
        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        let mut ready = false;
        while std::time::Instant::now() < deadline {
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            match read(remaining.min(Duration::from_millis(250))) {
                Ok(Some(line)) if line.trim() == "readyok" => { ready = true; break; }
                Ok(Some(line)) if line.starts_with("bestmove ") => {
                    pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
                }
                Ok(Some(_)) | Ok(None) => {}
                Err(error) => return fail(&mut env, error),
            }
        }
        if !ready { return fail(&mut env, "Native Stockfish option synchronization timed out".to_owned()); }
        if let Ok(mut process) = entry.lock() {
            process.configured_elo = Some(desired_elo);
            process.configured_multipv = pv;
        }
    }

    if let Err(error) = write(&position_command) {
        return fail(&mut env, error);
    }

    let clamped_movetime = movetime_ms.clamp(50, 120_000);
    pending.fetch_add(1, Ordering::AcqRel);
    let go_command = if continuous == JNI_TRUE {
        "go infinite".to_owned()
    } else {
        format!("go movetime {clamped_movetime}")
    };
    if let Err(error) = write(&go_command) {
        pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
        return fail(&mut env, error);
    }
    go_sent.store(true, Ordering::Release);
    if stop_requested.swap(false, Ordering::AcqRel) {
        if let Err(error) = write("stop") {
            pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
            return fail(&mut env, error);
        }
    }
    // Poll in short intervals so a stop request is observed promptly even when
    // Stockfish temporarily emits no info lines. A single quiet interval is not an
    // engine failure; only a genuinely stalled continuous search reaches the watchdog.
    const READ_POLL_INTERVAL: Duration = Duration::from_millis(40);
    let idle_timeout = Duration::from_secs(120);
    let mut last_output_at = std::time::Instant::now();
    let search_deadline = std::time::Instant::now() + Duration::from_millis(clamped_movetime as u64 + 2_500);
    loop {
        if stop_requested.swap(false, Ordering::AcqRel) {
            if let Err(error) = write("stop") {
                pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                return fail(&mut env, error);
            }
        }
        let wait = if continuous == JNI_TRUE {
            if last_output_at.elapsed() >= idle_timeout {
                pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                return fail(&mut env, "Native Stockfish continuous search stalled".to_owned());
            }
            READ_POLL_INTERVAL
        } else {
            let remaining = search_deadline.saturating_duration_since(std::time::Instant::now());
            if remaining.is_zero() {
                pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                return fail(&mut env, "Native Stockfish search timed out".to_owned());
            }
            remaining.min(READ_POLL_INTERVAL)
        };
        match read(wait) {
            Ok(Some(line)) if line.starts_with("info ") => {
                last_output_at = std::time::Instant::now();
                if let Ok(java_line) = env.new_string(&line) {
                    let object = JObject::from(java_line);
                    let _ = env.call_method(
                        &callback, "accept", "(Ljava/lang/Object;)V",
                        &[JValue::Object(&object)]
                    );
                    if env.exception_check().unwrap_or(false) {
                        let _ = env.exception_clear();
                    }
                }
            }
            Ok(Some(line)) if line.starts_with("bestmove ") => {
                pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                stop_requested.store(false, Ordering::Release);
                return return_java_string(&mut env, &line);
            }
            Ok(Some(_)) => { last_output_at = std::time::Instant::now(); }
            Ok(None) => {}
            Err(error) => {
                pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                return fail(&mut env, error);
            }
        }
    }
}


#[cfg(test)]
mod uci_option_cache_tests {
    use super::uci_options_changed;

    #[test]
    fn unchanged_ultra_options_skip_the_readiness_round_trip() {
        assert!(!uci_options_changed(Some(-1), 1, -1, 1));
    }

    #[test]
    fn changed_elo_or_multipv_requires_readiness_synchronization() {
        assert!(uci_options_changed(Some(-1), 1, 1800, 1));
        assert!(uci_options_changed(Some(-1), 1, -1, 3));
    }
}
