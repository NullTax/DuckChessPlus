use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::HashMap;
use std::io::{BufReader, Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SyncSender, TrySendError};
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
    stop_sent: Arc<std::sync::atomic::AtomicBool>,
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


fn valid_uci_move_token(token: &str) -> bool {
    let bytes = token.as_bytes();
    if bytes.len() != 4 && bytes.len() != 5 { return false; }
    if !(b'a'..=b'h').contains(&bytes[0]) || !(b'1'..=b'8').contains(&bytes[1]) ||
        !(b'a'..=b'h').contains(&bytes[2]) || !(b'1'..=b'8').contains(&bytes[3]) {
        return false;
    }
    bytes.len() == 4 || b"qrbn".contains(&bytes[4])
}

fn parse_uci_info_json(fen: &str, line: &str) -> Option<String> {
    use crate::live::position::Position;
    if line.len() > MAX_UCI_LINE_BYTES || !line.starts_with("info ") || !line.is_ascii() {
        return None;
    }
    let position = Position::parse(fen)?;
    let tokens: Vec<&str> = line.split_whitespace().collect();
    let (mut depth, mut sel_depth, mut hash_full, mut multipv) = (0i32, 0i32, 0i32, 1i32);
    let (mut nodes, mut nps, mut tablebase_hits, mut elapsed_ms) = (0i64, 0i64, 0i64, 0i64);
    let (mut score_type, mut score_value, mut white_expected_score) = (None, None, None);
    let mut pv_start = None;
    let turn_sign = if position.white_to_move { 1i64 } else { -1i64 };
    let mut index = 1usize;
    while index < tokens.len() {
        match tokens[index] {
            "depth" => if let Some(v) = tokens.get(index + 1).and_then(|v| v.parse::<i32>().ok()) { depth = v.clamp(0, 256); index += 1; },
            "seldepth" => if let Some(v) = tokens.get(index + 1).and_then(|v| v.parse::<i32>().ok()) { sel_depth = v.clamp(0, 256); index += 1; },
            "nodes" => if let Some(v) = tokens.get(index + 1).and_then(|v| v.parse::<i64>().ok()) { nodes = v.max(0); index += 1; },
            "nps" => if let Some(v) = tokens.get(index + 1).and_then(|v| v.parse::<i64>().ok()) { nps = v.max(0); index += 1; },
            "hashfull" => if let Some(v) = tokens.get(index + 1).and_then(|v| v.parse::<i32>().ok()) { hash_full = v.clamp(0, 1000); index += 1; },
            "tbhits" => if let Some(v) = tokens.get(index + 1).and_then(|v| v.parse::<i64>().ok()) { tablebase_hits = v.max(0); index += 1; },
            "time" => if let Some(v) = tokens.get(index + 1).and_then(|v| v.parse::<i64>().ok()) { elapsed_ms = v.max(0); index += 1; },
            "multipv" => if let Some(v) = tokens.get(index + 1).and_then(|v| v.parse::<i32>().ok()) { multipv = v.clamp(1, 6); index += 1; },
            "score" => {
                if let (Some(kind), Some(raw)) = (tokens.get(index + 1).copied(), tokens.get(index + 2).and_then(|v| v.parse::<i64>().ok())) {
                    if kind == "cp" || kind == "mate" {
                        score_type = Some(if kind == "mate" { "MATE" } else { "CP" });
                        let limit = if kind == "mate" { 1_000 } else { 100_000 };
                        score_value = Some(raw.clamp(-limit, limit) * turn_sign);
                    }
                    index += 2;
                }
            }
            "wdl" => {
                if let (Some(w), Some(d), Some(l)) = (
                    tokens.get(index + 1).and_then(|v| v.parse::<i64>().ok()),
                    tokens.get(index + 2).and_then(|v| v.parse::<i64>().ok()),
                    tokens.get(index + 3).and_then(|v| v.parse::<i64>().ok())
                ) {
                    if w >= 0 && d >= 0 && l >= 0 {
                        let total = w.saturating_add(d).saturating_add(l);
                        if total > 0 {
                            let side_expected = (w as f64 + d as f64 * 0.5) / total as f64;
                            white_expected_score = Some(if turn_sign > 0 { side_expected } else { 1.0 - side_expected });
                        }
                    }
                    index += 3;
                }
            }
            "pv" => { pv_start = Some(index + 1); break; }
            _ => {}
        }
        index += 1;
    }
    let start = pv_start?;
    if start >= tokens.len() { return None; }
    let mut pv = Vec::with_capacity((tokens.len() - start).min(16));
    for movement in tokens.iter().skip(start).take(16) {
        if !valid_uci_move_token(movement) { break; }
        if pv.is_empty() && position.apply_uci(movement).is_none() { return None; }
        pv.push(movement.to_string());
    }
    let movement = pv.first()?.clone();
    Some(serde_json::json!({
        "rank": multipv, "move": movement, "score_type": score_type,
        "score_value": score_value, "white_expected_score": white_expected_score,
        "depth": depth, "pv": pv, "sel_depth": sel_depth, "nodes": nodes,
        "nodes_per_second": nps, "hash_full_permille": hash_full,
        "tablebase_hits": tablebase_hits, "elapsed_ms": elapsed_ms
    }).to_string())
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

fn enqueue_reader_event(sender: &SyncSender<ReadEvent>, event: ReadEvent) -> bool {
    match sender.try_send(event) {
        Ok(()) => true,
        // Analysis info is replaceable telemetry. Drop new info when the bounded
        // channel is full rather than back-pressuring Stockfish's stdout pipe.
        Err(TrySendError::Full(ReadEvent::Line(line))) => {
            if line.starts_with("info ") { true }
            else { sender.send(ReadEvent::Line(line)).is_ok() }
        }
        // Never drop control events such as bestmove, readyok, EOF, or errors.
        Err(TrySendError::Full(event)) => sender.send(event).is_ok(),
        Err(TrySendError::Disconnected(_)) => false,
    }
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
                        let event = if saw_data {
                            ReadEvent::Line(String::from_utf8_lossy(&line).into_owned())
                        } else { ReadEvent::Eof };
                        let _ = enqueue_reader_event(&sender, event);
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
                    Err(error) => { let _ = enqueue_reader_event(&sender, ReadEvent::Error(error.to_string())); return; }
                }
            }
            let value = if overflow { String::new() } else { String::from_utf8_lossy(&line).into_owned() };
            if !enqueue_reader_event(&sender, ReadEvent::Line(value)) { return; }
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
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeParseUciInfo(
    mut env: JNIEnv<'_>, _class: JClass<'_>, fen: JString<'_>, line: JString<'_>
) -> jstring {
    let (Some(fen), Some(line)) = (
        read_java_string(&mut env, &fen), read_java_string(&mut env, &line)
    ) else { return std::ptr::null_mut(); };
    let Some(parsed) = parse_uci_info_json(&fen, &line) else { return std::ptr::null_mut(); };
    return_java_string(&mut env, &parsed)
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
        stop_sent: Arc::new(std::sync::atomic::AtomicBool::new(false)),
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
            process.stop_sent.store(true, Ordering::Release);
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
    process.stop_sent.store(false, Ordering::Release);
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
            process.stop_sent.store(false, Ordering::Release);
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
    let (receiver, pending, stop_requested, stop_sent, search_active, go_sent) = match entry.lock() {
        Ok(process) => (process.receiver.clone(), process.pending_bestmoves.clone(), process.stop_requested.clone(), process.stop_sent.clone(), process.search_active.clone(), process.go_sent.clone()),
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
    let mut stop_sent_at = None;
    if stop_requested.swap(false, Ordering::AcqRel) {
        if let Err(error) = write("stop") {
            pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
            search_active.store(false, Ordering::Release);
            go_sent.store(false, Ordering::Release);
            return fail(&mut env, error);
        }
        stop_sent_at = Some(std::time::Instant::now());
    }
    if stop_sent.swap(false, Ordering::AcqRel) && stop_sent_at.is_none() {
        stop_sent_at = Some(std::time::Instant::now());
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
            if stop_sent_at.is_none() { stop_sent_at = Some(std::time::Instant::now()); }
        }
        if stop_sent.swap(false, Ordering::AcqRel) && stop_sent_at.is_none() {
            stop_sent_at = Some(std::time::Instant::now());
        }
        if stop_sent_at.is_some_and(|sent_at: std::time::Instant| sent_at.elapsed() >= Duration::from_millis(2_500)) {
            pending.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some(value.saturating_sub(1))).ok();
            search_active.store(false, Ordering::Release);
            go_sent.store(false, Ordering::Release);
            stop_requested.store(false, Ordering::Release);
            stop_sent.store(false, Ordering::Release);
            terminate_entry(&entry);
            return fail(&mut env, "Native Stockfish did not acknowledge stop within 2500ms".to_owned());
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
                stop_sent.store(false, Ordering::Release);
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


#[cfg(test)]
mod uci_info_parser_tests {
    use super::parse_uci_info_json;
    const START: &str = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    #[test]
    fn parses_engine_metrics_and_legal_principal_variation() {
        let raw = parse_uci_info_json(START, "info depth 18 seldepth 24 multipv 1 score cp 42 nodes 123456 nps 987654 hashfull 17 tbhits 2 time 345 wdl 600 300 100 pv e2e4 e7e5 g1f3").unwrap();
        let value: serde_json::Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(value["move"], "e2e4");
        assert_eq!(value["pv"].as_array().unwrap().len(), 3);
        assert_eq!(value["score_value"], 42);
        assert_eq!(value["white_expected_score"].as_f64(), Some(0.75));
        assert_eq!(value["nodes"], 123456);
    }

    #[test]
    fn converts_black_side_evaluation_to_white_perspective() {
        let fen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR b KQkq - 0 1";
        let raw = parse_uci_info_json(fen, "info depth 9 score cp 35 pv e7e5").unwrap();
        let value: serde_json::Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(value["score_value"], -35);
    }

    #[test]
    fn rejects_illegal_or_empty_principal_variations() {
        assert!(parse_uci_info_json(START, "info depth 10 score cp 20 pv e2e5").is_none());
        assert!(parse_uci_info_json(START, "info depth 10 score cp 20 pv").is_none());
    }
}


#[cfg(test)]
mod reader_queue_tests {
    use super::{enqueue_reader_event, ReadEvent};
    use std::sync::mpsc;

    #[test]
    fn drops_replaceable_info_when_the_bounded_queue_is_full() {
        let (sender, receiver) = mpsc::sync_channel(1);
        assert!(sender.try_send(ReadEvent::Line("info depth 1 pv e2e4".to_owned())).is_ok());
        assert!(enqueue_reader_event(&sender, ReadEvent::Line("info depth 2 pv d2d4".to_owned())));
        assert!(matches!(receiver.try_recv(), Ok(ReadEvent::Line(line)) if line == "info depth 1 pv e2e4"));
        assert!(receiver.try_recv().is_err());
    }

    #[test]
    fn preserves_bestmove_control_events_when_the_queue_is_full() {
        let (sender, receiver) = mpsc::sync_channel(1);
        sender.try_send(ReadEvent::Line("info depth 1 pv e2e4".to_owned())).unwrap();
        let producer = sender.clone();
        let join = std::thread::spawn(move || {
            enqueue_reader_event(&producer, ReadEvent::Line("bestmove e2e4".to_owned()))
        });
        assert!(matches!(receiver.recv(), Ok(ReadEvent::Line(line)) if line.starts_with("info ")));
        assert!(join.join().unwrap());
        assert!(matches!(receiver.recv(), Ok(ReadEvent::Line(line)) if line == "bestmove e2e4"));
    }
}
