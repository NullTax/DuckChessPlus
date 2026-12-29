use jni::objects::{JBooleanArray, JClass, JFloatArray, JIntArray, JObjectArray, JString};
use jni::sys::{jboolean, jint, jintArray, jchar, jfloat, jfloatArray, jlong, jlongArray, jstring, jbooleanArray, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::{HashMap, VecDeque};
use std::time::{SystemTime, UNIX_EPOCH};
use std::sync::{Arc, Mutex, OnceLock};
use std::sync::atomic::{AtomicU64, Ordering};
const CORE_LOG_CAPACITY: usize = 6000;
static CORE_LOG_BUFFER: OnceLock<Mutex<VecDeque<String>>> = OnceLock::new();

fn core_log_buffer() -> &'static Mutex<VecDeque<String>> {
    CORE_LOG_BUFFER.get_or_init(|| Mutex::new(VecDeque::with_capacity(CORE_LOG_CAPACITY)))
}

fn core_log(event: &str) {
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default();
    let line = format!(
        "unix_ms={} [RUST] {}",
        now.as_millis(),
        event.replace('\n', " ").chars().take(1200).collect::<String>()
    );
    let mut logs = core_log_buffer().lock().unwrap_or_else(|p| p.into_inner());
    if logs.len() >= CORE_LOG_CAPACITY { logs.pop_front(); }
    logs.push_back(line);
}


mod native_stockfish {
use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jintArray, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::{BTreeMap, HashMap};
use std::io::{BufReader, Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::Ordering;
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SyncSender, TrySendError};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::Duration;

const MAX_UCI_LINE_BYTES: usize = 4096;
const MAX_UCI_COMMAND_BYTES: usize = 8192;

enum ReadEvent { Line(String), Eof, Error(String) }

struct NativeSearchLease {
    search_active: Arc<std::sync::atomic::AtomicBool>,
    stop_requested: Arc<std::sync::atomic::AtomicBool>,
    stop_sent: Arc<std::sync::atomic::AtomicBool>,
    go_sent: Arc<std::sync::atomic::AtomicBool>,
}

impl Drop for NativeSearchLease {
    fn drop(&mut self) {
        self.search_active.store(false, Ordering::Release);
        self.stop_requested.store(false, Ordering::Release);
        self.stop_sent.store(false, Ordering::Release);
        self.go_sent.store(false, Ordering::Release);
    }
}

struct SearchCallbackMetrics {
    handle: u64,
    piece_count: usize,
    started: std::time::Instant,
    info_lines: u64,
    info_processing_total_us: u64,
    callback_calls: u64,
    callback_total_us: u64,
    callback_max_us: u64,
    callback_failures: u64,
}

impl SearchCallbackMetrics {
    fn new(handle: u64, fen: &str) -> Self {
        let piece_count = fen.split_whitespace().next()
            .map(|placement| placement.bytes().filter(|byte| byte.is_ascii_alphabetic()).count())
            .unwrap_or(0);
        Self {
            handle, piece_count, started: std::time::Instant::now(),
            info_lines: 0, info_processing_total_us: 0, callback_calls: 0,
            callback_total_us: 0, callback_max_us: 0, callback_failures: 0,
        }
    }

    fn record_info_line(&mut self, elapsed: std::time::Duration) {
        self.info_lines = self.info_lines.saturating_add(1);
        self.info_processing_total_us = self.info_processing_total_us.saturating_add(
            elapsed.as_micros().min(u64::MAX as u128) as u64
        );
    }

    fn record_callback(&mut self, elapsed: std::time::Duration, failed: bool) {
        let elapsed_us = elapsed.as_micros().min(u64::MAX as u128) as u64;
        self.callback_calls = self.callback_calls.saturating_add(1);
        self.callback_total_us = self.callback_total_us.saturating_add(elapsed_us);
        self.callback_max_us = self.callback_max_us.max(elapsed_us);
        if failed { self.callback_failures = self.callback_failures.saturating_add(1); }
    }
}

impl Drop for SearchCallbackMetrics {
    fn drop(&mut self) {
        let elapsed_ms = self.started.elapsed().as_millis();
        let average_us = if self.callback_calls == 0 { 0 } else {
            self.callback_total_us / self.callback_calls
        };
        super::core_log(&format!(
            "stockfish.search.callback_metrics handle={} piece_count={} info_lines={} info_processing_total_us={} callback_calls={} callback_total_us={} callback_avg_us={} callback_max_us={} callback_failures={} elapsed_ms={}",
            self.handle, self.piece_count, self.info_lines, self.info_processing_total_us,
            self.callback_calls, self.callback_total_us, average_us,
            self.callback_max_us, self.callback_failures, elapsed_ms
        ));
    }
}

pub(super) struct NativeUciInfoAccumulator {
    fen: String,
    position: crate::live::position::Position,
    pub(super) lines: BTreeMap<usize, serde_json::Value>,
    pub(super) mate_zero: bool,
    last_published_at: Option<std::time::Instant>,
}

impl NativeUciInfoAccumulator {
    pub(super) fn new(fen: &str) -> Option<Self> {
        Self::with_max_suggestions(fen, 6)
    }

    pub(super) fn with_max_suggestions(
        fen: &str,
        max_suggestions: usize,
    ) -> Option<Self> {
        let position = crate::live::position::Position::parse(fen)?;
        Some(Self::from_position(fen, position, max_suggestions))
    }

    fn from_position(
        fen: &str,
        position: crate::live::position::Position,
        max_suggestions: usize,
    ) -> Self {
        Self {
            fen: fen.to_owned(),
            position,
            lines: BTreeMap::new(),
            mate_zero: false,
            max_suggestions: max_suggestions.clamp(1, 6),
            last_published_at: None,
        }
    }

    pub(super) fn ingest(&mut self, line: &str) -> bool {
        self.mate_zero |= super::uci_line_reports_mate_zero(line);
        if !line.contains(" pv ") { return false; }
        let Some(encoded) = super::parse_uci_info_json(&self.fen, line) else { return false; };
        let Ok(mut value) = serde_json::from_str::<serde_json::Value>(&encoded) else { return false; };
        let Some(rank) = value.get("rank").and_then(serde_json::Value::as_u64).map(|v| v as usize) else {
            return false;
        };
        let Some(movement) = value.get("move").and_then(serde_json::Value::as_str) else {
            return false;
        };
        let Some(san) = super::san_for_uci(&self.position, movement) else { return false; };
        value["san"] = serde_json::Value::String(san);
        self.lines.insert(rank, value);
        true
    }

    pub(super) fn should_publish(&self, enabled: bool, now: std::time::Instant) -> bool {
        enabled && !self.lines.is_empty() && self.last_published_at.map_or(true, |last| {
            now.duration_since(last) >= Duration::from_millis(40)
        })
    }

    pub(super) fn snapshot_payload(
        &mut self,
        best_move: Option<&str>,
        no_legal_best_move: bool,
        final_result: bool,
    ) -> String {
        self.last_published_at = Some(std::time::Instant::now());
        let lines_value = serde_json::Value::Array(self.lines.values().cloned().collect());
        let lines_json = lines_value.to_string();
        let suggestions = crate::live::quality::classify_engine_lines_json(
            &self.fen, &lines_json, self.max_suggestions
        ).and_then(|encoded| serde_json::from_str::<serde_json::Value>(&encoded).ok())
            .and_then(|value| value.get("suggestions").cloned())
            .filter(serde_json::Value::is_array)
            .unwrap_or_else(|| serde_json::json!([]));

        let top = self.lines.get(&1).or_else(|| self.lines.values().next());
        let validated_best = best_move.and_then(|movement| {
            super::san_for_uci(&self.position, movement)
                .map(|san| (movement.to_owned(), san))
        });
        let selected_move = validated_best.as_ref().map(|(movement, _)| movement.clone())
            .or_else(|| top.and_then(|line| line.get("move").and_then(serde_json::Value::as_str).map(str::to_owned)));
        let selected_san = validated_best.as_ref().map(|(_, san)| san.clone())
            .or_else(|| top.and_then(|line| line.get("san").and_then(serde_json::Value::as_str).map(str::to_owned)));

        let evaluation = if self.mate_zero && no_legal_best_move {
            Some(serde_json::json!({
                "type": "MATE",
                "value": 0,
                "whiteExpectedScore": null
            }))
        } else {
            top.and_then(|line| {
                let score_type = line.get("score_type")?.as_str()?;
                if score_type != "CP" && score_type != "MATE" { return None; }
                let score_value = line.get("score_value")?.as_i64()?;
                let expected = line.get("white_expected_score")
                    .and_then(serde_json::Value::as_f64)
                    .filter(|value| value.is_finite());
                Some(serde_json::json!({
                    "type": score_type,
                    "value": score_value,
                    "whiteExpectedScore": expected
                }))
            })
        };
        let telemetry = top.map(|line| serde_json::json!({
            "selDepth": line.get("sel_depth").and_then(serde_json::Value::as_i64).unwrap_or(0),
            "nodes": line.get("nodes").and_then(serde_json::Value::as_i64).unwrap_or(0),
            "nodesPerSecond": line.get("nodes_per_second").and_then(serde_json::Value::as_i64).unwrap_or(0),
            "hashFullPermille": line.get("hash_full_permille").and_then(serde_json::Value::as_i64).unwrap_or(0),
            "tablebaseHits": line.get("tablebase_hits").and_then(serde_json::Value::as_i64).unwrap_or(0),
            "elapsedMs": line.get("elapsed_ms").and_then(serde_json::Value::as_i64).unwrap_or(0)
        }));
        serde_json::json!({
            "fen": self.fen,
            "bestMove": selected_move,
            "bestSan": selected_san,
            "evaluation": evaluation,
            "depth": top.and_then(|line| line.get("depth").and_then(serde_json::Value::as_i64)).unwrap_or(0),
            "suggestions": suggestions,
            "isCheckmate": self.mate_zero && no_legal_best_move,
            "telemetry": telemetry,
            "final": final_result
        }).to_string()
    }
}

fn notify_analysis_callback(
    env: &mut JNIEnv<'_>,
    callback: &JObject<'_>,
    payload: &str,
    metrics: &mut SearchCallbackMetrics,
) {
    let callback_started = std::time::Instant::now();
    let mut callback_failed = false;
    match env.new_string(payload) {
        Ok(value) => {
            let object = JObject::from(value);
            if env.call_method(
                callback, "accept", "(Ljava/lang/Object;)V",
                &[JValue::Object(&object)]
            ).is_err() {
                callback_failed = true;
            }
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
                callback_failed = true;
            }
            // JNI local references otherwise accumulate until nativeSearch returns;
            // continuous Maximum/Ultra searches can keep that frame alive for a long time.
            let _ = env.delete_local_ref(object);
        }
        Err(_) => {
            callback_failed = true;
        }
    }
    metrics.record_callback(callback_started.elapsed(), callback_failed);
}

struct NativeProcess {
    child: Child,
    stdin: ChildStdin,
    receiver: Arc<Mutex<Receiver<ReadEvent>>>,
    stop_requested: Arc<std::sync::atomic::AtomicBool>,
    stop_sent: Arc<std::sync::atomic::AtomicBool>,
    search_active: Arc<std::sync::atomic::AtomicBool>,
    go_sent: Arc<std::sync::atomic::AtomicBool>,
    search_lock: Arc<Mutex<()>>,
    closing: Arc<std::sync::atomic::AtomicBool>,
    configured_elo: Option<i32>,
    configured_multipv: i32,
    configured_threads: i32,
    configured_hash_mb: i32,
    applied_hash_key: Option<String>,
}

static PROCESSES: OnceLock<Mutex<HashMap<u64, Arc<Mutex<NativeProcess>>>>> = OnceLock::new();

fn processes() -> &'static Mutex<HashMap<u64, Arc<Mutex<NativeProcess>>>> {
    PROCESSES.get_or_init(|| Mutex::new(HashMap::new()))
}


const STOP_ACK_TIMEOUT: Duration = Duration::from_millis(2_500);

fn stop_ack_timed_out(elapsed: Duration) -> bool {
    elapsed >= STOP_ACK_TIMEOUT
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

fn uci_line_reports_mate_zero(line: &str) -> bool {
    if line.len() > MAX_UCI_LINE_BYTES || !line.starts_with("info ") || !line.is_ascii() {
        return false;
    }
    let tokens: Vec<&str> = line.split_whitespace().collect();
    let Some(index) = tokens.iter().position(|token| *token == "score") else {
        return false;
    };
    tokens.get(index + 1) == Some(&"mate") &&
        tokens.get(index + 2).and_then(|value| value.parse::<i64>().ok()) == Some(0)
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

fn clamp_stockfish_multipv(requested: i32, legal_move_count: usize) -> i32 {
    requested.clamp(1, 6).min(legal_move_count.clamp(1, 6) as i32)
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

fn start_process(path: &str) -> Result<(Child, ChildStdin, Receiver<ReadEvent>), String> {
    if path.is_empty() || path.len() > 4096 || path.chars().any(char::is_control) {
        return Err("Invalid native Stockfish executable path".to_owned());
    }
    let mut child = Command::new(path)
        .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::null()).spawn()
        .map_err(|error| format!("Could not spawn native Stockfish executable: {error}"))?;
    let Some(stdin) = child.stdin.take() else {
        let _ = child.kill();
        let _ = child.wait();
        return Err("Native Stockfish process did not expose stdin".to_owned());
    };
    let Some(stdout) = child.stdout.take() else {
        let _ = child.kill();
        let _ = child.wait();
        return Err("Native Stockfish process did not expose stdout".to_owned());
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
    if let Err(error) = reader_thread {
        let _ = child.kill();
        let _ = child.wait();
        return Err(format!("Could not start native Stockfish output reader: {error}"));
    }
    Ok((child, stdin, receiver))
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
        Ok(ReadEvent::Line(line)) => {
            // Stockfish emits frequent "info" lines; don't serialize every line
            // into the diagnostic buffer on the engine's hot path.
            Ok(Some(line))
        }
        Ok(ReadEvent::Eof) => {
            super::core_log("stockfish.uci.eof");
            Err("Native Stockfish output closed".to_owned())
        }
        Ok(ReadEvent::Error(error)) => {
            super::core_log(&format!("stockfish.uci.error {}", error));
            Err(error)
        },
        Err(RecvTimeoutError::Timeout) => Ok(None),
        Err(RecvTimeoutError::Disconnected) => Err("Native Stockfish output disconnected".to_owned()),
    }
}

// Do not tear down a child while another JNI call is consuming its UCI stream.
fn stop_and_terminate_entry(entry: &Arc<Mutex<NativeProcess>>) {
    let search_lock = match entry.lock() {
        Ok(mut process) => {
            process.closing.store(true, Ordering::Release);
            if process.go_sent.load(Ordering::Acquire) {
                if process.stdin.write_all(b"stop\n").is_ok() {
                    let _ = process.stdin.flush();
                    process.stop_sent.store(true, Ordering::Release);
                }
            } else {
                process.stop_requested.store(true, Ordering::Release);
            }
            process.search_lock.clone()
        }
        Err(_) => return,
    };
    let _search_guard = search_lock.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    terminate_entry(entry);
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
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeUciLineReportsMateZero(
    mut env: JNIEnv<'_>, _class: JClass<'_>, line: JString<'_>
) -> jboolean {
    let Some(line) = read_java_string(&mut env, &line) else { return JNI_FALSE; };
    if uci_line_reports_mate_zero(&line) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeStart(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong, path: JString<'_>,
    hash_key: JString<'_>, threads: jint, hash_mb: jint
) -> jstring {
    if handle <= 0 || !(1..=16).contains(&threads) || !(16..=8192).contains(&hash_mb) {
        return return_java_string(&mut env, "\0ERROR:Invalid native Stockfish startup profile");
    }
    let Some(path) = read_java_string(&mut env, &path) else {
        return return_java_string(&mut env, "\0ERROR:Invalid native Stockfish executable path");
    };
    let Some(hash_key) = read_java_string(&mut env, &hash_key) else {
        return return_java_string(&mut env, "\0ERROR:Invalid native Stockfish resource key");
    };
    if hash_key.is_empty() || hash_key.len() > 128 || !hash_key.is_ascii() {
        return return_java_string(&mut env, "\0ERROR:Invalid native Stockfish resource key");
    }
    super::core_log(&format!("stockfish.start handle={} threads={} hash_mb={} executable={}", handle, threads, hash_mb, path));
    let (child, stdin, receiver) = match start_process(&path) {
        Ok(process) => process,
        Err(error) => return return_java_string(&mut env, &format!("\0ERROR:{error}")),
    };
    let entry = Arc::new(Mutex::new(NativeProcess {
        child, stdin, receiver: Arc::new(Mutex::new(receiver)),
        stop_requested: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        stop_sent: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        search_active: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        go_sent: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        search_lock: Arc::new(Mutex::new(())),
        closing: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        configured_elo: Some(-1), configured_multipv: 1,
        configured_threads: threads, configured_hash_mb: hash_mb,
        applied_hash_key: Some(hash_key),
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
    let Ok(mut map) = processes().lock() else {
        terminate_entry(&entry);
        return return_java_string(&mut env, "\0ERROR:Native process registry lock failed");
    };
    if let Some(old) = map.remove(&(handle as u64)) { stop_and_terminate_entry(&old); }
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
    if process.closing.load(Ordering::Acquire) || !matches!(process.child.try_wait(), Ok(None)) { return JNI_FALSE; }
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
    super::core_log(&format!("stockfish.uci.send handle={} command={}", handle, command));
    if process.stdin.write_all(command.as_bytes()).is_err() ||
        process.stdin.write_all(b"\n").is_err() || process.stdin.flush().is_err() { return JNI_FALSE; }
    JNI_TRUE
}

fn should_apply_native_hash_update(
    current_hash_mb: i32,
    requested_hash_mb: i32,
    key_changed: bool,
    allow_shrink: bool,
) -> bool {
    (key_changed || (requested_hash_mb < current_hash_mb && allow_shrink))
        && requested_hash_mb != current_hash_mb
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeApplyResourceProfile(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong,
    threads: jint, hash_mb: jint, hash_key: JString<'_>, allow_hash_shrink: jboolean,
) -> jintArray {
    if handle <= 0 || !(1..=16).contains(&threads) || !(16..=1_024).contains(&hash_mb) {
        return std::ptr::null_mut();
    }
    let hash_key: String = match env.get_string(&hash_key) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    if hash_key.is_empty() || hash_key.len() > 128 || !hash_key.is_ascii() {
        return std::ptr::null_mut();
    }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return std::ptr::null_mut(); };
    let values = {
        let Ok(mut process) = entry.lock() else { return std::ptr::null_mut(); };
        if process.closing.load(Ordering::Acquire) ||
            !matches!(process.child.try_wait(), Ok(None)) {
            return std::ptr::null_mut();
        }
        if process.configured_threads != threads {
            let command = format!("setoption name Threads value {threads}");
            if process.stdin.write_all(command.as_bytes()).is_err() ||
                process.stdin.write_all(b"\n").is_err() ||
                process.stdin.flush().is_err() {
                return std::ptr::null_mut();
            }
            process.configured_threads = threads;
            super::core_log(&format!("stockfish.profile.threads handle={} threads={}", handle, threads));
        }
        let key_changed = process.applied_hash_key.as_deref() != Some(hash_key.as_str());
        let allow_shrink = allow_hash_shrink == JNI_TRUE;
        if should_apply_native_hash_update(
            process.configured_hash_mb, hash_mb, key_changed, allow_shrink
        ) {
            let command = format!("setoption name Hash value {hash_mb}");
            if process.stdin.write_all(command.as_bytes()).is_err() ||
                process.stdin.write_all(b"\n").is_err() ||
                process.stdin.flush().is_err() {
                return std::ptr::null_mut();
            }
            process.configured_hash_mb = hash_mb;
            super::core_log(&format!("stockfish.profile.hash handle={} hash_mb={}", handle, hash_mb));
        }
        process.applied_hash_key = Some(hash_key);
        [process.configured_threads, process.configured_hash_mb]
    };
    let output = match env.new_int_array(2) { Ok(array) => array, Err(_) => return std::ptr::null_mut() };
    if env.set_int_array_region(&output, 0, &values).is_err() { return std::ptr::null_mut(); }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeGetResourceProfile(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong,
) -> jintArray {
    if handle <= 0 { return std::ptr::null_mut(); }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return std::ptr::null_mut(); };
    let values = {
        let Ok(process) = entry.lock() else { return std::ptr::null_mut(); };
        if process.closing.load(Ordering::Acquire) ||
            !matches!(process.child.try_wait(), Ok(None)) {
            return std::ptr::null_mut();
        }
        [process.configured_threads, process.configured_hash_mb]
    };
    let output = match env.new_int_array(2) { Ok(array) => array, Err(_) => return std::ptr::null_mut() };
    if env.set_int_array_region(&output, 0, &values).is_err() { return std::ptr::null_mut(); }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeDestroy(
    _env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong
) {
    if handle <= 0 { return; }
    let entry = processes().lock().ok().and_then(|mut map| map.remove(&(handle as u64)));
    if let Some(entry) = entry {
        super::core_log(&format!("stockfish.destroy handle={}", handle));
        stop_and_terminate_entry(&entry);
    }
}

 
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeBeginSearch(
    _env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong
) -> jboolean {
    if handle <= 0 { return JNI_FALSE; }
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return JNI_FALSE; };
    let Ok(mut process) = entry.lock() else { return JNI_FALSE; };
    if !matches!(process.child.try_wait(), Ok(None)) { return JNI_FALSE; }
    process.stop_requested.store(false, Ordering::Release);
    process.stop_sent.store(false, Ordering::Release);
    process.go_sent.store(false, Ordering::Release);
    process.search_active.store(true, Ordering::Release);
    super::core_log(&format!("stockfish.search.begin handle={}", handle));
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
            super::core_log(&format!("stockfish.search.end handle={} reason=adapter_end", handle));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_engine_NativeStockfishTransport_nativeSearch(
    mut env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong,
    position_command: JString<'_>, fen: JString<'_>, movetime_ms: jlong, multipv: jint,
    elo: jint, continuous: jboolean, stream_updates: jboolean, callback: JObject<'_>
) -> jstring {
    if handle <= 0 || movetime_ms < 0 { return return_java_string(&mut env, "\0ERROR:Invalid native search arguments"); }
    let Some(position_command) = read_java_string(&mut env, &position_command) else {
        return return_java_string(&mut env, "\0ERROR:Invalid UCI position command");
    };
    let Some(fen) = read_java_string(&mut env, &fen) else {
        return return_java_string(&mut env, "\0ERROR:Invalid search FEN");
    };
    if !position_command.starts_with("position fen ") || position_command.len() > MAX_UCI_COMMAND_BYTES ||
        !position_command.bytes().all(|byte| (0x20..=0x7e).contains(&byte)) ||
        fen.len() > 160 || !fen.is_ascii() {
        return return_java_string(&mut env, "\0ERROR:Unsafe UCI position command or invalid FEN");
    }
    let search_position = match crate::live::position::Position::parse(&fen) {
        Some(position) => position,
        None => return return_java_string(&mut env, "\0ERROR:Invalid Stockfish search FEN"),
    };
    // Maximum/Ultra always request one PV; do not generate all legal moves for those searches.
    let legal_move_count = if multipv > 1 { search_position.legal_uci().len() } else { 1 };
    let entry = processes().lock().ok().and_then(|map| map.get(&(handle as u64)).cloned());
    let Some(entry) = entry else { return return_java_string(&mut env, "\0ERROR:Native Stockfish process unavailable"); };
    // Serialize the complete UCI transaction in Rust, including position/go/read
    // and stop acknowledgement. This is the authoritative process-level lease.
    let search_lock = match entry.lock() {
        Ok(process) => process.search_lock.clone(),
        Err(_) => return return_java_string(&mut env, "\0ERROR:Native Stockfish process lock failed"),
    };
    let _search_guard = match search_lock.lock() {
        Ok(guard) => guard,
        Err(_) => return return_java_string(&mut env, "\0ERROR:Native Stockfish search lock failed"),
    };
    let (receiver, stop_requested, stop_sent, search_active, go_sent) = match entry.lock() {
        Ok(process) => {
            if process.closing.load(Ordering::Acquire) {
                return return_java_string(&mut env, "\0ERROR:Native Stockfish process is closing");
            }
            process.stop_requested.store(false, Ordering::Release);
            process.stop_sent.store(false, Ordering::Release);
            process.go_sent.store(false, Ordering::Release);
            process.search_active.store(true, Ordering::Release);
            (process.receiver.clone(), process.stop_requested.clone(), process.stop_sent.clone(), process.search_active.clone(), process.go_sent.clone())
        },
        Err(_) => return return_java_string(&mut env, "\0ERROR:Native Stockfish process lock failed"),
    };
    let _search_lease = NativeSearchLease {
        search_active: search_active.clone(),
        stop_requested: stop_requested.clone(),
        stop_sent: stop_sent.clone(),
        go_sent: go_sent.clone(),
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
    let pv = clamp_stockfish_multipv(multipv, legal_move_count);
    let desired_elo = if elo < 0 { -1 } else { elo.clamp(1320, 3190) };
    let (configured_elo, configured_multipv) = match entry.lock() {
        Ok(process) => (process.configured_elo, process.configured_multipv),
        Err(_) => return fail(&mut env, "Native process lock failed".to_owned()),
    };
    let options_changed = uci_options_changed(configured_elo, configured_multipv, desired_elo, pv);
    super::core_log(&format!(
        "stockfish.search.configure handle={} continuous={} movetime_ms={} elo={} multipv={} options_changed={}",
        handle, continuous == JNI_TRUE, movetime_ms, desired_elo, pv, options_changed
    ));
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
        super::core_log(&format!(
            "stockfish.options.update handle={} old_elo={:?} new_elo={} old_multipv={} new_multipv={}",
            handle, configured_elo, desired_elo, configured_multipv, pv
        ));
        if let Err(error) = write("isready") { return fail(&mut env, error); }
        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        let mut ready = false;
        while std::time::Instant::now() < deadline {
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            match read(remaining.min(Duration::from_millis(250))) {
                Ok(Some(line)) if line.trim() == "readyok" => { ready = true; break; }
                Ok(Some(line)) if line.starts_with("bestmove ") => {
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
        super::core_log(&format!("stockfish.search.error handle={} stage=position error={}", handle, error));
        return fail(&mut env, error);
    }

    let clamped_movetime = movetime_ms.clamp(50, 120_000);
    let go_command = if continuous == JNI_TRUE {
        "go infinite".to_owned()
    } else {
        format!("go movetime {clamped_movetime}")
    };
    if let Err(error) = write(&go_command) {
        super::core_log(&format!("stockfish.search.error handle={} stage=go error={}", handle, error));
        return fail(&mut env, error);
    }
    super::core_log(&format!(
        "stockfish.search.running handle={} command={} position={}",
        handle, go_command, position_command
    ));
    go_sent.store(true, Ordering::Release);
    // Aggregate synchronous JNI/Kotlin callback cost for this position. This is
    // intentionally observational: it does not throttle, skip, or reorder info lines.
    let mut callback_metrics = SearchCallbackMetrics::new(handle as u64, &fen);
    let mut info_accumulator = NativeUciInfoAccumulator::from_position(
        &fen, search_position, multipv.clamp(1, 6) as usize
    );
    let mut stop_sent_at = None;
    if stop_requested.swap(false, Ordering::AcqRel) {
        if let Err(error) = write("stop") {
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
            super::core_log(&format!("stockfish.search.stop_requested handle={}", handle));
            if let Err(error) = write("stop") {
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                return fail(&mut env, error);
            }
            if stop_sent_at.is_none() { stop_sent_at = Some(std::time::Instant::now()); }
        }
        if stop_sent.swap(false, Ordering::AcqRel) && stop_sent_at.is_none() {
            stop_sent_at = Some(std::time::Instant::now());
        }
        if stop_sent_at.is_some_and(|sent_at: std::time::Instant| stop_ack_timed_out(sent_at.elapsed())) {
            search_active.store(false, Ordering::Release);
            go_sent.store(false, Ordering::Release);
            stop_requested.store(false, Ordering::Release);
            stop_sent.store(false, Ordering::Release);
            terminate_entry(&entry);
            super::core_log(&format!("stockfish.search.timeout handle={} reason=stop_ack_timeout", handle));
            return fail(&mut env, "Native Stockfish did not acknowledge stop within 2500ms".to_owned());
        }
        let wait = if continuous == JNI_TRUE {
            if last_output_at.elapsed() >= idle_timeout {
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                super::core_log(&format!("stockfish.search.timeout handle={} reason=continuous_output_stall", handle));
                return fail(&mut env, "Native Stockfish continuous search stalled".to_owned());
            }
            READ_POLL_INTERVAL
        } else {
            let remaining = search_deadline.saturating_duration_since(std::time::Instant::now());
            if remaining.is_zero() {
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                super::core_log(&format!("stockfish.search.timeout handle={} reason=movetime_deadline", handle));
                return fail(&mut env, "Native Stockfish search timed out".to_owned());
            }
            remaining.min(READ_POLL_INTERVAL)
        };
        match read(wait) {
            Ok(Some(line)) if line.starts_with("info ") => {
                last_output_at = std::time::Instant::now();
                let processing_started = std::time::Instant::now();
                let has_valid_pv = info_accumulator.ingest(&line);
                let payload = if has_valid_pv && info_accumulator.should_publish(
                    stream_updates == JNI_TRUE, std::time::Instant::now()
                ) {
                    Some(info_accumulator.snapshot_payload(None, false, false))
                } else {
                    None
                };
                // Includes parsing, PV aggregation and snapshot serialization, but not JNI callback time.
                callback_metrics.record_info_line(processing_started.elapsed());
                if let Some(payload) = payload {
                    notify_analysis_callback(&mut env, &callback, &payload, &mut callback_metrics);
                }
            }
            Ok(Some(line)) if line.starts_with("bestmove ") => {
                search_active.store(false, Ordering::Release);
                go_sent.store(false, Ordering::Release);
                stop_requested.store(false, Ordering::Release);
                stop_sent.store(false, Ordering::Release);
                super::core_log(&format!("stockfish.search.bestmove handle={} result={}", handle, line));
                let result_parts = line.split_whitespace().collect::<Vec<_>>();
                let no_legal_best_move = result_parts.get(1) == Some(&"(none)");
                let best_move = result_parts.get(1).copied().filter(|value| *value != "(none)");
                let payload = info_accumulator.snapshot_payload(
                    best_move, no_legal_best_move, true
                );
                return return_java_string(&mut env, &payload);
            }
            Ok(Some(_)) => { last_output_at = std::time::Instant::now(); }
            Ok(None) => {}
            Err(error) => {
                super::core_log(&format!("stockfish.search.error handle={} stage=read error={}", handle, error));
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

    #[test]
    fn native_hash_policy_matches_settings_key_and_low_memory_shrink_rules() {
        assert!(!super::should_apply_native_hash_update(512, 512, true, true));
        assert!(!super::should_apply_native_hash_update(512, 256, false, false));
        assert!(super::should_apply_native_hash_update(512, 256, false, true));
        assert!(super::should_apply_native_hash_update(512, 768, true, false));
        assert!(!super::should_apply_native_hash_update(512, 768, false, true));
    }

    #[test]
    fn native_stockfish_multipv_is_clamped_to_the_number_of_legal_moves() {
        assert_eq!(super::clamp_stockfish_multipv(6, 20), 6);
        assert_eq!(super::clamp_stockfish_multipv(6, 2), 2);
        assert_eq!(super::clamp_stockfish_multipv(0, 1), 1);
        assert_eq!(super::clamp_stockfish_multipv(4, 0), 1);
    }

    #[test]
    fn native_search_lease_clears_state_on_every_exit_path() {
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::Arc;
        let active = Arc::new(AtomicBool::new(true));
        let stop_requested = Arc::new(AtomicBool::new(true));
        let stop_sent = Arc::new(AtomicBool::new(true));
        let go_sent = Arc::new(AtomicBool::new(true));
        {
            let _lease = super::NativeSearchLease {
                search_active: active.clone(),
                stop_requested: stop_requested.clone(),
                stop_sent: stop_sent.clone(),
                go_sent: go_sent.clone(),
            };
        }
        assert!(!active.load(Ordering::Acquire));
        assert!(!stop_requested.load(Ordering::Acquire));
        assert!(!stop_sent.load(Ordering::Acquire));
        assert!(!go_sent.load(Ordering::Acquire));
    }
}


#[cfg(test)]
mod uci_info_parser_tests {
    use super::{parse_uci_info_json, uci_line_reports_mate_zero};
    const START: &str = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    #[test]
    fn mate_zero_detection_is_owned_by_rust_and_requires_a_mate_zero_score() {
        assert!(uci_line_reports_mate_zero("info depth 0 score mate 0"));
        assert!(uci_line_reports_mate_zero("info depth 12 score mate 0 pv e2e4"));
        assert!(!uci_line_reports_mate_zero("info depth 12 score mate 1 pv e2e4"));
        assert!(!uci_line_reports_mate_zero("info depth 12 score cp 0 pv e2e4"));
        assert!(!uci_line_reports_mate_zero("bestmove (none)"));
        assert!(!uci_line_reports_mate_zero("info depth 0 score mate nope"));
    }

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
mod native_uci_info_accumulator_tests {
    use super::native_stockfish::NativeUciInfoAccumulator;
    use std::time::{Duration, Instant};

    const START: &str = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    #[test]
    fn accumulator_keeps_latest_valid_line_for_each_multipv_rank() {
        let mut accumulator = NativeUciInfoAccumulator::new(START).unwrap();
        assert!(accumulator.ingest(
            "info depth 18 multipv 1 score cp 42 nodes 123 pv e2e4 e7e5 g1f3"
        ));
        assert!(accumulator.ingest(
            "info depth 17 multipv 2 score cp 31 nodes 100 pv d2d4 d7d5 c2c4"
        ));
        assert!(accumulator.ingest(
            "info depth 19 multipv 1 score cp 44 nodes 150 pv e2e4 c7c5 g1f3"
        ));
        assert_eq!(accumulator.lines.len(), 2);
        assert_eq!(accumulator.lines.get(&1).and_then(|line| line["depth"].as_i64()), Some(19));
        assert_eq!(accumulator.lines.get(&1).and_then(|line| line["san"].as_str()), Some("e4"));
        assert_eq!(accumulator.lines.get(&2).and_then(|line| line["san"].as_str()), Some("d4"));
    }

    #[test]
    fn accumulator_tracks_mate_zero_without_requiring_a_principal_variation() {
        let mut accumulator = NativeUciInfoAccumulator::new(START).unwrap();
        assert!(!accumulator.ingest("info depth 0 score mate 0"));
        assert!(accumulator.mate_zero);
    }

    #[test]
    fn callback_publication_keeps_the_existing_forty_millisecond_interval() {
        let mut accumulator = NativeUciInfoAccumulator::new(START).unwrap();
        assert!(accumulator.ingest("info depth 1 score cp 12 pv e2e4"));
        let start = Instant::now();
        assert!(accumulator.should_publish(true, start));
        let _ = accumulator.snapshot_payload(None, false, false);
        let published = Instant::now();
        assert!(!accumulator.should_publish(true, published + Duration::from_millis(39)));
        assert!(accumulator.should_publish(true, published + Duration::from_millis(40)));
        assert!(!accumulator.should_publish(false, published + Duration::from_millis(80)));
    }

    #[test]
    fn native_snapshot_contains_the_complete_analysis_result() {
        let mut accumulator = NativeUciInfoAccumulator::new(START).unwrap();
        assert!(accumulator.ingest(
            "info depth 18 multipv 1 score cp 42 nodes 123 nps 4567 pv e2e4 e7e5 g1f3"
        ));
        let payload = accumulator.snapshot_payload(Some("e2e4"), false, true);
        let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(value["fen"], START);
        assert_eq!(value["final"], true);
        assert_eq!(value["bestMove"], "e2e4");
        assert_eq!(value["bestSan"], "e4");
        assert_eq!(value["evaluation"]["type"], "CP");
        assert_eq!(value["evaluation"]["value"], 42);
        assert_eq!(value["depth"], 18);
        assert_eq!(value["suggestions"][0]["move"], "e2e4");
        assert_eq!(value["suggestions"][0]["category"], "best");
        assert_eq!(value["telemetry"]["nodes"], 123);
        assert_eq!(value["telemetry"]["nodesPerSecond"], 4567);
        assert_eq!(value["isCheckmate"], false);
    }

    #[test]
    fn native_snapshot_respects_the_requested_multipv_suggestion_count() {
        let mut accumulator = NativeUciInfoAccumulator::with_max_suggestions(START, 2).unwrap();
        assert!(accumulator.ingest(
            "info depth 18 multipv 1 score cp 42 pv e2e4 e7e5"
        ));
        assert!(accumulator.ingest(
            "info depth 17 multipv 2 score cp 31 pv d2d4 d7d5"
        ));
        assert!(accumulator.ingest(
            "info depth 16 multipv 3 score cp 22 pv g1f3 g8f6"
        ));
        let payload = accumulator.snapshot_payload(None, false, false);
        let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(value["suggestions"].as_array().unwrap().len(), 2);
        assert_eq!(value["suggestions"][0]["move"], "e2e4");
        assert_eq!(value["suggestions"][1]["move"], "d2d4");
    }

    #[test]
    fn native_snapshot_marks_mate_zero_only_when_bestmove_has_no_legal_move() {
        let mut accumulator = NativeUciInfoAccumulator::new(START).unwrap();
        assert!(!accumulator.ingest("info depth 0 score mate 0"));
        assert!(accumulator.mate_zero);
        let payload = accumulator.snapshot_payload(None, true, true);
        let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(value["isCheckmate"], true);
        assert_eq!(value["evaluation"]["type"], "MATE");
        assert_eq!(value["evaluation"]["value"], 0);
    }

    #[test]
    fn non_checkmate_native_snapshot_does_not_promote_mate_zero_without_no_legal_bestmove() {
        let mut accumulator = NativeUciInfoAccumulator::new(START).unwrap();
        assert!(!accumulator.ingest("info depth 0 score mate 0"));
        let payload = accumulator.snapshot_payload(None, false, true);
        let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(value["isCheckmate"], false);
        assert!(value["evaluation"].is_null());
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


#[cfg(test)]
mod stop_ack_timeout_tests {
    use super::{stop_ack_timed_out, STOP_ACK_TIMEOUT};
    use std::time::Duration;

    #[test]
    fn stop_ack_timeout_waits_the_full_grace_period() {
        assert!(!stop_ack_timed_out(STOP_ACK_TIMEOUT - Duration::from_millis(1)));
        assert!(stop_ack_timed_out(STOP_ACK_TIMEOUT));
        assert!(stop_ack_timed_out(STOP_ACK_TIMEOUT + Duration::from_millis(1)));
    }
}

}


type SharedUciInfoAccumulator = Arc<Mutex<native_stockfish::NativeUciInfoAccumulator>>;
static WASM_UCI_INFO_ACCUMULATORS: OnceLock<
    Mutex<HashMap<(i64, u64), SharedUciInfoAccumulator>>
> = OnceLock::new();

fn wasm_uci_info_accumulators() -> &'static Mutex<HashMap<(i64, u64), SharedUciInfoAccumulator>> {
    WASM_UCI_INFO_ACCUMULATORS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn begin_wasm_uci_info_accumulator(
    session_id: i64, request_generation: u64, fen: &str, multipv: usize
) -> bool {
    if session_id <= 0 || request_generation == 0 || fen.len() > 160 || fen.is_empty() {
        return false;
    }
    let Some(accumulator) =
        native_stockfish::NativeUciInfoAccumulator::with_max_suggestions(fen, multipv)
    else { return false; };
    let Ok(mut states) = wasm_uci_info_accumulators().lock() else { return false; };
    // A new request supersedes any unfinished analysis accumulator in this session.
    states.retain(|(existing_session, _), _| *existing_session != session_id);
    states.insert((session_id, request_generation), Arc::new(Mutex::new(accumulator)));
    true
}

fn record_wasm_uci_info_line(
    session_id: i64, request_generation: u64, line: &str, stream_updates: bool
) -> Option<String> {
    if session_id <= 0 || request_generation == 0 || line.len() > MAX_UCI_LINE_BYTES {
        return None;
    }
    let accumulator = {
        let states = wasm_uci_info_accumulators().lock().ok()?;
        states.get(&(session_id, request_generation))?.clone()
    };
    let Ok(mut accumulator) = accumulator.lock() else { return None; };
    let accepted = accumulator.ingest(line);
    if accepted && accumulator.should_publish(stream_updates, std::time::Instant::now()) {
        Some(accumulator.snapshot_payload(None, false, false))
    } else {
        None
    }
}

fn finish_wasm_uci_info_accumulator(
    session_id: i64, request_generation: u64, best_move: &str, no_legal_best_move: bool
) -> Option<String> {
    if session_id <= 0 || request_generation == 0 || best_move.len() > 5 {
        return None;
    }
    let accumulator = {
        let mut states = wasm_uci_info_accumulators().lock().ok()?;
        states.remove(&(session_id, request_generation))?
    };
    let mut accumulator = accumulator.lock().ok()?;
    Some(accumulator.snapshot_payload(
        (!best_move.is_empty()).then_some(best_move),
        no_legal_best_move,
        true
    ))
}

fn clear_wasm_uci_info_accumulator(session_id: i64, request_generation: u64) {
    if session_id <= 0 || request_generation == 0 { return; }
    if let Ok(mut states) = wasm_uci_info_accumulators().lock() {
        states.remove(&(session_id, request_generation));
    }
}

fn clamp_uci_multipv_for_fen(fen: &str, requested: i32) -> Option<i32> {
    if fen.len() > 160 || fen.is_empty() { return None; }
    let position = crate::live::position::Position::parse(fen)?;
    let legal_count = position.legal_uci().len().clamp(1, 6) as i32;
    Some(requested.clamp(1, 6).min(legal_count))
}

fn wasm_skill_level_for_elo(elo: i32) -> i32 {
    if elo < 0 { return 20; }
    (((elo.clamp(200, 3_150) - 200) * 20) / (3_150 - 200)).clamp(0, 20)
}

fn wasm_hash_mb_for_profile(configured_hash_mb: i32) -> i32 {
    configured_hash_mb.clamp(16, 1_024).min(128)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeClampUciMultiPv(
    mut env: JNIEnv<'_>, _class: JClass<'_>, fen: JString<'_>, requested: jint,
) -> jint {
    let fen: String = match env.get_string(&fen) {
        Ok(value) => value.into(),
        Err(_) => return 0,
    };
    clamp_uci_multipv_for_fen(&fen, requested).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeWasmSkillLevel(
    _env: JNIEnv<'_>, _class: JClass<'_>, elo: jint,
) -> jint {
    wasm_skill_level_for_elo(elo)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeWasmHashMb(
    _env: JNIEnv<'_>, _class: JClass<'_>, configured_hash_mb: jint,
) -> jint {
    wasm_hash_mb_for_profile(configured_hash_mb)
}

#[cfg(test)]
mod wasm_engine_option_policy_tests {
    use super::*;

    #[test]
    fn wasm_multipv_is_clamped_by_rust_legal_move_count() {
        let start = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        let mate = "7k/6Q1/6K1/8/8/8/8/8 b - - 0 1";
        assert_eq!(clamp_uci_multipv_for_fen(start, 6), Some(6));
        assert_eq!(clamp_uci_multipv_for_fen(start, 0), Some(1));
        assert_eq!(clamp_uci_multipv_for_fen(mate, 6), Some(1));
        assert_eq!(clamp_uci_multipv_for_fen("bad fen", 6), None);
    }

    #[test]
    fn wasm_skill_level_mapping_matches_the_existing_200_to_3150_scale() {
        assert_eq!(wasm_skill_level_for_elo(-1), 20);
        assert_eq!(wasm_skill_level_for_elo(200), 0);
        assert_eq!(wasm_skill_level_for_elo(1_675), 10);
        assert_eq!(wasm_skill_level_for_elo(3_150), 20);
        assert_eq!(wasm_skill_level_for_elo(9_999), 20);
    }

    #[test]
    fn wasm_hash_cap_remains_128_mb() {
        assert_eq!(wasm_hash_mb_for_profile(16), 16);
        assert_eq!(wasm_hash_mb_for_profile(512), 128);
        assert_eq!(wasm_hash_mb_for_profile(1_024), 128);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeBeginWasmUciAccumulator(
    mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
    request_generation: jlong, fen: JString<'_>, multipv: jint,
) -> jboolean {
    let fen: String = match env.get_string(&fen) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if begin_wasm_uci_info_accumulator(
        session_id, request_generation as u64, &fen, multipv.clamp(1, 6) as usize
    ) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAccumulateWasmUciInfo(
    mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
    request_generation: jlong, line: JString<'_>, stream_updates: jboolean,
) -> jstring {
    let line: String = match env.get_string(&line) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(payload) = record_wasm_uci_info_line(
        session_id, request_generation as u64, &line, stream_updates == JNI_TRUE
    ) else { return std::ptr::null_mut(); };
    env.new_string(payload).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeFinishWasmUciAccumulator(
    mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
    request_generation: jlong, best_move: JString<'_>, no_legal_best_move: jboolean,
) -> jstring {
    let best_move: String = match env.get_string(&best_move) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(payload) = finish_wasm_uci_info_accumulator(
        session_id, request_generation as u64, &best_move, no_legal_best_move == JNI_TRUE
    ) else { return std::ptr::null_mut(); };
    env.new_string(payload).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeClearWasmUciAccumulator(
    _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong, request_generation: jlong,
) {
    clear_wasm_uci_info_accumulator(session_id, request_generation as u64);
}


#[derive(Default)]
struct VisionPerformance {
    board_track_hits: AtomicU64,
    board_track_full_searches: AtomicU64,
    square_cache_hits: AtomicU64,
    square_cache_misses: AtomicU64,
    square_cache_evictions: AtomicU64,
    square_cache_bytes: AtomicU64,
    square_cache_fingerprint_rejects: AtomicU64,
    square_cache_exact_checks: AtomicU64,
    square_cache_geometry_invalidations: AtomicU64,
    board_cache_lock_bypasses: AtomicU64,
    piece_cache_lock_bypasses: AtomicU64,
    overlay_mask_lock_bypasses: AtomicU64,
    workspace_lock_bypasses: AtomicU64,
    frame_buffer_lock_bypasses: AtomicU64,
    capture_buffer_lock_bypasses: AtomicU64,
    last_cache_lookup_us: AtomicU64,
    last_cnn_us: AtomicU64,
    full_recognition_scans: AtomicU64,
    last_jni_copy_us: AtomicU64,
    last_capture_buffer_wait_us: AtomicU64,
    last_workspace_wait_us: AtomicU64,
    last_locate_us: AtomicU64,
    last_prepare_us: AtomicU64,
    last_overlay_us: AtomicU64,
    last_classify_us: AtomicU64,
    apr_candidates: AtomicU64,
    apr_accepted: AtomicU64,
    apr_fallbacks: AtomicU64,
    last_apr_us: AtomicU64,
}

static VISION_PERFORMANCE: OnceLock<VisionPerformance> = OnceLock::new();

fn vision_performance() -> &'static VisionPerformance {
    VISION_PERFORMANCE.get_or_init(VisionPerformance::default)
}

// Native live-analysis pipeline: Rust owns vision, synchronization, verification,
// move matching, engine result generations, arrow state and Auto Play validation.
pub mod live {

    pub mod arrows {
        use std::hash::{Hash, Hasher};
        
        #[derive(Clone, Debug, PartialEq, Eq, Hash)]
        pub struct Arrow {
            pub from: u8,
            pub to: u8,
            pub category: u8,
            pub promotion: u8,
        }
        
        #[derive(Clone, Debug, PartialEq)]
        pub struct ArrowSnapshot {
            pub revision: u64,
            pub generation: u64,
            pub fen: String,
            pub orientation_black: bool,
            pub coordinates: Vec<f32>,
            pub arrows: Vec<Arrow>,
            pub signature: u64,
        }
        
        #[derive(Default)]
        pub struct ArrowPublisher {
            revision: u64,
            current: Option<ArrowSnapshot>,
        }
        
        impl ArrowPublisher {
            pub fn publish(
                &mut self, generation: u64, fen: &str, orientation_black: bool, arrows: &[Arrow]
            ) -> Option<ArrowSnapshot> {
                self.publish_with_clear(generation, fen, orientation_black, arrows, false)
            }

            pub fn publish_with_clear(
                &mut self, generation: u64, fen: &str, orientation_black: bool,
                arrows: &[Arrow], replace_empty: bool
            ) -> Option<ArrowSnapshot> {
                if generation == 0 { return self.current.clone(); }
                if let Some(old) = &self.current {
                    if generation < old.generation { return self.current.clone(); }
                    // Transient empty engine/recognition publications do not erase trusted arrows.
                    // Explicit UI clears (such as dismissing the last feedback arrow) may replace them.
                    if !replace_empty && arrows.is_empty() && !old.coordinates.is_empty() && fen == old.fen {
                        return self.current.clone();
                    }
                }
                let coordinates = arrow_coordinates(arrows, orientation_black);
                let mut hasher = std::collections::hash_map::DefaultHasher::new();
                generation.hash(&mut hasher);
                fen.hash(&mut hasher);
                orientation_black.hash(&mut hasher);
                for value in &coordinates { value.to_bits().hash(&mut hasher); }
                let signature = hasher.finish();
                if let Some(old) = &self.current {
                    if old.signature == signature { return Some(old.clone()); }
                }
                self.revision = self.revision.wrapping_add(1).max(1);
                let snapshot = ArrowSnapshot {
                    revision: self.revision, generation, fen: fen.to_owned(),
                    orientation_black, coordinates, arrows: arrows.to_vec(), signature
                };
                self.current = Some(snapshot.clone());
                Some(snapshot)
            }
        
            pub fn invalidate_generation(&mut self, generation: u64) {
                if self.current.as_ref().is_some_and(|old| old.generation < generation) {
                    self.current = None;
                }
            }
        
            pub fn current(&self) -> Option<ArrowSnapshot> { self.current.clone() }
        
            pub fn current_arrow_context(&self) -> (Vec<Arrow>, bool) {
                self.current.as_ref()
                    .map(|snapshot| (snapshot.arrows.clone(), snapshot.orientation_black))
                    .unwrap_or_default()
            }
        }
        
        pub fn arrow_coordinates(arrows: &[Arrow], orientation_black: bool) -> Vec<f32> {
            let mut out = Vec::with_capacity(arrows.len() * 4);
            for arrow in arrows.iter().take(24) {
                if arrow.from >= 64 || arrow.to >= 64 || arrow.from == arrow.to { continue; }
                let point = |square: u8| -> (f32, f32) {
                    let rank = (square / 8) as usize;
                    let file = (square % 8) as usize;
                    let (col, row) = if orientation_black { (7 - file, rank) } else { (file, 7 - rank) };
                    ((col as f32 + 0.5) / 8.0, (row as f32 + 0.5) / 8.0)
                };
                let (x1, y1) = point(arrow.from);
                let (x2, y2) = point(arrow.to);
                out.extend_from_slice(&[x1, y1, x2, y2]);
            }
            out
        }

        #[cfg(test)]
        mod tests {
            use super::*;

            #[test]
            fn transient_empty_keeps_arrows_but_explicit_clear_removes_them() {
                let mut publisher = ArrowPublisher::default();
                let arrow = Arrow { from: 12, to: 28, category: 1, promotion: 0 };
                let first = publisher.publish_with_clear(
                    7, "position", false, &[arrow], false
                ).unwrap();
                assert_eq!(first.arrows.len(), 1);

                let transient = publisher.publish(7, "position", false, &[]).unwrap();
                assert_eq!(transient.arrows.len(), 1);

                let cleared = publisher.publish_with_clear(
                    7, "position", false, &[], true
                ).unwrap();
                assert!(cleared.arrows.is_empty());
                assert!(cleared.coordinates.is_empty());
            }
        }
        
        #[derive(Clone, Copy, Debug, PartialEq)]
        pub struct CaptureViewRect {
            pub left: f32,
            pub top: f32,
            pub width: f32,
            pub height: f32,
        }

        /// Translate a rectangle in captured-frame coordinates into overlay-view coordinates.
        /// The capture origin is supplied by Android because it is framework/window geometry.
        pub fn map_capture_rect_to_view(
            rect: [f32; 4], capture_width: i32, capture_height: i32, origin_x: i32, origin_y: i32
        ) -> Option<CaptureViewRect> {
            let [left, top, right, bottom] = rect;
            if capture_width <= 0 || capture_height <= 0 ||
                !rect.iter().all(|value| value.is_finite()) ||
                left < 0.0 || top < 0.0 || right <= left || bottom <= top ||
                right > 1.0 || bottom > 1.0 {
                return None;
            }
            let (w, h) = (capture_width as f32, capture_height as f32);
            Some(CaptureViewRect {
                left: left * w - origin_x as f32,
                top: top * h - origin_y as f32,
                width: (right - left) * w,
                height: (bottom - top) * h,
            })
        }

        pub fn build_capture_mask(board_size: usize, arrows: &[Arrow], orientation_black: bool) -> Vec<bool> {
            if board_size < 64 || board_size > 768 || board_size % 8 != 0 { return Vec::new(); }
            let mut mask = vec![false; board_size * board_size];
            let coords = arrow_coordinates(arrows, orientation_black);
            let cell = board_size as f32 / 8.0;
            for points in coords.chunks_exact(4) {
                let (x1, y1, x2, y2) = (points[0] * board_size as f32, points[1] * board_size as f32,
                    points[2] * board_size as f32, points[3] * board_size as f32);
                let dx = x2 - x1;
                let dy = y2 - y1;
                let len2 = dx * dx + dy * dy;
                let radius = (cell * 0.11).max(2.0);
                let min_x = (x1.min(x2) - radius * 2.2).floor().max(0.0) as usize;
                let max_x = (x1.max(x2) + radius * 2.2).ceil().min(board_size as f32 - 1.0) as usize;
                let min_y = (y1.min(y2) - radius * 2.2).floor().max(0.0) as usize;
                let max_y = (y1.max(y2) + radius * 2.2).ceil().min(board_size as f32 - 1.0) as usize;
                for y in min_y..=max_y {
                    for x in min_x..=max_x {
                        let t = if len2 <= f32::EPSILON { 0.0 } else {
                            (((x as f32 - x1) * dx + (y as f32 - y1) * dy) / len2).clamp(0.0, 1.0)
                        };
                        let px = x1 + t * dx;
                        let py = y1 + t * dy;
                        if (x as f32 - px).powi(2) + (y as f32 - py).powi(2) <= radius * radius {
                            mask[y * board_size + x] = true;
                        }
                    }
                }
            }
            mask
        }
        
        #[cfg(test)]
        mod geometry_tests {
            use super::*;
            #[test]
            fn arrow_geometry_rotates_for_black_orientation() {
                let arrow = Arrow { from: 0, to: 63, category: 0, promotion: 0 };
                assert_eq!(arrow_coordinates(&[arrow.clone()], false), vec![0.0625,0.9375,0.9375,0.0625]);
                assert_eq!(arrow_coordinates(&[arrow], true), vec![0.9375,0.0625,0.0625,0.9375]);
            }
            #[test]
            fn identical_geometry_does_not_advance_revision() {
                let mut p = ArrowPublisher::default();
                let a = Arrow { from: 12, to: 28, category: 1, promotion: 0 };
                let first = p.publish(2, "fen", false, &[a.clone()]).unwrap();
                let second = p.publish(2, "fen", false, &[a]).unwrap();
                assert_eq!(first.revision, second.revision);
            }
        }
        
    }

    pub mod autoplay {
        use super::position::Position;
        
        #[derive(Clone, Debug)]
        pub struct PendingAutoPlay {
            pub board_generation: u64,
            pub fen: String,
            pub move_uci: String,
            pub deadline_ms: u64,
            pub package_name: String,
        }
        
        #[derive(Default)]
        pub struct AutoPlayGate {
            pub pending: Option<PendingAutoPlay>,
        }
        
        pub fn bot_target_allowed(package_name: &str, visible_text: &str) -> bool {
            let package = package_name.trim().to_ascii_lowercase();
            if !matches!(package.as_str(), "com.duckchess.plus" | "com.duckchess.plus.debug" |
                "com.chess" | "org.lichess.mobileapp") { return false; }
            let text = visible_text.to_ascii_lowercase();
            text.contains("computer opponent") || text.contains("bot opponent") ||
                text.contains("playing against computer") || text.contains("playing against a computer") ||
                text.contains("playing vs computer") || text.contains("playing versus computer") ||
                text.contains("playing against bot") || text.contains("playing vs bot") ||
                rated_computer_label(&text) || text.contains("opponent is a bot") ||
                text.contains("computer is your opponent")
        }
        
        fn rated_computer_label(text: &str) -> bool {
            let bytes = text.as_bytes();
            let needle = b"computer";
            let mut cursor = 0;
            while cursor + needle.len() <= bytes.len() {
                if bytes[cursor..].starts_with(needle) {
                    let rest = &text[cursor + needle.len()..];
                    let trimmed = rest.trim_start();
                    if let Some(after_open) = trimmed.strip_prefix('(') {
                        let digits: String = after_open.chars().take_while(|c| c.is_ascii_digit()).collect();
                        if digits.len() >= 3 && digits.len() <= 4 && after_open[digits.len()..].starts_with(')') {
                            return true;
                        }
                    }
                }
                cursor += 1;
            }
            false
        }
        
        impl AutoPlayGate {
            pub fn schedule(&mut self, position: &Position, board_generation: u64, move_uci: &str,
                package_name: &str, visible_text: &str, now_ms: u64, countdown_ms: u64) -> bool {
                if !bot_target_allowed(package_name, visible_text) ||
                    !position.legal_uci().iter().any(|candidate| candidate == move_uci) {
                    self.pending = None;
                    return false;
                }
                let fen = position.fen();
                if self.pending.as_ref().is_some_and(|pending|
                    pending.board_generation == board_generation && pending.fen == fen &&
                    pending.move_uci == move_uci && pending.package_name == package_name) {
                    return false;
                }
                self.pending = Some(PendingAutoPlay {
                    board_generation, fen, move_uci: move_uci.to_owned(),
                    deadline_ms: now_ms.saturating_add(countdown_ms), package_name: package_name.to_owned()
                });
                true
            }

            pub fn can_dispatch_move(&self, position: &Position, board_generation: u64,
                expected_generation: u64, expected_fen: &str, move_uci: &str,
                package_name: &str, visible_text: &str, now_ms: u64) -> bool {
                let Some(pending) = self.pending.as_ref() else { return false; };
                pending.move_uci == move_uci && pending.board_generation == expected_generation &&
                    pending.fen == expected_fen && self.can_dispatch(
                        position, board_generation, package_name, visible_text, now_ms)
            }
        
            pub fn can_dispatch(&self, position: &Position, board_generation: u64,
                package_name: &str, visible_text: &str, now_ms: u64) -> bool {
                let Some(pending) = &self.pending else { return false; };
                pending.board_generation == board_generation &&
                    pending.fen == position.fen() &&
                    pending.package_name == package_name &&
                    now_ms >= pending.deadline_ms &&
                    bot_target_allowed(package_name, visible_text) &&
                    position.legal_uci().iter().any(|m| m == &pending.move_uci)
            }
        
            pub fn validate_each_tap(&mut self, position: &Position, board_generation: u64,
                expected_generation: u64, expected_fen: &str, move_uci: &str) -> bool {
                let pending_matches = self.pending.as_ref().is_some_and(|pending|
                    pending.board_generation == expected_generation && pending.fen == expected_fen &&
                    pending.move_uci == move_uci);
                let ok = pending_matches && board_generation == expected_generation &&
                    position.fen() == expected_fen &&
                    position.legal_uci().iter().any(|m| m == move_uci);
                if !ok { self.pending = None; }
                ok
            }
        
            pub fn cancel(&mut self) { self.pending = None; }
        }
        
        pub fn tap_points(
            move_uci: &str, left: f32, top: f32, size: f32,
            screen_width: f32, screen_height: f32, orientation_black: bool
        ) -> Option<[f32; 4]> {
            if move_uci.len() < 4 || !left.is_finite() || !top.is_finite() ||
                !size.is_finite() || size < 120.0 || screen_width <= 0.0 || screen_height <= 0.0 {
                return None;
            }
            let from = super::position::parse_square(&move_uci[0..2])? as usize;
            let to = super::position::parse_square(&move_uci[2..4])? as usize;
            let point = |square: usize| {
                let rank = square / 8;
                let file = square % 8;
                let (col, row) = if orientation_black { (7 - file, rank) } else { (file, 7 - rank) };
                (left + (col as f32 + 0.5) * size / 8.0,
                    top + (row as f32 + 0.5) * size / 8.0)
            };
            let (x1, y1) = point(from);
            let (x2, y2) = point(to);
            if [x1,y1,x2,y2].iter().any(|v| !v.is_finite() || *v < 0.0 ||
                *v >= screen_width.max(screen_height) * 2.0) { return None; }
            Some([x1, y1, x2, y2])
        }
        
        #[cfg(test)]
        mod tests {
            use super::*;
            #[test] fn rejects_non_bot_target_and_accepts_rated_computer_context() {
                assert!(!bot_target_allowed("com.chess", "Playing against Jerald"));
                assert!(bot_target_allowed("com.chess", "Computer (1800)"));
                assert!(!bot_target_allowed("example.browser", "computer opponent"));
            }
        }
        
    }

    pub mod engine {
        use std::collections::HashMap;
        use std::sync::{Mutex, OnceLock};

        #[derive(Clone, Debug)]
        pub struct EngineRequest {
            pub request_generation: u64,
            pub board_generation: u64,
            pub fen: String,
        }
        
        #[derive(Default)]
        pub struct EngineCoordinator {
            next_request_generation: u64,
            current: Option<EngineRequest>,
        }
        
        impl EngineCoordinator {
            pub fn begin(&mut self, board_generation: u64, fen: &str) -> EngineRequest {
                self.next_request_generation = self.next_request_generation.wrapping_add(1).max(1);
                let request = EngineRequest {
                    request_generation: self.next_request_generation,
                    board_generation,
                    fen: fen.to_owned(),
                };
                self.current = Some(request.clone());
                request
            }

            /// Returns None when this exact position already owns the active search.
            /// The Android Stockfish adapter can therefore be called on every accepted
            /// board frame without restarting an unchanged search.
            pub fn begin_if_changed(&mut self, board_generation: u64, fen: &str) -> Option<EngineRequest> {
                if self.current.as_ref().is_some_and(|current|
                    current.board_generation == board_generation && current.fen == fen) {
                    return None;
                }
                Some(self.begin(board_generation, fen))
            }
        
            pub fn accepts(&self, request_generation: u64, board_generation: u64, fen: &str,
                current_board_generation: u64, current_fen: &str) -> bool {
                self.current.as_ref().is_some_and(|r|
                    r.request_generation == request_generation &&
                    r.board_generation == board_generation &&
                    r.board_generation == current_board_generation &&
                    r.fen == fen && r.fen == current_fen)
            }
        
            pub fn complete(&mut self, request_generation: u64, board_generation: u64, fen: &str) -> bool {
                let matches = self.current.as_ref().is_some_and(|current|
                    current.request_generation == request_generation &&
                    current.board_generation == board_generation &&
                    current.fen == fen
                );
                if matches { self.current = None; }
                matches
            }

            pub fn invalidate(&mut self) {
                self.next_request_generation = self.next_request_generation.wrapping_add(1).max(1);
                self.current = None;
            }
        }
        
        pub fn visible_suggestion_count(thinking_level:&str,move_count:i32)->usize {
            if thinking_level=="maximum" || thinking_level=="ultra" {1}
            else {(move_count.max(1) as usize).clamp(1,6)}
        }

        static STOCKFISH_ENGINE_COORDINATORS: OnceLock<Mutex<HashMap<i64, EngineCoordinator>>> = OnceLock::new();

        fn stockfish_engine_coordinators() -> &'static Mutex<HashMap<i64, EngineCoordinator>> {
            STOCKFISH_ENGINE_COORDINATORS.get_or_init(|| Mutex::new(HashMap::new()))
        }

        pub fn begin_stockfish_request(session_id:i64,fen:&str,minimum_generation:u64)->Option<u64> {
            if session_id<=0 || fen.is_empty() || fen.len()>160 {return None;}
            let mut states=stockfish_engine_coordinators().lock().ok()?;
            let state=states.entry(session_id).or_default();
            state.next_request_generation=state.next_request_generation.max(minimum_generation);
            let request=state.begin(1,fen);
            Some(request.request_generation)
        }

        pub fn is_current_stockfish_request(session_id:i64,request_generation:u64)->Option<bool> {
            if session_id<=0 || request_generation==0 {return Some(false);}
            let states=stockfish_engine_coordinators().lock().ok()?;
            Some(states.get(&session_id).and_then(|state|state.current.as_ref())
                .is_some_and(|request|request.request_generation==request_generation))
        }

        pub fn invalidate_stockfish_request(session_id:i64)->Option<u64> {
            if session_id<=0 {return None;}
            let mut states=stockfish_engine_coordinators().lock().ok()?;
            let state=states.entry(session_id).or_default();
            state.invalidate();
            Some(state.next_request_generation)
        }

        pub fn clear_stockfish_request(session_id:i64) {
            if session_id<=0 {return;}
            if let Ok(mut states)=stockfish_engine_coordinators().lock() {
                states.remove(&session_id);
            }
        }

        #[cfg(test)]
        mod stockfish_request_tests {
            use super::*;
            #[test]
            fn rust_visible_suggestion_count_keeps_maximum_and_ultra_single_arrow() {
                assert_eq!(visible_suggestion_count("maximum",6),1);
                assert_eq!(visible_suggestion_count("ultra",4),1);
                assert_eq!(visible_suggestion_count("balanced",6),6);
                assert_eq!(visible_suggestion_count("fast",0),1);
                assert_eq!(visible_suggestion_count("balanced",99),6);
            }

            #[test]
            fn rust_request_generation_rejects_superseded_and_invalidated_searches() {
                let session=987_654_321;
                let first=begin_stockfish_request(session,"fen-one",0).unwrap();
                assert_eq!(is_current_stockfish_request(session,first),Some(true));
                let second=begin_stockfish_request(session,"fen-two",first).unwrap();
                assert!(second>first);
                assert_eq!(is_current_stockfish_request(session,first),Some(false));
                assert_eq!(is_current_stockfish_request(session,second),Some(true));
                invalidate_stockfish_request(session).unwrap();
                assert_eq!(is_current_stockfish_request(session,second),Some(false));
                let third=begin_stockfish_request(session,"fen-three",second.max(500)).unwrap();
                assert!(third>500);
                assert_eq!(is_current_stockfish_request(session,second),Some(false));
                assert_eq!(is_current_stockfish_request(session,third),Some(true));
                clear_stockfish_request(session);
                assert_eq!(is_current_stockfish_request(session,third),Some(false));
            }
        }

        /// Select only legal and unique UCI moves; retain previous legal suggestions
        /// only while the current engine request has not produced a usable PV.
        pub fn select_suggestions(
            position: &super::position::Position,
            is_player_turn: bool,
            fresh: &[String],
            previous: &[String],
            limit: usize,
        ) -> Vec<String> {
            if !is_player_turn { return Vec::new(); }
            let legal = position.legal_uci();
            let cap = limit.clamp(1, 6);
            let select = |source: &[String]| {
                let mut selected: Vec<String> = Vec::with_capacity(cap);
                for candidate in source {
                    if legal.iter().any(|move_uci| move_uci == candidate) &&
                        !selected.iter().any(|existing| existing == candidate) {
                        selected.push(candidate.clone());
                        if selected.len() >= cap { break; }
                    }
                }
                selected
            };
            let mut selected = select(fresh);
            if selected.len() < cap {
                for candidate in select(previous) {
                    if !selected.iter().any(|existing| existing == &candidate) {
                        selected.push(candidate);
                        if selected.len() >= cap { break; }
                    }
                }
            }
            selected
        }

        /// Replay-verified move history owned by the Rust board-state authority.
        /// Only Ultra consumes this history; other levels receive a FEN position.
        #[derive(Clone, Debug, Default)]
        pub struct ConfirmedMoveHistory {
            anchor_fen: Option<String>,
            moves: Vec<String>,
            current_position: Option<super::position::Position>,
        }

        impl ConfirmedMoveHistory {
            pub fn accept(
                &mut self,
                previous_fen: &str,
                current_fen: &str,
                status: &str,
                board_changed: bool,
                accepted_moves: &[String],
            ) {
                if current_fen.is_empty() || !matches!(
                    status,
                    "ACCEPTED_SYNC" | "ACCEPTED_MOVE" | "ACCEPTED_FORCE_RECOVERY" |
                    "ACCEPTED_DUCKFUSION_CORRECTION" | "RECOVERED_UNCHANGED"
                ) {
                    return;
                }

                if matches!(
                    status,
                    "ACCEPTED_SYNC" | "ACCEPTED_FORCE_RECOVERY" | "ACCEPTED_DUCKFUSION_CORRECTION"
                ) {
                    self.reset(current_fen);
                    return;
                }

                if !board_changed {
                    // The last accepted transition already validated this exact position.
                    // Replaying the complete game for every unchanged camera frame was
                    // redundant and held the live-session mutex during Ultra scheduling.
                    if self.current_position.as_ref()
                        .map_or(true, |position| position.fen() != current_fen) {
                        self.reset(current_fen);
                    }
                    return;
                }

                if status != "ACCEPTED_MOVE" || previous_fen.is_empty() || accepted_moves.is_empty() {
                    self.reset(current_fen);
                    return;
                }

                if self.anchor_fen.is_none() {
                    self.anchor_fen = Some(previous_fen.to_owned());
                }
                let mut replay = self.current_position.clone()
                    .filter(|position| position.fen() == previous_fen)
                    .or_else(|| self.replay());
                if replay.as_ref().map_or(true, |position| position.fen() != previous_fen) {
                    self.anchor_fen = Some(previous_fen.to_owned());
                    self.moves.clear();
                    replay = super::position::Position::parse(previous_fen);
                }
                let Some(mut position) = replay else {
                    self.reset(current_fen);
                    return;
                };

                for movement in accepted_moves {
                    if (movement.len() != 4 && movement.len() != 5) || !movement.is_ascii() {
                        self.reset(current_fen);
                        return;
                    }
                    let Some(from) = super::position::parse_square(&movement[0..2]) else {
                        self.reset(current_fen);
                        return;
                    };
                    let Some(to) = super::position::parse_square(&movement[2..4]) else {
                        self.reset(current_fen);
                        return;
                    };
                    let moving_piece = position.board[from as usize];
                    let is_pawn_move = matches!(moving_piece, b'P' | b'p');
                    let is_capture = position.board[to as usize] != b'.' ||
                        (is_pawn_move && position.ep_square == to &&
                            from % 8 != to % 8);
                    let old_castling = position.castling;
                    let Some(next) = position.apply_uci(movement) else {
                        self.reset(current_fen);
                        return;
                    };
                    // Repetition can only involve positions since the latest irreversible
                    // transition. Re-anchor after pawn moves, captures (including en passant),
                    // and permanent castling-right loss so Stockfish never replays irrelevant
                    // earlier moves while retaining the complete legally relevant repetition
                    // window and the exact halfmove/fullmove/EP/castling FEN state.
                    if is_pawn_move || is_capture || old_castling != next.castling {
                        self.anchor_fen = Some(next.fen());
                        self.moves.clear();
                    } else {
                        self.moves.push(movement.clone());
                    }
                    position = next;
                }
                if position.fen() != current_fen {
                    self.reset(current_fen);
                    return;
                }

                self.current_position = Some(position);
                if self.moves.len() > 384 {
                    self.reset(current_fen);
                }
            }

            pub fn reset(&mut self, fen: &str) {
                self.anchor_fen = Some(fen.to_owned());
                self.moves.clear();
                self.current_position = super::position::Position::parse(fen);
            }

            pub fn position_command(&self, current_fen: &str) -> String {
                let Some(anchor) = self.anchor_fen.as_deref() else {
                    return format!("position fen {current_fen}");
                };
                let Some(position) = self.current_position.as_ref() else {
                    return format!("position fen {current_fen}");
                };
                if position.fen() != current_fen {
                    return format!("position fen {current_fen}");
                }
                let command = if self.moves.is_empty() {
                    format!("position fen {anchor}")
                } else {
                    format!("position fen {anchor} moves {}", self.moves.join(" "))
                };
                if command.len() <= 8_192 { command }
                else { format!("position fen {current_fen}") }
            }

            fn replay(&self) -> Option<super::position::Position> {
                let mut position = super::position::Position::parse(self.anchor_fen.as_deref()?)?;
                for movement in &self.moves {
                    position = position.apply_uci(movement)?;
                }
                Some(position)
            }
        }

        #[derive(Clone, Debug)]
        pub struct EngineProfile {
            pub movetime_ms: u64,
            pub multipv: usize,
            pub target_elo: Option<u16>,
            pub continuous: bool,
            pub hash_mb: usize,
        }
        
        pub fn profile(thinking_level: &str, is_player_turn: bool, configured_movetime_ms: u64,
            configured_multipv: usize, elo: Option<u16>) -> EngineProfile {
            match thinking_level {
                "fast" => EngineProfile { movetime_ms: if is_player_turn { 200 } else { 100 },
                    multipv: if is_player_turn { configured_multipv.clamp(1, 6) } else { 1 },
                    target_elo: elo, continuous: false, hash_mb: 128 },
                "maximum" => EngineProfile { movetime_ms: 30_000, multipv: 1,
                    target_elo: None, continuous: true, hash_mb: 878 },
                "ultra" => EngineProfile { movetime_ms: 120_000, multipv: 1,
                    target_elo: None, continuous: true, hash_mb: 1_024 },
                _ => EngineProfile { movetime_ms: if is_player_turn { configured_movetime_ms } else { configured_movetime_ms.min(140) },
                    multipv: if is_player_turn { configured_multipv.clamp(1, 6) } else { 1 },
                    target_elo: elo, continuous: false, hash_mb: 512 },
            }
        }
        
        #[cfg(test)]
        mod tests {
            use super::*;

            const START_FEN: &str = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
            const AFTER_E4_FEN: &str = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1";
            const AFTER_E5_FEN: &str = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq e6 0 2";

            #[test]
            fn confirmed_history_reanchors_after_irreversible_pawn_moves() {
                let mut history = ConfirmedMoveHistory::default();
                history.accept("", START_FEN, "ACCEPTED_SYNC", true, &[]);
                history.accept(START_FEN, AFTER_E4_FEN, "ACCEPTED_MOVE", true, &["e2e4".to_owned()]);
                assert!(history.moves.is_empty());
                assert_eq!(history.position_command(AFTER_E4_FEN), format!("position fen {AFTER_E4_FEN}"));
                history.accept(AFTER_E4_FEN, AFTER_E5_FEN, "ACCEPTED_MOVE", true, &["e7e5".to_owned()]);
                assert!(history.moves.is_empty());
                assert_eq!(history.position_command(AFTER_E5_FEN), format!("position fen {AFTER_E5_FEN}"));
            }

            #[test]
            fn confirmed_history_reanchors_after_en_passant_capture() {
                let before = "4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 2";
                let after = "4k3/8/3P4/8/8/8/8/4K3 b - - 0 2";
                let mut history = ConfirmedMoveHistory::default();
                history.accept("", before, "ACCEPTED_SYNC", true, &[]);
                history.accept(before, after, "ACCEPTED_MOVE", true, &["e5d6".to_owned()]);
                assert!(history.moves.is_empty());
                assert_eq!(history.position_command(after), format!("position fen {after}"));
            }

            #[test]
            fn confirmed_history_reanchors_after_promotion() {
                let before = "4k3/P7/8/8/8/8/8/4K3 w - - 0 1";
                let after = "Q3k3/8/8/8/8/8/8/4K3 b - - 0 1";
                let mut history = ConfirmedMoveHistory::default();
                history.accept("", before, "ACCEPTED_SYNC", true, &[]);
                history.accept(before, after, "ACCEPTED_MOVE", true, &["a7a8q".to_owned()]);
                assert!(history.moves.is_empty());
                assert_eq!(history.position_command(after), format!("position fen {after}"));
            }

            #[test]
            fn confirmed_history_reanchors_after_captures() {
                let after_d5 = "rnbqkbnr/ppp1pppp/8/3p4/4P3/8/PPPP1PPP/RNBQKBNR w KQkq d6 0 2";
                let after_exd5 = "rnbqkbnr/ppp1pppp/8/3P4/8/8/PPPP1PPP/RNBQKBNR b KQkq - 0 2";
                let mut history = ConfirmedMoveHistory::default();
                history.accept("", START_FEN, "ACCEPTED_SYNC", true, &[]);
                history.accept(START_FEN, AFTER_E4_FEN, "ACCEPTED_MOVE", true, &["e2e4".to_owned()]);
                history.accept(AFTER_E4_FEN, after_d5, "ACCEPTED_MOVE", true, &["d7d5".to_owned()]);
                history.accept(after_d5, after_exd5, "ACCEPTED_MOVE", true, &["e4d5".to_owned()]);
                assert!(history.moves.is_empty());
                assert_eq!(history.position_command(after_exd5), format!("position fen {after_exd5}"));
            }

            #[test]
            fn confirmed_history_reanchors_when_castling_rights_are_lost() {
                let before_rook_move = "4k3/8/8/8/8/8/8/4K2R w K - 0 1";
                let after_rook_move = "4k3/8/8/8/8/8/7R/4K3 b - - 1 1";
                let mut history = ConfirmedMoveHistory::default();
                history.accept("", before_rook_move, "ACCEPTED_SYNC", true, &[]);
                history.accept(before_rook_move, after_rook_move, "ACCEPTED_MOVE", true, &["h1h2".to_owned()]);
                assert!(history.moves.is_empty());
                assert_eq!(history.position_command(after_rook_move), format!("position fen {after_rook_move}"));
            }

            #[test]
            fn confirmed_history_keeps_reversible_moves_for_repetition_context() {
                let after_knight_cycle = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 4 3";
                let mut history = ConfirmedMoveHistory::default();
                history.accept("", START_FEN, "ACCEPTED_SYNC", true, &[]);
                let moves = ["g1f3", "g8f6", "f3g1", "f6g8"];
                let mut previous = START_FEN.to_owned();
                let mut position = super::super::position::Position::parse(START_FEN).unwrap();
                for movement in moves {
                    let next = position.apply_uci(movement).unwrap();
                    let current = next.fen();
                    history.accept(&previous, &current, "ACCEPTED_MOVE", true, &[movement.to_owned()]);
                    previous = current;
                    position = next;
                }
                assert_eq!(previous, after_knight_cycle);
                assert_eq!(history.moves, moves.iter().map(|m| m.to_string()).collect::<Vec<_>>());
                assert_eq!(
                    history.position_command(after_knight_cycle),
                    format!("position fen {START_FEN} moves g1f3 g8f6 f3g1 f6g8")
                );
            }

            #[test]
            fn unchanged_accepted_frames_keep_cached_ultra_position_and_repetition_history() {
                let after_knight_cycle = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 4 3";
                let mut history = ConfirmedMoveHistory::default();
                history.accept("", START_FEN, "ACCEPTED_SYNC", true, &[]);
                let moves = ["g1f3", "g8f6", "f3g1", "f6g8"];
                let mut previous = START_FEN.to_owned();
                let mut position = super::super::position::Position::parse(START_FEN).unwrap();
                for movement in moves {
                    let next = position.apply_uci(movement).unwrap();
                    let current = next.fen();
                    history.accept(&previous, &current, "ACCEPTED_MOVE", true, &[movement.to_owned()]);
                    previous = current;
                    position = next;
                }
                for _ in 0..64 {
                    history.accept(after_knight_cycle, after_knight_cycle, "RECOVERED_UNCHANGED", false, &[]);
                }
                assert_eq!(history.moves.len(), 4);
                assert_eq!(
                    history.position_command(after_knight_cycle),
                    format!("position fen {START_FEN} moves g1f3 g8f6 f3g1 f6g8")
                );
            }

            #[test]
            fn ultra_history_snapshot_can_be_replayed_without_holding_live_history_lock() {
                let after_knight_cycle = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 4 3";
                let mut live_history = ConfirmedMoveHistory::default();
                live_history.accept("", START_FEN, "ACCEPTED_SYNC", true, &[]);
                let moves = ["g1f3", "g8f6", "f3g1", "f6g8"];
                let mut previous = START_FEN.to_owned();
                let mut position = super::super::position::Position::parse(START_FEN).unwrap();
                for movement in moves {
                    let next = position.apply_uci(movement).unwrap();
                    let current = next.fen();
                    live_history.accept(&previous, &current, "ACCEPTED_MOVE", true, &[movement.to_owned()]);
                    previous = current;
                    position = next;
                }

                // The scheduler clones this compact history while holding the session
                // lock, then performs UCI replay after releasing the lock. Later frame
                // commits can mutate live_history without changing the prepared snapshot.
                let history_snapshot = live_history.clone();
                live_history.accept(
                    after_knight_cycle,
                    START_FEN,
                    "ACCEPTED_DUCKFUSION_CORRECTION",
                    true,
                    &[],
                );

                assert_eq!(
                    history_snapshot.position_command(after_knight_cycle),
                    format!("position fen {START_FEN} moves g1f3 g8f6 f3g1 f6g8")
                );
                assert_eq!(live_history.position_command(START_FEN), format!("position fen {START_FEN}"));
            }

            #[test]
            fn confirmed_history_reanchors_after_duckfusion_correction_and_rejects_bad_replay() {
                let mut history = ConfirmedMoveHistory::default();
                history.accept("", START_FEN, "ACCEPTED_SYNC", true, &[]);
                history.accept(START_FEN, AFTER_E4_FEN, "ACCEPTED_MOVE", true, &["e2e4".to_owned()]);
                history.accept(AFTER_E4_FEN, START_FEN, "ACCEPTED_DUCKFUSION_CORRECTION", true, &[]);
                assert_eq!(history.moves.len(), 0);
                assert_eq!(history.position_command(START_FEN), format!("position fen {START_FEN}"));
                history.accept(START_FEN, AFTER_E4_FEN, "ACCEPTED_MOVE", true, &["e2e5".to_owned()]);
                assert_eq!(history.moves.len(), 0);
                assert_eq!(history.position_command(AFTER_E4_FEN), format!("position fen {AFTER_E4_FEN}"));
            }

            #[test]
            fn fast_and_balanced_respect_the_configured_candidate_count() {
                for count in 1..=6 {
                    assert_eq!(profile("fast", true, 400, count, Some(1600)).multipv, count);
                    assert_eq!(profile("balanced", true, 400, count, Some(1600)).multipv, count);
                }
                assert_eq!(profile("fast", false, 400, 6, Some(1600)).multipv, 1);
            }

            #[test] fn maximum_keeps_878_mb_and_ultra_uses_1024_mb_hash_budget() {
                assert_eq!(profile("maximum", true, 400, 6, Some(1600)).hash_mb, 878);
                assert_eq!(profile("ultra", true, 400, 6, Some(1600)).hash_mb, 1_024);
                assert!(profile("ultra", true, 400, 6, Some(1600)).continuous);
                assert_eq!(profile("ultra", true, 400, 6, Some(1600)).target_elo, None);
            }
            #[test] fn stale_engine_generations_are_rejected() {
                let mut c = EngineCoordinator::default();
                let req = c.begin(4, "a");
                let _new = c.begin(5, "b");
                assert!(!c.accepts(req.request_generation, 4, "a", 5, "b"));
            }

            #[test]
            fn completed_search_releases_same_position_for_retry() {
                let mut c = EngineCoordinator::default();
                let first = c.begin(4, "same-fen");
                assert!(c.complete(first.request_generation, 4, "same-fen"));
                assert!(c.begin_if_changed(4, "same-fen").is_some());
            }

            #[test]
            fn stale_completion_cannot_release_a_newer_search() {
                let mut c = EngineCoordinator::default();
                let old = c.begin(4, "old-fen");
                let current = c.begin(5, "new-fen");
                assert!(!c.complete(old.request_generation, 4, "old-fen"));
                assert!(c.accepts(current.request_generation, 5, "new-fen", 5, "new-fen"));
            }

            #[test]
            fn suggestion_policy_filters_illegal_moves_and_falls_back_to_previous_legal_moves() {
                let position = super::super::position::Position::parse(
                    "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
                ).unwrap();
                let fresh = vec!["e2e5".to_owned()];
                let previous = vec!["d2d4".to_owned(), "e2e4".to_owned()];
                assert_eq!(
                    select_suggestions(&position, true, &fresh, &previous, 2),
                    vec!["d2d4".to_owned(), "e2e4".to_owned()]
                );
                assert!(select_suggestions(&position, false, &previous, &previous, 2).is_empty());
            }

            #[test]
            fn suggestion_policy_merges_previous_legal_lines_while_new_multipv_arrives() {
                let position = super::super::position::Position::parse(
                    "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
                ).unwrap();
                let fresh = vec!["e2e4".to_owned()];
                let previous = vec!["d2d4".to_owned(), "g1f3".to_owned(), "c2c4".to_owned()];
                assert_eq!(
                    select_suggestions(&position, true, &fresh, &previous, 4),
                    vec!["e2e4".to_owned(), "d2d4".to_owned(), "g1f3".to_owned(), "c2c4".to_owned()]
                );
            }

            #[test]
            fn suggestion_policy_keeps_fresh_legal_order_without_duplicates() {
                let position = super::super::position::Position::parse(
                    "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
                ).unwrap();
                let fresh = vec!["e2e4".to_owned(), "d2d4".to_owned(), "e2e4".to_owned()];
                assert_eq!(
                    select_suggestions(&position, true, &fresh, &[], 2),
                    vec!["e2e4".to_owned(), "d2d4".to_owned()]
                );
            }
        }
        
    }

    pub mod frame_diff {
        #[derive(Default)]
        pub struct FrameDifferenceGate {
            previous: Option<[u32; 48 * 48]>,
            pub skipped_frames: u64,
            pub analyzed_frames: u64,
        }
        
        impl FrameDifferenceGate {
            pub fn should_analyze(&mut self, pixels: &[i32], width: usize, height: usize, force: bool) -> bool {
                if width == 0 || height == 0 || width.checked_mul(height) != Some(pixels.len()) {
                    return false;
                }
                let mut thumb = [0u32; 48 * 48];
                for y in 0..48 {
                    let sy = (((y as f32 + 0.5) * height as f32) / 48.0) as usize;
                    let row = sy.min(height - 1) * width;
                    for x in 0..48 {
                        let sx = (((x as f32 + 0.5) * width as f32) / 48.0) as usize;
                        thumb[y * 48 + x] = pixels[row + sx.min(width - 1)] as u32;
                    }
                }
                let Some(previous) = self.previous.as_ref() else {
                    self.previous = Some(thumb);
                    self.analyzed_frames = self.analyzed_frames.saturating_add(1);
                    return true;
                };
                if force {
                    self.previous = Some(thumb);
                    self.analyzed_frames = self.analyzed_frames.saturating_add(1);
                    return true;
                }
                let mut maximum = 0.0f32;
                for block_y in 0..8 {
                    for block_x in 0..8 {
                        let mut sum = 0.0f32;
                        for y in 0..6 {
                            for x in 0..6 {
                                let index = (block_y * 6 + y) * 48 + block_x * 6 + x;
                                let a = previous[index];
                                let b = thumb[index];
                                let dr = ((a >> 16) & 255) as f32 - ((b >> 16) & 255) as f32;
                                let dg = ((a >> 8) & 255) as f32 - ((b >> 8) & 255) as f32;
                                let db = (a & 255) as f32 - (b & 255) as f32;
                                sum += (dr * dr + dg * dg + db * db) / 3.0;
                            }
                        }
                        maximum = maximum.max((sum / 36.0).sqrt());
                    }
                }
                if maximum <= 2.1 {
                    self.skipped_frames = self.skipped_frames.saturating_add(1);
                    false
                } else {
                    self.previous = Some(thumb);
                    self.analyzed_frames = self.analyzed_frames.saturating_add(1);
                    true
                }
            }
        
            pub fn reset(&mut self) {
                self.previous = None;
                self.skipped_frames = 0;
                self.analyzed_frames = 0;
            }
        }
        
        #[cfg(test)]
        mod tests {
            use super::*;
            #[test]
            fn identical_frames_are_skipped_until_forced() {
                let mut gate = FrameDifferenceGate::default();
                let frame = vec![0xff202020u32 as i32; 160 * 160];
                assert!(gate.should_analyze(&frame, 160, 160, false));
                assert!(!gate.should_analyze(&frame, 160, 160, false));
                assert!(gate.should_analyze(&frame, 160, 160, true));
            }
            #[test]
            fn frame_size_mismatch_is_rejected() {
                let mut gate = FrameDifferenceGate::default();
                assert!(!gate.should_analyze(&[0; 10], 160, 160, true));
            }
        }
        
    }

    pub mod jni {
        use jni::objects::{JClass, JIntArray, JObjectArray, JString};
        use jni::sys::{jboolean, jint, jfloat, jfloatArray, jlong, jstring, JNI_FALSE, JNI_TRUE};
        use std::sync::atomic::Ordering;
        use crate::vision_performance;
        use jni::JNIEnv;
        use serde_json::json;
        
        use super::{is_confirmed_starting_position, remove_session, session, DuckIdlerMode};
        use super::arrows::Arrow;
        use super::autoplay::{bot_target_allowed, tap_points};
        use super::position::{Position, parse_square};
        use super::quality;
        
        fn json_string(env: &mut JNIEnv<'_>, value: serde_json::Value) -> jstring {
            env.new_string(value.to_string()).map_or(std::ptr::null_mut(), |s| s.into_raw())
        }
        
        fn read_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<String> {
            env.get_string(value).ok().map(|s| s.into())
        }

        fn read_string_array(env: &mut JNIEnv<'_>, array: &JObjectArray<'_>) -> Option<Vec<String>> {
            let len = env.get_array_length(array).ok()?;
            if len < 0 || len > 24 { return None; }
            let mut values = Vec::with_capacity(len as usize);
            for index in 0..len {
                let object = env.get_object_array_element(array, index).ok()?;
                let value = JString::from(object);
                values.push(read_string(env, &value)?);
            }
            Some(values)
        }

        fn frame_status_message(status: &str, board_changed: bool, moves: &[String], request_sync: bool) -> String {
            if request_sync {
                return "Vision disagreement · recovering with a fresh full-board scan".to_owned();
            }
            if status == "ACCEPTED_DUCKFUSION_CORRECTION" {
                return "DuckFusion corrected a stale board read".to_owned();
            }
            if board_changed {
                return match moves {
                    [one] => format!("Move confirmed · {}", one),
                    [one, two] => format!("Two-ply update confirmed · {} {}", one, two),
                    _ => "Board synchronized".to_owned(),
                };
            }
            match status {
                "UNCHANGED" | "RECOVERED_UNCHANGED" => "Board stable · monitoring".to_owned(),
                "UNCHANGED_DISPUTED" => "Unchanged disputed square · requesting fresh pixels".to_owned(),
                "LOW_CHANGED_SQUARE_CONFIDENCE" => "Disputed square · waiting for clearer pixels".to_owned(),
                "AMBIGUOUS" => "Ambiguous move · preserving last trusted board".to_owned(),
                "DISPUTED" => "Board disagreement · preserving last trusted board".to_owned(),
                "NO_BOARD" => "Searching for chessboard…".to_owned(),
                "LOW_CONFIDENCE" => "Low vision confidence · requesting a fresh frame".to_owned(),
                "STALE" => "Discarded an obsolete capture".to_owned(),
                _ => format!("Vision · {}", status.to_ascii_lowercase().replace('_', " ")),
            }
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeResetSession(
            _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
        ) {
            super::move_quality_worker::worker().invalidate_session(session_id);
            crate::core_log(&format!("session.reset id={}", session_id));
            crate::invalidate_tracked_board_rust();
            if let Some(s) = session(session_id) {
                if let Ok(mut pipeline) = s.lock() { pipeline.reset(); }
            }
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeDestroySession(
            _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
        ) {
            super::move_quality_worker::worker().invalidate_session(session_id);
            crate::core_log(&format!("session.destroy id={}", session_id));
            remove_session(session_id);
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeForceSync(
            _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong, _manual: jboolean
        ) {
            crate::invalidate_tracked_board_rust();
            crate::core_log(&format!("vision.force_sync session={}", session_id));
            if let Some(s) = session(session_id) {
                if let Ok(mut pipeline) = s.lock() {
                    // A pending Force Sync already owns the next recognition pass. Duplicate
                    // requests must not invalidate that in-flight capture or restart the queue.
                    if pipeline.scheduler.force_sync {
                        return;
                    }
                    pipeline.scheduler.request_force_sync();
                    pipeline.state.invalidate_inflight_for_force_sync();
                    // Keep the running search: results are still checked against board generation and FEN.
                    pipeline.auto_play.cancel();
                }
            }
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeEnterDuckIdlerCheckmate(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            request_generation: jlong, board_generation: jlong, fen: JString<'_>
        ) -> jboolean {
            if session_id <= 0 || request_generation <= 0 || board_generation <= 0 {
                return JNI_FALSE;
            }
            let Some(fen) = read_string(&mut env, &fen) else { return JNI_FALSE; };
            let Some(s) = session(session_id) else { return JNI_FALSE; };
            let transitioned = {
                let Ok(mut pipeline) = s.lock() else { return JNI_FALSE; };
                let (current_generation, current_fen, is_terminal, board) = {
                    let current = &pipeline.state.snapshot;
                    let Some(position) = current.position.as_ref() else { return JNI_FALSE; };
                    (current.board_generation, position.fen(), position.is_terminal(), position.board)
                };
                if current_generation != board_generation as u64 || current_fen != fen ||
                    !is_terminal || !pipeline.engine.accepts(
                        request_generation as u64, board_generation as u64, &fen,
                        current_generation, &current_fen
                    ) {
                    return JNI_FALSE;
                }
                let changed = pipeline.duck_idler.enter_checkmate(
                    board_generation as u64, fen, board
                );
                if changed {
                    pipeline.invalidate_after_board_change();
                    pipeline.duck_fusion.reset();
                }
                changed
            };
            if transitioned {
                super::move_quality_worker::worker().invalidate_session(session_id);
                JNI_TRUE
            } else {
                JNI_FALSE
            }
        }

        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeProcessFrame(
            mut env: JNIEnv<'_>, _class: JClass<'_>,
            session_id: jlong, pixels: JIntArray<'_>, width: jint, height: jint,
            frame_sequence: jlong, timestamp_ms: jlong, force_sync: jboolean,
            preferred_side: JString<'_>
        ) -> jstring {
            if width < 160 || height < 160 || width > 4096 || height > 4096 ||
                frame_sequence <= 0 || timestamp_ms < 0 { return std::ptr::null_mut(); }
            // Per-frame logging is intentionally disabled: formatting and locking a
            // diagnostic buffer on every capture adds latency to the live vision path.
            let Some(preferred_side) = read_string(&mut env, &preferred_side) else {
                return std::ptr::null_mut();
            };
            let count = match (width as usize).checked_mul(height as usize) {
                Some(n) if n <= 16_000_000 => n, _ => return std::ptr::null_mut()
            };
            if env.get_array_length(&pixels).unwrap_or(-1) as usize != count { return std::ptr::null_mut(); }
            const MAX_REUSED_CAPTURE_BYTES: usize = 8 * 1024 * 1024;
            let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
            let capture_buffer = {
                let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
                pipeline.capture_buffer.clone()
            };
            let capture_wait_started = std::time::Instant::now();
            let mut reusable_capture = capture_buffer.try_lock().ok();
            let capture_buffer_busy = reusable_capture.is_none();
            let capture_lock_wait_us = capture_wait_started.elapsed().as_micros() as u64;
            vision_performance().last_capture_buffer_wait_us.store(
                capture_lock_wait_us, Ordering::Relaxed
            );
            let copy_started = std::time::Instant::now();
            let needs_temporary_capture =
                count.saturating_mul(std::mem::size_of::<i32>()) > MAX_REUSED_CAPTURE_BYTES ||
                reusable_capture.is_none();
            if capture_buffer_busy {
                vision_performance().capture_buffer_lock_bypasses.fetch_add(1, Ordering::Relaxed);
            }
            let mut temporary_capture =
                needs_temporary_capture.then(|| vec![0i32; count]);
            let argb: &[i32] = if let Some(frame) = temporary_capture.as_mut() {
                if env.get_int_array_region(&pixels, 0, frame).is_err() {
                    return std::ptr::null_mut();
                }
                frame.as_slice()
            } else {
                let Some(reusable) = reusable_capture.as_mut() else {
                    return std::ptr::null_mut();
                };
                reusable.resize(count, 0);
                if env.get_int_array_region(&pixels, 0, &mut reusable[..count]).is_err() {
                    return std::ptr::null_mut();
                }
                &reusable[..count]
            };
            vision_performance().last_jni_copy_us.store(
                copy_started.elapsed().as_micros() as u64, Ordering::Relaxed
            );
        
            let force = force_sync == JNI_TRUE;
            let ticket = {
                let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
                let forced = force || pipeline.scheduler.force_sync;
                if forced { crate::invalidate_tracked_board_rust(); }
                let disputed = pipeline.state.snapshot.disputed_since_ms > 0;
                let ticket = pipeline.state.begin_frame(frame_sequence as u64, timestamp_ms as u64, forced);
                if let Some(_ticket) = ticket {
                    // Stable full-screen thumbnails are skipped natively. During dispute, retry
                    // recognition periodically even on identical pixels, and never gate Force Sync.
                    let retry_dispute = disputed && frame_sequence % 3 == 0;
                    // Never let the frame-difference optimization starve board discovery.
                    // While no position is known, probe every frame; after a board has been
                    // found, force a periodic recognition pass and keep probing while DuckIdler
                    // is idle so an unchanged capture can still reacquire the board.
                    let retry_board_discovery = pipeline.state.snapshot.position.is_none()
                        || pipeline.duck_idler.mode() != DuckIdlerMode::Active
                        || frame_sequence % 4 == 0;
                    let analyze = pipeline.frame_gate.should_analyze(
                        &argb, width as usize, height as usize,
                        forced || retry_dispute || retry_board_discovery
                    );
                    if !analyze {
                        pipeline.scheduler.mark_processed(frame_sequence as u64, timestamp_ms as u64);
                        return json_string(&mut env, json!({
                            "status":"UNCHANGED",
                            "accepted":false,
                            "stale":false,
                            "boardChanged":false,
                            "engineInvalidated":false,
                            "statusMessage":match pipeline.duck_idler.mode() {
                                DuckIdlerMode::Active => "Board stable · monitoring",
                                DuckIdlerMode::BoardAbsent => "DuckIdler · idle · board not detected",
                                DuckIdlerMode::Checkmate => "DuckIdler · checkmate · waiting for the next game",
                            },
                            "duckIdlerMode":pipeline.duck_idler.mode().as_wire(),
                            "generation":pipeline.state.snapshot.board_generation,
                            "frameSequence":frame_sequence,
                            "fen":pipeline.state.snapshot.position.as_ref().map(Position::fen).unwrap_or_default(),
                            "boardFen":pipeline.state.snapshot.position.as_ref().map(Position::placement).unwrap_or_default(),
                            "orientation":pipeline.state.snapshot.orientation,
                            "whiteToMove":pipeline.state.snapshot.position.as_ref().map(|position| position.white_to_move).unwrap_or(true),
                            "fullmoveNumber":pipeline.state.snapshot.position.as_ref().map(|position| position.fullmove).unwrap_or(1),
                            "left":pipeline.state.snapshot.board_left,
                            "top":pipeline.state.snapshot.board_top,
                            "size":pipeline.state.snapshot.board_size,
                            "confidence":pipeline.state.snapshot.confidence,
                            "changedSquares":[],
                            "moves":[],
                            "requestSync":false,
                            "requestNudge":false,
                            "diagnostics":format!("native frame gate · skipped={} frame={}",pipeline.frame_gate.skipped_frames,frame_sequence)
                        }));
                    }
                }
                ticket
            };
            let Some(ticket) = ticket else {
                let mode = s.lock().map(|pipeline| pipeline.duck_idler.mode().as_wire())
                    .unwrap_or("ACTIVE");
                return json_string(&mut env, json!({
                    "status":"STALE", "accepted":false, "stale":true,
                    "boardChanged":false, "engineInvalidated":false,
                    "statusMessage":"Discarded an obsolete capture",
                    "duckIdlerMode":mode,
                    "generation":0, "frameSequence":frame_sequence,
                    "requestSync":false, "requestNudge":false, "diagnostics":"out-of-order capture dropped"
                }));
            };
        
            // Expensive image processing happens without the state/session lock. A later frame
            // can advance the capture generation while this inference runs; apply_observation
            // rejects this result on return if it is no longer the newest request.
            let (overlay_arrows, overlay_orientation_black, workspace_handle) = {
                let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
                let (arrows, orientation) = pipeline.arrows.current_arrow_context();
                (arrows, orientation, pipeline.vision_workspace.clone())
            };
            let workspace_wait_started = std::time::Instant::now();
            let vision_started = std::time::Instant::now();
            let scan_result = match workspace_handle.try_lock() {
                Ok(mut workspace) => {
                    vision_performance().last_workspace_wait_us.store(
                        workspace_wait_started.elapsed().as_micros() as u64, Ordering::Relaxed
                    );
                    super::vision::scan_frame_with_workspace(
                        &argb, width as usize, height as usize, &overlay_arrows,
                        overlay_orientation_black, &mut workspace
                    )
                }
                Err(_) => {
                    // A contended per-session scratch/cache workspace must never serialize
                    // live frame recognition. Run this frame with isolated scratch storage.
                    vision_performance().workspace_lock_bypasses.fetch_add(1, Ordering::Relaxed);
                    vision_performance().last_workspace_wait_us.store(0, Ordering::Relaxed);
                    let mut fallback = super::vision::VisionWorkspace::default();
                    super::vision::scan_frame_with_workspace(
                        &argb, width as usize, height as usize, &overlay_arrows,
                        overlay_orientation_black, &mut fallback
                    )
                }
            };
            let (mut observation, scan_failure) = match scan_result {
                Ok(observation) => (Some(observation), None),
                // Geometry/crop failures mean the board was not found. Feed these
                // through DuckIdler's bounded absence counter instead of leaving it
                // ACTIVE forever on a non-board frame.
                Err(reason) if matches!(reason,
                    "board_not_detected" | "missing_horizontal_grid" |
                    "missing_vertical_grid" | "board_slicing_failed"
                ) => (None, Some("board_not_detected")),
                Err(reason) => (None, Some(reason)),
            };
            // Keep a selected player-side lock during an active game, release it while
            // waiting after checkmate, and apply it again only when the next start is verified.
            // Auto mode changes its stored orientation only for a verified starting layout.
            if let Some(obs) = observation.as_mut() {
                if let Ok(mut pipeline) = s.lock() {
                    let checkmate_probe = pipeline.duck_idler.mode() == DuckIdlerMode::Checkmate;
                    // Once locked, this probe sleeps on unchanged boards. It wakes from
                    // the same live-vision result when the board changes or checkmate arrives.
                    let board_changed = pipeline.state.snapshot.position.as_ref()
                        .map_or(true, |position| position.board != obs.board);
                    let probe_awake = !pipeline.duck_idler.orientation_locked() ||
                        checkmate_probe || board_changed;
                    let starting_layout_probe = probe_awake && is_confirmed_starting_position(obs);
                    if starting_layout_probe && board_changed && !checkmate_probe &&
                        pipeline.state.snapshot.position.is_some() {
                        // A verified reset candidate releases the old game's orientation
                        // and player-color locks while the new board completes Force Sync.
                        pipeline.duck_idler.release_orientation_and_player_color_lock();
                    }
                    let desired = match preferred_side.as_str() {
                        "white" if !checkmate_probe || starting_layout_probe => Some("white"),
                        "black" if !checkmate_probe || starting_layout_probe => Some("black"),
                        _ if starting_layout_probe => None,
                        _ if pipeline.state.snapshot.position.is_some() && !checkmate_probe =>
                            match pipeline.state.snapshot.orientation.as_str() {
                                "white" => Some("white"),
                                "black" => Some("black"),
                                _ => None,
                            },
                        _ => None,
                    };
                    if let Some(desired) = desired {
                        if obs.orientation != desired {
                            let old_board = obs.board;
                            let old_confidences = obs.square_confidences;
                            let old_margins = obs.square_margins;
                            for square in 0..64 {
                                let rotated = 63 - square;
                                obs.board[square] = old_board[rotated];
                                obs.square_confidences[square] = old_confidences[rotated];
                                obs.square_margins[square] = old_margins[rotated];
                            }
                        }
                        obs.orientation = desired.to_owned();
                    }
                }
            }
            let vision_elapsed_us = vision_started.elapsed().as_micros() as u64;
            // The native frame is no longer borrowed; release the per-session capture buffer
            // before taking the state lock or publishing any board/engine decisions.
            drop(reusable_capture);
            let vision_cache_diagnostics = super::vision::cache_diagnostics();
            if scan_failure == Some("board_not_detected") {
                let (mode, transitioned, generation, fen, board_fen) = {
                    let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
                    if pipeline.state.reject_stale(ticket) {
                        return json_string(&mut env, json!({
                            "status":"STALE", "accepted":false, "stale":true,
                            "boardChanged":false, "engineInvalidated":false,
                            "statusMessage":"Discarded an obsolete capture",
                            "duckIdlerMode":pipeline.duck_idler.mode().as_wire(),
                            "generation":0, "frameSequence":frame_sequence,
                            "requestSync":false, "requestNudge":false,
                            "diagnostics":"stale no-board observation ignored"
                        }));
                    }
                    crate::live_intelligence::set_board_presence(false, timestamp_ms);
                    pipeline.scheduler.force_sync = false;
                    pipeline.state.snapshot.sync_pending = false;
                    let transitioned = pipeline.duck_idler.note_board_absent();
                    if transitioned {
                        crate::core_log(&format!(
                            "duckidler.transition session={} from=active to=board_absent frame={} board_generation={}",
                            session_id, frame_sequence, pipeline.state.snapshot.board_generation
                        ));
                        pipeline.invalidate_after_board_change();
                        pipeline.duck_fusion.reset();
                    }
                    let snapshot = &pipeline.state.snapshot;
                    (
                        pipeline.duck_idler.mode().as_wire(), transitioned,
                        snapshot.board_generation,
                        snapshot.position.as_ref().map(Position::fen).unwrap_or_default(),
                        snapshot.position.as_ref().map(Position::placement).unwrap_or_default()
                    )
                };
                if transitioned {
                    super::move_quality_worker::worker().invalidate_session(session_id);
                }
                let idle_confirmed = mode == DuckIdlerMode::BoardAbsent.as_wire();
                return json_string(&mut env, json!({
                    "status":if idle_confirmed { "DUCKIDLER_IDLE" } else { "NO_BOARD_TRANSIENT" },
                    "accepted":false,
                    "stale":false,
                    "boardChanged":false,
                    "engineInvalidated":transitioned,
                    "statusMessage":if idle_confirmed {
                        "DuckIdler · idle · board not detected"
                    } else {
                        "Vision · temporary board miss · keeping current position"
                    },
                    "duckIdlerMode":mode,
                    "duckIdlerTransition":transitioned,
                    "generation":generation,
                    "frameSequence":frame_sequence,
                    "fen":fen,
                    "boardFen":board_fen,
                    "orientation":"white",
                    "whiteToMove":true,
                    "fullmoveNumber":1,
                    "left":0,
                    "top":0,
                    "size":0,
                    "confidence":0.0,
                    "changedSquares":[],
                    "moves":[],
                    "requestSync":false,
                    "requestNudge":false,
                    "diagnostics":format!("DuckIdler skipped ChessTal/APR/DuckFusion work · frame={}", frame_sequence)
                }));
            }
            if observation.is_some() {
                if let Ok(mut pipeline) = s.lock() {
                    if !pipeline.state.reject_stale(ticket) {
                        pipeline.duck_idler.note_board_seen();
                    }
                }
            }
            let (idler_state_before_scan, checkmate_resume_candidate, active_new_game_candidate, starting_layout_candidate) = {
                let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
                if pipeline.state.reject_stale(ticket) {
                    return json_string(&mut env, json!({
                        "status":"STALE", "accepted":false, "stale":true,
                        "boardChanged":false, "engineInvalidated":false,
                        "statusMessage":"Discarded an obsolete capture",
                        "duckIdlerMode":pipeline.duck_idler.mode().as_wire(),
                        "generation":0, "frameSequence":frame_sequence,
                        "requestSync":false, "requestNudge":false,
                        "diagnostics":"stale new-game orientation probe ignored"
                    }));
                }
                let mode = pipeline.duck_idler.mode();
                let board_changed = observation.as_ref().and_then(|value|
                    pipeline.state.snapshot.position.as_ref()
                        .map(|position| position.board != value.board)
                ).unwrap_or(true);
                let probe_awake = !pipeline.duck_idler.orientation_locked() ||
                    mode == DuckIdlerMode::Checkmate || board_changed;
                let starting_layout_candidate = probe_awake && observation.as_ref()
                    .is_some_and(is_confirmed_starting_position);
                let checkmate_candidate = mode == DuckIdlerMode::Checkmate &&
                    observation.as_ref().is_some_and(|value|
                        pipeline.duck_idler.is_new_game_candidate(value)
                    );
                let active_reset_candidate = mode == DuckIdlerMode::Active &&
                    starting_layout_candidate;
                (mode, checkmate_candidate, active_reset_candidate, starting_layout_candidate)
            };
            if idler_state_before_scan == DuckIdlerMode::Checkmate && !checkmate_resume_candidate {
                let (generation, fen, board_fen, mode, orientation, left, top, size, confidence, white_to_move, fullmove_number) = {
                    let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
                    pipeline.scheduler.force_sync = false;
                    pipeline.state.snapshot.sync_pending = false;
                    let snapshot = &pipeline.state.snapshot;
                    let observed = observation.as_ref();
                    (
                        snapshot.board_generation,
                        snapshot.position.as_ref().map(Position::fen).unwrap_or_default(),
                        snapshot.position.as_ref().map(Position::placement).unwrap_or_default(),
                        pipeline.duck_idler.mode().as_wire(),
                        observed.map(|value| value.orientation.clone()).unwrap_or_else(|| snapshot.orientation.clone()),
                        observed.map(|value| value.left).unwrap_or(snapshot.board_left),
                        observed.map(|value| value.top).unwrap_or(snapshot.board_top),
                        observed.map(|value| value.size).unwrap_or(snapshot.board_size),
                        observed.map(|value| value.overall_confidence).unwrap_or(snapshot.confidence),
                        snapshot.position.as_ref().map(|position| position.white_to_move).unwrap_or(true),
                        snapshot.position.as_ref().map(|position| position.fullmove).unwrap_or(1)
                    )
                };
                return json_string(&mut env, json!({
                    "status":"DUCKIDLER_CHECKMATE_IDLE",
                    "accepted":false,
                    "stale":false,
                    "boardChanged":false,
                    "engineInvalidated":false,
                    "statusMessage":"DuckIdler · checkmate · waiting for the next game",
                    "duckIdlerMode":mode,
                    "duckIdlerTransition":false,
                    "generation":generation,
                    "frameSequence":frame_sequence,
                    "fen":fen,
                    "boardFen":board_fen,
                    "orientation":orientation,
                    "left":left,
                    "top":top,
                    "size":size,
                    "confidence":confidence,
                    "whiteToMove":white_to_move,
                    "fullmoveNumber":fullmove_number,
                    "changedSquares":[],
                    "moves":[],
                    "requestSync":false,
                    "requestNudge":false,
                    "diagnostics":format!("DuckIdler kept all expensive workloads idle · frame={}", frame_sequence)
                }));
            }
            let mut ticket = ticket;
            let (decision, board_changed, preserve_quality) = {
                let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
                let idler_mode_before_apply = pipeline.duck_idler.mode();
                let resuming_from_idle = idler_mode_before_apply == DuckIdlerMode::BoardAbsent ||
                    (idler_mode_before_apply == DuckIdlerMode::Checkmate && checkmate_resume_candidate);
                let starting_new_game = idler_mode_before_apply == DuckIdlerMode::Active &&
                    active_new_game_candidate;
                let resetting_for_new_game = resuming_from_idle || starting_new_game;
                let ticket_is_current = !pipeline.state.reject_stale(ticket);
                if resetting_for_new_game && ticket_is_current {
                    ticket.force_sync = true;
                    pipeline.state.snapshot.sync_pending = true;
                }
                let previous_position = pipeline.state.snapshot.position.clone();
                let previous_fen = previous_position.as_ref().map(Position::fen).unwrap_or_default();
                let previous_generation = pipeline.state.snapshot.board_generation;
                // A frame may become obsolete while CNN inference runs. Do not let its
                // observation advance DuckFusion's multi-frame agreement/rollback counters.
                if ticket_is_current {
                    crate::live_intelligence::set_board_presence(true, timestamp_ms);
                }
                let correction = if resetting_for_new_game || !ticket_is_current { None } else {
                    pipeline.duck_fusion.observe(
                        frame_sequence as u64, previous_generation, observation.as_ref()
                    )
                };
                let correction_decision = if let (Some(proposal), Some(current_observation)) =
                    (correction, observation.as_ref()) {
                    pipeline.state.apply_duckfusion_restore(
                        ticket, proposal.frame_sequence, proposal.expected_generation,
                        proposal.expected_current_board, proposal.restore_position, current_observation
                    )
                } else { None };
                let mut decision = correction_decision
                    .unwrap_or_else(|| pipeline.state.apply_observation(ticket, observation));
                if let Some(reason) = scan_failure {
                    decision.diagnostics = format!("{} scanFailure={}", decision.diagnostics, reason);
                }
                decision.diagnostics = format!(
                    "{} visionUs={} {} {}",
                    decision.diagnostics, vision_elapsed_us, vision_cache_diagnostics,
                    pipeline.duck_fusion.diagnostics()
                );
                if decision.status != "STALE" {
                    pipeline.scheduler.mark_processed(frame_sequence as u64, timestamp_ms as u64);
                }
                let accepted_position = matches!(
                    decision.status,
                    "ACCEPTED_SYNC" | "ACCEPTED_MOVE" | "ACCEPTED_FORCE_RECOVERY" |
                    "ACCEPTED_DUCKFUSION_CORRECTION" | "RECOVERED_UNCHANGED"
                );
                let changed = accepted_position &&
                    (decision.generation != previous_generation || decision.fen != previous_fen);
                if accepted_position && starting_layout_candidate {
                    pipeline.duck_idler.lock_orientation_and_player_color(
                        &preferred_side, &decision.orientation
                    );
                }
                let player_white = match preferred_side.as_str() {
                    "white" => true,
                    "black" => false,
                    _ => pipeline.duck_idler.locked_player_white()
                        .unwrap_or(decision.orientation != "black"),
                };
                let preserve_quality = !changed || (
                    decision.status == "ACCEPTED_MOVE" &&
                    decision.moves.len() == 1 &&
                    previous_position.as_ref().is_some_and(|position|
                        position.white_to_move != player_white
                    )
                );
                if accepted_position && changed {
                    crate::core_log(&format!(
                        "vision.board.accepted session={} frame={} status={} generation={} confidence={:.3} orientation={} moves={} fen={}",
                        session_id, frame_sequence, decision.status, decision.generation,
                        decision.confidence, decision.orientation, decision.moves.join(","),
                        decision.fen
                    ));
                    if resuming_from_idle {
                        crate::core_log(&format!(
                            "duckidler.transition session={} from=idle to=active frame={} generation={}",
                            session_id, frame_sequence, decision.generation
                        ));
                    }
                    pipeline.invalidate_after_board_change();
                    pipeline.watchdog.reset();
                    if decision.status == "ACCEPTED_DUCKFUSION_CORRECTION" {
                        pipeline.duck_fusion.reset();
                    } else if !resetting_for_new_game {
                        if let Some(accepted) = pipeline.state.snapshot.position.clone() {
                            pipeline.duck_fusion.begin(
                                decision.generation, frame_sequence as u64, accepted, previous_position
                            );
                        }
                    } else {
                        pipeline.duck_fusion.reset();
                    }
                }
                if resuming_from_idle && ticket_is_current {
                    if accepted_position {
                        pipeline.duck_idler.activate_after_sync();
                        pipeline.duck_fusion.reset();
                    } else {
                        // The next idle probe retries the same existing recognition path.
                        pipeline.frame_gate.reset();
                    }
                }
                if accepted_position {
                    pipeline.move_history.accept(
                        &previous_fen,
                        &decision.fen,
                        decision.status,
                        changed,
                        &decision.moves,
                    );
                }
                if decision.request_sync {
                    crate::core_log(&format!(
                        "vision.sync.requested session={} frame={} status={} generation={} diagnostics={}",
                        session_id, frame_sequence, decision.status, decision.generation,
                        decision.diagnostics
                    ));
                    pipeline.scheduler.request_force_sync();
                }
                if decision.status == "STALE" || decision.status == "AMBIGUOUS" ||
                    decision.status == "DISPUTED" || decision.status == "LOW_CONFIDENCE" ||
                    decision.status == "NO_BOARD" || decision.status == "INVALID" {
                    crate::core_log(&format!(
                        "vision.frame.rejected session={} frame={} status={} generation={} confidence={:.3} diagnostics={}",
                        session_id, frame_sequence, decision.status, decision.generation,
                        decision.confidence, decision.diagnostics
                    ));
                }
                (decision, changed, preserve_quality)
            };
            if matches!(
                decision.status,
                "ACCEPTED_SYNC" | "ACCEPTED_MOVE" | "ACCEPTED_FORCE_RECOVERY" |
                "ACCEPTED_DUCKFUSION_CORRECTION" | "RECOVERED_UNCHANGED"
            ) {
                super::move_quality_worker::worker().set_current_position(
                    session_id, decision.generation, decision.fen.clone(), preserve_quality
                );
            }
            // Read worker counters independently after releasing the RIBS session lock.
            let quality_diagnostics = super::move_quality_worker::worker().diagnostics();
            let status_message = frame_status_message(
                decision.status, board_changed, &decision.moves, decision.request_sync
            );
            let duck_idler_mode = {
                let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
                pipeline.duck_idler.mode().as_wire()
            };

            json_string(&mut env, json!({
                "status":decision.status,
                "duckIdlerMode":duck_idler_mode,
                "accepted":matches!(
                    decision.status,
                    "ACCEPTED_SYNC" | "ACCEPTED_MOVE" | "ACCEPTED_FORCE_RECOVERY" |
                    "ACCEPTED_DUCKFUSION_CORRECTION" | "RECOVERED_UNCHANGED"
                ),
                "stale":decision.status == "STALE",
                "boardChanged":board_changed,
                "engineInvalidated":board_changed,
                "statusMessage":status_message,
                "generation":decision.generation,
                "frameSequence":decision.frame_sequence,
                "fen":decision.fen,
                "boardFen":decision.board_fen,
                "orientation":decision.orientation,
                "whiteToMove":decision.white_to_move,
                "fullmoveNumber":decision.fullmove_number,
                "left":decision.left,
                "top":decision.top,
                "size":decision.size,
                "confidence":decision.confidence,
                "changedSquares":decision.changed_squares,
                "moves":decision.moves,
                "requestSync":decision.request_sync,
                "requestNudge":decision.request_nudge,
                "diagnostics":format!("{} {}", decision.diagnostics, quality_diagnostics)
            }))
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeAcceptEngineResult(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            request_generation: jlong, board_generation: jlong, fen: JString<'_>
        ) -> jboolean {
            if request_generation <= 0 || board_generation <= 0 { return JNI_FALSE; }
            let Some(fen) = read_string(&mut env, &fen) else { return JNI_FALSE; };
            let Some(s) = session(session_id) else { return JNI_FALSE; };
            let Ok(pipeline) = s.lock() else { return JNI_FALSE; };
            let current = &pipeline.state.snapshot;
            if pipeline.engine.accepts(request_generation as u64, board_generation as u64, &fen,
                current.board_generation, current.position.as_ref().map(Position::fen).as_deref().unwrap_or("")) {
                JNI_TRUE
            } else { JNI_FALSE }
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeScheduleEngine(
            mut env: JNIEnv<'_>, _class: JClass<'_>,
            session_id: jlong, board_generation: jlong, fen: JString<'_>,
            thinking_level: JString<'_>, player_side: JString<'_>, orientation: JString<'_>,
            configured_movetime_ms: jlong, configured_multipv: jint, elo: jint
        ) -> jstring {
            if board_generation <= 0 || configured_movetime_ms < 0 { return std::ptr::null_mut(); }
            let (Some(fen), Some(level), Some(side), Some(orientation)) = (
                read_string(&mut env, &fen), read_string(&mut env, &thinking_level),
                read_string(&mut env, &player_side), read_string(&mut env, &orientation)
            ) else { return std::ptr::null_mut(); };
            let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
            // Take only immutable snapshots under the live-session mutex. Ultra's
            // confirmed-history replay is prepared after releasing it, so frame
            // recognition/state commits never wait for move-history construction.
            let lock_wait_started = std::time::Instant::now();
            let (position, history_snapshot) = {
                let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
                let state = &pipeline.state.snapshot;
                if state.board_generation != board_generation as u64 ||
                    state.position.as_ref().map(Position::fen).as_deref() != Some(fen.as_str()) {
                    return std::ptr::null_mut();
                }
                let Some(position) = state.position.as_ref() else { return std::ptr::null_mut(); };
                (position.clone(), pipeline.move_history.clone())
            };
            let mut session_lock_wait_us =
                lock_wait_started.elapsed().as_micros().min(u64::MAX as u128) as u64;

            let player_white = match side.as_str() {
                "white" => true,
                "black" => false,
                _ => orientation != "black",
            };
            let is_player_turn = position.white_to_move == player_white;
            let target_elo = if elo < 0 { None } else { Some(elo.clamp(100, 3200) as u16) };
            let profile = super::engine::profile(
                &level, is_player_turn,
                configured_movetime_ms.clamp(0, 600_000) as u64,
                (configured_multipv.max(1) as usize).clamp(1, 6),
                target_elo,
            );
            let history_prepare_started = std::time::Instant::now();
            let position_command = if level == "ultra" {
                history_snapshot.position_command(&fen)
            } else {
                format!("position fen {fen}")
            };
            let history_preparation_us = history_prepare_started.elapsed().as_micros().min(u64::MAX as u128) as u64;
            crate::core_log(&format!(
                "engine.schedule level={} history_preparation_us={} session_lock_wait_us={} position_command_bytes={}",
                level, history_preparation_us, session_lock_wait_us, position_command.len()
            ));

            // Reacquire briefly and reject the prepared command if recognition committed
            // a newer board while the history snapshot was being replayed.
            let lock_wait_started = std::time::Instant::now();
            let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
            session_lock_wait_us = session_lock_wait_us.saturating_add(
                lock_wait_started.elapsed().as_micros().min(u64::MAX as u128) as u64
            );
            let state = &pipeline.state.snapshot;
            if state.board_generation != board_generation as u64 ||
                state.position.as_ref().map(Position::fen).as_deref() != Some(fen.as_str()) {
                return std::ptr::null_mut();
            }
            let Some(request) = pipeline.engine.begin_if_changed(board_generation as u64, &fen) else {
                return std::ptr::null_mut();
            };
            json_string(&mut env, json!({
                "requestGeneration": request.request_generation,
                "positionCommand": position_command,
                "boardGeneration": request.board_generation,
                "fen": request.fen,
                "isPlayerTurn": is_player_turn,
                "movetimeMs": profile.movetime_ms,
                "multipv": profile.multipv,
                "elo": profile.target_elo.map(|value| value as i32).unwrap_or(-1),
                "continuous": profile.continuous,
                "hashMb": profile.hash_mb,
                "sessionLockWaitUs": session_lock_wait_us,
                "historyPreparationUs": history_preparation_us
            }))
        }

        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativePrepareEnginePublication(
            mut env: JNIEnv<'_>, _class: JClass<'_>,
            session_id: jlong, request_generation: jlong, board_generation: jlong,
            fen: JString<'_>, player_side: JString<'_>, orientation: JString<'_>,
            thinking_level: JString<'_>, move_count: jint, depth: jint, final_result: jboolean,
            fresh_moves: JObjectArray<'_>, previous_moves: JObjectArray<'_>
        ) -> jstring {
            if request_generation <= 0 || board_generation <= 0 { return std::ptr::null_mut(); }
            let (Some(fen), Some(side), Some(orientation), Some(level)) = (
                read_string(&mut env, &fen), read_string(&mut env, &player_side),
                read_string(&mut env, &orientation), read_string(&mut env, &thinking_level)
            ) else { return std::ptr::null_mut(); };
            let Some(fresh) = read_string_array(&mut env, &fresh_moves) else { return std::ptr::null_mut(); };
            let Some(previous) = read_string_array(&mut env, &previous_moves) else { return std::ptr::null_mut(); };
            let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
            let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
            let current = &pipeline.state.snapshot;
            let Some(position) = current.position.as_ref() else { return std::ptr::null_mut(); };
            if !pipeline.engine.accepts(
                request_generation as u64, board_generation as u64, &fen,
                current.board_generation, &position.fen()
            ) {
                return json_string(&mut env, json!({
                    "accepted": false, "isPlayerTurn": false, "selectedMoves": [],
                    "statusKind": "stale", "statusMessage": "Discarded stale engine result"
                }));
            }
            let player_white = match side.as_str() {
                "white" => true,
                "black" => false,
                _ => orientation != "black",
            };
            let is_player_turn = position.white_to_move == player_white;
            let visible_count = super::engine::visible_suggestion_count(&level,move_count);
            let selected = super::engine::select_suggestions(
                position, is_player_turn, &fresh, &previous, visible_count
            );
            let status_kind = if !is_player_turn {
                if level == "maximum" || level == "ultra" { "opponent_live" } else { "opponent_wait" }
            } else if level == "maximum" || level == "ultra" {
                "live"
            } else if final_result == JNI_TRUE {
                "ready"
            } else {
                "analyzing"
            };
            let status_message = match status_kind {
                "opponent_live" => format!("Opponent's turn · Live search · Depth {}", depth.max(0)),
                "opponent_wait" => "Opponent's turn · Monitoring".to_owned(),
                "live" => format!("Live search · Depth {}", depth.max(0)),
                "ready" => format!("Suggestion ready · Depth {}", depth.max(0)),
                _ => format!("Analyzing · Depth {}", depth.max(0)),
            };
            json_string(&mut env, json!({
                "accepted": true, "isPlayerTurn": is_player_turn,
                "selectedMoves": selected, "statusKind": status_kind, "statusMessage": status_message
            }))
        }

        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeInvalidateEngine(
            _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
        ) {
            if let Some(s) = session(session_id) {
                if let Ok(mut pipeline) = s.lock() { pipeline.engine.invalidate(); }
            }
        }

        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeCompleteEngineRequest(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            request_generation: jlong, board_generation: jlong, fen: JString<'_>
        ) -> jboolean {
            if session_id <= 0 || request_generation <= 0 || board_generation <= 0 { return JNI_FALSE; }
            let Some(fen) = read_string(&mut env, &fen) else { return JNI_FALSE; };
            let Some(s) = session(session_id) else { return JNI_FALSE; };
            let Ok(mut pipeline) = s.lock() else { return JNI_FALSE; };
            if pipeline.state.snapshot.board_generation != board_generation as u64 ||
                pipeline.state.snapshot.position.as_ref().map(Position::fen).as_deref() != Some(fen.as_str()) {
                return JNI_FALSE;
            }
            if pipeline.engine.complete(request_generation as u64, board_generation as u64, &fen) {
                JNI_TRUE
            } else { JNI_FALSE }
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeValidateAutoPlay(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            board_generation: jlong, fen: JString<'_>, move_uci: JString<'_>,
            package_name: JString<'_>, visible_text: JString<'_>, now_ms: jlong, countdown_ms: jlong
        ) -> jboolean {
            let (Some(fen), Some(move_uci), Some(package_name), Some(visible_text)) = (
                read_string(&mut env, &fen), read_string(&mut env, &move_uci),
                read_string(&mut env, &package_name), read_string(&mut env, &visible_text)
            ) else { return JNI_FALSE; };
            let Some(s) = session(session_id) else { return JNI_FALSE; };
            let Ok(mut pipeline) = s.lock() else { return JNI_FALSE; };
            let (position, current_generation) = {
                let current = &pipeline.state.snapshot;
                if current.board_generation != board_generation as u64 ||
                    current.position.as_ref().map(Position::fen).as_deref() != Some(fen.as_str()) ||
                    !bot_target_allowed(&package_name, &visible_text) { return JNI_FALSE; }
                let Some(position) = current.position.as_ref() else { return JNI_FALSE; };
                (position.clone(), current.board_generation)
            };
            if !position.legal_uci().iter().any(|m| m == &move_uci) { return JNI_FALSE; }
            if pipeline.auto_play.schedule(&position, current_generation, &move_uci,
                &package_name, &visible_text, now_ms.max(0) as u64, countdown_ms.max(0) as u64) {
                JNI_TRUE
            } else { JNI_FALSE }
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeCanDispatchAutoPlay(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            expected_generation: jlong, fen: JString<'_>, move_uci: JString<'_>,
            package_name: JString<'_>, visible_text: JString<'_>, now_ms: jlong
        ) -> jboolean {
            let (Some(fen), Some(move_uci), Some(package_name), Some(visible_text)) = (
                read_string(&mut env, &fen), read_string(&mut env, &move_uci),
                read_string(&mut env, &package_name), read_string(&mut env, &visible_text)
            ) else { return JNI_FALSE; };
            let Some(s) = session(session_id) else { return JNI_FALSE; };
            let Ok(pipeline) = s.lock() else { return JNI_FALSE; };
            let current = &pipeline.state.snapshot;
            let Some(position) = current.position.as_ref() else { return JNI_FALSE; };
            if pipeline.auto_play.can_dispatch_move(position, current.board_generation,
                expected_generation as u64, &fen, &move_uci, &package_name, &visible_text,
                now_ms.max(0) as u64) { JNI_TRUE } else { JNI_FALSE }
        }

        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeCancelAutoPlay(
            _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
        ) {
            if let Some(s) = session(session_id) {
                if let Ok(mut pipeline) = s.lock() { pipeline.auto_play.cancel(); }
            }
        }

        // Screen-off policy belongs to the Rust pipeline: stop automated taps,
        // but deliberately leave the Stockfish search and engine generation intact.
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeHandleScreenOff(
            _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
        ) {
            if let Some(s) = session(session_id) {
                if let Ok(mut pipeline) = s.lock() {
                    pipeline.auto_play.cancel();
                }
            }
        }

        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeValidateTap(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            expected_generation: jlong, fen: JString<'_>, move_uci: JString<'_>,
            package_name: JString<'_>, visible_text: JString<'_>
        ) -> jboolean {
            let (Some(fen), Some(move_uci), Some(package_name), Some(visible_text)) = (
                read_string(&mut env, &fen), read_string(&mut env, &move_uci),
                read_string(&mut env, &package_name), read_string(&mut env, &visible_text)
            ) else { return JNI_FALSE; };
            let Some(s) = session(session_id) else { return JNI_FALSE; };
            let Ok(mut pipeline) = s.lock() else { return JNI_FALSE; };
            let generation = pipeline.state.snapshot.board_generation;
            let Some(position) = pipeline.state.snapshot.position.as_ref() else { return JNI_FALSE; };
            let position = position.clone();
            if !bot_target_allowed(&package_name, &visible_text) ||
                !pipeline.auto_play.validate_each_tap(
                    &position, generation, expected_generation as u64, &fen, &move_uci
                ) {
                pipeline.auto_play.cancel();
                return JNI_FALSE;
            }
            JNI_TRUE
        }
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeTapPoints(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            expected_generation: jlong, fen: JString<'_>, move_uci: JString<'_>,
            left: jfloat, top: jfloat, size: jfloat, screen_width: jint, screen_height: jint,
            orientation_black: jboolean
        ) -> jfloatArray {
            let (Some(fen), Some(move_uci)) = (read_string(&mut env, &fen), read_string(&mut env, &move_uci))
                else { return std::ptr::null_mut(); };
            let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
            let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
            let current = &pipeline.state.snapshot;
            let Some(position) = current.position.as_ref() else { return std::ptr::null_mut(); };
            if current.board_generation != expected_generation as u64 || position.fen() != fen ||
                !position.legal_uci().iter().any(|m| m == &move_uci) { return std::ptr::null_mut(); }
            let Some(points) = tap_points(&move_uci, left, top, size, screen_width as f32,
                screen_height as f32, orientation_black == JNI_TRUE) else { return std::ptr::null_mut(); };
            let out = match env.new_float_array(4) { Ok(a) => a, Err(_) => return std::ptr::null_mut() };
            if env.set_float_array_region(&out, 0, &points).is_err() { return std::ptr::null_mut(); }
            out.into_raw()
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeMapCaptureRect(
            env: JNIEnv<'_>, _class: JClass<'_>,
            left: jfloat, top: jfloat, right: jfloat, bottom: jfloat,
            capture_width: jint, capture_height: jint, origin_x: jint, origin_y: jint
        ) -> jfloatArray {
            let Some(bounds) = super::arrows::map_capture_rect_to_view(
                [left, top, right, bottom], capture_width, capture_height, origin_x, origin_y
            ) else { return std::ptr::null_mut(); };
            let values = [bounds.left, bounds.top, bounds.width, bounds.height];
            let output = match env.new_float_array(4) {
                Ok(array) => array, Err(_) => return std::ptr::null_mut(),
            };
            if env.set_float_array_region(&output, 0, &values).is_err() {
                return std::ptr::null_mut();
            }
            output.into_raw()
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeArrowCoordinates(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            board_generation: jlong, fen: JString<'_>, orientation_black: jboolean,
            moves: JObjectArray<'_>, categories: JIntArray<'_>,
            mask_only_move: JString<'_>, replace_empty: jboolean
        ) -> jfloatArray {
            let Some(fen) = read_string(&mut env, &fen) else { return std::ptr::null_mut(); };
            let length = env.get_array_length(&moves).unwrap_or(-1);
            if length < 0 || length > 24 || env.get_array_length(&categories).unwrap_or(-1) != length {
                return std::ptr::null_mut();
            }
            let mut category_values = vec![0i32; length as usize];
            if env.get_int_array_region(&categories, 0, &mut category_values).is_err() ||
                category_values.iter().any(|value| !(0..=3).contains(value)) {
                return std::ptr::null_mut();
            }
            let mut parsed = Vec::with_capacity(length as usize + 1);
            for index in 0..length {
                let object = match env.get_object_array_element(&moves, index) { Ok(v) => v, Err(_) => continue };
                let item = JString::from(object);
                let Some(text) = read_string(&mut env, &item) else { continue; };
                if !(4..=5).contains(&text.len()) { continue; }
                let Some(from) = parse_square(&text[0..2]) else { continue; };
                let Some(to) = parse_square(&text[2..4]) else { continue; };
                parsed.push(Arrow {
                    from: from as u8, to: to as u8,
                    category: category_values[index as usize] as u8,
                    promotion: if text.len() >= 5 { text.as_bytes()[4] } else { 0 }
                });
            }
            if let Some(text) = read_string(&mut env, &mask_only_move)
                .filter(|value| (4..=5).contains(&value.len())) {
                if let (Some(from), Some(to)) = (parse_square(&text[0..2]), parse_square(&text[2..4])) {
                    parsed.push(Arrow {
                        from: from as u8, to: to as u8,
                        // The displayed quality arrow has a soft outer glow; request the
                        // matching wider Rust mask without treating it as a candidate category.
                        category: 0,
                        promotion: 2
                    });
                }
            }
            if parsed.len() > 24 { return std::ptr::null_mut(); }
            let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
            let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
            let current = &pipeline.state.snapshot;
            if current.board_generation != board_generation as u64 ||
                current.position.as_ref().map(Position::fen).as_deref() != Some(fen.as_str()) {
                return std::ptr::null_mut();
            }
            let snapshot = pipeline.arrows.publish_with_clear(
                board_generation as u64, &fen, orientation_black == JNI_TRUE,
                &parsed, replace_empty == JNI_TRUE
            );
            let coordinates = snapshot.map(|s| s.coordinates).unwrap_or_default();
            let out = match env.new_float_array(coordinates.len() as i32) { Ok(a) => a, Err(_) => return std::ptr::null_mut() };
            if env.set_float_array_region(&out, 0, &coordinates).is_err() { return std::ptr::null_mut(); }
            out.into_raw()
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeNextCaptureIntervalMs(
            _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            modal_occluded: jboolean, scroll_relocating: jboolean
        ) -> jint {
            let Some(s) = session(session_id) else { return 165; };
            let Ok(pipeline) = s.lock() else { return 165; };
            let state = &pipeline.state.snapshot;
            let force_sync = pipeline.scheduler.force_sync || state.sync_pending;
            if pipeline.duck_idler.mode() != DuckIdlerMode::Active && !force_sync { return 1_000; }
            pipeline.scheduler.capture_interval_ms(
                force_sync,
                state.position.is_some(),
                state.disputed_since_ms > 0,
                modal_occluded == JNI_TRUE,
                scroll_relocating == JNI_TRUE,
            ).min(i32::MAX as u64) as jint
        }
        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeDiagnostics(
            env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
        ) -> jstring {
            let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
            let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
            let state = &pipeline.state.snapshot;
            let text = format!(
                "captureGen={} boardGen={} latestFrame={} acceptedFrame={} scans={} rejected={} skipped={} {} disputedAgeMs={} syncPending={} duckIdler={}",
                state.capture_generation, state.board_generation, state.latest_frame_sequence,
                state.last_accepted_frame_sequence, state.recognition_frames, state.rejected_frames,
                pipeline.frame_gate.skipped_frames, pipeline.duck_fusion.diagnostics(),
                pipeline.watchdog.unresolved_age_ms(state.latest_timestamp_ms),
                state.sync_pending, pipeline.duck_idler.mode().as_wire()
            );
            env.new_string(text).map_or(std::ptr::null_mut(), |v| v.into_raw())
        }
        

        
        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeClassifyEngineLines(
            mut env: JNIEnv<'_>, _class: JClass<'_>, fen: JString<'_>,
            lines_json: JString<'_>, max_suggestions: jint
        ) -> jstring {
            let (Some(fen), Some(lines_json)) = (
                read_string(&mut env, &fen), read_string(&mut env, &lines_json)
            ) else { return std::ptr::null_mut(); };
            if fen.len() > 256 || lines_json.len() > 65_536 { return std::ptr::null_mut(); }
            let Some(result) = quality::classify_engine_lines_json(
                &fen, &lines_json, max_suggestions.clamp(1, 6) as usize
            ) else { return std::ptr::null_mut(); };
            env.new_string(result).map_or(std::ptr::null_mut(), |value| value.into_raw())
        }

        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeSubmitPlayedMoveQuality(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong, generation: jlong,
            fen_before: JString<'_>, move_uci: JString<'_>, fen_after: JString<'_>,
            before_type: JString<'_>, before_value: jint,
            after_type: JString<'_>, after_value: jint, brilliant_hint: jboolean
        ) -> jboolean {
            if session_id <= 0 || generation <= 0 { return JNI_FALSE; }
            let (Some(fen_before), Some(move_uci), Some(fen_after), Some(before_type), Some(after_type)) = (
                read_string(&mut env, &fen_before), read_string(&mut env, &move_uci),
                read_string(&mut env, &fen_after), read_string(&mut env, &before_type),
                read_string(&mut env, &after_type)
            ) else { return JNI_FALSE; };
            if fen_before.len() > 256 || fen_after.len() > 256 || move_uci.len() > 5 {
                return JNI_FALSE;
            }
            if super::move_quality_worker::worker().submit(
                session_id, generation as u64, fen_before, move_uci, fen_after,
                before_type, before_value, after_type, after_value, brilliant_hint == JNI_TRUE
            ) { JNI_TRUE } else { JNI_FALSE }
        }

        #[no_mangle]
        pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativePollPlayedMoveQuality(
            mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
            generation: jlong, fen: JString<'_>
        ) -> jstring {
            if session_id <= 0 || generation <= 0 { return std::ptr::null_mut(); }
            let Some(fen) = read_string(&mut env, &fen) else { return std::ptr::null_mut(); };
            let Some(result) = super::move_quality_worker::worker().poll(
                session_id, generation as u64, &fen
            ) else { return std::ptr::null_mut(); };
            env.new_string(result).map_or(std::ptr::null_mut(), |value| value.into_raw())
        }

    }

    pub mod position {
        #[derive(Clone, Debug, PartialEq, Eq)]
        pub struct Position {
            pub board: [u8; 64], // a1..h8
            pub white_to_move: bool,
            pub castling: i32,
            pub ep_square: i32,
            pub halfmove: i32,
            pub fullmove: i32,
        }
        
        impl Position {
            pub fn parse(fen: &str) -> Option<Self> {
                let mut parts = fen.split_whitespace();
                let placement = parts.next()?;
                let active = parts.next().unwrap_or("w");
                let castling = parts.next().unwrap_or("-");
                let ep = parts.next().unwrap_or("-");
                let halfmove = parts.next().unwrap_or("0").parse::<i32>().ok()?;
                let fullmove = parts.next().unwrap_or("1").parse::<i32>().ok()?;
                let mut board = [b'.'; 64];
                let rows: Vec<&str> = placement.split('/').collect();
                if rows.len() != 8 { return None; }
                for (fen_row, row) in rows.iter().enumerate() {
                    let mut file = 0usize;
                    for token in row.bytes() {
                        if token.is_ascii_digit() {
                            file = file.checked_add((token - b'0') as usize)?;
                        } else if b"PNBRQKpnbrqk".contains(&token) {
                            if file >= 8 { return None; }
                            let rank = 7 - fen_row;
                            board[rank * 8 + file] = token;
                            file += 1;
                        } else { return None; }
                    }
                    if file != 8 { return None; }
                }
                let mut rights = 0;
                if castling.contains('K') { rights |= 1; }
                if castling.contains('Q') { rights |= 2; }
                if castling.contains('k') { rights |= 4; }
                if castling.contains('q') { rights |= 8; }
                let ep_square = parse_square(ep).unwrap_or(-1);
                let position = Self {
                    board, white_to_move: active == "w", castling: rights, ep_square,
                    halfmove: halfmove.clamp(0, 1000), fullmove: fullmove.clamp(1, 10000)
                };
                if !position.is_sane() { return None; }
                Some(position)
            }
        
            pub fn from_board(board: [u8; 64], white_to_move: bool) -> Option<Self> {
                let mut castling = 0;
                if board[4] == b'K' && board[7] == b'R' { castling |= 1; }
                if board[4] == b'K' && board[0] == b'R' { castling |= 2; }
                if board[60] == b'k' && board[63] == b'r' { castling |= 4; }
                if board[60] == b'k' && board[56] == b'r' { castling |= 8; }
                let p = Self { board, white_to_move, castling, ep_square: -1, halfmove: 0, fullmove: 1 };
                p.is_sane().then_some(p)
            }
        
            /// Recovery constructor used only after repeated high-confidence Force Sync frames.
            /// Unknown castling/en-passant history is cleared conservatively rather than inferred
            /// from piece placement, which could incorrectly restore castling rights.
            pub fn from_recovered_board(board: [u8; 64], white_to_move: bool) -> Option<Self> {
                let p = Self {
                    board,
                    white_to_move,
                    castling: 0,
                    ep_square: -1,
                    halfmove: 0,
                    fullmove: 1,
                };
                p.is_sane().then_some(p)
            }
        
            pub fn is_sane(&self) -> bool {
                if !self.board.iter().all(|p| b".PNBRQKpnbrqk".contains(p)) { return false; }
                if self.board.iter().filter(|p| **p == b'K').count() != 1 ||
                    self.board.iter().filter(|p| **p == b'k').count() != 1 { return false; }
                let pawns_w = self.board.iter().filter(|p| **p == b'P').count();
                let pawns_b = self.board.iter().filter(|p| **p == b'p').count();
                if pawns_w > 8 || pawns_b > 8 { return false; }
                if self.board[..8].iter().chain(self.board[56..].iter()).any(|p| *p == b'P' || *p == b'p') {
                    return false;
                }
                true
            }
        
            pub fn placement(&self) -> String {
                let mut out = String::with_capacity(72);
                for fen_row in (0..8).rev() {
                    if fen_row != 7 { out.push('/'); }
                    let mut empty = 0;
                    for file in 0..8 {
                        let piece = self.board[fen_row * 8 + file];
                        if piece == b'.' { empty += 1; }
                        else {
                            if empty > 0 { out.push(char::from(b'0' + empty as u8)); empty = 0; }
                            out.push(piece as char);
                        }
                    }
                    if empty > 0 { out.push(char::from(b'0' + empty as u8)); }
                }
                out
            }
        
            pub fn fen(&self) -> String {
                let mut castle = String::new();
                if self.castling & 1 != 0 { castle.push('K'); }
                if self.castling & 2 != 0 { castle.push('Q'); }
                if self.castling & 4 != 0 { castle.push('k'); }
                if self.castling & 8 != 0 { castle.push('q'); }
                if castle.is_empty() { castle.push('-'); }
                let ep = square_name(self.ep_square).unwrap_or_else(|| "-".to_owned());
                format!("{} {} {} {} {} {}", self.placement(),
                    if self.white_to_move { "w" } else { "b" },
                    castle, ep, self.halfmove, self.fullmove)
            }
        
            pub fn legal_uci(&self) -> Vec<String> {
                crate::legal_moves(&self.board, self.white_to_move, self.castling, self.ep_square)
                    .into_iter().map(|m| move_uci(m.0, m.1, m.2)).collect()
            }
        
            pub fn apply_uci(&self, uci: &str) -> Option<Self> {
                if uci.len() != 4 && uci.len() != 5 { return None; }
                let from = parse_square(&uci[0..2])?;
                let to = parse_square(&uci[2..4])?;
                let promotion = if uci.len() == 5 {
                    let p = uci.as_bytes()[4].to_ascii_lowercase();
                    if !b"qrbn".contains(&p) { return None; }
                    p
                } else { 0 };
                if !crate::legal_moves(&self.board, self.white_to_move, self.castling, self.ep_square)
                    .iter().any(|m| m.0 == from as usize && m.1 == to as usize && m.2 == promotion) {
                    return None;
                }
                let (board, white_to_move, castling, ep_square, halfmove, fullmove) =
                    crate::apply_position_move(&self.board, self.white_to_move, self.castling,
                        self.ep_square, self.halfmove, self.fullmove,
                        from as usize, to as usize, promotion)?;
                Some(Self { board, white_to_move, castling, ep_square, halfmove, fullmove })
            }
        
            pub fn is_terminal(&self) -> bool {
                crate::legal_moves(&self.board, self.white_to_move, self.castling, self.ep_square).is_empty()
            }
        }
        
        pub fn parse_square(s: &str) -> Option<i32> {
            let b = s.as_bytes();
            if b.len() != 2 || !(b'a'..=b'h').contains(&b[0]) || !(b'1'..=b'8').contains(&b[1]) {
                return None;
            }
            Some(((b[1] - b'1') as i32) * 8 + (b[0] - b'a') as i32)
        }
        
        pub fn square_name(square: i32) -> Option<String> {
            if !(0..64).contains(&square) { return None; }
            let file = (b'a' + (square as usize % 8) as u8) as char;
            let rank = (b'1' + (square as usize / 8) as u8) as char;
            Some(format!("{file}{rank}"))
        }
        
        pub fn move_uci(from: usize, to: usize, promotion: u8) -> String {
            let mut out = format!("{}{}", square_name(from as i32).unwrap_or_default(),
                square_name(to as i32).unwrap_or_default());
            if promotion != 0 { out.push(promotion as char); }
            out
        }
        
        pub fn infer_side_to_move(board: &[u8; 64]) -> bool {
            let white_attacks = crate::attack_map(board, true);
            let black_attacks = crate::attack_map(board, false);
            let white_king = board.iter().position(|p| *p == b'K');
            let black_king = board.iter().position(|p| *p == b'k');
            let white_in_check = white_king.map(|sq| black_attacks & (1u64 << sq) != 0).unwrap_or(false);
            let black_in_check = black_king.map(|sq| white_attacks & (1u64 << sq) != 0).unwrap_or(false);
            if white_in_check && !black_in_check { true }
            else if black_in_check && !white_in_check { false }
            else { true }
        }
        
        pub fn format_path(path: &[(usize, usize, u8)]) -> Vec<String> {
            path.iter().map(|(from, to, promo)| move_uci(*from, *to, *promo)).collect()
        }
        
        #[cfg(test)]
        mod tests {
            use super::*;
            #[test] fn fen_roundtrip_start_position() {
                let fen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
                assert_eq!(Position::parse(fen).unwrap().fen(), fen);
            }
            #[test] fn coordinates_follow_a1_zero_convention() {
                assert_eq!(parse_square("a1"), Some(0));
                assert_eq!(parse_square("h8"), Some(63));
                assert_eq!(square_name(60).as_deref(), Some("e8"));
            }
        }
        
    }


    pub mod quality {
        use super::position::Position;
        use serde_json::{json, Value};
        use std::collections::HashSet;

        #[derive(Clone)]
        struct EngineLine {
            rank: usize,
            movement: String,
            san: String,
            score_type: Option<String>,
            score_value: Option<i64>,
            depth: i32,
            pv: Vec<String>,
        }

        fn score_for_side_to_move(position: &Position, line: &EngineLine) -> Option<i64> {
            let value = line.score_value?;
            let sign = if position.white_to_move { 1i64 } else { -1i64 };
            if line.score_type.as_deref() == Some("MATE") {
                let mate = value.clamp(-1_000, 1_000) * sign;
                Some(match mate.cmp(&0) {
                    std::cmp::Ordering::Greater => 100_000 - (mate.abs() * 100).min(9_000),
                    std::cmp::Ordering::Less => -100_000 + (mate.abs() * 100).min(9_000),
                    std::cmp::Ordering::Equal => 0,
                })
            } else if line.score_type.as_deref() == Some("CP") {
                Some(value.clamp(-100_000, 100_000) * sign)
            } else {
                None
            }
        }

        fn piece_value(piece: u8) -> i32 {
            match piece.to_ascii_lowercase() {
                b'p' => 1, b'n' | b'b' => 3, b'r' => 5, b'q' => 9, b'k' => 20, _ => 0
            }
        }

        fn move_is_capture(position: &Position, from: usize, to: usize) -> bool {
            position.board.get(to).copied().unwrap_or(b'.') != b'.' ||
                (position.board.get(from).copied().unwrap_or(b'.').to_ascii_lowercase() == b'p' &&
                 to as i32 == position.ep_square)
        }

        fn move_is_promotion(position: &Position, from: usize, to: usize) -> bool {
            position.board.get(from).copied().unwrap_or(b'.').to_ascii_lowercase() == b'p' &&
                ((position.white_to_move && to / 8 == 7) || (!position.white_to_move && to / 8 == 0))
        }

        fn is_sacrifice(position: &Position, movement: &str) -> bool {
            let Some(after) = position.apply_uci(movement) else { return false; };
            let bytes = movement.as_bytes();
            if bytes.len() < 4 { return false; }
            let Some(from) = super::position::parse_square(&movement[0..2]).map(|v| v as usize) else { return false; };
            let Some(to) = super::position::parse_square(&movement[2..4]).map(|v| v as usize) else { return false; };
            let moving_piece = position.board[from];
            let kind = moving_piece.to_ascii_lowercase();
            if moving_piece == b'.' { return false; }
            let mover_white = position.white_to_move;
            let captured_value = if position.board[to] != b'.' {
                piece_value(position.board[to])
            } else if kind == b'p' && to as i32 == position.ep_square {
                1
            } else { 0 };
            let moved_value = piece_value(moving_piece);

            let replies = crate::legal_moves(&after.board, after.white_to_move, after.castling, after.ep_square);
            if replies.is_empty() && crate::in_check_board(&after.board, after.white_to_move) {
                return false;
            }
            let own_attacks = crate::attack_map(&after.board, mover_white);
            let direct_candidate = kind != b'p' && kind != b'k' && moved_value >= 3 &&
                (moved_value - captured_value >= 2 || captured_value == 0);
            if direct_candidate {
                for (reply_from, reply_to, _) in &replies {
                    if *reply_to != to || !move_is_capture(&after, *reply_from, *reply_to) { continue; }
                    let attacker_value = piece_value(after.board[*reply_from]);
                    let is_defended = own_attacks & (1u64 << to) != 0;
                    if !is_defended ||
                        (attacker_value < moved_value && moved_value - captured_value - attacker_value >= -1) {
                        return true;
                    }
                }
            }

            for square in 0..64 {
                let victim = after.board[square];
                if victim == b'.' || victim.is_ascii_uppercase() != mover_white ||
                    square == to || victim.to_ascii_lowercase() == b'k' {
                    continue;
                }
                let victim_value = piece_value(victim);
                if victim_value < 3 || captured_value >= victim_value - 1 { continue; }
                let attacked_by_cheaper_or_hanging = replies.iter().any(|(reply_from, reply_to, _)| {
                    if *reply_to != square || !move_is_capture(&after, *reply_from, *reply_to) {
                        return false;
                    }
                    if own_attacks & (1u64 << square) == 0 { return true; }
                    let attacker_value = piece_value(after.board[*reply_from]);
                    attacker_value <= victim_value - 2
                });
                if !attacked_by_cheaper_or_hanging { continue; }

                let saved_before = position.legal_uci().iter().any(|alternative| {
                    if alternative == movement { return false; }
                    let Some(alternative_after) = position.apply_uci(alternative) else { return false; };
                    let responses = crate::legal_moves(
                        &alternative_after.board, alternative_after.white_to_move,
                        alternative_after.castling, alternative_after.ep_square
                    );
                    !responses.iter().any(|(reply_from, reply_to, _)| {
                        *reply_to == square && move_is_capture(&alternative_after, *reply_from, *reply_to)
                    })
                });
                if saved_before { return true; }
            }
            false
        }

        fn is_forcing_line(position: &Position, pv: &[String]) -> bool {
            let mut current = position.clone();
            let mut forcing = 0usize;
            for movement in pv.iter().take(5) {
                let bytes = movement.as_bytes();
                if bytes.len() < 4 { break; }
                let (Some(from), Some(to)) = (
                    super::position::parse_square(&movement[0..2]).map(|v| v as usize),
                    super::position::parse_square(&movement[2..4]).map(|v| v as usize)
                ) else { break; };
                let capture = move_is_capture(&current, from, to);
                let promotion = movement.len() == 5 || move_is_promotion(&current, from, to);
                let Some(next) = current.apply_uci(movement) else { break; };
                if capture || promotion || crate::in_check_board(&next.board, next.white_to_move) {
                    forcing += 1;
                }
                current = next;
            }
            forcing >= 2
        }

        fn classify_best_line(position: &Position, lines: &[EngineLine]) -> Option<String> {
            if lines.len() < 2 || lines[0].movement.is_empty() { return None; }
            if lines[0].depth.min(lines[1].depth) < 12 { return None; }
            let top_score = score_for_side_to_move(position, &lines[0])?;
            if !is_sacrifice(position, &lines[0].movement) { return None; }

            let best_non_sacrifice = lines.iter().skip(1)
                .filter(|line| !line.movement.is_empty() && line.score_value.is_some() &&
                    !is_sacrifice(position, &line.movement))
                .filter_map(|line| score_for_side_to_move(position, line).map(|score| (line, score)))
                .max_by_key(|(_, score)| *score);
            let compare_score = best_non_sacrifice
                .map(|(_, score)| score)
                .or_else(|| score_for_side_to_move(position, &lines[1]))?;
            if top_score >= 90_000 && compare_score < 90_000 {
                return Some("Forced mate after a precise sacrifice".to_owned());
            }
            if top_score >= -15 && compare_score < 400 {
                if top_score >= 80 && (top_score - compare_score >= 60 || compare_score <= 30) {
                    return Some("Precise sacrifice creates a decisive advantage".to_owned());
                }
                if top_score >= -15 && compare_score <= -150 {
                    return Some("Precise sacrifice saves a difficult position".to_owned());
                }
            }
            if top_score >= 400 && top_score - compare_score >= 220 {
                return Some("Precise sacrifice creates a winning advantage".to_owned());
            }
            None
        }

        fn parse_engine_lines(value: &Value) -> Option<Vec<EngineLine>> {
            let input = value.as_array()?;
            if input.is_empty() || input.len() > 24 { return None; }
            let mut lines = Vec::with_capacity(input.len());
            for (index, item) in input.iter().enumerate() {
                let movement = item.get("move")?.as_str()?.to_owned();
                let san = item.get("san").and_then(Value::as_str).unwrap_or("").to_owned();
                let score_type = item.get("score_type").and_then(Value::as_str).map(str::to_owned);
                let score_value = item.get("score_value").and_then(Value::as_i64);
                let depth = item.get("depth").and_then(Value::as_i64).unwrap_or(0).clamp(0, 256) as i32;
                let rank = item.get("rank").and_then(Value::as_u64).unwrap_or(index as u64 + 1) as usize;
                let pv = item.get("pv").and_then(Value::as_array).map(|array| {
                    array.iter().filter_map(Value::as_str).take(64).map(str::to_owned).collect()
                }).unwrap_or_default();
                if movement.len() < 4 || movement.len() > 5 { continue; }
                lines.push(EngineLine { rank, movement, san, score_type, score_value, depth, pv });
            }
            if lines.is_empty() { return None; }
            lines.sort_by_key(|line| line.rank);
            Some(lines)
        }

        pub fn classify_engine_lines_json(fen: &str, lines_json: &str, max_suggestions: usize) -> Option<String> {
            let position = Position::parse(fen)?;
            let value: Value = serde_json::from_str(lines_json).ok()?;
            let mut lines = parse_engine_lines(&value)?;
            lines.retain(|line| position.apply_uci(&line.movement).is_some());
            if lines.is_empty() { return None; }

            let best_score = score_for_side_to_move(&position, &lines[0]);
            let best_brilliant_reason = classify_best_line(&position, &lines);
            let mut used = HashSet::new();
            let mut suggestions = Vec::with_capacity(max_suggestions.min(6));
            let mut brilliant_found = best_brilliant_reason.is_some();

            for (index, line) in lines.iter().enumerate() {
                if suggestions.len() >= max_suggestions.min(6) { break; }
                if !used.insert(line.movement.clone()) { continue; }
                let score = score_for_side_to_move(&position, line);
                let Some(best) = best_score else { continue; };
                let Some(score) = score else { continue; };
                let loss = if index == 0 { 0 } else { best.saturating_sub(score).max(0).min(100_000) as i32 };

                // Candidate arrows show the requested legal MultiPV set even when an
                // alternative is materially worse; evaluation quality is metadata,
                // not a reason to silently hide otherwise valid candidate lines.
                let mut category = if index == 0 {
                    "best"
                } else {
                    match loss {
                        0..=20 => "excellent",
                        21..=50 => "good",
                        51..=100 => "inaccuracy",
                        101..=200 => "mistake",
                        _ => "blunder",
                    }
                };
                let mut reason: Option<String> = None;
                if index == 0 {
                    if let Some(message) = &best_brilliant_reason {
                        category = "brilliant";
                        reason = Some(message.clone());
                    }
                } else if !brilliant_found && loss <= 25 && score >= 100 && best < 600 &&
                    line.depth >= 14 && is_sacrifice(&position, &line.movement) &&
                    is_forcing_line(&position, &line.pv) {
                    category = "brilliant";
                    reason = Some("Forcing sacrifice remains close to the top engine line".to_owned());
                    brilliant_found = true;
                }

                suggestions.push(json!({
                    "move": line.movement,
                    "san": line.san,
                    "category": category,
                    "evaluation_type": line.score_type,
                    "evaluation_value": line.score_value,
                    "depth": line.depth,
                    "loss_cp": loss,
                    "reason": reason
                }));
            }
            Some(json!({ "suggestions": suggestions }).to_string())
        }

        fn score_from_white_view(score_type: &str, value: i32) -> Option<i64> {
            match score_type {
                "CP" => Some(value.clamp(-100_000, 100_000) as i64),
                "MATE" => {
                    let mate = (value as i64).clamp(-1_000, 1_000);
                    Some(match mate.cmp(&0) {
                        std::cmp::Ordering::Greater => 100_000 - (mate.abs() * 100).min(9_000),
                        std::cmp::Ordering::Less => -100_000 + (mate.abs() * 100).min(9_000),
                        std::cmp::Ordering::Equal => 0,
                    })
                }
                _ => None
            }
        }

        fn quality_label(category: &str) -> &'static str {
            match category {
                "brilliant" => "Brilliant",
                "best" => "Best",
                "excellent" => "Excellent",
                "good" => "Good",
                "inaccuracy" => "Inaccuracy",
                "mistake" => "Mistake",
                _ => "Blunder",
            }
        }

        pub fn classify_played_move_quality_json(
            fen_before: &str, movement: &str, fen_after: &str,
            before_type: &str, before_value: i32, after_type: &str, after_value: i32,
            brilliant_hint: bool
        ) -> Option<String> {
            let before = Position::parse(fen_before)?;
            let observed_after = Position::parse(fen_after)?;
            let computed_after = before.apply_uci(movement)?;
            // Never attach a grade to a move unless it legally produces the recognized position.
            if computed_after != observed_after { return None; }
            let before_score = score_from_white_view(before_type, before_value)?;
            let after_score = score_from_white_view(after_type, after_value)?;
            let sign = if before.white_to_move { 1i64 } else { -1i64 };
            let loss = before_score.saturating_mul(sign)
                .saturating_sub(after_score.saturating_mul(sign)).max(0);
            // With MultiPV 1 (Maximum/Ultra), an engine-supported sacrifice that
            // preserves the evaluation can still be identified as Brilliant without
            // requiring a second candidate line.
            let brilliant_sacrifice = loss <= 25 && is_sacrifice(&before, movement);
            let category = if brilliant_hint || brilliant_sacrifice {
                "brilliant"
            } else {
                match loss {
                    0..=5 => "best",
                    6..=20 => "excellent",
                    21..=50 => "good",
                    51..=100 => "inaccuracy",
                    101..=200 => "mistake",
                    _ => "blunder",
                }
            };
            let label = quality_label(category);
            let loss_cp = loss.min(i32::MAX as i64) as i32;
            Some(json!({
                "move": movement,
                "category": category,
                "label": label,
                "loss_cp": loss_cp
            }).to_string())
        }

        #[cfg(test)]
        mod tests {
            use super::*;

            const START: &str = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
            const AFTER_E4: &str = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1";

            #[test]
            fn played_move_grade_is_checked_against_the_observed_position() {
                let result = classify_played_move_quality_json(
                    START, "e2e4", AFTER_E4, "CP", 50, "CP", 30, false
                ).unwrap();
                let parsed: Value = serde_json::from_str(&result).unwrap();
                assert_eq!(parsed["category"], "excellent");
                assert_eq!(parsed["loss_cp"], 20);
                assert!(classify_played_move_quality_json(
                    START, "e2e4", START, "CP", 50, "CP", 30, false
                ).is_none());
            }

            #[test]
            fn played_move_grade_uses_the_moving_side_perspective_for_black() {
                let before = Position::parse(AFTER_E4).unwrap();
                let after = before.apply_uci("e7e5").unwrap();
                let result = classify_played_move_quality_json(
                    AFTER_E4, "e7e5", &after.fen(), "CP", 10, "CP", 30, false
                ).unwrap();
                let parsed: Value = serde_json::from_str(&result).unwrap();
                assert_eq!(parsed["category"], "excellent");
                assert_eq!(parsed["loss_cp"], 20);
            }

            #[test]
            fn played_move_grades_cover_best_through_blunder_thresholds() {
                let cases = [
                    (5, "best"),
                    (6, "excellent"),
                    (20, "excellent"),
                    (21, "good"),
                    (50, "good"),
                    (51, "inaccuracy"),
                    (100, "inaccuracy"),
                    (101, "mistake"),
                    (200, "mistake"),
                    (201, "blunder"),
                    (600, "blunder"),
                ];
                for (loss, expected) in cases {
                    let result = classify_played_move_quality_json(
                        START, "e2e4", AFTER_E4, "CP", 100, "CP", 100-loss,
                        false
                    ).unwrap();
                    let parsed: Value = serde_json::from_str(&result).unwrap();
                    assert_eq!(parsed["category"], expected, "loss={loss}");
                    assert_eq!(parsed["loss_cp"], loss);
                }
            }

            #[test]
            fn brilliant_hint_keeps_brilliant_label_even_with_a_declining_eval() {
                let result = classify_played_move_quality_json(
                    START, "e2e4", AFTER_E4, "CP", 100, "CP", -150, true
                ).unwrap();
                let parsed: Value = serde_json::from_str(&result).unwrap();
                assert_eq!(parsed["category"], "brilliant");
                assert_eq!(parsed["label"], "Brilliant");
            }

            #[test]
            fn candidate_lines_keep_best_green_candidate_first_and_alternatives() {
                let lines = json!([
                    {"rank":1,"move":"e2e4","san":"e4","score_type":"CP","score_value":30,"depth":16,"pv":["e2e4","e7e5"]},
                    {"rank":2,"move":"d2d4","san":"d4","score_type":"CP","score_value":20,"depth":16,"pv":["d2d4","d7d5"]},
                    {"rank":3,"move":"g1f3","san":"Nf3","score_type":"CP","score_value":-10,"depth":16,"pv":["g1f3","d7d5"]}
                ]).to_string();
                let result = classify_engine_lines_json(START, &lines, 6).unwrap();
                let parsed: Value = serde_json::from_str(&result).unwrap();
                let items = parsed["suggestions"].as_array().unwrap();
                assert_eq!(items[0]["category"], "best");
                assert_eq!(items[1]["category"], "excellent");
                assert_eq!(items[2]["category"], "good");
            }

            #[test]
            fn all_requested_legal_multipv_lines_survive_large_evaluation_gaps() {
                let lines = json!([
                    {"rank":1,"move":"e2e4","san":"e4","score_type":"CP","score_value":30,"depth":16,"pv":["e2e4"]},
                    {"rank":2,"move":"d2d4","san":"d4","score_type":"CP","score_value":-260,"depth":16,"pv":["d2d4"]},
                    {"rank":3,"move":"g1f3","san":"Nf3","score_type":"CP","score_value":-430,"depth":16,"pv":["g1f3"]},
                    {"rank":4,"move":"c2c4","san":"c4","score_type":"CP","score_value":-610,"depth":16,"pv":["c2c4"]},
                    {"rank":5,"move":"b1c3","san":"Nc3","score_type":"CP","score_value":-840,"depth":16,"pv":["b1c3"]},
                    {"rank":6,"move":"f2f4","san":"f4","score_type":"CP","score_value":-1200,"depth":16,"pv":["f2f4"]}
                ]).to_string();
                let parsed: Value = serde_json::from_str(
                    &classify_engine_lines_json(START, &lines, 6).unwrap()
                ).unwrap();
                assert_eq!(parsed["suggestions"].as_array().unwrap().len(), 6);
                assert_eq!(parsed["suggestions"][0]["category"], "best");
                assert_eq!(parsed["suggestions"][5]["category"], "blunder");
            }

            #[test]
            fn brilliant_classifier_keeps_depth_and_sacrifice_requirements() {
                let fen = "r1bq1rk1/pppn1ppp/4pn2/3p4/2PP4/2NBPN2/PP3PPP/R1BQ1RK1 w - - 0 8";
                assert!(is_sacrifice(&Position::parse(fen).unwrap(), "d3h7"));
                let shallow = json!([
                    {"rank":1,"move":"d3h7","san":"Bxh7+","score_type":"CP","score_value":260,"depth":8,"pv":["d3h7","g8h7"]},
                    {"rank":2,"move":"c3b5","san":"Nb5","score_type":"CP","score_value":30,"depth":8,"pv":["c3b5"]}
                ]).to_string();
                let deep = json!([
                    {"rank":1,"move":"d3h7","san":"Bxh7+","score_type":"CP","score_value":260,"depth":14,"pv":["d3h7","g8h7"]},
                    {"rank":2,"move":"c3b5","san":"Nb5","score_type":"CP","score_value":30,"depth":14,"pv":["c3b5"]}
                ]).to_string();
                let position = Position::parse(fen).unwrap();
                let deep_value: Value = serde_json::from_str(&deep).unwrap();
                let deep_lines = parse_engine_lines(&deep_value).unwrap();
                assert_eq!(deep_lines.len(), 2);
                assert_eq!(score_for_side_to_move(&position, &deep_lines[0]), Some(260));
                assert_eq!(score_for_side_to_move(&position, &deep_lines[1]), Some(30));
                assert!(!is_sacrifice(&position, "c3b5"));
                assert!(classify_best_line(&position, &deep_lines).is_some());
                assert_eq!(serde_json::from_str::<Value>(&classify_engine_lines_json(fen, &shallow, 6).unwrap()).unwrap()["suggestions"][0]["category"], "best");
                assert_eq!(serde_json::from_str::<Value>(&classify_engine_lines_json(fen, &deep, 6).unwrap()).unwrap()["suggestions"][0]["category"], "brilliant");
            }
        }
    }

    pub mod move_quality_worker {
        use super::quality;
        use std::sync::{Arc, Condvar, Mutex, OnceLock};

        #[derive(Clone, Debug, PartialEq, Eq)]
        struct PositionKey {
            session_id: i64,
            generation: u64,
            fen: String,
        }

        #[derive(Clone, Debug)]
        struct Request {
            key: PositionKey,
            fen_before: String,
            movement: String,
            before_type: String,
            before_value: i32,
            after_type: String,
            after_value: i32,
            brilliant_hint: bool,
        }

        #[derive(Clone, Debug)]
        struct Job {
            token: u64,
            request: Request,
        }

        #[derive(Clone, Debug)]
        struct Completed {
            key: PositionKey,
            json: String,
        }

        #[derive(Default)]
        struct QueueState {
            current: Option<PositionKey>,
            pending: Option<Job>,
            completed: Option<Completed>,
            next_token: u64,
            latest_token: u64,
            submitted: u64,
            replaced: u64,
            discarded: u64,
            processed: u64,
            rejected: u64,
            running: bool,
        }

        impl QueueState {
            fn advance_token(&mut self) -> u64 {
                self.next_token = self.next_token.wrapping_add(1).max(1);
                self.latest_token = self.next_token;
                self.latest_token
            }

            fn set_position(&mut self, key: PositionKey, preserve_previous_work: bool) {
                if self.current.as_ref() == Some(&key) { return; }
                let same_session = self.current.as_ref()
                    .is_some_and(|previous| previous.session_id == key.session_id);
                self.current = Some(key);
                // A single opponent reply preserves the preceding player's grade only
                // within the same live session. New sessions always invalidate old work.
                if !preserve_previous_work || !same_session {
                    self.advance_token();
                    if self.pending.take().is_some() { self.discarded = self.discarded.saturating_add(1); }
                    if self.completed.take().is_some() { self.discarded = self.discarded.saturating_add(1); }
                }
            }

            fn submit(&mut self, request: Request) -> bool {
                if !self.running || self.current.as_ref() != Some(&request.key) ||
                    request.key.generation == 0 || request.movement.len() < 4 {
                    return false;
                }
                let token = self.advance_token();
                if self.pending.take().is_some() { self.replaced = self.replaced.saturating_add(1); }
                if self.completed.take().is_some() { self.replaced = self.replaced.saturating_add(1); }
                self.submitted = self.submitted.saturating_add(1);
                self.pending = Some(Job { token, request });
                true
            }

            fn complete(&mut self, job: Job, result: Option<String>) {
                let still_current = self.latest_token == job.token;
                if !still_current {
                    self.discarded = self.discarded.saturating_add(1);
                    return;
                }
                match result {
                    Some(json) => {
                        self.processed = self.processed.saturating_add(1);
                        self.completed = Some(Completed { key: job.request.key, json });
                    }
                    None => {
                        self.rejected = self.rejected.saturating_add(1);
                    }
                }
            }

            fn poll(&mut self, key: &PositionKey) -> Option<String> {
                let completed = self.completed.take()?;
                if completed.key == *key { Some(completed.json) } else {
                    self.discarded = self.discarded.saturating_add(1);
                    None
                }
            }
        }

        struct Shared {
            state: Mutex<QueueState>,
            wake: Condvar,
        }

        pub struct Worker {
            shared: Arc<Shared>,
        }

        impl Worker {
            fn new() -> Self {
                let shared = Arc::new(Shared {
                    state: Mutex::new(QueueState { running: true, ..QueueState::default() }),
                    wake: Condvar::new(),
                });
                let background = Arc::clone(&shared);
                if std::thread::Builder::new()
                    .name("duckchess-move-quality".to_owned())
                    .spawn(move || loop {
                        let job = {
                            let mut state = background.state.lock()
                                .unwrap_or_else(|poisoned| poisoned.into_inner());
                            while state.pending.is_none() && state.running {
                                state = background.wake.wait(state)
                                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                            }
                            if !state.running { break; }
                            state.pending.take()
                        };
                        let Some(job) = job else { continue; };
                        let request = &job.request;
                        let result = quality::classify_played_move_quality_json(
                            &request.fen_before,
                            &request.movement,
                            &request.key.fen,
                            &request.before_type,
                            request.before_value,
                            &request.after_type,
                            request.after_value,
                            request.brilliant_hint,
                        );
                        let mut state = background.state.lock()
                            .unwrap_or_else(|poisoned| poisoned.into_inner());
                        state.complete(job, result);
                    })
                    .is_err()
                {
                    shared.state.lock()
                        .unwrap_or_else(|poisoned| poisoned.into_inner())
                        .running = false;
                }
                Self { shared }
            }

            pub fn set_current_position(
                &self, session_id: i64, generation: u64, fen: String, preserve_previous_work: bool
            ) {
                if session_id <= 0 || generation == 0 || fen.is_empty() { return; }
                let key = PositionKey { session_id, generation, fen };
                let mut state = self.shared.state.lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                state.set_position(key, preserve_previous_work);
            }

            pub fn invalidate_session(&self, session_id: i64) {
                let mut state = self.shared.state.lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if state.current.as_ref().is_some_and(|key| key.session_id == session_id) {
                    state.current = None;
                    state.advance_token();
                    if state.pending.take().is_some() { state.discarded = state.discarded.saturating_add(1); }
                    if state.completed.take().is_some() { state.discarded = state.discarded.saturating_add(1); }
                }
            }

            #[allow(clippy::too_many_arguments)]
            pub fn submit(
                &self, session_id: i64, generation: u64, fen_before: String, movement: String,
                fen_after: String, before_type: String, before_value: i32,
                after_type: String, after_value: i32, brilliant_hint: bool
            ) -> bool {
                if session_id <= 0 || generation == 0 || fen_before.is_empty() ||
                    fen_after.is_empty() || movement.len() < 4 || movement.len() > 5 {
                    return false;
                }
                let request = Request {
                    key: PositionKey { session_id, generation, fen: fen_after },
                    fen_before, movement, before_type, before_value,
                    after_type, after_value, brilliant_hint,
                };
                let mut state = self.shared.state.lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                let accepted = state.submit(request);
                if accepted { self.shared.wake.notify_one(); }
                accepted
            }

            pub fn poll(&self, session_id: i64, generation: u64, fen: &str) -> Option<String> {
                if session_id <= 0 || generation == 0 || fen.is_empty() { return None; }
                let key = PositionKey { session_id, generation, fen: fen.to_owned() };
                self.shared.state.lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .poll(&key)
            }

            pub fn diagnostics(&self) -> String {
                let state = self.shared.state.lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                format!(
                    "qualitySubmitted={} qualityReplaced={} qualityProcessed={} qualityDiscarded={} qualityRejected={} qualityPending={} qualityReady={}",
                    state.submitted, state.replaced, state.processed, state.discarded,
                    state.rejected, state.pending.is_some() as u8, state.completed.is_some() as u8
                )
            }
        }

        static WORKER: OnceLock<Worker> = OnceLock::new();

        pub fn worker() -> &'static Worker {
            WORKER.get_or_init(Worker::new)
        }

        #[cfg(test)]
        mod tests {
            use super::*;

            fn request(key: PositionKey, movement: &str) -> Request {
                Request {
                    key,
                    fen_before: "before".to_owned(),
                    movement: movement.to_owned(),
                    before_type: "CP".to_owned(),
                    before_value: 20,
                    after_type: "CP".to_owned(),
                    after_value: 10,
                    brilliant_hint: false,
                }
            }

            #[test]
            fn newest_request_replaces_older_pending_job() {
                let key = PositionKey {
                    session_id: 1, generation: 4, fen: "after".to_owned()
                };
                let mut state = QueueState { running: true, ..QueueState::default() };
                state.set_position(key.clone(), false);
                assert!(state.submit(request(key.clone(), "e2e4")));
                assert!(state.submit(request(key.clone(), "d2d4")));
                assert_eq!(state.pending.as_ref().unwrap().request.movement, "d2d4");
                assert_eq!(state.replaced, 1);
            }

            #[test]
            fn result_from_superseded_job_is_discarded() {
                let key = PositionKey {
                    session_id: 1, generation: 4, fen: "after".to_owned()
                };
                let mut state = QueueState { running: true, ..QueueState::default() };
                state.set_position(key.clone(), false);
                state.submit(request(key.clone(), "e2e4"));
                let old = state.pending.take().unwrap();
                state.submit(request(key.clone(), "d2d4"));
                state.complete(old, Some("{\"move\":\"e2e4\"}".to_owned()));
                assert!(state.completed.is_none());
                assert_eq!(state.discarded, 1);
            }

            #[test]
            fn position_change_discards_pending_job_and_its_late_result() {
                let first = PositionKey {
                    session_id: 1, generation: 4, fen: "after".to_owned()
                };
                let second = PositionKey {
                    session_id: 1, generation: 5, fen: "reply".to_owned()
                };
                let mut state = QueueState { running: true, ..QueueState::default() };
                state.set_position(first.clone(), false);
                state.submit(request(first, "e2e4"));
                let old = state.pending.take().unwrap();
                state.set_position(second, false);
                state.complete(old, Some("{\"move\":\"e2e4\"}".to_owned()));
                assert!(state.completed.is_none());
                assert_eq!(state.discarded, 1);
            }

            #[test]
            fn new_position_discards_an_unread_completed_result() {
                let first = PositionKey {
                    session_id: 1, generation: 4, fen: "after".to_owned()
                };
                let second = PositionKey {
                    session_id: 1, generation: 5, fen: "reply".to_owned()
                };
                let mut state = QueueState { running: true, ..QueueState::default() };
                state.set_position(first.clone(), false);
                state.submit(request(first, "e2e4"));
                let job = state.pending.take().unwrap();
                state.complete(job, Some("{\"move\":\"e2e4\"}".to_owned()));
                assert!(state.completed.is_some());
                state.set_position(second, false);
                assert!(state.completed.is_none());
                assert_eq!(state.discarded, 1);
            }

            #[test]
            fn opponent_reply_preserves_pending_work_and_its_result() {
                let after_user_move = PositionKey {
                    session_id: 1, generation: 4, fen: "after-user-move".to_owned()
                };
                let after_opponent_reply = PositionKey {
                    session_id: 1, generation: 5, fen: "after-opponent-reply".to_owned()
                };
                let mut state = QueueState { running: true, ..QueueState::default() };
                state.set_position(after_user_move.clone(), false);
                assert!(state.submit(request(after_user_move.clone(), "e2e4")));
                let in_flight = state.pending.take().unwrap();

                state.set_position(after_opponent_reply, true);
                state.complete(in_flight, Some("{\"move\":\"e2e4\"}".to_owned()));

                assert_eq!(
                    state.poll(&after_user_move).as_deref(),
                    Some("{\"move\":\"e2e4\"}")
                );
                assert_eq!(state.discarded, 0);
            }

            #[test]
            fn newer_request_replaces_unread_completed_result() {
                let key = PositionKey {
                    session_id: 1, generation: 4, fen: "after".to_owned()
                };
                let mut state = QueueState { running: true, ..QueueState::default() };
                state.set_position(key.clone(), false);
                state.submit(request(key.clone(), "e2e4"));
                let job = state.pending.take().unwrap();
                state.complete(job, Some("{\"move\":\"e2e4\"}".to_owned()));
                assert!(state.completed.is_some());
                assert!(state.submit(request(key, "d2d4")));
                assert!(state.completed.is_none());
                assert_eq!(state.replaced, 1);
            }
        }
    }

    pub mod scheduler {
        #[derive(Default)]
        pub struct LiveScheduler {
            pub last_processed_sequence: u64,
            pub last_recognition_ms: u64,
            pub last_idle_probe_ms: u64,
            pub last_occlusion_probe_ms: u64,
            pub hud_quiet_until_ms: u64,
            pub board_occluded_since_ms: u64,
            pub force_sync: bool,
        }
        
        impl LiveScheduler {
            pub fn should_process(
                &self, sequence: u64, now_ms: u64, service_active: bool, screen_interactive: bool,
                deep_idle: bool, hud_dragging: bool, occlusion_probe_due: bool
            ) -> bool {
                if !service_active || sequence == 0 || sequence <= self.last_processed_sequence { return false; }
                if self.force_sync { return true; }
                if !screen_interactive || deep_idle || hud_dragging || now_ms < self.hud_quiet_until_ms {
                    return false;
                }
                if self.board_occluded_since_ms > 0 && !occlusion_probe_due { return false; }
                true
            }
        
            pub fn mark_processed(&mut self, sequence: u64, now_ms: u64) {
                // Completion order can differ from capture order when recognition calls
                // overlap. Never let an older completion rewind scheduler state or clear
                // a Force Sync requested for a newer frame.
                if sequence == 0 || sequence <= self.last_processed_sequence {
                    return;
                }
                self.last_processed_sequence = sequence;
                self.last_recognition_ms = self.last_recognition_ms.max(now_ms);
                self.force_sync = false;
            }
        
            pub fn request_force_sync(&mut self) { self.force_sync = true; }
        
            pub fn set_hud_drag(&mut self, dragging: bool, now_ms: u64) {
                if dragging { self.hud_quiet_until_ms = u64::MAX; }
                else { self.hud_quiet_until_ms = now_ms.saturating_add(450); }
            }
        
            pub fn capture_interval_ms(
                &self,
                force_sync: bool,
                has_board: bool,
                disputed: bool,
                modal_occluded: bool,
                scroll_relocating: bool,
            ) -> u64 {
                if force_sync { return 70; }
                if modal_occluded { return 750; }
                if disputed || scroll_relocating { return 90; }
                if has_board { return 165; }
                380
            }
        
            pub fn next_delay_ms(&self, now_ms: u64, has_board: bool) -> u64 {
                if self.force_sync { return 0; }
                if !has_board {
                    if self.last_idle_probe_ms == 0 { return 0; }
                    return 300u64.saturating_sub(now_ms.saturating_sub(self.last_idle_probe_ms)).clamp(80, 300);
                }
                20u64.saturating_sub(now_ms.saturating_sub(self.last_recognition_ms)).min(20)
            }
        }
        
        #[derive(Default)]
        pub struct ReconciliationWatchdog {
            unresolved_since_ms: u64,
            last_nudge_ms: u64,
        }
        
        impl ReconciliationWatchdog {
            pub fn note_unresolved(&mut self, now_ms: u64) -> (bool, bool) {
                if self.unresolved_since_ms == 0 { self.unresolved_since_ms = now_ms.max(1); }
                let nudge = self.last_nudge_ms == 0 || now_ms.saturating_sub(self.last_nudge_ms) >= 120;
                if nudge { self.last_nudge_ms = now_ms.max(1); }
                let escalate = now_ms.saturating_sub(self.unresolved_since_ms) >= 900;
                (nudge, escalate)
            }
            pub fn reset(&mut self) {
                self.unresolved_since_ms = 0;
                self.last_nudge_ms = 0;
            }
            pub fn unresolved_age_ms(&self, now_ms: u64) -> u64 {
                if self.unresolved_since_ms == 0 { 0 } else { now_ms.saturating_sub(self.unresolved_since_ms) }
            }
        }
        
        #[cfg(test)]
        mod tests {
            use super::*;
            #[test] fn force_sync_bypasses_hud_drag_and_idle_gates() {
                let mut s = LiveScheduler::default();
                s.request_force_sync();
                assert!(s.should_process(1, 100, true, true, true, true, false));
            }

            #[test]
            fn duplicate_force_sync_requests_remain_one_pending_request() {
                let mut s = LiveScheduler::default();
                s.request_force_sync();
                let pending_before_duplicate = s.force_sync;
                s.request_force_sync();
                assert!(pending_before_duplicate);
                assert!(s.force_sync);
                s.mark_processed(1, 100);
                assert!(!s.force_sync);
            }

            #[test]
            fn older_frame_completion_cannot_rewind_scheduler_or_clear_force_sync() {
                let mut s = LiveScheduler::default();
                s.mark_processed(5, 500);
                s.request_force_sync();
                s.mark_processed(4, 600);
                assert_eq!(s.last_processed_sequence, 5);
                assert_eq!(s.last_recognition_ms, 500);
                assert!(s.force_sync);
            }

        }
        
    }

    pub mod state {
        use super::position::{Position, infer_side_to_move};
        
        #[derive(Clone, Copy, Debug)]
        pub struct FrameTicket {
            pub request_generation: u64,
            pub session_epoch: u64,
            pub frame_sequence: u64,
            pub timestamp_ms: u64,
            pub force_sync: bool,
        }
        
        #[derive(Clone, Debug, Default)]
        pub struct StateSnapshot {
            pub session_epoch: u64,
            pub capture_generation: u64,
            pub board_generation: u64,
            pub latest_frame_sequence: u64,
            pub latest_timestamp_ms: u64,
            pub last_accepted_frame_sequence: u64,
            pub position: Option<Position>,
            pub orientation: String,
            pub board_left: i32,
            pub board_top: i32,
            pub board_size: i32,
            pub confidence: f32,
            pub disputed_since_ms: u64,
            pub last_nudge_ms: u64,
            pub rejected_frames: u64,
            pub recognition_frames: u64,
            pub sync_pending: bool,
            pub unchanged_trusted_streak: u8,
            pub last_trusted_confirmation_sequence: u64,
            pub disputed_squares: Vec<usize>,
            pub force_candidate_board: Option<[u8; 64]>,
            pub force_candidate_count: u8,
            pub force_candidate_last_sequence: u64,
        }
        
        #[derive(Clone, Debug)]
        pub struct FrameDecision {
            pub status: &'static str,
            pub generation: u64,
            pub frame_sequence: u64,
            pub fen: String,
            pub board_fen: String,
            pub orientation: String,
            pub white_to_move: bool,
            pub fullmove_number: i32,
            pub left: i32,
            pub top: i32,
            pub size: i32,
            pub confidence: f32,
            pub changed_squares: Vec<usize>,
            pub moves: Vec<String>,
            pub request_sync: bool,
            pub request_nudge: bool,
            pub diagnostics: String,
        }
        
        #[derive(Default)]
        pub struct StateOwner {
            pub snapshot: StateSnapshot,
        }
        
        impl StateOwner {
            pub fn reset(&mut self) {
                let epoch = self.snapshot.session_epoch.wrapping_add(1).max(1);
                self.snapshot = StateSnapshot { session_epoch: epoch, ..StateSnapshot::default() };
            }
        
            pub fn begin_frame(&mut self, sequence: u64, timestamp_ms: u64, force_sync: bool) -> Option<FrameTicket> {
                if sequence == 0 || sequence <= self.snapshot.latest_frame_sequence { return None; }
                self.snapshot.latest_frame_sequence = sequence;
                self.snapshot.latest_timestamp_ms = timestamp_ms;
                self.snapshot.capture_generation = self.snapshot.capture_generation.wrapping_add(1).max(1);
                if force_sync { self.snapshot.sync_pending = true; }
                Some(FrameTicket {
                    request_generation: self.snapshot.capture_generation,
                    session_epoch: self.snapshot.session_epoch,
                    frame_sequence: sequence,
                    timestamp_ms,
                    force_sync
                })
            }

            /// Invalidate any recognition already in flight so a newly requested Force
            /// Sync cannot be accidentally satisfied or cleared by an older capture.
            pub fn invalidate_inflight_for_force_sync(&mut self) {
                self.snapshot.capture_generation =
                    self.snapshot.capture_generation.wrapping_add(1).max(1);
                self.snapshot.sync_pending = true;
            }
        
            pub fn reject_stale(&self, ticket: FrameTicket) -> bool {
                ticket.session_epoch != self.snapshot.session_epoch ||
                    ticket.request_generation != self.snapshot.capture_generation ||
                    ticket.frame_sequence != self.snapshot.latest_frame_sequence
            }
        
            pub fn apply_observation(
                &mut self,
                ticket: FrameTicket,
                observation: Option<super::vision::VisionObservation>
            ) -> FrameDecision {
                if self.reject_stale(ticket) {
                    self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
                    return self.decision("STALE", ticket.frame_sequence, Vec::new(), Vec::new(), false, false);
                }
                self.snapshot.recognition_frames = self.snapshot.recognition_frames.saturating_add(1);
                let Some(obs) = observation else {
                    self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
                    let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                    return self.decision("NO_BOARD", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
                };
        
                self.snapshot.board_left = obs.left;
                self.snapshot.board_top = obs.top;
                self.snapshot.board_size = obs.size;
                // Orientation is already normalized against the manual selection or
                // the previously accepted game orientation before this observation arrives.
                self.snapshot.confidence = obs.overall_confidence;

                if !obs.overall_confidence.is_finite() || obs.overall_confidence < 0.78 {
                    self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
                    let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                    return self.decision("LOW_CONFIDENCE", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
                }
                // Only commit orientation after the observation clears the confidence gate.
                self.snapshot.orientation = obs.orientation.clone();
        
                if self.snapshot.position.is_none() {
                    // A single plausible, readable full-board observation can initialize
                    // live state. Background verification observes it afterward; it is not
                    // a prerequisite for publishing the first board generation.
                    if obs.overall_confidence < 0.82 || !position_is_plausible(&obs.board) {
                        self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
                        let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                        return self.decision("DISPUTED", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
                    }
                    let side = infer_side_to_move(&obs.board);
                    let Some(position) = Position::from_board(obs.board, side) else {
                        let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                        return self.decision("DISPUTED", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
                    };
                    self.accept(ticket.frame_sequence, position);
                    return self.decision("ACCEPTED_SYNC", ticket.frame_sequence, (0..64).collect(), Vec::new(), false, false);
                }
        
                let trusted = self.snapshot.position.as_ref().unwrap().clone();
                if trusted.board == obs.board {
                    self.snapshot.last_accepted_frame_sequence = ticket.frame_sequence;
                    self.snapshot.force_candidate_board = None;
                    self.snapshot.force_candidate_count = 0;
                    if self.snapshot.disputed_since_ms == 0 {
                        self.snapshot.sync_pending = false;
                        self.snapshot.unchanged_trusted_streak = 0;
                        if ticket.force_sync {
                            return self.decision("RECOVERED_UNCHANGED", ticket.frame_sequence, Vec::new(), Vec::new(), false, false);
                        }
                        return self.decision("UNCHANGED", ticket.frame_sequence, Vec::new(), Vec::new(), false, false);
                    }
                    let disputed_confidence_ok = if self.snapshot.disputed_squares.is_empty() {
                        obs.overall_confidence >= 0.86
                    } else {
                        self.snapshot.disputed_squares.iter()
                            .all(|sq| *sq < 64 && obs.square_confidences[*sq] >= 0.80)
                    };
                    if disputed_confidence_ok &&
                        ticket.frame_sequence > self.snapshot.last_trusted_confirmation_sequence {
                        self.snapshot.unchanged_trusted_streak =
                            self.snapshot.unchanged_trusted_streak.saturating_add(1);
                        self.snapshot.last_trusted_confirmation_sequence = ticket.frame_sequence;
                    } else {
                        self.snapshot.unchanged_trusted_streak = 0;
                    }
                    if self.snapshot.unchanged_trusted_streak >= 2 && obs.overall_confidence >= 0.86 {
                        self.snapshot.disputed_since_ms = 0;
                        self.snapshot.sync_pending = false;
                        self.snapshot.last_nudge_ms = 0;
                        self.snapshot.unchanged_trusted_streak = 0;
                        self.snapshot.disputed_squares.clear();
                        self.snapshot.last_accepted_frame_sequence = ticket.frame_sequence;
                        return self.decision("RECOVERED_UNCHANGED", ticket.frame_sequence, Vec::new(), Vec::new(), false, false);
                    }
                    let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                    return self.decision("UNCHANGED_DISPUTED", ticket.frame_sequence, Vec::new(), Vec::new(), sync, nudge);
                }
        
                let changed: Vec<usize> = (0..64).filter(|sq| trusted.board[*sq] != obs.board[*sq]).collect();
                if changed.is_empty() {
                    let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                    return self.decision("DISPUTED", ticket.frame_sequence, changed, Vec::new(), sync, nudge);
                }
                let min_conf = changed.iter().map(|sq| obs.square_confidences[*sq]).fold(1.0f32, f32::min);
                let min_margin = changed.iter().map(|sq| obs.square_margins[*sq]).fold(1.0f32, f32::min);
                // A verified starting arrangement has its own stricter identity rule:
                // exact piece/color placement plus 15 confident pieces. It is then
                // confirmed across three frames, so it does not need the normal move gate.
                let verified_new_game_start = super::is_confirmed_starting_position(&obs);
                // Legal-continuation matching below is the main identity guard. Requiring
                // 0.93 CNN probability on every changed square rejected too many real moves;
                // retain a meaningful confidence + top-two margin floor instead.
                if !verified_new_game_start &&
                    (!min_conf.is_finite() || min_conf < 0.76 ||
                     !min_margin.is_finite() || min_margin < 0.06) {
                    self.snapshot.disputed_squares = changed.clone();
                    let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                    return self.decision("LOW_CHANGED_SQUARE_CONFIDENCE", ticket.frame_sequence, changed, Vec::new(), sync, nudge);
                }
        
                // A verified reset to the exact starting layout is a new game,
                // not an ordinary legal undo (even if it happens to be one ply away).
                let paths = if ticket.force_sync && verified_new_game_start {
                    Vec::new()
                } else {
                    crate::find_exact_paths(
                        &trusted.board, trusted.white_to_move, trusted.castling, trusted.ep_square,
                        &obs.board, 2
                    )
                };
                if paths.len() == 1 {
                    self.snapshot.force_candidate_board = None;
                    self.snapshot.force_candidate_count = 0;
                    let path = &paths[0];
                    let mut position = trusted;
                    let mut moves = Vec::with_capacity(path.len());
                    for (from, to, promotion) in path {
                        let uci = super::position::move_uci(*from, *to, *promotion);
                        let Some(next) = position.apply_uci(&uci) else {
                            let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                            return self.decision("DISPUTED", ticket.frame_sequence, changed, Vec::new(), sync, nudge);
                        };
                        moves.push(uci);
                        position = next;
                    }
                    if position.board != obs.board {
                        let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                        return self.decision("DISPUTED", ticket.frame_sequence, changed, Vec::new(), sync, nudge);
                    }
                    self.accept(ticket.frame_sequence, position);
                    return self.decision("ACCEPTED_MOVE", ticket.frame_sequence, changed, moves, false, false);
                }
        
                if ticket.force_sync &&
                    (verified_new_game_start ||
                     (obs.overall_confidence >= 0.90 &&
                      changed.iter().all(|sq| obs.square_confidences[*sq] >= 0.95))) &&
                    position_is_plausible(&obs.board) {
                    if self.snapshot.force_candidate_board.as_ref() == Some(&obs.board) &&
                        ticket.frame_sequence > self.snapshot.force_candidate_last_sequence {
                        self.snapshot.force_candidate_count = self.snapshot.force_candidate_count.saturating_add(1);
                    } else {
                        self.snapshot.force_candidate_board = Some(obs.board);
                        self.snapshot.force_candidate_count = 1;
                    }
                    self.snapshot.force_candidate_last_sequence = ticket.frame_sequence;
                    if self.snapshot.force_candidate_count >= 3 {
                        let side = infer_side_to_move(&obs.board);
                        if let Some(recovered) = Position::from_recovered_board(obs.board, side) {
                            self.snapshot.force_candidate_board = None;
                            self.snapshot.force_candidate_count = 0;
                            self.accept(ticket.frame_sequence, recovered);
                            return self.decision("ACCEPTED_FORCE_RECOVERY", ticket.frame_sequence,
                                changed, Vec::new(), false, false);
                        }
                    }
                } else if ticket.force_sync {
                    self.snapshot.force_candidate_board = None;
                    self.snapshot.force_candidate_count = 0;
                }
        
                self.snapshot.rejected_frames = self.snapshot.rejected_frames.saturating_add(1);
                self.snapshot.disputed_squares = changed.clone();
                self.snapshot.unchanged_trusted_streak = 0;
                let (sync, nudge) = self.note_dispute(ticket.timestamp_ms);
                self.decision(if paths.len() > 1 { "AMBIGUOUS" } else { "DISPUTED" },
                    ticket.frame_sequence, changed, Vec::new(), sync, nudge)
            }
        
            /// Restore a complete saved Position only while its DuckFusion ticket and
            /// expected current board generation are still authoritative.
            pub fn apply_duckfusion_restore(
                &mut self,
                ticket: FrameTicket,
                proposal_frame_sequence: u64,
                expected_generation: u64,
                expected_current_board: [u8; 64],
                restore_position: Position,
                observation: &super::vision::VisionObservation,
            ) -> Option<FrameDecision> {
                if self.reject_stale(ticket) ||
                    ticket.frame_sequence != proposal_frame_sequence ||
                    ticket.frame_sequence <= self.snapshot.last_accepted_frame_sequence ||
                    self.snapshot.board_generation != expected_generation ||
                    self.snapshot.position.as_ref().map(|position| position.board) != Some(expected_current_board) ||
                    observation.board != restore_position.board ||
                    !position_is_plausible(&restore_position.board) ||
                    restore_position.board == expected_current_board {
                    return None;
                }
                let changed: Vec<usize> = (0..64)
                    .filter(|square| expected_current_board[*square] != restore_position.board[*square])
                    .collect();
                if changed.is_empty() { return None; }
                self.snapshot.board_left = observation.left;
                self.snapshot.board_top = observation.top;
                self.snapshot.board_size = observation.size;
                self.snapshot.orientation = observation.orientation.clone();
                self.snapshot.confidence = observation.overall_confidence;
                self.accept(ticket.frame_sequence, restore_position);
                Some(self.decision(
                    "ACCEPTED_DUCKFUSION_CORRECTION", ticket.frame_sequence,
                    changed, Vec::new(), false, false
                ))
            }

            fn accept(&mut self, sequence: u64, position: Position) {
                self.snapshot.position = Some(position);
                self.snapshot.board_generation = self.snapshot.board_generation.wrapping_add(1).max(1);
                self.snapshot.last_accepted_frame_sequence = sequence;
                self.snapshot.disputed_since_ms = 0;
                self.snapshot.last_nudge_ms = 0;
                self.snapshot.sync_pending = false;
                self.snapshot.force_candidate_board = None;
                self.snapshot.force_candidate_count = 0;
                self.snapshot.unchanged_trusted_streak = 0;
                self.snapshot.disputed_squares.clear();
            }
        
            fn note_dispute(&mut self, now_ms: u64) -> (bool, bool) {
                if self.snapshot.disputed_since_ms == 0 { self.snapshot.disputed_since_ms = now_ms.max(1); }
                let age = now_ms.saturating_sub(self.snapshot.disputed_since_ms);
                let nudge = self.snapshot.last_nudge_ms == 0 ||
                    now_ms.saturating_sub(self.snapshot.last_nudge_ms) >= 120;
                if nudge { self.snapshot.last_nudge_ms = now_ms.max(1); }
                // A disagreement never blocks live recognition: after 900 ms escalate to a
                // full re-detection request while preserving the last trusted board and arrows.
                let sync = age >= 900;
                if sync { self.snapshot.sync_pending = true; }
                (sync, nudge)
            }
        
            fn decision(
                &self, status: &'static str, sequence: u64,
                changed: Vec<usize>, moves: Vec<String>, request_sync: bool, request_nudge: bool
            ) -> FrameDecision {
                let position = self.snapshot.position.as_ref();
                let fen = position.map(Position::fen).unwrap_or_default();
                let board_fen = position.map(Position::placement).unwrap_or_default();
                let diagnostics = format!(
                    "frame={} gen={} boardGen={} scans={} rejected={} confidence={:.0}%{}",
                    sequence, self.snapshot.capture_generation, self.snapshot.board_generation,
                    self.snapshot.recognition_frames, self.snapshot.rejected_frames,
                    self.snapshot.confidence * 100.0,
                    if self.snapshot.disputed_since_ms > 0 { " disputed" } else { "" }
                );
                FrameDecision {
                    status, generation: self.snapshot.board_generation, frame_sequence: sequence,
                    fen, board_fen, orientation: self.snapshot.orientation.clone(),
                    white_to_move: position.map(|value| value.white_to_move).unwrap_or(true),
                    fullmove_number: position.map(|value| value.fullmove).unwrap_or(1),
                    left: self.snapshot.board_left, top: self.snapshot.board_top, size: self.snapshot.board_size,
                    confidence: self.snapshot.confidence, changed_squares: changed, moves,
                    request_sync, request_nudge, diagnostics
                }
            }
        }
        
        fn position_is_plausible(board: &[u8; 64]) -> bool {
            if !crate::plausible_position(board) { return false; }
            let kings = board.iter().filter(|p| **p == b'K' || **p == b'k').count();
            kings == 2
        }
        
        #[cfg(test)]
        mod tests {
            use super::*;
            #[test]
            fn stale_frame_ticket_cannot_replace_a_newer_capture() {
                let mut owner = StateOwner::default();
                let old = owner.begin_frame(1, 100, false).unwrap();
                let _new = owner.begin_frame(2, 110, false).unwrap();
                assert!(owner.reject_stale(old));
            }

            #[test]
            fn force_sync_invalidates_recognition_already_in_flight() {
                let mut owner = StateOwner::default();
                let in_flight = owner.begin_frame(1, 100, false).unwrap();
                owner.invalidate_inflight_for_force_sync();
                assert!(owner.reject_stale(in_flight));
                assert!(owner.snapshot.sync_pending);
            }
            #[test]
            fn repeated_disagreement_escalates_without_mutating_trusted_position() {
                let mut owner = StateOwner::default();
                owner.snapshot.disputed_since_ms = 100;
                let (sync, _) = owner.note_dispute(1_050);
                assert!(sync);
                assert!(owner.snapshot.position.is_none());
            }

            #[test]
            fn one_confident_legal_observation_publishes_initial_board_immediately() {
                let position = Position::parse(
                    "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
                ).unwrap();
                let mut owner = StateOwner::default();
                let ticket = owner.begin_frame(1, 100, false).unwrap();
                let observation = super::super::vision::VisionObservation {
                    board: position.board,
                    square_confidences: [0.84; 64],
                    square_margins: [0.12; 64],
                    overall_confidence: 0.84,
                    grid_score: 1.0,
                    orientation: "white".into(),
                    left: 10, top: 10, size: 640,
                };
                let decision = owner.apply_observation(ticket, Some(observation));
                assert_eq!(decision.status, "ACCEPTED_SYNC");
                assert_eq!(decision.generation, 1);
            }

            #[test]
            fn legal_move_is_not_rejected_only_for_sub_093_square_probability() {
                let start = Position::parse(
                    "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
                ).unwrap();
                let moved = start.apply_uci("e2e4").unwrap();
                let mut owner = StateOwner::default();
                let first = owner.begin_frame(1, 100, false).unwrap();
                let initial = super::super::vision::VisionObservation {
                    board: start.board,
                    square_confidences: [0.95; 64],
                    square_margins: [0.20; 64],
                    overall_confidence: 0.95,
                    grid_score: 1.0,
                    orientation: "white".into(),
                    left: 10, top: 10, size: 640,
                };
                assert_eq!(owner.apply_observation(first, Some(initial)).status, "ACCEPTED_SYNC");
                let second = owner.begin_frame(2, 200, false).unwrap();
                let mut confidences = [0.95; 64];
                let mut margins = [0.20; 64];
                confidences[12] = 0.78;
                confidences[28] = 0.78;
                margins[12] = 0.08;
                margins[28] = 0.08;
                let observation = super::super::vision::VisionObservation {
                    board: moved.board,
                    square_confidences: confidences,
                    square_margins: margins,
                    overall_confidence: 0.90,
                    grid_score: 1.0,
                    orientation: "white".into(),
                    left: 10, top: 10, size: 640,
                };
                let decision = owner.apply_observation(second, Some(observation));
                assert_eq!(decision.status, "ACCEPTED_MOVE");
                assert_eq!(decision.moves, vec!["e2e4"]);
            }

            #[test]
            fn duckfusion_restore_advances_generation_and_restores_full_position_state() {
                let start = Position::parse(
                    "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
                ).unwrap();
                let moved = start.apply_uci("e2e4").unwrap();
                let mut owner = StateOwner::default();
                let first = owner.begin_frame(1, 100, false).unwrap();
                let initial_observation = super::super::vision::VisionObservation {
                    board: start.board, square_confidences: [0.98; 64], square_margins: [0.20; 64],
                    overall_confidence: 0.96, grid_score: 1.0, orientation: "white".into(),
                    left: 10, top: 10, size: 640,
                };
                assert_eq!(owner.apply_observation(first, Some(initial_observation.clone())).status, "ACCEPTED_SYNC");
                let second = owner.begin_frame(2, 200, false).unwrap();
                let moved_observation = super::super::vision::VisionObservation {
                    board: moved.board, ..initial_observation.clone()
                };
                assert_eq!(owner.apply_observation(second, Some(moved_observation)).status, "ACCEPTED_MOVE");
                let latest = owner.begin_frame(3, 300, false).unwrap();
                let correction = owner.apply_duckfusion_restore(
                    latest, 3, 2, moved.board, start.clone(), &initial_observation
                ).unwrap();
                assert_eq!(correction.status, "ACCEPTED_DUCKFUSION_CORRECTION");
                assert_eq!(owner.snapshot.board_generation, 3);
                assert_eq!(owner.snapshot.position.as_ref().unwrap().fen(), start.fen());
            }

            #[test]
            fn duckfusion_restore_rejects_stale_capture_tickets() {
                let start = Position::parse(
                    "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
                ).unwrap();
                let moved = start.apply_uci("e2e4").unwrap();
                let mut owner = StateOwner::default();
                let first = owner.begin_frame(1, 100, false).unwrap();
                let initial_observation = super::super::vision::VisionObservation {
                    board: start.board, square_confidences: [0.98; 64], square_margins: [0.20; 64],
                    overall_confidence: 0.96, grid_score: 1.0, orientation: "white".into(),
                    left: 10, top: 10, size: 640,
                };
                owner.apply_observation(first, Some(initial_observation.clone()));
                let second = owner.begin_frame(2, 200, false).unwrap();
                owner.apply_observation(second, Some(super::super::vision::VisionObservation {
                    board: moved.board, ..initial_observation.clone()
                }));
                let stale = owner.begin_frame(3, 300, false).unwrap();
                let _newest = owner.begin_frame(4, 400, false).unwrap();
                assert!(owner.apply_duckfusion_restore(
                    stale, 3, 2, moved.board, start, &initial_observation
                ).is_none());
                assert_eq!(owner.snapshot.position.as_ref().unwrap().board, moved.board);
            }
        }
        
    }

    pub mod themes {
        use std::collections::HashMap;
        use std::io::{Cursor, Read};
        
        use flate2::read::GzDecoder;
        use serde_json::{json, Value};
        
        use super::position::Position;
        
        pub const SIGNATURE_LEN: usize = 2592;
        pub const CLASS_COUNT: usize = 13;
        pub const MAX_PROTOTYPES_PER_CLASS: usize = 8;
        pub const MAX_THEME_BANK: usize = 50;
        
        const PIECE_CLASSES: [u8; CLASS_COUNT] = *b".PNBRQKpnbrqk";
        const MAX_THEME_JSON_BYTES: usize = 24 * 1024 * 1024;
        const MAX_BUILTIN_GZIP_BYTES: usize = 12 * 1024 * 1024;
        const MAX_BUILTIN_RAW_BYTES: usize = 24 * 1024 * 1024;
        
        #[derive(Clone, Debug)]
        pub struct ThemeProfile {
            pub prototypes: HashMap<u8, Vec<Vec<f32>>>,
            pub orientation: bool,
            pub mean_vector: Vec<f32>,
            pub white_l: f32,
            pub black_l: f32,
        }
        
        impl ThemeProfile {
            fn new(prototypes: HashMap<u8, Vec<Vec<f32>>>, orientation_black: bool,
                white_l: f32, black_l: f32) -> Self {
                let mean_vector = mean_proto_vector(&prototypes);
                Self { prototypes, orientation: orientation_black, mean_vector, white_l, black_l }
            }
        
            fn packed(&self) -> (Vec<i32>, Vec<i32>, Vec<f32>) {
                let codes: Vec<i32> = PIECE_CLASSES.iter().map(|p| *p as i32).collect();
                let mut counts = vec![0i32; CLASS_COUNT];
                let mut packed = vec![0.0f32; CLASS_COUNT * MAX_PROTOTYPES_PER_CLASS * SIGNATURE_LEN];
                for (class_index, piece) in PIECE_CLASSES.iter().enumerate() {
                    if let Some(prototypes) = self.prototypes.get(piece) {
                        counts[class_index] = prototypes.len().min(MAX_PROTOTYPES_PER_CLASS) as i32;
                        for (prototype_index, prototype) in prototypes.iter()
                            .take(MAX_PROTOTYPES_PER_CLASS).enumerate() {
                            if prototype.len() != SIGNATURE_LEN { continue; }
                            let base = (class_index * MAX_PROTOTYPES_PER_CLASS + prototype_index) * SIGNATURE_LEN;
                            packed[base..base + SIGNATURE_LEN].copy_from_slice(prototype);
                        }
                    }
                }
                (codes, counts, packed)
            }
        }
        
        #[derive(Clone, Debug, Default)]
        pub struct ThemeBank {
            pub learned: Vec<ThemeProfile>,
            pub built_in: Vec<ThemeProfile>,
            pub active: Option<ThemeProfile>,
        }
        
        impl ThemeBank {
            pub fn with_builtins() -> Self {
                let mut bank = Self::default();
                let data = include_bytes!("../../../app/src/main/resources/duckchess_builtin_themes.bin.gz");
                let _ = bank.load_builtin_gzip(data);
                bank
            }
        
            pub fn learned_count(&self) -> usize { self.learned.len() }
        
            pub fn clear(&mut self) {
                self.learned.clear();
                self.active = None;
            }
        
            pub fn load_json(&mut self, input: &str) -> Result<usize, String> {
                if input.len() > MAX_THEME_JSON_BYTES { return Err("theme bank exceeds size limit".into()); }
                let root: Value = serde_json::from_str(input).map_err(|e| e.to_string())?;
                let themes = root.get("themes").and_then(Value::as_array)
                    .ok_or_else(|| "theme bank has no themes array".to_owned())?;
                let mut parsed = Vec::new();
                for item in themes.iter().take(MAX_THEME_BANK) {
                    let orientation = item.get("orientation").and_then(Value::as_str) == Some("black");
                    let white_l = finite_number(item.get("whiteL")).unwrap_or(f32::NAN);
                    let black_l = finite_number(item.get("blackL")).unwrap_or(f32::NAN);
                    let Some(prototype_object) = item.get("prototypes").and_then(Value::as_object) else { continue; };
                    let mut prototypes = HashMap::<u8, Vec<Vec<f32>>>::new();
                    for (key, values) in prototype_object {
                        let key_bytes = key.as_bytes();
                        if key_bytes.len() != 1 || !PIECE_CLASSES.contains(&key_bytes[0]) { continue; }
                        let Some(array) = values.as_array() else { continue; };
                        let mut rows = Vec::new();
                        for row in array.iter().take(MAX_PROTOTYPES_PER_CLASS) {
                            let Some(vector) = row.as_array() else { continue; };
                            if vector.len() != SIGNATURE_LEN { continue; }
                            let mut out = Vec::with_capacity(SIGNATURE_LEN);
                            let mut valid = true;
                            for value in vector {
                                match finite_number(Some(value)) {
                                    Some(v) if v.abs() <= 8.0 => out.push(v),
                                    _ => { valid = false; break; }
                                }
                            }
                            if valid { rows.push(out); }
                        }
                        if !rows.is_empty() { prototypes.insert(key_bytes[0], rows); }
                    }
                    if !prototypes.is_empty() { parsed.push(ThemeProfile::new(prototypes, orientation, white_l, black_l)); }
                }
                self.learned = parsed;
                self.active = self.learned.first().cloned();
                Ok(self.learned.len())
            }
        
            pub fn to_json(&self) -> Result<String, String> {
                let themes: Vec<Value> = self.learned.iter().take(MAX_THEME_BANK).map(|profile| {
                    let mut prototypes = serde_json::Map::new();
                    for (piece, vectors) in &profile.prototypes {
                        if !PIECE_CLASSES.contains(piece) { continue; }
                        let rows: Vec<Value> = vectors.iter().take(MAX_PROTOTYPES_PER_CLASS)
                            .map(|vector| Value::Array(vector.iter().map(|value|
                                json!(if value.is_finite() { *value } else { 0.0 })).collect()))
                            .collect();
                        prototypes.insert((*piece as char).to_string(), Value::Array(rows));
                    }
                    let mut object = serde_json::Map::new();
                    object.insert("orientation".into(), json!(if profile.orientation { "black" } else { "white" }));
                    if profile.white_l.is_finite() { object.insert("whiteL".into(), json!(profile.white_l)); }
                    if profile.black_l.is_finite() { object.insert("blackL".into(), json!(profile.black_l)); }
                    object.insert("prototypes".into(), Value::Object(prototypes));
                    Value::Object(object)
                }).collect();
                serde_json::to_string(&json!({"themes": themes})).map_err(|e| e.to_string())
            }
        
            pub fn load_builtin_gzip(&mut self, compressed: &[u8]) -> Result<usize, String> {
                if compressed.len() > MAX_BUILTIN_GZIP_BYTES { return Err("built-in themes exceed compressed size limit".into()); }
                let decoder = GzDecoder::new(Cursor::new(compressed));
                let mut raw = Vec::new();
                decoder.take((MAX_BUILTIN_RAW_BYTES + 1) as u64).read_to_end(&mut raw)
                    .map_err(|e| e.to_string())?;
                if raw.len() > MAX_BUILTIN_RAW_BYTES { return Err("built-in themes exceed expanded size limit".into()); }
                let mut cursor = Cursor::new(raw);
                let mut magic = [0u8; 4];
                cursor.read_exact(&mut magic).map_err(|e| e.to_string())?;
                if &magic != b"DCBT" { return Err("invalid built-in theme header".into()); }
                let version = read_u16(&mut cursor)?;
                if version != 1 { return Err("unsupported built-in theme version".into()); }
                let theme_count = read_u16(&mut cursor)? as usize;
                if !(1..=128).contains(&theme_count) { return Err("invalid built-in theme count".into()); }
                let mut profiles = Vec::with_capacity(theme_count);
                for _ in 0..theme_count {
                    let orientation = read_u8(&mut cursor)? == 1;
                    let class_count = read_u8(&mut cursor)? as usize;
                    if !(1..=CLASS_COUNT).contains(&class_count) { return Err("invalid theme class count".into()); }
                    let mut prototypes = HashMap::new();
                    for _ in 0..class_count {
                        let piece = read_u8(&mut cursor)?;
                        let vector_count = read_u8(&mut cursor)? as usize;
                        if !PIECE_CLASSES.contains(&piece) || !(1..=MAX_PROTOTYPES_PER_CLASS).contains(&vector_count) {
                            return Err("invalid built-in prototype header".into());
                        }
                        let mut vectors = Vec::with_capacity(vector_count);
                        for _ in 0..vector_count {
                            let mut vector = Vec::with_capacity(SIGNATURE_LEN);
                            for _ in 0..SIGNATURE_LEN {
                                vector.push((read_u16(&mut cursor)? as f32 / 10000.0).clamp(0.0, 1.0));
                            }
                            vectors.push(vector);
                        }
                        prototypes.insert(piece, vectors);
                    }
                    profiles.push(ThemeProfile::new(prototypes, orientation, f32::NAN, f32::NAN));
                }
                self.built_in = profiles;
                Ok(self.built_in.len())
            }
        
            pub fn calibrate(&mut self, position: &Position, signatures: &[f32],
                orientation_black: bool, white_l: f32, black_l: f32) -> bool {
                if signatures.len() != 64 * SIGNATURE_LEN { return false; }
                let mut prototypes: HashMap<u8, Vec<Vec<f32>>> = HashMap::new();
                // Match the former classifier's preference for central files and non-back-rank
                // samples before edge squares, reducing border/UI artefacts in learned prototypes.
                let mut order: Vec<usize> = (0..64).collect();
                order.sort_by_key(|visual| {
                    let row = visual / 8;
                    let col = visual % 8;
                    (if col == 0 || col == 7 { 2 } else { 0 }) + (if row == 0 || row == 7 { 1 } else { 0 })
                });
                for visual in order {
                    let square = visual_to_square(visual, orientation_black);
                    let piece = position.board[square];
                    let list = prototypes.entry(piece).or_default();
                    if list.len() < MAX_PROTOTYPES_PER_CLASS {
                        let start = visual * SIGNATURE_LEN;
                        list.push(signatures[start..start + SIGNATURE_LEN].to_vec());
                    }
                }
                if !prototypes.contains_key(&b'.') || prototypes.len() < 4 { return false; }
                let profile = ThemeProfile::new(prototypes, orientation_black, white_l, black_l);
                self.upsert(profile.clone());
                self.active = Some(profile);
                true
            }
        
            pub fn learn_confirmed(&mut self, position: &Position, signatures: &[f32],
                confidences: &[f32; 64], mask: &[u8], orientation_black: bool) -> bool {
                if signatures.len() != 64 * SIGNATURE_LEN { return false; }
                let Some(active) = self.active.as_ref() else { return false; };
                let mut updated = active.prototypes.clone();
                let mut changed = false;
                for visual in 0..64 {
                    if confidences[visual] < 0.60 { continue; }
                    if !mask.is_empty() && mask_square_fraction(mask, visual) > 0.0 { continue; }
                    let square = visual_to_square(visual, orientation_black);
                    let piece = position.board[square];
                    let list = updated.entry(piece).or_default();
                    if list.len() >= MAX_PROTOTYPES_PER_CLASS { continue; }
                    let start = visual * SIGNATURE_LEN;
                    let signature = &signatures[start..start + SIGNATURE_LEN];
                    if list.iter().all(|prototype| zero_shift_mse(signature, prototype) > 0.012) {
                        list.push(signature.to_vec());
                        changed = true;
                    }
                }
                if changed {
                    let profile = ThemeProfile::new(updated, orientation_black, active.white_l, active.black_l);
                    self.active = Some(profile.clone());
                    self.upsert(profile);
                }
                changed
            }
        
            pub fn select_best(&mut self, signatures: &[f32]) -> bool {
                if signatures.len() != 64 * SIGNATURE_LEN { return false; }
                let best_user = self.learned.iter()
                    .map(|profile| (profile, score_profile(signatures, profile)))
                    .min_by(|a, b| a.1.total_cmp(&b.1));
                if let Some((profile, score)) = best_user {
                    if score < 0.048 {
                        self.active = Some(profile.clone());
                        return true;
                    }
                }
                let best_builtin = self.built_in.iter()
                    .map(|profile| (profile, score_profile(signatures, profile)))
                    .min_by(|a, b| a.1.total_cmp(&b.1));
                if let Some((profile, score)) = best_builtin {
                    if score < 0.056 {
                        self.active = Some(profile.clone());
                        return true;
                    }
                }
                false
            }
        
            pub fn active_profile(&self) -> Option<&ThemeProfile> { self.active.as_ref() }
        
            pub fn active_packed(&self) -> (Vec<i32>, Vec<i32>, Vec<f32>) {
                self.active.as_ref().map(ThemeProfile::packed)
                    .unwrap_or_else(|| universal_prior_pack())
            }
        
            fn upsert(&mut self, profile: ThemeProfile) {
                let duplicate = self.learned.iter().position(|old| {
                    if old.orientation != profile.orientation || old.mean_vector.len() != profile.mean_vector.len() {
                        return false;
                    }
                    let mean = old.mean_vector.iter().zip(&profile.mean_vector)
                        .map(|(a,b)| (a-b)*(a-b)).sum::<f32>() / profile.mean_vector.len().max(1) as f32;
                    mean < 0.0045
                });
                if let Some(index) = duplicate { self.learned.remove(index); }
                self.learned.insert(0, profile);
                self.learned.truncate(MAX_THEME_BANK);
            }
        }
        
        pub fn zero_shift_mse(a: &[f32], b: &[f32]) -> f32 {
            if a.len() != SIGNATURE_LEN || b.len() != SIGNATURE_LEN { return f32::MAX; }
            let mut total = 0.0;
            for (x, y) in a.iter().zip(b) { total += (x-y)*(x-y); }
            total / SIGNATURE_LEN as f32
        }
        
        fn score_profile(signatures: &[f32], profile: &ThemeProfile) -> f32 {
            let mut flattened = Vec::new();
            for piece in PIECE_CLASSES {
                if let Some(rows) = profile.prototypes.get(&piece) {
                    for row in rows { flattened.extend_from_slice(row); }
                }
            }
            crate::score_theme_profile_rust(signatures, &flattened).unwrap_or(f32::MAX)
        }
        
        fn mean_proto_vector(prototypes: &HashMap<u8, Vec<Vec<f32>>>) -> Vec<f32> {
            let mut out = vec![0.0f32; SIGNATURE_LEN];
            let mut count = 0usize;
            for (piece, rows) in prototypes {
                if *piece == b'.' { continue; }
                for row in rows {
                    if row.len() != SIGNATURE_LEN { continue; }
                    for (target, value) in out.iter_mut().zip(row) { *target += *value; }
                    count += 1;
                }
            }
            if count > 0 { for value in &mut out { *value /= count as f32; } }
            out
        }
        
        fn visual_to_square(visual: usize, black: bool) -> usize {
            let row = visual / 8;
            let col = visual % 8;
            if black { row * 8 + (7-col) } else { (7-row) * 8 + col }
        }
        
        fn mask_square_fraction(mask: &[u8], visual: usize) -> f32 {
            if mask.len() != 384 * 384 { return 0.0; }
            let row = visual / 8;
            let col = visual % 8;
            let mut count = 0usize;
            for y in row*48..(row+1)*48 {
                for x in col*48..(col+1)*48 { count += (mask[y*384+x] != 0) as usize; }
            }
            count as f32 / (48*48) as f32
        }
        
        fn finite_number(value: Option<&Value>) -> Option<f32> {
            let n = value?.as_f64()?;
            let f = n as f32;
            (n.is_finite() && f.is_finite()).then_some(f)
        }
        
        fn read_u8(reader: &mut impl Read) -> Result<u8, String> {
            let mut b = [0u8;1]; reader.read_exact(&mut b).map_err(|e|e.to_string())?; Ok(b[0])
        }
        fn read_u16(reader: &mut impl Read) -> Result<u16, String> {
            let mut b = [0u8;2]; reader.read_exact(&mut b).map_err(|e|e.to_string())?; Ok(u16::from_be_bytes(b))
        }
        
        // Port of UniversalPiecePriors: two synthetic 36x36 signatures per piece provide
        // a native fallback before any user theme has been calibrated.
        fn universal_prior_pack() -> (Vec<i32>, Vec<i32>, Vec<f32>) {
            let mut codes = Vec::new();
            let mut counts = vec![0i32; CLASS_COUNT];
            let mut packed = vec![0.0f32; CLASS_COUNT*MAX_PROTOTYPES_PER_CLASS*SIGNATURE_LEN];
            for (class_index, piece) in PIECE_CLASSES.iter().enumerate() {
                codes.push(*piece as i32);
                if *piece == b'.' { continue; }
                let white = piece.is_ascii_uppercase();
                let kind = (*piece as char).to_ascii_lowercase();
                let light = synthetic_signature(kind, white, 0.85);
                let dark = synthetic_signature(kind, white, 0.45);
                counts[class_index] = 2;
                for (prototype_index, signature) in [light, dark].iter().enumerate() {
                    let start = (class_index*MAX_PROTOTYPES_PER_CLASS + prototype_index)*SIGNATURE_LEN;
                    packed[start..start+SIGNATURE_LEN].copy_from_slice(signature);
                }
            }
            (codes, counts, packed)
        }
        
        fn synthetic_signature(kind: char, white: bool, tile_luma: f32) -> Vec<f32> {
            const SIZE: usize = 48;
            const GAUSS: [f32;5] = [0.120078,0.233881,0.292082,0.233881,0.120078];
            const DEADZONE: f32 = 0.004;
            let fill = if white {0.96} else {0.16};
            let stroke = if white {0.12} else {0.06};
            let mut img = vec![tile_luma; SIZE*SIZE];
            for y in 0..SIZE {
                for x in 0..SIZE {
                    let d = sdf_piece(kind,x as f32/SIZE as f32,y as f32/SIZE as f32);
                    if d < 0.0 { img[y*SIZE+x] = if d > -0.045 {stroke} else {fill}; }
                }
            }
            let mut tmp=vec![0.0f32;SIZE*SIZE];
            let mut blur=vec![0.0f32;SIZE*SIZE];
            for y in 0..SIZE { for x in 0..SIZE {
                let mut acc=0.0;
                for k in -2isize..=2 {let sx=(x as isize+k).clamp(0,47) as usize;acc+=img[y*SIZE+sx]*GAUSS[(k+2) as usize];}
                tmp[y*SIZE+x]=acc;
            }}
            for y in 0..SIZE { for x in 0..SIZE {
                let mut acc=0.0;
                for k in -2isize..=2 {let sy=(y as isize+k).clamp(0,47) as usize;acc+=tmp[sy*SIZE+x]*GAUSS[(k+2) as usize];}
                blur[y*SIZE+x]=acc;
            }}
            let mut signed=vec![0.0f32;SIZE*SIZE];
            let mut edge=vec![0.0f32;SIZE*SIZE];
            for i in 0..img.len() {
                let raw=img[i]-blur[i]; let lc=if raw.abs()<=DEADZONE{0.0}else{raw};
                signed[i]=(lc*4.0+0.5).clamp(0.0,1.0);
                edge[i]=(lc.abs()*4.0).clamp(0.0,1.0);
            }
            let mut out=vec![0.0f32;SIGNATURE_LEN];
            for y in 0..36 {for x in 0..36 {
                let sy=(y*SIZE/36).min(47);let sx=(x*SIZE/36).min(47);let src=sy*SIZE+sx;let dst=y*36+x;
                out[dst]=signed[src];out[1296+dst]=edge[src];
            }}
            out
        }
        
        fn sdf_piece(kind: char, x: f32, y: f32) -> f32 {
            let dx=(x-0.5).abs();
            match kind {
                'p' => {
                    let head=(((x-0.5).powi(2)+(y-0.30).powi(2)).sqrt())-0.11;
                    let body=(y-0.84).max((0.38-y).max(dx-(0.08+0.19*(y-0.38).max(0.0)/0.46)));
                    head.min(body)
                }
                'r' => {
                    let base=((y-0.78).abs()-0.08).max(dx-0.25);
                    let tower=((y-0.52).abs()-0.22).max(dx-0.16);
                    let crown=((y-0.24).abs()-0.08).max(dx-0.22);
                    base.min(tower.min(crown))
                }
                'n' => {
                    let base=((y-0.78).abs()-0.08).max(dx-0.24);
                    let neck=((((x-0.52)*1.1).powi(2)+((y-0.46)*0.85).powi(2)).sqrt())-0.21;
                    let snout=((((x-0.36)*1.3).powi(2)+((y-0.34)*1.6).powi(2)).sqrt())-0.12;
                    base.min(neck.min(snout))
                }
                'b' => {
                    let base=((y-0.79).abs()-0.07).max(dx-0.24);
                    let mitre=((((x-0.5)*1.25).powi(2)+((y-0.48)*0.9).powi(2)).sqrt())-0.18;
                    let finial=(((x-0.5).powi(2)+(y-0.20).powi(2)).sqrt())-0.06;
                    base.min(mitre.min(finial))
                }
                'q' => {
                    let base=((y-0.79).abs()-0.07).max(dx-0.26);
                    let body=(y-0.75).max((0.32-y).max(dx-(0.12+0.14*(0.75-y)/0.43)));
                    let crown=(((x-0.5).powi(2)+(y-0.22).powi(2)).sqrt())-0.06;
                    base.min(body.min(crown))
                }
                _ => {
                    let base=((y-0.79).abs()-0.07).max(dx-0.26);
                    let body=((y-0.53).abs()-0.20).max(dx-0.20);
                    let cross_v=((y-0.20).abs()-0.10).max(dx-0.04);
                    let cross_h=((y-0.18).abs()-0.04).max(dx-0.10);
                    base.min(body).min(cross_v.min(cross_h))
                }
            }
        }
        
    }

    pub mod vision {
        use std::sync::{Mutex, OnceLock};
        use std::sync::atomic::Ordering;
        use std::time::Instant;
        
        use crate::chesstal::{Image, Level, PieceRecognizer, slice_board};
        use crate::vision_performance;
        use super::arrows::Arrow;
        
        static LIVE_RECOGNIZER: OnceLock<Result<Mutex<PieceRecognizer>, String>> = OnceLock::new();
        
        #[derive(Clone, Debug)]
        pub struct VisionObservation {
            pub board: [u8; 64], // canonical a1..h8
            pub square_confidences: [f32; 64],
            pub square_margins: [f32; 64],
            pub overall_confidence: f32,
            pub grid_score: f64,
            pub orientation: String,
            pub left: i32,
            pub top: i32,
            pub size: i32,
        }
        
        fn recognizer() -> Option<&'static Mutex<PieceRecognizer>> {
            LIVE_RECOGNIZER.get_or_init(|| PieceRecognizer::with_threads(1).map(Mutex::new)
                .map_err(|e| e.to_string())).as_ref().ok()
        }

        // V Cache is a persistent-per-session recognition memory, not a tiny
        // one-frame memoization table. The larger fixed pool is bounded and does
        // not perform runtime/adaptive memory-budget calculations.
        const SQUARE_CACHE_MAX_BYTES: usize = 32 * 1024 * 1024;
        const SQUARE_CACHE_MAX_VARIANTS_PER_SQUARE: usize = 8;
        const SQUARE_CACHE_STALE_AFTER_SCANS: u64 = 900;
        const SQUARE_CACHE_MAINTENANCE_INTERVAL: u64 = 120;
        // Bump these independently when the model/class mapping or tile preprocessing changes.
        const SQUARE_RECOGNITION_MODEL_VERSION: u32 = 1;
        const SQUARE_RECOGNITION_PREPROCESS_VERSION: u32 = 3;
        const FULL_RECOGNITION_INTERVAL: u64 = 60;
        const FULL_RECOGNITION_GROUP_SIZE: usize = 8;
        const APR_MAX_SQUARES_PER_SCAN: usize = 16;
        const APR_CACHEABLE_CONFIDENCE: f32 = 0.82;
        const APR_CACHEABLE_MARGIN: f32 = 0.16;
        const APR_CONFIDENCE_THRESHOLD: f32 = 0.82;
        const APR_MARGIN_THRESHOLD: f32 = 0.16;

        #[derive(Clone, Copy, Debug, PartialEq, Eq)]
        struct VisionGeometryKey {
            frame_width: usize,
            frame_height: usize,
            left: usize,
            top: usize,
            right: usize,
            bottom: usize,
            direct_crop: bool,
        }

        #[derive(Clone)]
        struct SquareCacheEntry {
            width: usize,
            height: usize,
            channels: usize,
            model_version: u32,
            preprocess_version: u32,
            sampled_fingerprint: u64,
            /// Coarse visual descriptor used only to reject obviously incompatible variants.
            /// Exact pixels remain mandatory before a cached classification can be reused.
            visual_descriptor: [u8; 16],
            pixels: Vec<u8>,
            result: (Option<char>, f32, f32),
            sequence: u64,
            last_used_sequence: u64,
            hit_count: u32,
        }

        struct SquareRecognitionCache {
            // A bounded set of exact crop variants per visual square tolerates small
            // board-geometry and scale oscillations without abandoning useful cache entries.
            entries: Vec<Vec<SquareCacheEntry>>,
            bytes: usize,
        }

        impl Default for SquareRecognitionCache {
            fn default() -> Self {
                Self {
                    entries: (0..64).map(|_| Vec::with_capacity(SQUARE_CACHE_MAX_VARIANTS_PER_SQUARE)).collect(),
                    bytes: 0,
                }
            }
        }

        impl SquareRecognitionCache {
            fn lookup(
                &mut self,
                index: usize,
                image: &Image,
                sampled_fingerprint: u64,
                sequence: u64,
            ) -> Option<(Option<char>, f32, f32)> {
                let bucket = self.entries.get_mut(index)?;
                let mut fingerprint_candidate_seen = false;
                let mut image_descriptor = None;
                for entry in bucket.iter_mut() {
                    if entry.width != image.width || entry.height != image.height ||
                        entry.channels != image.channels ||
                        entry.model_version != SQUARE_RECOGNITION_MODEL_VERSION ||
                        entry.preprocess_version != SQUARE_RECOGNITION_PREPROCESS_VERSION {
                        continue;
                    }
                    if entry.sampled_fingerprint != sampled_fingerprint { continue; }
                    let descriptor = *image_descriptor.get_or_insert_with(|| visual_descriptor(image));
                    if visual_descriptor_distance(&entry.visual_descriptor, &descriptor) != 0 { continue; }
                    fingerprint_candidate_seen = true;
                    // Fingerprints are rejection filters only. Exact bytes always decide a hit.
                    vision_performance().square_cache_exact_checks.fetch_add(1, Ordering::Relaxed);
                    if entry.pixels.as_slice() == image.data.as_slice() {
                        entry.last_used_sequence = entry.last_used_sequence.max(sequence);
                        entry.hit_count = entry.hit_count.saturating_add(1);
                        return Some(entry.result);
                    }
                }
                if !bucket.is_empty() && !fingerprint_candidate_seen {
                    vision_performance().square_cache_fingerprint_rejects.fetch_add(1, Ordering::Relaxed);
                }
                None
            }

            fn store(
                &mut self,
                index: usize,
                image: &Image,
                result: (Option<char>, f32, f32),
                sequence: u64,
                sampled_fingerprint: u64,
            ) {
                if index >= 64 || image.channels != 1 || image.data.is_empty() ||
                    image.data.len() > SQUARE_CACHE_MAX_BYTES ||
                    !result.1.is_finite() || !(0.0..=1.0).contains(&result.1) ||
                    !result.2.is_finite() || !(0.0..=1.0).contains(&result.2) ||
                    result.0.is_some_and(|piece| !b".PNBRQKpnbrqk".contains(&(piece as u8))) {
                    return;
                }

                // A late result from an older scan must not displace a newer variant.
                if self.entries[index].iter().any(|entry| entry.sequence > sequence) {
                    return;
                }
                let image_descriptor = visual_descriptor(image);

                if let Some(entry) = self.entries[index].iter_mut().find(|entry| {
                    entry.width == image.width && entry.height == image.height &&
                        entry.channels == image.channels &&
                        entry.model_version == SQUARE_RECOGNITION_MODEL_VERSION &&
                        entry.preprocess_version == SQUARE_RECOGNITION_PREPROCESS_VERSION &&
                        entry.sampled_fingerprint == sampled_fingerprint &&
                        entry.visual_descriptor == image_descriptor &&
                        entry.pixels.as_slice() == image.data.as_slice()
                }) {
                    if entry.sequence > sequence { return; }
                    entry.result = result;
                    entry.sequence = sequence;
                    entry.last_used_sequence = sequence;
                    return;
                }

                let needed = image.data.len();
                if self.entries[index].len() >= SQUARE_CACHE_MAX_VARIANTS_PER_SQUARE {
                    if !self.remove_ranked_victim(Some(index), sequence) {
                        return;
                    }
                }

                while self.bytes.saturating_add(needed) > SQUARE_CACHE_MAX_BYTES {
                    if !self.remove_ranked_victim(None, sequence) {
                        break;
                    }
                }

                if self.bytes.saturating_add(needed) <= SQUARE_CACHE_MAX_BYTES {
                    self.entries[index].push(SquareCacheEntry {
                        width: image.width,
                        height: image.height,
                        channels: image.channels,
                        model_version: SQUARE_RECOGNITION_MODEL_VERSION,
                        preprocess_version: SQUARE_RECOGNITION_PREPROCESS_VERSION,
                        sampled_fingerprint,
                        visual_descriptor: image_descriptor,
                        pixels: image.data.clone(),
                        result,
                        sequence,
                        last_used_sequence: sequence,
                        hit_count: 0,
                    });
                    self.bytes += needed;
                }
                vision_performance().square_cache_bytes.store(self.bytes as u64, Ordering::Relaxed);
            }
        }

        impl SquareRecognitionCache {
            /// Periodic maintenance removes entries that have not been reused for
            /// a long time. It is intentionally amortized and never runs per square.
            fn prune_stale(&mut self, sequence: u64) -> usize {
                let mut removed = 0usize;
                for bucket in &mut self.entries {
                    let before = bucket.len();
                    bucket.retain(|entry| {
                        sequence.saturating_sub(entry.last_used_sequence)
                            <= SQUARE_CACHE_STALE_AFTER_SCANS
                    });
                    removed = removed.saturating_add(before.saturating_sub(bucket.len()));
                }
                if removed > 0 {
                    self.bytes = self.entries.iter().flatten()
                        .map(|entry| entry.pixels.len())
                        .sum();
                    vision_performance().square_cache_evictions
                        .fetch_add(removed as u64, Ordering::Relaxed);
                    vision_performance().square_cache_bytes
                        .store(self.bytes as u64, Ordering::Relaxed);
                }
                removed
            }

        }

        /// Builds a deterministic, low-cost descriptor from a 4x4 grid of local
        /// luminance samples. It is a cache candidate filter, never a recognition result.
        fn visual_descriptor(image: &Image) -> [u8; 16] {
            let mut descriptor = [0u8; 16];
            if image.width == 0 || image.height == 0 || image.channels == 0 || image.data.is_empty() {
                return descriptor;
            }
            for gy in 0..4usize {
                for gx in 0..4usize {
                    let x = ((gx * 2 + 1) * image.width / 8).min(image.width - 1);
                    let y = ((gy * 2 + 1) * image.height / 8).min(image.height - 1);
                    let offset = (y * image.width + x).saturating_mul(image.channels);
                    descriptor[gy * 4 + gx] = image.data.get(offset).copied().unwrap_or(0);
                }
            }
            descriptor
        }

        /// Hamming-like byte distance for coarse descriptors. Kept available for
        /// diagnostics and future multi-variant lookup policies.
        fn visual_descriptor_distance(left: &[u8; 16], right: &[u8; 16]) -> u16 {
            left.iter().zip(right.iter())
                .map(|(a, b)| (a.abs_diff(*b) > 24) as u16)
                .sum()
        }

        fn sampled_visual_fingerprint(image: &Image) -> u64 {
            let mut hash = 0xcbf29ce484222325u64;
            hash ^= image.width as u64;
            hash = hash.wrapping_mul(0x100000001b3);
            hash ^= image.height as u64;
            hash = hash.wrapping_mul(0x100000001b3);
            hash ^= image.channels as u64;
            hash = hash.wrapping_mul(0x100000001b3);
            let length = image.data.len();
            if length == 0 { return hash; }
            // 32 evenly distributed samples form a quick negative filter, not a unique key.
            for sample in 0..32usize {
                let index = sample.saturating_mul(length - 1) / 31;
                hash ^= u64::from(image.data[index]);
                hash = hash.wrapping_mul(0x100000001b3);
            }
            hash
        }

        fn should_force_square_recognition(scan_sequence: u64, index: usize) -> bool {
            if index >= 64 || FULL_RECOGNITION_INTERVAL == 0 {
                return false;
            }
            let sequence_in_cycle = scan_sequence.saturating_sub(1) % FULL_RECOGNITION_INTERVAL;
            let group = sequence_in_cycle * FULL_RECOGNITION_GROUP_SIZE as u64
                / FULL_RECOGNITION_INTERVAL;
            let previous_group = if sequence_in_cycle == 0 {
                FULL_RECOGNITION_GROUP_SIZE as u64 - 1
            } else {
                (sequence_in_cycle - 1) * FULL_RECOGNITION_GROUP_SIZE as u64
                    / FULL_RECOGNITION_INTERVAL
            };
            group != previous_group && index % FULL_RECOGNITION_GROUP_SIZE == group as usize
        }

        // ---------------------------------------------------------------------
        // V Cache temporal memory layer.
        //
        // This layer records what the recognizer actually observed over time. It
        // never substitutes a remembered label for a fresh classifier result.
        // Its purpose is to expose stable/changed/uncertain square information to
        // downstream validation and to make cache effectiveness measurable.
        // ---------------------------------------------------------------------

        #[cfg(test)]
        const V_CACHE_BOARD_HISTORY: usize = 12;
        #[cfg(test)]
        const V_CACHE_APPEARANCE_VARIANTS: usize = 6;
        #[cfg(test)]
        const V_CACHE_CONFIDENCE_WINDOW: usize = 16;
        #[cfg(test)]
        const V_CACHE_STABLE_OBSERVATIONS: u16 = 2;
        #[cfg(test)]
        const V_CACHE_VARIANT_DISTANCE_LIMIT: u16 = 5;

        #[derive(Clone, Copy, Debug, Default, PartialEq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheSquareMemory {
            last_piece: Option<char>,
            last_confidence: f32,
            last_margin: f32,
            confidence_ema: f32,
            margin_ema: f32,
            observations: u16,
            consecutive_same: u16,
            consecutive_disagreement: u16,
            change_count: u32,
            last_seen_sequence: u64,
            last_change_sequence: u64,
            last_fingerprint: u64,
            visual_descriptor: [u8; 16],
            verified: bool,
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheSquareDelta {
            changed: bool,
            piece_changed: bool,
            appearance_changed: bool,
            stable: bool,
            uncertain: bool,
            consecutive_same: u16,
            change_count: u32,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheBoardSnapshot {
            sequence: u64,
            board: [u8; 64],
            fingerprint: u64,
            changed_mask: u64,
            uncertain_mask: u64,
            confidence_sum_milli: u32,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheBoardSnapshot {
            fn default() -> Self {
                Self {
                    sequence: 0,
                    board: [b'.'; 64],
                    fingerprint: 0,
                    changed_mask: 0,
                    uncertain_mask: 0,
                    confidence_sum_milli: 0,
                }
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheAppearanceVariant {
            piece: u8,
            descriptor: [u8; 16],
            observations: u16,
            last_seen_sequence: u64,
            confidence_milli: u16,
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheConfidenceWindow {
            values: [u16; V_CACHE_CONFIDENCE_WINDOW],
            cursor: usize,
            len: usize,
            sum: u64,
            low_count: u16,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheConfidenceWindow {
            fn push(&mut self, confidence: f32) {
                let value = (confidence.clamp(0.0, 1.0) * 1000.0).round() as u16;
                if self.len == V_CACHE_CONFIDENCE_WINDOW {
                    let old = self.values[self.cursor];
                    self.sum = self.sum.saturating_sub(old as u64);
                    if old < 700 { self.low_count = self.low_count.saturating_sub(1); }
                } else {
                    self.len += 1;
                }
                self.values[self.cursor] = value;
                self.sum = self.sum.saturating_add(value as u64);
                if value < 700 { self.low_count = self.low_count.saturating_add(1); }
                self.cursor = (self.cursor + 1) % V_CACHE_CONFIDENCE_WINDOW;
            }

            fn mean(&self) -> f32 {
                if self.len == 0 { 0.0 } else {
                    self.sum as f32 / (self.len as f32 * 1000.0)
                }
            }

            fn low_ratio(&self) -> f32 {
                if self.len == 0 { 0.0 } else {
                    self.low_count as f32 / self.len as f32
                }
            }

            fn clear(&mut self) {
                *self = Self::default();
            }
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheTemporalMemory {
            squares: [VCacheSquareMemory; 64],
            confidence: [VCacheConfidenceWindow; 64],
            appearances: Vec<VCacheAppearanceVariant>,
            piece_identity: VCachePieceIdentityMemory,
            board_history: Vec<VCacheBoardSnapshot>,
            last_board: Option<[u8; 64]>,
            last_sequence: u64,
            total_observations: u64,
            total_square_changes: u64,
            total_uncertain_observations: u64,
            total_appearance_matches: u64,
            total_appearance_misses: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheTemporalMemory {
            fn default() -> Self {
                Self {
                    squares: [VCacheSquareMemory::default(); 64],
                    confidence: [VCacheConfidenceWindow::default(); 64],
                    appearances: Vec::with_capacity(12 * V_CACHE_APPEARANCE_VARIANTS),
                    piece_identity: VCachePieceIdentityMemory::default(),
                    board_history: Vec::with_capacity(V_CACHE_BOARD_HISTORY),
                    last_board: None,
                    last_sequence: 0,
                    total_observations: 0,
                    total_square_changes: 0,
                    total_uncertain_observations: 0,
                    total_appearance_matches: 0,
                    total_appearance_misses: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheTemporalMemory {
            #[cfg(test)]
            #[allow(dead_code)]
            fn reset(&mut self) {
                *self = Self::default();
            }

            fn observe(
                &mut self,
                classified: &[(Option<char>, f32, f32); 64],
                images: &[Image],
                sequence: u64,
            ) -> [VCacheSquareDelta; 64] {
                let mut deltas = [VCacheSquareDelta::default(); 64];
                if sequence == 0 || sequence < self.last_sequence || images.len() != 64 {
                    return deltas;
                }
                self.total_observations = self.total_observations.saturating_add(1);
                self.last_sequence = sequence;
                let mut board = [b'.'; 64];
                let mut changed_mask = 0u64;
                let mut uncertain_mask = 0u64;
                let mut confidence_sum_milli = 0u32;

                for index in 0..64 {
                    let (piece, confidence, margin) = classified[index];
                    let piece = piece.filter(|value| b".PNBRQKpnbrqk".contains(&(*value as u8)));
                    let confidence = if confidence.is_finite() { confidence.clamp(0.0, 1.0) } else { 0.0 };
                    let margin = if margin.is_finite() { margin.clamp(0.0, 1.0) } else { 0.0 };
                    let descriptor = visual_descriptor(&images[index]);
                    let fingerprint = sampled_visual_fingerprint(&images[index]);
                    let memory = &mut self.squares[index];
                    let first = memory.observations == 0;
                    let piece_changed = !first && memory.last_piece != piece;
                    let appearance_changed = !first && memory.visual_descriptor != descriptor;
                    let changed = piece_changed || appearance_changed;
                    let uncertain = piece.is_none() || confidence < APR_CONFIDENCE_THRESHOLD ||
                        margin < APR_MARGIN_THRESHOLD;
                    if changed {
                        memory.change_count = memory.change_count.saturating_add(1);
                        memory.last_change_sequence = sequence;
                        self.total_square_changes = self.total_square_changes.saturating_add(1);
                        memory.consecutive_same = 0;
                    } else if !first {
                        // The first observation establishes a baseline; only later
                        // matching frames count toward temporal stability.
                        memory.consecutive_same = memory.consecutive_same.saturating_add(1);
                    }
                    if uncertain {
                        memory.consecutive_disagreement = memory.consecutive_disagreement.saturating_add(1);
                        self.total_uncertain_observations = self.total_uncertain_observations.saturating_add(1);
                        uncertain_mask |= 1u64 << index;
                    } else {
                        memory.consecutive_disagreement = 0;
                    }
                    let alpha = if first { 1.0 } else { 0.25 };
                    memory.confidence_ema = memory.confidence_ema * (1.0 - alpha) + confidence * alpha;
                    memory.margin_ema = memory.margin_ema * (1.0 - alpha) + margin * alpha;
                    memory.last_piece = piece;
                    memory.last_confidence = confidence;
                    memory.last_margin = margin;
                    memory.last_seen_sequence = sequence;
                    memory.last_fingerprint = fingerprint;
                    memory.visual_descriptor = descriptor;
                    memory.observations = memory.observations.saturating_add(1);
                    memory.verified = !uncertain && memory.consecutive_same >= V_CACHE_STABLE_OBSERVATIONS;
                    self.confidence[index].push(confidence);
                    confidence_sum_milli = confidence_sum_milli.saturating_add(
                        (confidence * 1000.0).round() as u32
                    );
                    board[index] = piece.unwrap_or('.') as u8;
                    if changed { changed_mask |= 1u64 << index; }
                    deltas[index] = VCacheSquareDelta {
                        changed,
                        piece_changed,
                        appearance_changed,
                        stable: memory.verified,
                        uncertain,
                        consecutive_same: memory.consecutive_same,
                        change_count: memory.change_count,
                    };
                    if let Some(piece) = piece {
                        let stable_observation = memory.verified;
                        self.observe_appearance(piece as u8, descriptor, confidence, sequence);
                        self.piece_identity.observe(
                            piece, confidence, margin, sequence, stable_observation
                        );
                    }
                }

                let fingerprint = board_fingerprint(&board);
                let snapshot = VCacheBoardSnapshot {
                    sequence,
                    board,
                    fingerprint,
                    changed_mask,
                    uncertain_mask,
                    confidence_sum_milli,
                };
                self.push_board_snapshot(snapshot);
                self.last_board = Some(board);
                deltas
            }

            fn observe_appearance(
                &mut self,
                piece: u8,
                descriptor: [u8; 16],
                confidence: f32,
                sequence: u64,
            ) {
                if let Some(variant) = self.appearances.iter_mut().find(|variant| {
                    variant.piece == piece &&
                        visual_descriptor_distance(&variant.descriptor, &descriptor)
                            <= V_CACHE_VARIANT_DISTANCE_LIMIT
                }) {
                    variant.observations = variant.observations.saturating_add(1);
                    variant.last_seen_sequence = sequence;
                    let sample = (confidence.clamp(0.0, 1.0) * 1000.0).round() as u16;
                    variant.confidence_milli = ((variant.confidence_milli as u32 * 3 + sample as u32) / 4) as u16;
                    self.total_appearance_matches = self.total_appearance_matches.saturating_add(1);
                    return;
                }
                self.total_appearance_misses = self.total_appearance_misses.saturating_add(1);
                let count_for_piece = self.appearances.iter().filter(|variant| variant.piece == piece).count();
                if count_for_piece >= V_CACHE_APPEARANCE_VARIANTS {
                    if let Some(victim) = self.appearances.iter().enumerate()
                        .filter(|(_, variant)| variant.piece == piece)
                        .min_by_key(|(_, variant)| (variant.observations, variant.last_seen_sequence))
                        .map(|(index, _)| index) {
                        self.appearances.remove(victim);
                    }
                }
                self.appearances.push(VCacheAppearanceVariant {
                    piece,
                    descriptor,
                    observations: 1,
                    last_seen_sequence: sequence,
                    confidence_milli: (confidence.clamp(0.0, 1.0) * 1000.0).round() as u16,
                });
            }

            fn push_board_snapshot(&mut self, snapshot: VCacheBoardSnapshot) {
                if self.board_history.len() == V_CACHE_BOARD_HISTORY {
                    self.board_history.remove(0);
                }
                self.board_history.push(snapshot);
            }

            fn latest_snapshot(&self) -> Option<&VCacheBoardSnapshot> {
                self.board_history.last()
            }

            fn snapshot_by_fingerprint(&self, fingerprint: u64) -> Option<&VCacheBoardSnapshot> {
                self.board_history.iter().rev().find(|snapshot| snapshot.fingerprint == fingerprint)
            }

            fn square_memory(&self, index: usize) -> Option<&VCacheSquareMemory> {
                self.squares.get(index)
            }

            fn square_confidence_mean(&self, index: usize) -> Option<f32> {
                self.confidence.get(index).map(VCacheConfidenceWindow::mean)
            }

            fn square_low_confidence_ratio(&self, index: usize) -> Option<f32> {
                self.confidence.get(index).map(VCacheConfidenceWindow::low_ratio)
            }

            fn appearance_variant_count(&self, piece: char) -> usize {
                self.appearances.iter().filter(|variant| variant.piece == piece as u8).count()
            }

            fn diagnostics(&self) -> VCacheTemporalDiagnostics {
                VCacheTemporalDiagnostics {
                    observations: self.total_observations,
                    square_changes: self.total_square_changes,
                    uncertain_observations: self.total_uncertain_observations,
                    appearance_matches: self.total_appearance_matches,
                    appearance_misses: self.total_appearance_misses,
                    board_history_len: self.board_history.len(),
                    appearance_variants: self.appearances.len(),
                    cache_confidence_mean: if self.confidence.iter().map(VCacheConfidenceWindow::mean).sum::<f32>() > 0.0 {
                        self.confidence.iter().map(VCacheConfidenceWindow::mean).sum::<f32>() / 64.0
                    } else { 0.0 },
                }
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheTransition {
            from_fingerprint: u64,
            to_fingerprint: u64,
            from_sequence: u64,
            to_sequence: u64,
            changed_squares: u8,
            uncertain_squares: u8,
            accepted_as_stable: bool,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheTransitionLedger {
            entries: Vec<VCacheTransition>,
            total_transitions: u64,
            repeated_transitions: u64,
            high_change_transitions: u64,
            uncertain_transitions: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheTransitionLedger {
            fn default() -> Self {
                Self {
                    entries: Vec::with_capacity(V_CACHE_BOARD_HISTORY),
                    total_transitions: 0,
                    repeated_transitions: 0,
                    high_change_transitions: 0,
                    uncertain_transitions: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheTransitionLedger {
            fn record(&mut self, previous: &VCacheBoardSnapshot, next: &VCacheBoardSnapshot) {
                if next.sequence <= previous.sequence { return; }
                let changed = next.changed_mask.count_ones().min(64) as u8;
                let uncertain = next.uncertain_mask.count_ones().min(64) as u8;
                let accepted = changed <= 4 && uncertain <= 8;
                let transition = VCacheTransition {
                    from_fingerprint: previous.fingerprint,
                    to_fingerprint: next.fingerprint,
                    from_sequence: previous.sequence,
                    to_sequence: next.sequence,
                    changed_squares: changed,
                    uncertain_squares: uncertain,
                    accepted_as_stable: accepted,
                };
                if self.entries.iter().any(|entry| {
                    entry.from_fingerprint == transition.from_fingerprint &&
                        entry.to_fingerprint == transition.to_fingerprint
                }) {
                    self.repeated_transitions = self.repeated_transitions.saturating_add(1);
                }
                if changed > 4 {
                    self.high_change_transitions = self.high_change_transitions.saturating_add(1);
                }
                if uncertain > 8 {
                    self.uncertain_transitions = self.uncertain_transitions.saturating_add(1);
                }
                self.total_transitions = self.total_transitions.saturating_add(1);
                if self.entries.len() == V_CACHE_BOARD_HISTORY { self.entries.remove(0); }
                self.entries.push(transition);
            }

            fn find(&self, from: u64, to: u64) -> Option<&VCacheTransition> {
                self.entries.iter().rev().find(|entry| {
                    entry.from_fingerprint == from && entry.to_fingerprint == to
                })
            }

            fn recent_change_average(&self) -> f32 {
                if self.entries.is_empty() { return 0.0; }
                self.entries.iter().map(|entry| entry.changed_squares as u32).sum::<u32>() as f32
                    / self.entries.len() as f32
            }

            fn clear(&mut self) {
                self.entries.clear();
                self.total_transitions = 0;
                self.repeated_transitions = 0;
                self.high_change_transitions = 0;
                self.uncertain_transitions = 0;
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheGeometryRecord {
            key: Option<VisionGeometryKey>,
            observations: u32,
            last_seen_sequence: u64,
            changes_after: u32,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheGeometryMemory {
            records: Vec<VCacheGeometryRecord>,
            active: Option<VisionGeometryKey>,
            total_changes: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheGeometryMemory {
            fn default() -> Self {
                Self {
                    records: Vec::with_capacity(16),
                    active: None,
                    total_changes: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheGeometryMemory {
            fn observe(&mut self, key: VisionGeometryKey, sequence: u64) -> bool {
                if self.active == Some(key) {
                    if let Some(record) = self.records.iter_mut().find(|record| record.key == Some(key)) {
                        record.observations = record.observations.saturating_add(1);
                        record.last_seen_sequence = sequence;
                    }
                    return false;
                }
                let changed = self.active.is_some();
                if changed {
                    self.total_changes = self.total_changes.saturating_add(1);
                    if let Some(previous) = self.records.iter_mut().find(|record| record.key == self.active) {
                        previous.changes_after = previous.changes_after.saturating_add(1);
                    }
                }
                self.active = Some(key);
                if let Some(record) = self.records.iter_mut().find(|record| record.key == Some(key)) {
                    record.observations = record.observations.saturating_add(1);
                    record.last_seen_sequence = sequence;
                } else {
                    if self.records.len() >= 16 {
                        if let Some(victim) = self.records.iter().enumerate()
                            .min_by_key(|(_, record)| (record.observations, record.last_seen_sequence))
                            .map(|(index, _)| index) {
                            self.records.remove(victim);
                        }
                    }
                    self.records.push(VCacheGeometryRecord {
                        key: Some(key), observations: 1, last_seen_sequence: sequence, changes_after: 0,
                    });
                }
                changed
            }

            fn frequency(&self, key: VisionGeometryKey) -> u32 {
                self.records.iter().find(|record| record.key == Some(key))
                    .map(|record| record.observations).unwrap_or(0)
            }

            fn most_frequent(&self) -> Option<VisionGeometryKey> {
                self.records.iter().max_by_key(|record| record.observations)
                    .and_then(|record| record.key)
            }

            fn clear(&mut self) {
                self.records.clear();
                self.active = None;
                self.total_changes = 0;
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheSquareChangeSummary {
            changed_mask: u64,
            uncertain_mask: u64,
            stable_mask: u64,
            piece_change_count: u8,
            appearance_change_count: u8,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheSquareChangeSummary {
            fn from_deltas(deltas: &[VCacheSquareDelta; 64]) -> Self {
                let mut summary = Self::default();
                for (index, delta) in deltas.iter().enumerate() {
                    let bit = 1u64 << index;
                    if delta.changed { summary.changed_mask |= bit; }
                    if delta.uncertain { summary.uncertain_mask |= bit; }
                    if delta.stable { summary.stable_mask |= bit; }
                    if delta.piece_changed {
                        summary.piece_change_count = summary.piece_change_count.saturating_add(1);
                    }
                    if delta.appearance_changed {
                        summary.appearance_change_count = summary.appearance_change_count.saturating_add(1);
                    }
                }
                summary
            }

            fn changed_count(&self) -> u32 { self.changed_mask.count_ones() }
            fn uncertain_count(&self) -> u32 { self.uncertain_mask.count_ones() }
            fn stable_count(&self) -> u32 { self.stable_mask.count_ones() }

            fn is_quiet(&self) -> bool {
                self.changed_mask == 0 && self.uncertain_count() <= 2
            }

            fn needs_rescan(&self) -> bool {
                self.uncertain_count() > 8 || self.piece_change_count > 4
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        struct VCacheLookupStats {
            hits: u64,
            misses: u64,
            #[cfg(test)]
            exact_pixel_checks: u64,
            #[cfg(test)]
            fingerprint_rejects: u64,
            #[cfg(test)]
            stale_rejects: u64,
            invalidation_count: u64,
        }

        impl VCacheLookupStats {
            #[cfg(test)]
            fn hit_rate(&self) -> f32 {
                let total = self.hits.saturating_add(self.misses);
                if total == 0 { 0.0 } else { self.hits as f32 / total as f32 }
            }

            fn record_hit(&mut self) { self.hits = self.hits.saturating_add(1); }
            fn record_miss(&mut self) { self.misses = self.misses.saturating_add(1); }
            #[cfg(test)]
            #[allow(dead_code)]
            fn record_exact_check(&mut self) { self.exact_pixel_checks = self.exact_pixel_checks.saturating_add(1); }
            #[cfg(test)]
            #[allow(dead_code)]
            fn record_fingerprint_reject(&mut self) { self.fingerprint_rejects = self.fingerprint_rejects.saturating_add(1); }
            #[cfg(test)]
            #[allow(dead_code)]
            fn record_stale_reject(&mut self) { self.stale_rejects = self.stale_rejects.saturating_add(1); }
            fn record_invalidation(&mut self) { self.invalidation_count = self.invalidation_count.saturating_add(1); }
            #[cfg(test)]
            fn reset(&mut self) { *self = Self::default(); }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        enum VCacheSquareEventKind {
            #[default]
            FirstObservation,
            StableObservation,
            PieceIdentityChanged,
            AppearanceChanged,
            EmptySquareDetected,
            UncertainObservation,
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheSquareEvent {
            sequence: u64,
            square: u8,
            kind: VCacheSquareEventKind,
            piece_before: u8,
            piece_after: u8,
            confidence_milli: u16,
            margin_milli: u16,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheSquareEventHistory {
            events: [VCacheSquareEvent; 32],
            cursor: usize,
            len: usize,
            total_events: u64,
            dropped_events: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheSquareEventHistory {
            fn default() -> Self {
                Self {
                    events: [VCacheSquareEvent::default(); 32],
                    cursor: 0,
                    len: 0,
                    total_events: 0,
                    dropped_events: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheSquareEventHistory {
            fn push(&mut self, event: VCacheSquareEvent) {
                if self.len == self.events.len() {
                    self.dropped_events = self.dropped_events.saturating_add(1);
                } else {
                    self.len += 1;
                }
                self.events[self.cursor] = event;
                self.cursor = (self.cursor + 1) % self.events.len();
                self.total_events = self.total_events.saturating_add(1);
            }

            fn newest(&self, offset: usize) -> Option<&VCacheSquareEvent> {
                if offset >= self.len { return None; }
                let index = (self.cursor + self.events.len() - 1 - offset) % self.events.len();
                self.events.get(index)
            }

            fn count_kind(&self, kind: VCacheSquareEventKind) -> usize {
                (0..self.len).filter(|offset| {
                    self.newest(*offset).is_some_and(|event| event.kind == kind)
                }).count()
            }

            fn clear(&mut self) {
                *self = Self::default();
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheRescanCandidate {
            square: u8,
            priority: u16,
            reason_mask: u8,
            last_scheduled_sequence: u64,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheUncertaintyScheduler {
            candidates: [Option<VCacheRescanCandidate>; 64],
            scheduled_total: u64,
            deferred_total: u64,
            completed_total: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheUncertaintyScheduler {
            fn default() -> Self {
                Self {
                    candidates: [None; 64],
                    scheduled_total: 0,
                    deferred_total: 0,
                    completed_total: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheUncertaintyScheduler {
            fn update(&mut self, deltas: &[VCacheSquareDelta; 64], sequence: u64) {
                for (index, delta) in deltas.iter().enumerate() {
                    let mut reason = 0u8;
                    if delta.uncertain { reason |= 1; }
                    if delta.piece_changed { reason |= 2; }
                    if delta.appearance_changed { reason |= 4; }
                    if delta.consecutive_same == 0 && delta.changed { reason |= 8; }
                    if reason == 0 {
                        if self.candidates[index].is_some() {
                            self.candidates[index] = None;
                            self.completed_total = self.completed_total.saturating_add(1);
                        }
                        continue;
                    }
                    let priority = (delta.uncertain as u16 * 800)
                        .saturating_add(delta.piece_changed as u16 * 500)
                        .saturating_add(delta.appearance_changed as u16 * 200)
                        .saturating_add((delta.change_count.min(255)) as u16);
                    if self.candidates[index].is_none() {
                        self.scheduled_total = self.scheduled_total.saturating_add(1);
                    }
                    self.candidates[index] = Some(VCacheRescanCandidate {
                        square: index as u8,
                        priority,
                        reason_mask: reason,
                        last_scheduled_sequence: sequence,
                    });
                }
            }

            fn next_batch(&mut self, limit: usize) -> Vec<VCacheRescanCandidate> {
                let mut selected: Vec<VCacheRescanCandidate> =
                    self.candidates.iter().flatten().copied().collect();
                selected.sort_by(|left, right| {
                    right.priority.cmp(&left.priority)
                        .then_with(|| left.last_scheduled_sequence.cmp(&right.last_scheduled_sequence))
                        .then_with(|| left.square.cmp(&right.square))
                });
                selected.truncate(limit.min(64));
                self.deferred_total = self.deferred_total.saturating_add(
                    self.candidates.iter().flatten().count().saturating_sub(selected.len()) as u64
                );
                selected
            }

            fn mark_completed(&mut self, square: usize) -> bool {
                let Some(slot) = self.candidates.get_mut(square) else { return false; };
                if slot.take().is_some() {
                    self.completed_total = self.completed_total.saturating_add(1);
                    true
                } else { false }
            }

            fn pending_mask(&self) -> u64 {
                self.candidates.iter().enumerate().fold(0u64, |mask, (index, candidate)| {
                    if candidate.is_some() { mask | (1u64 << index) } else { mask }
                })
            }

            fn clear(&mut self) {
                *self = Self::default();
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheBoardArchiveEntry {
            fingerprint: u64,
            first_seen_sequence: u64,
            last_seen_sequence: u64,
            occurrences: u16,
            changed_from_previous: u8,
            uncertainty_at_capture: u8,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheBoardStateArchive {
            entries: Vec<VCacheBoardArchiveEntry>,
            repeated_state_hits: u64,
            unique_states: u64,
            transitions: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheBoardStateArchive {
            fn default() -> Self {
                Self {
                    entries: Vec::with_capacity(96),
                    repeated_state_hits: 0,
                    unique_states: 0,
                    transitions: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheBoardStateArchive {
            fn observe(&mut self, snapshot: &VCacheBoardSnapshot) -> bool {
                if let Some(entry) = self.entries.iter_mut()
                    .find(|entry| entry.fingerprint == snapshot.fingerprint) {
                    entry.last_seen_sequence = snapshot.sequence;
                    entry.occurrences = entry.occurrences.saturating_add(1);
                    entry.changed_from_previous = snapshot.changed_mask.count_ones().min(64) as u8;
                    entry.uncertainty_at_capture = snapshot.uncertain_mask.count_ones().min(64) as u8;
                    self.repeated_state_hits = self.repeated_state_hits.saturating_add(1);
                    return true;
                }
                if self.entries.len() >= 96 {
                    if let Some(victim) = self.entries.iter().enumerate()
                        .min_by_key(|(_, entry)| (entry.occurrences, entry.last_seen_sequence))
                        .map(|(index, _)| index) {
                        self.entries.remove(victim);
                    }
                }
                self.entries.push(VCacheBoardArchiveEntry {
                    fingerprint: snapshot.fingerprint,
                    first_seen_sequence: snapshot.sequence,
                    last_seen_sequence: snapshot.sequence,
                    occurrences: 1,
                    changed_from_previous: snapshot.changed_mask.count_ones().min(64) as u8,
                    uncertainty_at_capture: snapshot.uncertain_mask.count_ones().min(64) as u8,
                });
                self.unique_states = self.unique_states.saturating_add(1);
                false
            }

            fn find(&self, fingerprint: u64) -> Option<&VCacheBoardArchiveEntry> {
                self.entries.iter().find(|entry| entry.fingerprint == fingerprint)
            }

            fn most_repeated(&self) -> Option<&VCacheBoardArchiveEntry> {
                self.entries.iter().max_by_key(|entry| entry.occurrences)
            }

            fn clear(&mut self) {
                self.entries.clear();
                self.repeated_state_hits = 0;
                self.unique_states = 0;
                self.transitions = 0;
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCachePieceMovement {
            from_square: u8,
            to_square: u8,
            piece: u8,
            confidence_milli: u16,
            sequence: u64,
            corroborated: bool,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheMovementHistory {
            movements: Vec<VCachePieceMovement>,
            candidate_pairs: u64,
            corroborated_pairs: u64,
            rejected_pairs: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheMovementHistory {
            fn default() -> Self {
                Self {
                    movements: Vec::with_capacity(32),
                    candidate_pairs: 0,
                    corroborated_pairs: 0,
                    rejected_pairs: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheMovementHistory {
            fn compare_boards(
                &mut self,
                previous: &[u8; 64],
                current: &[u8; 64],
                confidences: &[f32; 64],
                sequence: u64,
            ) -> Vec<VCachePieceMovement> {
                let mut emptied = Vec::with_capacity(8);
                let mut filled = Vec::with_capacity(8);
                for index in 0..64 {
                    if previous[index] != current[index] {
                        if previous[index] != b'.' { emptied.push(index); }
                        if current[index] != b'.' { filled.push(index); }
                    }
                }
                let mut candidates = Vec::new();
                'candidate_search: for from in &emptied {
                    for to in &filled {
                        if previous[*from] == current[*to] {
                            self.candidate_pairs = self.candidate_pairs.saturating_add(1);
                            let confidence = if confidences[*to].is_finite() {
                                confidences[*to].clamp(0.0, 1.0)
                            } else { 0.0 };
                            candidates.push(VCachePieceMovement {
                                from_square: *from as u8,
                                to_square: *to as u8,
                                piece: previous[*from],
                                confidence_milli: (confidence * 1000.0).round() as u16,
                                sequence,
                                corroborated: confidence >= 0.85,
                            });
                            // Motion memory is a hint, not a move solver. Bound its
                            // worst-case work when a noisy frame changes many squares.
                            if candidates.len() >= 64 { break 'candidate_search; }
                        }
                    }
                }
                candidates.sort_by(|left, right| {
                    right.confidence_milli.cmp(&left.confidence_milli)
                        .then_with(|| left.from_square.cmp(&right.from_square))
                        .then_with(|| left.to_square.cmp(&right.to_square))
                });
                let mut used_from = 0u64;
                let mut used_to = 0u64;
                let mut accepted = Vec::new();
                for candidate in candidates {
                    let from_bit = 1u64 << candidate.from_square;
                    let to_bit = 1u64 << candidate.to_square;
                    if used_from & from_bit != 0 || used_to & to_bit != 0 {
                        self.rejected_pairs = self.rejected_pairs.saturating_add(1);
                        continue;
                    }
                    used_from |= from_bit;
                    used_to |= to_bit;
                    if candidate.corroborated {
                        self.corroborated_pairs = self.corroborated_pairs.saturating_add(1);
                    }
                    accepted.push(candidate);
                }
                self.movements.extend(accepted.iter().copied());
                if self.movements.len() > 128 {
                    let remove_count = self.movements.len() - 128;
                    self.movements.drain(0..remove_count);
                }
                accepted
            }

            fn latest(&self) -> Option<&VCachePieceMovement> {
                self.movements.last()
            }

            fn clear(&mut self) {
                self.movements.clear();
                self.candidate_pairs = 0;
                self.corroborated_pairs = 0;
                self.rejected_pairs = 0;
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        enum VCacheInvalidationReason {
            #[default]
            None,
            ModelVersionChanged,
            PreprocessVersionChanged,
            CropDimensionsChanged,
            GeometryReplaced,
            FingerprintMismatch,
            PixelMismatch,
            EntryExpired,
            IntegrityRepair,
            ManualReset,
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        struct VCacheModelEpoch {
            model_version: u32,
            preprocess_version: u32,
            generation: u64,
            invalidations: u64,
        }

        impl VCacheModelEpoch {
            fn observe_versions(&mut self, model: u32, preprocess: u32) -> bool {
                if self.generation == 0 {
                    self.model_version = model;
                    self.preprocess_version = preprocess;
                    self.generation = 1;
                    return false;
                }
                if self.model_version == model && self.preprocess_version == preprocess {
                    return false;
                }
                self.model_version = model;
                self.preprocess_version = preprocess;
                self.generation = self.generation.saturating_add(1);
                self.invalidations = self.invalidations.saturating_add(1);
                true
            }

        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheLineagePoint {
            fingerprint: u64,
            descriptor: [u8; 16],
            sequence: u64,
            piece: u8,
            confidence_milli: u16,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheSquareLineage {
            points: [[VCacheLineagePoint; 8]; 64],
            cursors: [u8; 64],
            lengths: [u8; 64],
            repeated_visuals: u64,
            changed_visuals: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheSquareLineage {
            fn default() -> Self {
                Self {
                    points: [[VCacheLineagePoint::default(); 8]; 64],
                    cursors: [0; 64],
                    lengths: [0; 64],
                    repeated_visuals: 0,
                    changed_visuals: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheSquareLineage {
            fn record(
                &mut self,
                square: usize,
                image: &Image,
                piece: char,
                confidence: f32,
                sequence: u64,
            ) -> bool {
                if square >= 64 { return false; }
                let fingerprint = sampled_visual_fingerprint(image);
                let descriptor = visual_descriptor(image);
                let cursor = self.cursors[square] as usize;
                let len = self.lengths[square] as usize;
                let previous = if len == 0 {
                    None
                } else {
                    let index = (cursor + 7) % 8;
                    Some(self.points[square][index])
                };
                let repeated = previous.is_some_and(|point| {
                    point.fingerprint == fingerprint && point.descriptor == descriptor
                });
                if repeated {
                    self.repeated_visuals = self.repeated_visuals.saturating_add(1);
                } else if previous.is_some() {
                    self.changed_visuals = self.changed_visuals.saturating_add(1);
                }
                self.points[square][cursor] = VCacheLineagePoint {
                    fingerprint,
                    descriptor,
                    sequence,
                    piece: piece as u8,
                    confidence_milli: (confidence.clamp(0.0, 1.0) * 1000.0).round() as u16,
                };
                self.cursors[square] = ((cursor + 1) % 8) as u8;
                self.lengths[square] = (len + 1).min(8) as u8;
                repeated
            }

            fn recent(&self, square: usize, offset: usize) -> Option<VCacheLineagePoint> {
                if square >= 64 || offset >= self.lengths[square] as usize { return None; }
                let cursor = self.cursors[square] as usize;
                let index = (cursor + 7 - offset) % 8;
                Some(self.points[square][index])
            }

            fn count_piece(&self, square: usize, piece: char) -> usize {
                (0..self.lengths.get(square).copied().unwrap_or(0) as usize)
                    .filter(|offset| self.recent(square, *offset).is_some_and(|point| point.piece == piece as u8))
                    .count()
            }

            fn clear_square(&mut self, square: usize) {
                if square >= 64 { return; }
                self.points[square] = [VCacheLineagePoint::default(); 8];
                self.cursors[square] = 0;
                self.lengths[square] = 0;
            }

            fn clear(&mut self) {
                *self = Self::default();
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        struct VCacheIntegrityReport {
            entries: usize,
            accounted_bytes: usize,
            actual_bytes: usize,
            oversized_buckets: usize,
            invalid_confidences: usize,
            invalid_labels: usize,
            stale_entries: usize,
            repaired: bool,
        }

        impl VCacheIntegrityReport {
            fn is_clean(&self) -> bool {
                self.accounted_bytes == self.actual_bytes &&
                    self.oversized_buckets == 0 &&
                    self.invalid_confidences == 0 &&
                    self.invalid_labels == 0
            }
        }

        impl SquareRecognitionCache {
            fn audit_integrity(&mut self, sequence: u64, repair: bool) -> VCacheIntegrityReport {
                let mut report = VCacheIntegrityReport {
                    accounted_bytes: self.bytes,
                    ..VCacheIntegrityReport::default()
                };
                for bucket in &self.entries {
                    if bucket.len() > SQUARE_CACHE_MAX_VARIANTS_PER_SQUARE {
                        report.oversized_buckets += 1;
                    }
                    for entry in bucket {
                        report.entries += 1;
                        report.actual_bytes = report.actual_bytes.saturating_add(entry.pixels.len());
                        if !entry.result.1.is_finite() || !(0.0..=1.0).contains(&entry.result.1) ||
                            !entry.result.2.is_finite() || !(0.0..=1.0).contains(&entry.result.2) {
                            report.invalid_confidences += 1;
                        }
                        if entry.result.0.is_some_and(|piece| !b".PNBRQKpnbrqk".contains(&(piece as u8))) {
                            report.invalid_labels += 1;
                        }
                        if sequence.saturating_sub(entry.last_used_sequence) > SQUARE_CACHE_STALE_AFTER_SCANS {
                            report.stale_entries += 1;
                        }
                    }
                }
                if repair && !report.is_clean() {
                    for bucket in &mut self.entries {
                        bucket.retain(|entry| {
                            entry.result.1.is_finite() && (0.0..=1.0).contains(&entry.result.1) &&
                                entry.result.2.is_finite() && (0.0..=1.0).contains(&entry.result.2) &&
                                entry.result.0.is_none_or(|piece| b".PNBRQKpnbrqk".contains(&(piece as u8))) &&
                                sequence.saturating_sub(entry.last_used_sequence) <= SQUARE_CACHE_STALE_AFTER_SCANS
                        });
                        while bucket.len() > SQUARE_CACHE_MAX_VARIANTS_PER_SQUARE {
                            bucket.remove(0);
                        }
                    }
                    self.bytes = self.entries.iter().flatten()
                        .map(|entry| entry.pixels.len()).sum();
                    report.repaired = true;
                }
                report
            }

        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheFrameMetrics {
            sequence: u64,
            lookup_hits: u8,
            lookup_misses: u8,
            cache_bytes: u32,
            changed_squares: u8,
            uncertain_squares: u8,
            stable_squares: u8,
            elapsed_classify_us: u32,
            full_scan: bool,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheFrameHistory {
            frames: [VCacheFrameMetrics; 32],
            cursor: usize,
            len: usize,
            total_frames: u64,
            total_cache_hits: u64,
            total_cache_misses: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheFrameHistory {
            fn default() -> Self {
                Self {
                    frames: [VCacheFrameMetrics::default(); 32],
                    cursor: 0,
                    len: 0,
                    total_frames: 0,
                    total_cache_hits: 0,
                    total_cache_misses: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheFrameHistory {
            fn push(&mut self, metrics: VCacheFrameMetrics) {
                if self.len < self.frames.len() { self.len += 1; }
                self.frames[self.cursor] = metrics;
                self.cursor = (self.cursor + 1) % self.frames.len();
                self.total_frames = self.total_frames.saturating_add(1);
                self.total_cache_hits = self.total_cache_hits.saturating_add(metrics.lookup_hits as u64);
                self.total_cache_misses = self.total_cache_misses.saturating_add(metrics.lookup_misses as u64);
            }

            fn newest(&self, offset: usize) -> Option<VCacheFrameMetrics> {
                if offset >= self.len { return None; }
                let index = (self.cursor + self.frames.len() - 1 - offset) % self.frames.len();
                Some(self.frames[index])
            }

            fn average_hit_rate(&self) -> f32 {
                let total = self.total_cache_hits.saturating_add(self.total_cache_misses);
                if total == 0 { 0.0 } else { self.total_cache_hits as f32 / total as f32 }
            }

            fn full_scan_count(&self) -> usize {
                (0..self.len).filter(|offset| self.newest(*offset).is_some_and(|frame| frame.full_scan)).count()
            }

            fn clear(&mut self) {
                *self = Self::default();
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheConfidenceTrend {
            samples: u16,
            early_mean_milli: u16,
            recent_mean_milli: u16,
            improving: bool,
            degrading: bool,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheConfidenceWindow {
            fn trend(&self) -> VCacheConfidenceTrend {
                if self.len < 4 {
                    return VCacheConfidenceTrend { samples: self.len as u16, ..VCacheConfidenceTrend::default() };
                }
                let mut ordered = [0u16; V_CACHE_CONFIDENCE_WINDOW];
                for (offset, value) in ordered.iter_mut().take(self.len).enumerate() {
                    let index = (self.cursor + V_CACHE_CONFIDENCE_WINDOW - self.len + offset)
                        % V_CACHE_CONFIDENCE_WINDOW;
                    *value = self.values[index];
                }
                let half = self.len / 2;
                let early_sum: u32 = ordered[..half].iter().map(|value| *value as u32).sum();
                let recent_sum: u32 = ordered[half..self.len].iter().map(|value| *value as u32).sum();
                let early = (early_sum / half as u32) as u16;
                let recent_count = self.len - half;
                let recent = (recent_sum / recent_count as u32) as u16;
                let delta = recent as i32 - early as i32;
                VCacheConfidenceTrend {
                    samples: self.len as u16,
                    early_mean_milli: early,
                    recent_mean_milli: recent,
                    improving: delta >= 80,
                    degrading: delta <= -80,
                }
            }

            fn percentile(&self, percentile: u8) -> f32 {
                if self.len == 0 { return 0.0; }
                let mut values = [0u16; V_CACHE_CONFIDENCE_WINDOW];
                for (offset, value) in values.iter_mut().take(self.len).enumerate() {
                    let index = (self.cursor + V_CACHE_CONFIDENCE_WINDOW - self.len + offset)
                        % V_CACHE_CONFIDENCE_WINDOW;
                    *value = self.values[index];
                }
                values[..self.len].sort_unstable();
                let rank = ((self.len - 1) * percentile.min(100) as usize) / 100;
                values[rank] as f32 / 1000.0
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheSquareAnomaly {
            square: u8,
            piece_oscillations: u16,
            appearance_oscillations: u16,
            low_confidence_streak: u16,
            repeated_uncertain_streak: u16,
            severity: u8,
            last_sequence: u64,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheAnomalyDetector {
            squares: [VCacheSquareAnomaly; 64],
            total_anomalies: u64,
            critical_anomalies: u64,
            recovered_squares: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheAnomalyDetector {
            fn default() -> Self {
                Self {
                    squares: [VCacheSquareAnomaly::default(); 64],
                    total_anomalies: 0,
                    critical_anomalies: 0,
                    recovered_squares: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheAnomalyDetector {
            fn observe(&mut self, deltas: &[VCacheSquareDelta; 64], memory: &[VCacheSquareMemory; 64], sequence: u64) {
                for index in 0..64 {
                    let delta = deltas[index];
                    let state = &mut self.squares[index];
                    state.square = index as u8;
                    state.last_sequence = sequence;
                    if delta.piece_changed {
                        state.piece_oscillations = state.piece_oscillations.saturating_add(1);
                    }
                    if delta.appearance_changed {
                        state.appearance_oscillations = state.appearance_oscillations.saturating_add(1);
                    }
                    if delta.uncertain {
                        state.low_confidence_streak = state.low_confidence_streak.saturating_add(1);
                        state.repeated_uncertain_streak = state.repeated_uncertain_streak.saturating_add(1);
                    } else {
                        if state.repeated_uncertain_streak > 0 {
                            self.recovered_squares = self.recovered_squares.saturating_add(1);
                        }
                        state.low_confidence_streak = 0;
                        state.repeated_uncertain_streak = 0;
                    }
                    let volatility = state.piece_oscillations
                        .saturating_add(state.appearance_oscillations / 2);
                    let severity = if state.repeated_uncertain_streak >= 8 || volatility >= 12 {
                        3
                    } else if state.repeated_uncertain_streak >= 4 || volatility >= 6 {
                        2
                    } else if state.repeated_uncertain_streak >= 2 || volatility >= 3 {
                        1
                    } else { 0 };
                    if severity > state.severity {
                        self.total_anomalies = self.total_anomalies.saturating_add(1);
                    }
                    if severity == 3 && state.severity != 3 {
                        self.critical_anomalies = self.critical_anomalies.saturating_add(1);
                    }
                    state.severity = severity;
                    if memory[index].observations > 0 && memory[index].confidence_ema >= 0.9 &&
                        state.repeated_uncertain_streak == 0 {
                        state.piece_oscillations = state.piece_oscillations.saturating_sub(1);
                        state.appearance_oscillations = state.appearance_oscillations.saturating_sub(1);
                    }
                }
            }

            fn most_unstable(&self) -> Option<VCacheSquareAnomaly> {
                self.squares.iter().copied()
                    .filter(|square| square.severity > 0)
                    .max_by_key(|square| (square.severity, square.repeated_uncertain_streak,
                        square.piece_oscillations, square.last_sequence))
            }

            fn unstable_mask(&self) -> u64 {
                self.squares.iter().enumerate().fold(0u64, |mask, (index, square)| {
                    if square.severity > 0 { mask | (1u64 << index) } else { mask }
                })
            }

            fn clear(&mut self) {
                *self = Self::default();
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheConsensusResult {
            fingerprint: u64,
            matching_snapshots: u8,
            total_snapshots: u8,
            consensus: bool,
            latest_sequence: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheTemporalMemory {
            fn board_consensus(&self, fingerprint: u64, required: usize) -> VCacheConsensusResult {
                let matches = self.board_history.iter()
                    .filter(|snapshot| snapshot.fingerprint == fingerprint).count();
                let total = self.board_history.len();
                VCacheConsensusResult {
                    fingerprint,
                    matching_snapshots: matches.min(255) as u8,
                    total_snapshots: total.min(255) as u8,
                    consensus: required > 0 && matches >= required && total >= required,
                    latest_sequence: self.board_history.last().map(|snapshot| snapshot.sequence).unwrap_or(0),
                }
            }

            fn square_stability_mask(&self) -> u64 {
                self.squares.iter().enumerate().fold(0u64, |mask, (index, square)| {
                    if square.verified { mask | (1u64 << index) } else { mask }
                })
            }

            fn square_uncertainty_mask(&self) -> u64 {
                self.squares.iter().enumerate().fold(0u64, |mask, (index, square)| {
                    if square.last_confidence < APR_CONFIDENCE_THRESHOLD ||
                        square.last_margin < APR_MARGIN_THRESHOLD {
                        mask | (1u64 << index)
                    } else { mask }
                })
            }

            fn weakest_squares(&self, limit: usize) -> Vec<(usize, f32, f32)> {
                let mut weakest: Vec<(usize, f32, f32)> = self.squares.iter().enumerate()
                    .filter(|(_, square)| square.observations > 0)
                    .map(|(index, square)| (index, square.confidence_ema, square.margin_ema))
                    .collect();
                weakest.sort_by(|left, right| {
                    left.1.total_cmp(&right.1)
                        .then_with(|| left.2.total_cmp(&right.2))
                        .then_with(|| left.0.cmp(&right.0))
                });
                weakest.truncate(limit.min(64));
                weakest
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        struct VCacheRetentionRank {
            reuse_count: u32,
            recency: u64,
            confidence_milli: u16,
            protected: bool,
        }

        impl VCacheRetentionRank {
            fn for_entry(entry: &SquareCacheEntry, sequence: u64) -> Self {
                Self {
                    reuse_count: entry.hit_count,
                    recency: entry.last_used_sequence.min(sequence),
                    confidence_milli: (entry.result.1.clamp(0.0, 1.0) * 1000.0).round() as u16,
                    protected: entry.result.1 >= 0.97 && entry.result.2 >= 0.45,
                }
            }

            fn eviction_tuple(self) -> (bool, u32, u16, u64) {
                (self.protected, self.reuse_count, self.confidence_milli, self.recency)
            }
        }

        impl SquareRecognitionCache {
            fn ranked_victim(&self, square: Option<usize>, sequence: u64) -> Option<(usize, usize)> {
                let squares: Vec<usize> = square.map(|index| vec![index]).unwrap_or_else(|| (0..64).collect());
                squares.into_iter().flat_map(|index| {
                    self.entries.get(index).into_iter().flat_map(move |bucket| {
                        bucket.iter().enumerate().map(move |(slot, entry)| {
                            (index, slot, VCacheRetentionRank::for_entry(entry, sequence).eviction_tuple())
                        })
                    })
                }).min_by_key(|(_, _, rank)| *rank)
                    .map(|(index, slot, _)| (index, slot))
            }

            fn remove_ranked_victim(&mut self, square: Option<usize>, sequence: u64) -> bool {
                let Some((index, slot)) = self.ranked_victim(square, sequence) else { return false; };
                if let Some(bucket) = self.entries.get_mut(index) {
                    if slot < bucket.len() {
                        let removed = bucket.remove(slot);
                        self.bytes = self.bytes.saturating_sub(removed.pixels.len());
                        vision_performance().square_cache_evictions.fetch_add(1, Ordering::Relaxed);
                        vision_performance().square_cache_bytes.store(self.bytes as u64, Ordering::Relaxed);
                        return true;
                    }
                }
                false
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheFrameCoherence {
            changed_squares: u8,
            uncertain_squares: u8,
            stable_squares: u8,
            anomaly_squares: u8,
            coherence_score: u16,
            requires_review: bool,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheFrameCoherence {
            fn evaluate(
                summary: VCacheSquareChangeSummary,
                anomalies: u64,
                history: &VCacheFrameHistory,
            ) -> Self {
                let changed = summary.changed_count().min(64) as u8;
                let uncertain = summary.uncertain_count().min(64) as u8;
                let stable = summary.stable_count().min(64) as u8;
                let anomaly_count = anomalies.count_ones().min(64) as u8;
                let score = (stable as i32 * 12 - uncertain as i32 * 18 -
                    changed as i32 * 3 - anomaly_count as i32 * 8 + 512).clamp(0, 1000) as u16;
                let baseline = history.newest(0).map(|frame| frame.changed_squares).unwrap_or(0);
                let requires_review = uncertain > 8 || anomaly_count > 8 ||
                    (changed > baseline.saturating_add(24) && history.len > 2);
                Self {
                    changed_squares: changed,
                    uncertain_squares: uncertain,
                    stable_squares: stable,
                    anomaly_squares: anomaly_count,
                    coherence_score: score,
                    requires_review,
                }
            }
        }

        #[cfg(test)]
        const V_CACHE_PIECE_CLASSES: usize = 12;

        #[cfg(test)]
        #[allow(dead_code)]
        fn v_cache_piece_index(piece: char) -> Option<usize> {
            b"PNBRQKpnbrqk".iter().position(|candidate| *candidate == piece as u8)
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCachePieceIdentityProfile {
            piece: u8,
            observations: u64,
            confidence_ema: f32,
            margin_ema: f32,
            confidence_min: f32,
            confidence_max: f32,
            first_seen_sequence: u64,
            last_seen_sequence: u64,
            stable_observations: u64,
            uncertain_observations: u64,
            appearance_variants: u16,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCachePieceIdentityMemory {
            profiles: [VCachePieceIdentityProfile; V_CACHE_PIECE_CLASSES],
            total_classifications: u64,
            total_uncertain: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCachePieceIdentityMemory {
            fn default() -> Self {
                Self {
                    profiles: [VCachePieceIdentityProfile::default(); V_CACHE_PIECE_CLASSES],
                    total_classifications: 0,
                    total_uncertain: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCachePieceIdentityMemory {
            fn observe(
                &mut self,
                piece: char,
                confidence: f32,
                margin: f32,
                sequence: u64,
                stable: bool,
            ) {
                let Some(index) = v_cache_piece_index(piece) else { return; };
                let confidence = if confidence.is_finite() { confidence.clamp(0.0, 1.0) } else { 0.0 };
                let margin = if margin.is_finite() { margin.clamp(0.0, 1.0) } else { 0.0 };
                let profile = &mut self.profiles[index];
                if profile.observations == 0 {
                    profile.piece = piece as u8;
                    profile.first_seen_sequence = sequence;
                    profile.confidence_min = confidence;
                    profile.confidence_max = confidence;
                    profile.confidence_ema = confidence;
                    profile.margin_ema = margin;
                } else {
                    profile.confidence_min = profile.confidence_min.min(confidence);
                    profile.confidence_max = profile.confidence_max.max(confidence);
                    profile.confidence_ema = profile.confidence_ema * 0.8 + confidence * 0.2;
                    profile.margin_ema = profile.margin_ema * 0.8 + margin * 0.2;
                }
                profile.observations = profile.observations.saturating_add(1);
                profile.last_seen_sequence = sequence;
                if stable { profile.stable_observations = profile.stable_observations.saturating_add(1); }
                if confidence < APR_CACHEABLE_CONFIDENCE || margin < APR_CACHEABLE_MARGIN {
                    profile.uncertain_observations = profile.uncertain_observations.saturating_add(1);
                    self.total_uncertain = self.total_uncertain.saturating_add(1);
                }
                self.total_classifications = self.total_classifications.saturating_add(1);
            }

            fn profile(&self, piece: char) -> Option<&VCachePieceIdentityProfile> {
                self.profiles.get(v_cache_piece_index(piece)?)
                    .filter(|profile| profile.observations > 0)
            }

            fn most_reliable(&self) -> Option<&VCachePieceIdentityProfile> {
                self.profiles.iter().filter(|profile| profile.observations > 0)
                    .max_by(|left, right| {
                        left.confidence_ema.total_cmp(&right.confidence_ema)
                            .then_with(|| left.stable_observations.cmp(&right.stable_observations))
                    })
            }

            fn least_reliable(&self) -> Option<&VCachePieceIdentityProfile> {
                self.profiles.iter().filter(|profile| profile.observations > 0)
                    .min_by(|left, right| {
                        left.confidence_ema.total_cmp(&right.confidence_ema)
                            .then_with(|| right.uncertain_observations.cmp(&left.uncertain_observations))
                    })
            }

            fn clear(&mut self) {
                *self = Self::default();
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheMotionPattern {
            from_square: u8,
            to_square: u8,
            piece: u8,
            occurrences: u16,
            first_seen_sequence: u64,
            last_seen_sequence: u64,
            corroborated_occurrences: u16,
        }

        #[derive(Clone, Debug)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheMotionPatternMemory {
            patterns: Vec<VCacheMotionPattern>,
            repeated_patterns: u64,
            new_patterns: u64,
            corroborated_patterns: u64,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl Default for VCacheMotionPatternMemory {
            fn default() -> Self {
                Self {
                    patterns: Vec::with_capacity(128),
                    repeated_patterns: 0,
                    new_patterns: 0,
                    corroborated_patterns: 0,
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheMotionPatternMemory {
            fn observe(&mut self, movement: VCachePieceMovement) {
                if let Some(pattern) = self.patterns.iter_mut().find(|pattern| {
                    pattern.from_square == movement.from_square &&
                        pattern.to_square == movement.to_square && pattern.piece == movement.piece
                }) {
                    pattern.occurrences = pattern.occurrences.saturating_add(1);
                    pattern.last_seen_sequence = movement.sequence;
                    if movement.corroborated {
                        pattern.corroborated_occurrences = pattern.corroborated_occurrences.saturating_add(1);
                        self.corroborated_patterns = self.corroborated_patterns.saturating_add(1);
                    }
                    self.repeated_patterns = self.repeated_patterns.saturating_add(1);
                    return;
                }
                if self.patterns.len() >= 128 {
                    if let Some(victim) = self.patterns.iter().enumerate()
                        .min_by_key(|(_, pattern)| (pattern.occurrences, pattern.last_seen_sequence))
                        .map(|(index, _)| index) {
                        self.patterns.remove(victim);
                    }
                }
                self.patterns.push(VCacheMotionPattern {
                    from_square: movement.from_square,
                    to_square: movement.to_square,
                    piece: movement.piece,
                    occurrences: 1,
                    first_seen_sequence: movement.sequence,
                    last_seen_sequence: movement.sequence,
                    corroborated_occurrences: movement.corroborated as u16,
                });
                self.new_patterns = self.new_patterns.saturating_add(1);
            }

            fn most_common(&self) -> Option<&VCacheMotionPattern> {
                self.patterns.iter().max_by_key(|pattern| pattern.occurrences)
            }

            fn clear(&mut self) {
                self.patterns.clear();
                self.repeated_patterns = 0;
                self.new_patterns = 0;
                self.corroborated_patterns = 0;
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheTemporalMemory {
            fn recent_change_mask(&self, since_sequence: u64) -> u64 {
                self.squares.iter().enumerate().fold(0u64, |mask, (index, square)| {
                    if square.last_change_sequence >= since_sequence &&
                        square.last_change_sequence != 0 {
                        mask | (1u64 << index)
                    } else { mask }
                })
            }

            fn frequently_changing_squares(&self, minimum_changes: u32) -> u64 {
                self.squares.iter().enumerate().fold(0u64, |mask, (index, square)| {
                    if square.change_count >= minimum_changes {
                        mask | (1u64 << index)
                    } else { mask }
                })
            }

            fn recent_board_fingerprint_count(&self, fingerprint: u64) -> usize {
                self.board_history.iter()
                    .filter(|snapshot| snapshot.fingerprint == fingerprint)
                    .count()
            }

            fn latest_board_confidence(&self) -> f32 {
                self.board_history.last().map(|snapshot| {
                    snapshot.confidence_sum_milli as f32 / 64_000.0
                }).unwrap_or(0.0)
            }

            fn board_history_change_rate(&self) -> f32 {
                if self.board_history.len() < 2 { return 0.0; }
                let changed: u32 = self.board_history.iter()
                    .map(|snapshot| snapshot.changed_mask.count_ones())
                    .sum();
                changed as f32 / ((self.board_history.len() - 1) * 64) as f32
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheUncertaintyScheduler {
            fn pending_count(&self) -> usize {
                self.candidates.iter().flatten().count()
            }

            fn highest_priority(&self) -> Option<VCacheRescanCandidate> {
                self.candidates.iter().flatten().copied().max_by_key(|candidate| {
                    (candidate.priority, candidate.last_scheduled_sequence, std::cmp::Reverse(candidate.square))
                })
            }

            fn pending_for_reason(&self, reason_mask: u8) -> usize {
                self.candidates.iter().flatten()
                    .filter(|candidate| candidate.reason_mask & reason_mask != 0)
                    .count()
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheMotionPatternMemory {
            fn most_corroborated(&self) -> Option<&VCacheMotionPattern> {
                self.patterns.iter().max_by_key(|pattern| {
                    (pattern.corroborated_occurrences, pattern.occurrences)
                })
            }

            fn recent_pattern_count(&self, since_sequence: u64) -> usize {
                self.patterns.iter()
                    .filter(|pattern| pattern.last_seen_sequence >= since_sequence)
                    .count()
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheAnomalyDetector {
            fn severity_count(&self, minimum_severity: u8) -> usize {
                self.squares.iter().filter(|square| square.severity >= minimum_severity).count()
            }

            fn highest_severity_mask(&self, severity: u8) -> u64 {
                self.squares.iter().enumerate().fold(0u64, |mask, (index, square)| {
                    if square.severity >= severity { mask | (1u64 << index) } else { mask }
                })
            }
        }

        #[derive(Clone, Copy, Debug, Default, PartialEq)]
        #[cfg(test)]
        #[allow(dead_code)]
        struct VCacheTemporalDiagnostics {
            observations: u64,
            square_changes: u64,
            uncertain_observations: u64,
            appearance_matches: u64,
            appearance_misses: u64,
            board_history_len: usize,
            appearance_variants: usize,
            cache_confidence_mean: f32,
        }

        #[cfg(test)]
        #[allow(dead_code)]
        impl VCacheTemporalDiagnostics {
            fn has_useful_history(&self) -> bool {
                self.observations > 1 && self.board_history_len > 1
            }

            fn appearance_hit_rate(&self) -> f32 {
                let total = self.appearance_matches.saturating_add(self.appearance_misses);
                if total == 0 { 0.0 } else { self.appearance_matches as f32 / total as f32 }
            }

            fn uncertainty_rate(&self) -> f32 {
                if self.observations == 0 { 0.0 } else {
                    self.uncertain_observations as f32 / (self.observations as f32 * 64.0)
                }
            }
        }

        #[cfg(test)]
        #[allow(dead_code)]
        fn board_fingerprint(board: &[u8; 64]) -> u64 {
            board.iter().fold(0xcbf29ce484222325u64, |hash, piece| {
                (hash ^ u64::from(*piece)).wrapping_mul(0x100000001b3)
            })
        }

        struct ScanScratch {
            frame_rgb: Image,
            squares: Vec<Image>,
            overlay_original: Vec<u8>,
            apr_enhanced_squares: Vec<Image>,
            apr_indexes: Vec<usize>,
            apr_considered_mask: u64,
            misses: Vec<(usize, u64)>,
            uncertain_squares: Vec<(usize, f32, f32)>,
        }

        impl Default for ScanScratch {
            fn default() -> Self {
                Self {
                    frame_rgb: Image::new(0, 0, 3),
                    squares: Vec::with_capacity(64),
                    overlay_original: Vec::new(),
                    apr_enhanced_squares: Vec::with_capacity(APR_MAX_SQUARES_PER_SCAN),
                    apr_indexes: Vec::with_capacity(APR_MAX_SQUARES_PER_SCAN),
                    apr_considered_mask: 0,
                    misses: Vec::with_capacity(64),
                    uncertain_squares: Vec::with_capacity(64),
                }
            }
        }

        pub(super) struct VisionWorkspace {
            scratch: ScanScratch,
            cache: SquareRecognitionCache,
            lookup_stats: VCacheLookupStats,
            model_epoch: VCacheModelEpoch,
            scan_sequence: u64,
            geometry: Option<VisionGeometryKey>,
        }

        impl Default for VisionWorkspace {
            fn default() -> Self {
                Self {
                    scratch: ScanScratch::default(),
                    cache: SquareRecognitionCache::default(),
                    lookup_stats: VCacheLookupStats::default(),
                    model_epoch: VCacheModelEpoch::default(),
                    scan_sequence: 0,
                    geometry: None,
                }
            }
        }

        fn resize_image_buffer(image: &mut Image, width: usize, height: usize, channels: usize) {
            image.width = width;
            image.height = height;
            image.channels = channels;
            image.data.resize(width.saturating_mul(height).saturating_mul(channels), 0);
        }

        const MAX_REUSED_FRAME_RGB_BYTES: usize = 8 * 1024 * 1024;

        fn fill_rgb_frame(image: &mut Image, argb: &[i32], width: usize, height: usize) {
            resize_image_buffer(image, width, height, 3);
            for (pixel, output) in argb.iter().zip(image.data.chunks_exact_mut(3)) {
                let value = *pixel as u32;
                output[0] = (value >> 16) as u8;
                output[1] = (value >> 8) as u8;
                output[2] = value as u8;
            }
        }

        #[inline]
        fn rounded_eighth_boundary(index: usize, side: usize) -> usize {
            let numerator = index * side;
            let quotient = numerator / 8;
            let remainder = numerator % 8;
            if remainder > 4 || (remainder == 4 && quotient % 2 == 1) {
                quotient + 1
            } else {
                quotient
            }
        }

        fn fill_reused_board_squares(
            squares: &mut Vec<Image>, argb: &[i32], frame_width: usize,
            left: usize, top: usize, side: usize
        ) {
            squares.resize_with(64, || Image::new(0, 0, 1));
            let boundaries: [usize; 9] =
                std::array::from_fn(|index| rounded_eighth_boundary(index, side));

            for row in 0..8 {
                let y0 = boundaries[row];
                let y1 = boundaries[row + 1];
                for col in 0..8 {
                    let x0 = boundaries[col];
                    let x1 = boundaries[col + 1];
                    let square = &mut squares[row * 8 + col];
                    let square_width = x1 - x0;
                    let square_height = y1 - y0;
                    resize_image_buffer(square, square_width, square_height, 1);

                    // Row-wise slices reduce repeated address arithmetic. Use the same
                    // fixed-point RGB-to-gray conversion as the shared imaging path.
                    for y in y0..y1 {
                        let source_start = (top + y) * frame_width + left + x0;
                        let source = &argb[source_start..source_start + square_width];
                        let output_start = (y - y0) * square_width;
                        let output = &mut square.data[output_start..output_start + square_width];
                        for (pixel, gray) in source.iter().zip(output.iter_mut()) {
                            let value = *pixel as u32;
                            let red = (value >> 16) & 255;
                            let green = (value >> 8) & 255;
                            let blue = value & 255;
                            let luminance = red * 4899 + green * 9617 + blue * 1868;
                            *gray = ((luminance + (1 << 13)) >> 14) as u8;
                        }
                    }
                }
            }
        }

        fn copy_squares_reusing_buffers(destination: &mut Vec<Image>, source: &[Image]) {
            destination.resize_with(source.len(), || Image::new(0, 0, 1));
            for (target, original) in destination.iter_mut().zip(source) {
                resize_image_buffer(target, original.width, original.height, original.channels);
                target.data.copy_from_slice(&original.data);
            }
        }

        pub(super) fn cache_diagnostics() -> String {
            let perf = vision_performance();
            format!(
                "trackHit={} fullLocate={} squareHit={} squareMiss={} fingerprintReject={} exactChecks={} geometryInvalidations={} boardCacheBypass={} pieceCacheBypass={} overlayMaskBypass={} workspaceBypass={} frameBufferBypass={} captureBufferBypass={} cacheLookupUs={} cnnUs={} cacheEvict={} cacheKB={} fullRecognition={} jniCopyUs={} captureBufferWaitUs={} workspaceWaitUs={} locateUs={} prepareUs={} overlayUs={} classifyUs={} aprCandidates={} aprAccepted={} aprFallbacks={} aprUs={}",
                perf.board_track_hits.load(Ordering::Relaxed),
                perf.board_track_full_searches.load(Ordering::Relaxed),
                perf.square_cache_hits.load(Ordering::Relaxed),
                perf.square_cache_misses.load(Ordering::Relaxed),
                perf.square_cache_fingerprint_rejects.load(Ordering::Relaxed),
                perf.square_cache_exact_checks.load(Ordering::Relaxed),
                perf.square_cache_geometry_invalidations.load(Ordering::Relaxed),
                perf.board_cache_lock_bypasses.load(Ordering::Relaxed),
                perf.piece_cache_lock_bypasses.load(Ordering::Relaxed),
                perf.overlay_mask_lock_bypasses.load(Ordering::Relaxed),
                perf.workspace_lock_bypasses.load(Ordering::Relaxed),
                perf.frame_buffer_lock_bypasses.load(Ordering::Relaxed),
                perf.capture_buffer_lock_bypasses.load(Ordering::Relaxed),
                perf.last_cache_lookup_us.load(Ordering::Relaxed),
                perf.last_cnn_us.load(Ordering::Relaxed),
                perf.square_cache_evictions.load(Ordering::Relaxed),
                perf.square_cache_bytes.load(Ordering::Relaxed) / 1024,
                perf.full_recognition_scans.load(Ordering::Relaxed),
                perf.last_jni_copy_us.load(Ordering::Relaxed),
                perf.last_capture_buffer_wait_us.load(Ordering::Relaxed),
                perf.last_workspace_wait_us.load(Ordering::Relaxed),
                perf.last_locate_us.load(Ordering::Relaxed),
                perf.last_prepare_us.load(Ordering::Relaxed),
                perf.last_overlay_us.load(Ordering::Relaxed),
                perf.last_classify_us.load(Ordering::Relaxed),
                perf.apr_candidates.load(Ordering::Relaxed),
                perf.apr_accepted.load(Ordering::Relaxed),
                perf.apr_fallbacks.load(Ordering::Relaxed),
                perf.last_apr_us.load(Ordering::Relaxed)
            )
        }
        
        fn build_overlay_mask(
            arrows: &[Arrow], orientation_black: bool
        ) -> Option<Vec<u8>> {
            let from: Vec<i32> = arrows.iter().map(|a| a.from as i32).collect();
            let to: Vec<i32> = arrows.iter().map(|a| a.to as i32).collect();
            let categories: Vec<i32> = arrows.iter().map(|a| (a.category.min(3)) as i32).collect();
            let promotions: Vec<u8> = arrows.iter().map(|a| a.promotion).collect();
            crate::build_overlay_arrow_mask_rust(
                384, &from, &to, &categories, &promotions, orientation_black
            )
        }

        fn apply_overlay_mask_to_squares(
            squares: &mut [Image], mask: &[u8], original: &mut Vec<u8>
        ) {
            const BOARD: usize = 384;
            const CELL: usize = 48;
            if mask.len() != BOARD * BOARD || squares.len() != 64 { return; }
            for square_index in 0..64 {
                let image = &mut squares[square_index];
                if image.channels != 1 || image.width == 0 || image.height == 0 { continue; }
                let row = square_index / 8;
                let col = square_index % 8;
                let mask_top = row * CELL;
                let mask_left = col * CELL;
                let mut affected = false;
                'mask_check: for my in mask_top..mask_top + CELL {
                    for mx in mask_left..mask_left + CELL {
                        if mask[my * BOARD + mx] != 0 {
                            affected = true;
                            break 'mask_check;
                        }
                    }
                }
                if !affected { continue; }
                original.clear();
                original.extend_from_slice(&image.data);
                for y in 0..image.height {
                    for x in 0..image.width {
                        let mx = col * CELL + ((x as f32 + 0.5) * CELL as f32 / image.width as f32) as usize;
                        let my = row * CELL + ((y as f32 + 0.5) * CELL as f32 / image.height as f32) as usize;
                        let mx = mx.min(BOARD - 1);
                        let my = my.min(BOARD - 1);
                        if mask[my * BOARD + mx] == 0 { continue; }
                        let mut sum = 0u32;
                        let mut count = 0u32;
                        for radius in 1..=4isize {
                            for (dx, dy) in [
                                (-radius, 0), (radius, 0), (0, -radius), (0, radius),
                                (-radius, -radius), (radius, -radius), (-radius, radius), (radius, radius)
                            ] {
                                let nx = x as isize + dx;
                                let ny = y as isize + dy;
                                if nx < 0 || ny < 0 || nx >= image.width as isize || ny >= image.height as isize {
                                    continue;
                                }
                                let nmx = col * CELL + ((nx as f32 + 0.5) * CELL as f32 / image.width as f32) as usize;
                                let nmy = row * CELL + ((ny as f32 + 0.5) * CELL as f32 / image.height as f32) as usize;
                                if mask[nmy.min(BOARD - 1) * BOARD + nmx.min(BOARD - 1)] != 0 { continue; }
                                sum += original[ny as usize * image.width + nx as usize] as u32;
                                count += 1;
                            }
                            if count >= 4 { break; }
                        }
                        if count > 0 {
                            image.data[y * image.width + x] = (sum / count) as u8;
                        }
                    }
                }
            }
        }

        fn erase_overlay_mask_from_squares(
            squares: &mut [Image],
            arrows: &[Arrow],
            orientation_black: bool,
            original: &mut Vec<u8>,
        ) {
            if arrows.is_empty() || squares.len() != 64 { return; }
            static OVERLAY_MASK_CACHE: OnceLock<Mutex<Option<(Vec<Arrow>, bool, Vec<u8>)>>> =
                OnceLock::new();
            let cache = OVERLAY_MASK_CACHE.get_or_init(|| Mutex::new(None));
            if let Ok(mut cached) = cache.try_lock() {
                let refresh = cached.as_ref().map_or(true, |(old_arrows, old_orientation, _)| {
                    *old_orientation != orientation_black || old_arrows.as_slice() != arrows
                });
                if refresh {
                    let Some(mask) = build_overlay_mask(arrows, orientation_black) else { return; };
                    *cached = Some((arrows.to_vec(), orientation_black, mask));
                }
                if let Some((_, _, mask)) = cached.as_ref() {
                    apply_overlay_mask_to_squares(squares, mask, original);
                }
                return;
            }
            // Cache contention must not skip overlay removal or delay recognition.
            vision_performance().overlay_mask_lock_bypasses.fetch_add(1, Ordering::Relaxed);
            if let Some(mask) = build_overlay_mask(arrows, orientation_black) {
                apply_overlay_mask_to_squares(squares, &mask, original);
            }
        }
        
        pub fn scan_frame(
            argb: &[i32],
            width: usize,
            height: usize,
            overlay_arrows: &[Arrow],
            overlay_orientation_black: bool,
        ) -> Result<VisionObservation, &'static str> {
            static LEGACY_WORKSPACE: OnceLock<Mutex<VisionWorkspace>> = OnceLock::new();
            let workspace_lock = LEGACY_WORKSPACE.get_or_init(|| Mutex::new(VisionWorkspace::default()));
            if let Ok(mut workspace) = workspace_lock.try_lock() {
                scan_frame_with_workspace(
                    argb, width, height, overlay_arrows, overlay_orientation_black, &mut workspace
                )
            } else {
                // A busy reusable workspace is an optimization miss, not a reason to
                // stall the live recognition path. Use an isolated one-shot workspace.
                vision_performance().workspace_lock_bypasses.fetch_add(1, Ordering::Relaxed);
                let mut fallback = VisionWorkspace::default();
                scan_frame_with_workspace(
                    argb, width, height, overlay_arrows, overlay_orientation_black, &mut fallback
                )
            }
        }

        pub(super) fn scan_frame_with_workspace(
            argb: &[i32],
            width: usize,
            height: usize,
            overlay_arrows: &[Arrow],
            overlay_orientation_black: bool,
            workspace: &mut VisionWorkspace,
        ) -> Result<VisionObservation, &'static str> {
            if width < 160 || height < 160 || width > 4096 || height > 4096 ||
                width.checked_mul(height).ok_or("frame_size_overflow")? != argb.len() || argb.len() > 16_000_000 { return Err("invalid_frame_dimensions"); }
            let scan_started = std::time::Instant::now();
            let mut cache_prune_us = 0u64;
            let mut cache_audit_us = 0u64;
            workspace.scan_sequence = workspace.scan_sequence.wrapping_add(1).max(1);
            let scan_sequence = workspace.scan_sequence;
            if workspace.model_epoch.observe_versions(
                SQUARE_RECOGNITION_MODEL_VERSION,
                SQUARE_RECOGNITION_PREPROCESS_VERSION
            ) {
                workspace.cache.entries.iter_mut().for_each(Vec::clear);
                workspace.cache.bytes = 0;
                vision_performance().square_cache_bytes.store(0, Ordering::Relaxed);
            }
            // Keep stale pruning before lookup, as in the original recognition path.
            if scan_sequence % SQUARE_CACHE_MAINTENANCE_INTERVAL == 0 {
                let maintenance_started = Instant::now();
                workspace.cache.prune_stale(scan_sequence);
                cache_prune_us = maintenance_started.elapsed().as_micros() as u64;
            }
            let locate_started = Instant::now();
            let located = crate::locate_board_tracked_rust(argb, width, height)
                .filter(|(left, top, side, _)| {
                    *side >= 120 &&
                    left.checked_add(*side).is_some_and(|right| right <= width) &&
                    top.checked_add(*side).is_some_and(|bottom| bottom <= height)
                });
            vision_performance().last_locate_us.store(locate_started.elapsed().as_micros() as u64, Ordering::Relaxed);

            let scratch = &mut workspace.scratch;
            let prepare_started = Instant::now();
            let (grid_score, left, top, right, bottom) = if let Some((x, y, side, score)) = located {
                fill_reused_board_squares(&mut scratch.squares, argb, width, x, y, side);
                (score as f64, x as i32, y as i32, (x + side) as i32, (y + side) as i32)
            } else {
                let frame_bytes = width.saturating_mul(height).saturating_mul(3);
                let sliced = if frame_bytes <= MAX_REUSED_FRAME_RGB_BYTES {
                    fill_rgb_frame(&mut scratch.frame_rgb, argb, width, height);
                    slice_board(&scratch.frame_rgb)
                } else {
                    let mut frame = Image::new(width, height, 3);
                    fill_rgb_frame(&mut frame, argb, width, height);
                    slice_board(&frame)
                };
                // SceneSearch may score below TRUST_SCORE, but its crop must still
                // describe a complete, in-bounds 9x9 grid with strictly increasing lines.
                let horizontal = &sliced.grid.0;
                let vertical = &sliced.grid.1;
                let valid_lines = |lines: &[usize], bound: usize| {
                    lines.len() == 9 &&
                    lines.first().is_some_and(|first| *first < bound) &&
                    lines.windows(2).all(|pair| pair[0] < pair[1]) &&
                    lines.last().is_some_and(|last| *last <= bound)
                };
                if (sliced.level != Level::SceneSearch && sliced.score < crate::slicer::TRUST_SCORE) ||
                    !valid_lines(horizontal, sliced.image.height) ||
                    !valid_lines(vertical, sliced.image.width) {
                    return Err("board_not_detected");
                }
                let top = *horizontal.first().ok_or("missing_horizontal_grid")? as i32;
                let bottom = *horizontal.last().ok_or("missing_horizontal_grid")? as i32;
                let left = *vertical.first().ok_or("missing_vertical_grid")? as i32;
                let right = *vertical.last().ok_or("missing_vertical_grid")? as i32;
                copy_squares_reusing_buffers(&mut scratch.squares, &sliced.squares);
                (sliced.score as f64, left, top, right, bottom)
            };
            vision_performance().last_prepare_us.store(prepare_started.elapsed().as_micros() as u64, Ordering::Relaxed);
            if scratch.squares.len() != 64 { return Err("board_slicing_failed"); }

            let geometry_key = VisionGeometryKey {
                frame_width: width,
                frame_height: height,
                left: left.max(0) as usize,
                top: top.max(0) as usize,
                right: right.max(0) as usize,
                bottom: bottom.max(0) as usize,
                direct_crop: located.is_some(),
            };
            if workspace.geometry != Some(geometry_key) {
                if workspace.geometry.is_some() {
                    // Geometry changes do not invalidate exact crop classifications:
                    // hits still require matching dimensions, versions, fingerprint,
                    // and exact pixel bytes for the same visual square.
                    vision_performance().square_cache_geometry_invalidations.fetch_add(1, Ordering::Relaxed);
                }
                workspace.geometry = Some(geometry_key);
            }

            let overlay_started = Instant::now();
            erase_overlay_mask_from_squares(
                &mut scratch.squares, overlay_arrows, overlay_orientation_black,
                &mut scratch.overlay_original
            );
            vision_performance().last_overlay_us.store(overlay_started.elapsed().as_micros() as u64, Ordering::Relaxed);

            let classify_started = Instant::now();
            let cache_lookup_started = Instant::now();
            let mut classified = [(None, 0.0f32, 0.0f32); 64];
            scratch.misses.clear();
            for index in 0..64 {
                let fingerprint = sampled_visual_fingerprint(&scratch.squares[index]);
                if !should_force_square_recognition(scan_sequence, index) {
                    if let Some(result) = workspace.cache.lookup(
                        index, &scratch.squares[index], fingerprint, scan_sequence
                    ) {
                        classified[index] = result;
                        workspace.lookup_stats.record_hit();
                        vision_performance().square_cache_hits.fetch_add(1, Ordering::Relaxed);
                        continue;
                    }
                }
                scratch.misses.push((index, fingerprint));
                workspace.lookup_stats.record_miss();
                vision_performance().square_cache_misses.fetch_add(1, Ordering::Relaxed);
            }
            let full_recognition_scan = scratch.misses.len() == 64;
            if full_recognition_scan {
                vision_performance().full_recognition_scans.fetch_add(1, Ordering::Relaxed);
            }
            vision_performance().last_cache_lookup_us.store(
                cache_lookup_started.elapsed().as_micros() as u64, Ordering::Relaxed
            );
            vision_performance().last_cnn_us.store(0, Ordering::Relaxed);
            vision_performance().last_apr_us.store(0, Ordering::Relaxed);
            if !scratch.misses.is_empty() {
                let engine = recognizer().ok_or("recognizer_unavailable")?;
                let model = engine.lock().map_err(|_| "recognizer_lock_poisoned")?;
                let mut uncached_squares: [&Image; 64] =
                    std::array::from_fn(|_| &scratch.squares[0]);
                for (slot, (index, _)) in scratch.misses.iter().enumerate() {
                    uncached_squares[slot] = &scratch.squares[*index];
                }
                let cnn_started = Instant::now();
                let fresh = model.classify_board_refs_with_confidence(
                    &uncached_squares[..scratch.misses.len()]
                ).map_err(|_| "piece_classifier_failed")?;
                vision_performance().last_cnn_us.store(
                    cnn_started.elapsed().as_micros() as u64, Ordering::Relaxed
                );
                if fresh.len() != scratch.misses.len() { return Err("classifier_returned_wrong_square_count"); }
                for ((index, _), result) in scratch.misses.iter().copied().zip(fresh.iter().copied()) {
                    classified[index] = result;
                }

                // APR is part of this Live Vision pass: enhance only uncertain square crops,
                // then classify those crops in one bounded batch. Captured/source pixels remain
                // untouched. V-Caching stores the final result after this one APR attempt.
                let apr_started = Instant::now();
                scratch.apr_indexes.clear();
                scratch.apr_considered_mask = 0;
                scratch.uncertain_squares.clear();
                scratch.uncertain_squares.extend(
                    scratch.misses.iter().zip(fresh.iter())
                        .filter_map(|((index, _), (_, confidence, margin))| {
                            let uncertain = !confidence.is_finite() || !margin.is_finite() ||
                                *confidence < APR_CONFIDENCE_THRESHOLD || *margin < APR_MARGIN_THRESHOLD;
                            uncertain.then_some((*index, *confidence, *margin))
                        })
                );
                // Spend the bounded APR budget on the weakest classifications first. Squares
                // beyond this frame's cap remain uncached so later frames can process them.
                scratch.uncertain_squares.sort_unstable_by(|left, right| {
                    let confidence_order = (if left.1.is_finite() { left.1 } else { f32::NEG_INFINITY })
                        .total_cmp(&(if right.1.is_finite() { right.1 } else { f32::NEG_INFINITY }));
                    confidence_order.then_with(|| {
                        (if left.2.is_finite() { left.2 } else { f32::NEG_INFINITY })
                            .total_cmp(&(if right.2.is_finite() { right.2 } else { f32::NEG_INFINITY }))
                    }).then_with(|| left.0.cmp(&right.0))
                });
                let apr_attempts = scratch.uncertain_squares.len().min(APR_MAX_SQUARES_PER_SCAN);
                for (index, _, _) in scratch.uncertain_squares.iter()
                    .take(APR_MAX_SQUARES_PER_SCAN).copied()
                {
                    scratch.apr_considered_mask |= 1u64 << index;
                    let slot = scratch.apr_indexes.len();
                    if scratch.apr_enhanced_squares.len() <= slot {
                        scratch.apr_enhanced_squares.push(Image::new(0, 0, 1));
                    }
                    let destination = &mut scratch.apr_enhanced_squares[slot];
                    if crate::chesstal::adaptive_piece_render_into(&scratch.squares[index], destination) {
                        scratch.apr_indexes.push(index);
                    } else {
                        vision_performance().apr_fallbacks.fetch_add(1, Ordering::Relaxed);
                    }
                }
                if apr_attempts > 0 {
                    vision_performance().apr_candidates.fetch_add(apr_attempts as u64, Ordering::Relaxed);
                }
                if !scratch.apr_indexes.is_empty() {
                    let enhanced_count = scratch.apr_indexes.len();
                    let mut enhanced_images: [&Image; APR_MAX_SQUARES_PER_SCAN] =
                        std::array::from_fn(|_| &scratch.apr_enhanced_squares[0]);
                    for (slot, image) in enhanced_images.iter_mut().enumerate().take(enhanced_count) {
                        *image = &scratch.apr_enhanced_squares[slot];
                    }
                    match model.classify_board_refs_with_confidence(&enhanced_images[..enhanced_count]) {
                        Ok(enhanced_results) if enhanced_results.len() == scratch.apr_indexes.len() => {
                            for (slot, candidate) in enhanced_results.into_iter().enumerate() {
                                let index = scratch.apr_indexes[slot];
                                if crate::chesstal::should_use_apr_result(classified[index], candidate) {
                                    classified[index] = candidate;
                                    vision_performance().apr_accepted.fetch_add(1, Ordering::Relaxed);
                                } else {
                                    vision_performance().apr_fallbacks.fetch_add(1, Ordering::Relaxed);
                                }
                            }
                        }
                        _ => {
                            vision_performance().apr_fallbacks.fetch_add(
                                scratch.apr_indexes.len() as u64, Ordering::Relaxed
                            );
                        }
                    }
                }
                vision_performance().last_apr_us.store(
                    apr_started.elapsed().as_micros() as u64, Ordering::Relaxed
                );

                // A low-confidence fallback is deterministic for these exact pixels after its
                // bounded APR attempt. StateOwner still enforces confidence and legal-move checks.
                for (index, fingerprint) in scratch.misses.iter().copied() {
                    let result = classified[index];
                    let apr_was_considered = scratch.apr_considered_mask & (1u64 << index) != 0;
                    let safe_cached_result =
                        result.1.is_finite() && result.1 >= APR_CACHEABLE_CONFIDENCE &&
                        result.2.is_finite() && result.2 >= APR_CACHEABLE_MARGIN;
                    if apr_was_considered || safe_cached_result {
                        workspace.cache.store(
                            index, &scratch.squares[index], result, scan_sequence, fingerprint
                        );
                    }
                }
            }
            if scan_sequence % SQUARE_CACHE_MAINTENANCE_INTERVAL == 0 {
                let maintenance_started = Instant::now();
                let integrity = workspace.cache.audit_integrity(scan_sequence, true);
                cache_audit_us = maintenance_started.elapsed().as_micros() as u64;
                if integrity.repaired {
                    workspace.lookup_stats.record_invalidation();
                }
            }
            vision_performance().last_classify_us.store(classify_started.elapsed().as_micros() as u64, Ordering::Relaxed);
        
            // The CNN labels are in screen row-major order. Infer which army occupies the
            // lower ranks before converting to canonical a1..h8 square indexing.
            let mut white_bottom = 0.0f32;
            let mut black_bottom = 0.0f32;
            for visual in 0..64 {
                let row = visual / 8;
                let piece = classified[visual].0.unwrap_or('.');
                let edge_weight = 2.0f32;
                if row >= 6 {
                    if piece.is_ascii_uppercase() && piece != '.' { white_bottom += edge_weight; }
                    if piece.is_ascii_lowercase() && piece != '.' { black_bottom += edge_weight; }
                } else if row <= 1 {
                    if piece.is_ascii_uppercase() && piece != '.' { white_bottom -= edge_weight; }
                    if piece.is_ascii_lowercase() && piece != '.' { black_bottom -= edge_weight; }
                }
            }
            let orientation = if white_bottom >= black_bottom { "white" } else { "black" };
        
            let mut board = [b'.'; 64];
            let mut confidences = [0.0f32; 64];
            let mut margins = [0.0f32; 64];
            let mut confidence_sum = 0.0f32;
            for screen_index in 0..64 {
                let row = screen_index / 8;
                let col = screen_index % 8;
                let (rank, file) = if orientation == "white" {
                    (7 - row, col)
                } else {
                    (row, 7 - col)
                };
                let internal = rank * 8 + file;
                let (piece, confidence, margin) = classified[screen_index];
                let piece = piece.unwrap_or('.');
                if !b".PNBRQKpnbrqk".contains(&(piece as u8)) { return Err("invalid_piece_label"); }
                board[internal] = piece as u8;
                if !confidence.is_finite() || !(0.0..=1.0).contains(&confidence) ||
                    !margin.is_finite() || !(0.0..=1.0).contains(&margin) { return Err("invalid_piece_confidence"); }
                confidences[internal] = confidence;
                margins[internal] = margin;
                confidence_sum += confidence;
            }
            if !crate::plausible_position(&board) { return Err("implausible_recognized_board"); }
        
            let size = (right - left).min(bottom - top);
            if left < 0 || top < 0 || size < 120 || left + size > width as i32 ||
                top + size > height as i32 { return Err("invalid_board_bounds"); }
        
            let observation = VisionObservation {
                board,
                square_confidences: confidences,
                square_margins: margins,
                overall_confidence: confidence_sum / 64.0,
                grid_score: grid_score as _,
                orientation: orientation.to_owned(),
                left,
                top,
                size,
            };
            let total_scan_us = scan_started.elapsed().as_micros() as u64;
            if total_scan_us >= 40_000 {
                let now_unix_ms = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap_or_default()
                    .as_millis() as u64;
                let previous_log_ms = crate::LAST_SLOW_VISION_LOG_UNIX_MS.load(Ordering::Relaxed);
                if now_unix_ms.saturating_sub(previous_log_ms) >= 1_000 &&
                    crate::LAST_SLOW_VISION_LOG_UNIX_MS.compare_exchange(
                        previous_log_ms, now_unix_ms, Ordering::Relaxed, Ordering::Relaxed
                    ).is_ok()
                {
                    let piece_count = observation.board.iter().filter(|piece| **piece != b'.').count();
                    let performance = vision_performance();
                    crate::core_log(&format!(
                        "vision.slow_scan total_us={} sequence={} pieces={} misses={} uncertain={} apr_used={} cache_bytes={} locate_us={} prepare_us={} cache_lookup_us={} cnn_us={} apr_us={} classify_us={} cache_prune_us={} cache_audit_us={} track_hits={} full_searches={} workspace_bypasses={}",
                        total_scan_us,
                        scan_sequence,
                        piece_count,
                        scratch.misses.len(),
                        scratch.uncertain_squares.len(),
                        scratch.apr_indexes.len(),
                        performance.square_cache_bytes.load(Ordering::Relaxed),
                        performance.last_locate_us.load(Ordering::Relaxed),
                        performance.last_prepare_us.load(Ordering::Relaxed),
                        performance.last_cache_lookup_us.load(Ordering::Relaxed),
                        performance.last_cnn_us.load(Ordering::Relaxed),
                        performance.last_apr_us.load(Ordering::Relaxed),
                        performance.last_classify_us.load(Ordering::Relaxed),
                        cache_prune_us,
                        cache_audit_us,
                        performance.board_track_hits.load(Ordering::Relaxed),
                        performance.board_track_full_searches.load(Ordering::Relaxed),
                        performance.workspace_lock_bypasses.load(Ordering::Relaxed),
                    ));
                }
            }
            Ok(observation)
        }
        
        #[cfg(test)]
        mod tests {
            use super::*;
        
            #[test]
            fn visual_descriptor_is_deterministic_and_dimension_sensitive() {
                let image = Image { width: 8, height: 8, channels: 1, data: (0..64).collect() };
                let same = image.clone();
                assert_eq!(visual_descriptor(&image), visual_descriptor(&same));
                let mut changed = image.clone();
                changed.data[0] = 255;
                assert_eq!(visual_descriptor(&image), visual_descriptor(&changed));
                changed.data[45] = 255;
                assert_ne!(visual_descriptor(&image), visual_descriptor(&changed));
            }

            #[test]
            fn visual_descriptor_distance_is_bounded_to_sixteen_cells() {
                let a = [0u8; 16];
                let b = [255u8; 16];
                assert_eq!(visual_descriptor_distance(&a, &a), 0);
                assert_eq!(visual_descriptor_distance(&a, &b), 16);
            }

            #[test]
            fn temporal_memory_tracks_stability_and_piece_changes_without_overriding_input() {
                let mut memory = VCacheTemporalMemory::default();
                let images: Vec<Image> = (0..64).map(|index| Image {
                    width: 4, height: 4, channels: 1, data: vec![index as u8; 16]
                }).collect();
                let mut classified = [(Some('P'), 0.95, 0.5); 64];
                let first = memory.observe(&classified, &images, 1);
                assert!(first.iter().all(|delta| !delta.stable));
                let second = memory.observe(&classified, &images, 2);
                assert!(second.iter().all(|delta| !delta.stable));
                let third = memory.observe(&classified, &images, 3);
                assert!(third.iter().all(|delta| delta.stable));
                classified[9] = (Some('N'), 0.97, 0.6);
                let fourth = memory.observe(&classified, &images, 4);
                assert!(fourth[9].piece_changed);
                assert!(fourth[9].changed);
                assert_eq!(fourth[9].change_count, 1);
                assert_eq!(memory.square_memory(9).and_then(|square| square.last_piece), Some('N'));
            }

            #[test]
            fn temporal_memory_rejects_out_of_order_scans() {
                let mut memory = VCacheTemporalMemory::default();
                let images: Vec<Image> = (0..64).map(|_| Image {
                    width: 2, height: 2, channels: 1, data: vec![4; 4]
                }).collect();
                let classified = [(Some('B'), 0.9, 0.4); 64];
                memory.observe(&classified, &images, 12);
                let before = memory.total_observations;
                memory.observe(&classified, &images, 11);
                assert_eq!(memory.total_observations, before);
                assert_eq!(memory.last_sequence, 12);
            }

            #[test]
            fn confidence_window_evicts_old_values_and_reports_low_ratio() {
                let mut window = VCacheConfidenceWindow::default();
                for _ in 0..V_CACHE_CONFIDENCE_WINDOW { window.push(0.5); }
                assert_eq!(window.len, V_CACHE_CONFIDENCE_WINDOW);
                assert!((window.low_ratio() - 1.0).abs() < f32::EPSILON);
                window.push(0.95);
                assert!(window.mean() > 0.5);
                assert!(window.low_ratio() < 1.0);
                window.clear();
                assert_eq!(window.len, 0);
                assert_eq!(window.mean(), 0.0);
            }

            #[test]
            fn board_history_is_bounded_and_searchable_by_fingerprint() {
                let mut memory = VCacheTemporalMemory::default();
                let images: Vec<Image> = (0..64).map(|_| Image {
                    width: 2, height: 2, channels: 1, data: vec![8; 4]
                }).collect();
                let classified = [(Some('R'), 0.95, 0.5); 64];
                for sequence in 1..=(V_CACHE_BOARD_HISTORY as u64 + 3) {
                    memory.observe(&classified, &images, sequence);
                }
                assert_eq!(memory.board_history.len(), V_CACHE_BOARD_HISTORY);
                let fingerprint = board_fingerprint(&[b'R'; 64]);
                assert!(memory.snapshot_by_fingerprint(fingerprint).is_some());
                assert_eq!(memory.latest_snapshot().map(|snapshot| snapshot.sequence), Some(15));
            }

            #[test]
            fn appearance_catalog_keeps_piece_variants_separate() {
                let mut memory = VCacheTemporalMemory::default();
                let first = [10u8; 16];
                let second = [200u8; 16];
                memory.observe_appearance(b'P', first, 0.9, 1);
                memory.observe_appearance(b'N', first, 0.9, 1);
                memory.observe_appearance(b'P', second, 0.8, 2);
                assert_eq!(memory.appearance_variant_count('P'), 2);
                assert_eq!(memory.appearance_variant_count('N'), 1);
                assert_eq!(memory.total_appearance_misses, 3);
            }

            #[test]
            fn transition_ledger_tracks_repeats_and_bounds_history() {
                let mut ledger = VCacheTransitionLedger::default();
                let first = VCacheBoardSnapshot {
                    sequence: 1, fingerprint: 11, ..VCacheBoardSnapshot::default()
                };
                let second = VCacheBoardSnapshot {
                    sequence: 2, fingerprint: 12, changed_mask: 0b11,
                    ..VCacheBoardSnapshot::default()
                };
                ledger.record(&first, &second);
                ledger.record(&first, &second);
                assert_eq!(ledger.total_transitions, 2);
                assert_eq!(ledger.repeated_transitions, 1);
                assert_eq!(ledger.find(11, 12).map(|entry| entry.changed_squares), Some(2));
                assert!((ledger.recent_change_average() - 2.0).abs() < f32::EPSILON);
                ledger.clear();
                assert!(ledger.entries.is_empty());
            }

            #[test]
            fn geometry_memory_tracks_reuse_and_limits_history() {
                let mut memory = VCacheGeometryMemory::default();
                let key = VisionGeometryKey {
                    frame_width: 800, frame_height: 600, left: 10, top: 20,
                    right: 490, bottom: 500, direct_crop: true,
                };
                assert!(!memory.observe(key, 1));
                assert!(!memory.observe(key, 2));
                assert_eq!(memory.frequency(key), 2);
                let mut next = key;
                next.left += 1;
                assert!(memory.observe(next, 3));
                assert_eq!(memory.most_frequent(), Some(key));
                for index in 0..20 {
                    let mut other = key;
                    other.left = index + 100;
                    memory.observe(other, index as u64 + 4);
                }
                assert!(memory.records.len() <= 16);
                memory.clear();
                assert!(memory.active.is_none());
            }

            #[test]
            fn square_change_summary_uses_independent_bitmasks() {
                let mut deltas = [VCacheSquareDelta::default(); 64];
                deltas[0].changed = true;
                deltas[0].piece_changed = true;
                deltas[1].uncertain = true;
                deltas[2].stable = true;
                let summary = VCacheSquareChangeSummary::from_deltas(&deltas);
                assert_eq!(summary.changed_count(), 1);
                assert_eq!(summary.uncertain_count(), 1);
                assert_eq!(summary.stable_count(), 1);
                assert_eq!(summary.piece_change_count, 1);
                assert!(!summary.is_quiet());
                assert!(!summary.needs_rescan());
            }

            #[test]
            fn lookup_stats_report_safe_empty_and_nonempty_hit_rates() {
                let mut stats = VCacheLookupStats::default();
                assert_eq!(stats.hit_rate(), 0.0);
                stats.record_hit();
                stats.record_miss();
                stats.record_exact_check();
                stats.record_fingerprint_reject();
                assert!((stats.hit_rate() - 0.5).abs() < f32::EPSILON);
                assert_eq!(stats.exact_pixel_checks, 1);
                assert_eq!(stats.fingerprint_rejects, 1);
                stats.reset();
                assert_eq!(stats.hits, 0);
            }

            #[test]
            fn square_event_history_is_a_bounded_newest_first_ring() {
                let mut history = VCacheSquareEventHistory::default();
                for sequence in 1..=40 {
                    history.push(VCacheSquareEvent {
                        sequence,
                        square: 4,
                        kind: VCacheSquareEventKind::StableObservation,
                        ..VCacheSquareEvent::default()
                    });
                }
                assert_eq!(history.len, 32);
                assert_eq!(history.newest(0).map(|event| event.sequence), Some(40));
                assert_eq!(history.newest(31).map(|event| event.sequence), Some(9));
                assert_eq!(history.dropped_events, 8);
                assert_eq!(history.count_kind(VCacheSquareEventKind::StableObservation), 32);
            }

            #[test]
            fn uncertainty_scheduler_prioritizes_changed_uncertain_squares() {
                let mut scheduler = VCacheUncertaintyScheduler::default();
                let mut deltas = [VCacheSquareDelta::default(); 64];
                deltas[7].uncertain = true;
                deltas[7].piece_changed = true;
                deltas[20].appearance_changed = true;
                scheduler.update(&deltas, 9);
                let batch = scheduler.next_batch(1);
                assert_eq!(batch.len(), 1);
                assert_eq!(batch[0].square, 7);
                assert_ne!(scheduler.pending_mask(), 0);
                assert!(scheduler.mark_completed(7));
                assert_eq!(scheduler.pending_mask() & (1 << 7), 0);
            }

            #[test]
            fn board_archive_tracks_repeated_positions_without_unbounded_growth() {
                let mut archive = VCacheBoardStateArchive::default();
                let snapshot = VCacheBoardSnapshot {
                    sequence: 1, board: [b'P'; 64], fingerprint: 88,
                    ..VCacheBoardSnapshot::default()
                };
                assert!(!archive.observe(&snapshot));
                let mut repeated = snapshot.clone();
                repeated.sequence = 2;
                assert!(archive.observe(&repeated));
                assert_eq!(archive.find(88).map(|entry| entry.occurrences), Some(2));
                assert_eq!(archive.most_repeated().map(|entry| entry.fingerprint), Some(88));
                for fingerprint in 100..220 {
                    let item = VCacheBoardSnapshot { fingerprint, ..snapshot.clone() };
                    archive.observe(&item);
                }
                assert!(archive.entries.len() <= 96);
            }

            #[test]
            fn movement_history_only_matches_same_piece_from_vacated_to_filled_squares() {
                let mut history = VCacheMovementHistory::default();
                let mut before = [b'.'; 64];
                let mut after = before;
                before[8] = b'P';
                after[8] = b'.';
                after[24] = b'P';
                let mut confidence = [0.0f32; 64];
                confidence[24] = 0.97;
                let movements = history.compare_boards(&before, &after, &confidence, 4);
                assert_eq!(movements.len(), 1);
                assert_eq!(movements[0].from_square, 8);
                assert_eq!(movements[0].to_square, 24);
                assert!(movements[0].corroborated);
                assert_eq!(history.latest(), movements.first());
            }

            #[test]
            fn movement_history_rejects_low_confidence_as_uncorroborated() {
                let mut history = VCacheMovementHistory::default();
                let mut before = [b'.'; 64];
                let mut after = before;
                before[1] = b'N';
                after[1] = b'.';
                after[18] = b'N';
                let mut confidence = [0.0f32; 64];
                confidence[18] = 0.55;
                let movements = history.compare_boards(&before, &after, &confidence, 7);
                assert_eq!(movements.len(), 1);
                assert!(!movements[0].corroborated);
                assert_eq!(history.corroborated_pairs, 0);
            }

            #[test]
            fn model_epoch_invalidates_only_when_versions_change() {
                let mut epoch = VCacheModelEpoch::default();
                assert!(!epoch.observe_versions(2, 3));
                assert_eq!(epoch.generation, 1);
                assert!(!epoch.observe_versions(2, 3));
                assert!(epoch.observe_versions(3, 3));
                assert_eq!(epoch.generation, 2);
                assert_eq!(epoch.invalidations, 1);
            }

            #[test]
            fn square_lineage_keeps_eight_recent_visual_observations() {
                let mut lineage = VCacheSquareLineage::default();
                let image = Image { width: 4, height: 4, channels: 1, data: vec![7; 16] };
                assert!(!lineage.record(4, &image, 'P', 0.9, 1));
                assert!(lineage.record(4, &image, 'P', 0.9, 2));
                for sequence in 3..=12 {
                    lineage.record(4, &Image {
                        width: 4, height: 4, channels: 1, data: vec![sequence as u8; 16]
                    }, 'P', 0.9, sequence);
                }
                assert_eq!(lineage.recent(4, 0).map(|point| point.sequence), Some(12));
                assert_eq!(lineage.recent(4, 7).map(|point| point.sequence), Some(5));
                assert_eq!(lineage.count_piece(4, 'P'), 8);
                assert!(lineage.repeated_visuals >= 1);
            }

            #[test]
            fn cache_integrity_audit_detects_and_repairs_accounting_drift() {
                let mut cache = SquareRecognitionCache::default();
                let image = Image { width: 2, height: 2, channels: 1, data: vec![3; 4] };
                cache.store(0, &image, (Some('P'), 0.9, 0.4), 1, sampled_visual_fingerprint(&image));
                cache.bytes = 99;
                let report = cache.audit_integrity(2, true);
                assert!(report.repaired);
                assert_eq!(cache.bytes, 4);
                assert_eq!(cache.audit_integrity(3, false).actual_bytes, 4);
            }

            #[test]
            fn frame_history_aggregates_hits_and_wraps_without_growth() {
                let mut history = VCacheFrameHistory::default();
                for sequence in 1..=40 {
                    history.push(VCacheFrameMetrics {
                        sequence,
                        lookup_hits: 3,
                        lookup_misses: 1,
                        full_scan: sequence % 10 == 0,
                        ..VCacheFrameMetrics::default()
                    });
                }
                assert_eq!(history.len, 32);
                assert_eq!(history.newest(0).map(|frame| frame.sequence), Some(40));
                assert_eq!(history.full_scan_count(), 4);
                assert!((history.average_hit_rate() - 0.75).abs() < f32::EPSILON);
            }

            #[test]
            fn confidence_trend_detects_recovery_and_degradation() {
                let mut window = VCacheConfidenceWindow::default();
                for value in [0.4, 0.45, 0.5, 0.9, 0.95, 0.98] { window.push(value); }
                let trend = window.trend();
                assert!(trend.improving);
                assert!(!trend.degrading);
                assert!(window.percentile(50) > 0.4);
                window.clear();
                for value in [0.95, 0.9, 0.8, 0.5, 0.4, 0.3] { window.push(value); }
                assert!(window.trend().degrading);
            }

            #[test]
            fn anomaly_detector_marks_repeated_uncertain_squares() {
                let mut detector = VCacheAnomalyDetector::default();
                let memory = [VCacheSquareMemory::default(); 64];
                let mut deltas = [VCacheSquareDelta::default(); 64];
                deltas[22].uncertain = true;
                for sequence in 1..=8 { detector.observe(&deltas, &memory, sequence); }
                assert_eq!(detector.squares[22].severity, 3);
                assert_ne!(detector.unstable_mask() & (1 << 22), 0);
                assert_eq!(detector.most_unstable().map(|square| square.square), Some(22));
                deltas[22].uncertain = false;
                detector.observe(&deltas, &memory, 9);
                assert_eq!(detector.squares[22].repeated_uncertain_streak, 0);
                assert!(detector.recovered_squares > 0);
            }

            #[test]
            fn board_consensus_requires_multiple_observed_frames() {
                let mut memory = VCacheTemporalMemory::default();
                let images: Vec<Image> = (0..64).map(|_| Image {
                    width: 2, height: 2, channels: 1, data: vec![6; 4]
                }).collect();
                let classified = [(Some('Q'), 0.95, 0.5); 64];
                for sequence in 1..=4 { memory.observe(&classified, &images, sequence); }
                let fingerprint = board_fingerprint(&[b'Q'; 64]);
                let consensus = memory.board_consensus(fingerprint, 3);
                assert!(consensus.consensus);
                assert_eq!(consensus.matching_snapshots, 4);
                assert_eq!(memory.square_stability_mask().count_ones(), 64);
                assert_eq!(memory.square_uncertainty_mask(), 0);
                assert_eq!(memory.weakest_squares(4).len(), 4);
            }

            #[test]
            fn retention_rank_protects_reused_high_confidence_entries() {
                let cold = SquareCacheEntry {
                    width: 2, height: 2, channels: 1, model_version: 1,
                    preprocess_version: 1, sampled_fingerprint: 1,
                    visual_descriptor: [0; 16], pixels: vec![1; 4],
                    result: (Some('P'), 0.75, 0.2), sequence: 1,
                    last_used_sequence: 1, hit_count: 0,
                };
                let protected = SquareCacheEntry {
                    hit_count: 10, result: (Some('N'), 0.99, 0.6),
                    last_used_sequence: 2, ..cold.clone()
                };
                assert!(VCacheRetentionRank::for_entry(&protected, 20).eviction_tuple()
                    > VCacheRetentionRank::for_entry(&cold, 20).eviction_tuple());
            }

            #[test]
            fn ranked_cache_eviction_removes_low_value_variant_first() {
                let mut cache = SquareRecognitionCache::default();
                let low = Image { width: 2, height: 2, channels: 1, data: vec![1; 4] };
                let high = Image { width: 2, height: 2, channels: 1, data: vec![2; 4] };
                cache.store(0, &low, (Some('P'), 0.75, 0.2), 1, sampled_visual_fingerprint(&low));
                cache.store(1, &high, (Some('N'), 0.99, 0.6), 2, sampled_visual_fingerprint(&high));
                for _ in 0..10 {
                    cache.lookup(1, &high, sampled_visual_fingerprint(&high), 3);
                }
                assert!(cache.remove_ranked_victim(None, 20));
                assert!(cache.lookup(0, &low, sampled_visual_fingerprint(&low), 21).is_none());
                assert!(cache.lookup(1, &high, sampled_visual_fingerprint(&high), 22).is_some());
            }

            #[test]
            fn frame_coherence_penalizes_uncertain_and_anomalous_squares() {
                let history = VCacheFrameHistory::default();
                let mut summary = VCacheSquareChangeSummary::default();
                summary.stable_mask = u64::MAX;
                let clean = VCacheFrameCoherence::evaluate(summary, 0, &history);
                summary.uncertain_mask = 0xFFFF;
                let noisy = VCacheFrameCoherence::evaluate(summary, 0xFFFF, &history);
                assert!(clean.coherence_score > noisy.coherence_score);
                assert!(noisy.requires_review);
            }

            #[test]
            fn piece_identity_profiles_track_confidence_and_stability() {
                let mut profiles = VCachePieceIdentityMemory::default();
                profiles.observe('N', 0.95, 0.5, 1, true);
                profiles.observe('N', 0.75, 0.4, 2, false);
                profiles.observe('B', 0.70, 0.2, 3, false);
                let knight = profiles.profile('N').unwrap();
                assert_eq!(knight.observations, 2);
                assert_eq!(knight.stable_observations, 1);
                assert!(knight.confidence_min <= knight.confidence_max);
                assert_eq!(profiles.most_reliable().map(|profile| profile.piece), Some(b'N'));
                assert_eq!(profiles.least_reliable().map(|profile| profile.piece), Some(b'B'));
                assert_eq!(profiles.total_classifications, 3);
                assert_eq!(profiles.total_uncertain, 2);
            }

            #[test]
            fn piece_identity_profiles_ignore_unknown_labels() {
                let mut profiles = VCachePieceIdentityMemory::default();
                profiles.observe('?', 0.99, 0.99, 1, true);
                profiles.observe('.', 0.99, 0.99, 2, true);
                assert_eq!(profiles.total_classifications, 0);
                assert!(profiles.profile('?').is_none());
            }

            #[test]
            fn motion_pattern_memory_counts_repeated_piece_paths() {
                let mut memory = VCacheMotionPatternMemory::default();
                let first = VCachePieceMovement {
                    from_square: 12, to_square: 28, piece: b'P',
                    confidence_milli: 970, sequence: 1, corroborated: true,
                };
                memory.observe(first);
                memory.observe(VCachePieceMovement { sequence: 5, ..first });
                assert_eq!(memory.patterns.len(), 1);
                assert_eq!(memory.patterns[0].occurrences, 2);
                assert_eq!(memory.repeated_patterns, 1);
                assert_eq!(memory.most_common().map(|pattern| pattern.last_seen_sequence), Some(5));
            }

            #[test]
            fn motion_pattern_memory_keeps_distinct_paths_separate() {
                let mut memory = VCacheMotionPatternMemory::default();
                let first = VCachePieceMovement {
                    from_square: 8, to_square: 16, piece: b'P',
                    confidence_milli: 900, sequence: 1, corroborated: true,
                };
                memory.observe(first);
                memory.observe(VCachePieceMovement { to_square: 24, sequence: 2, ..first });
                memory.observe(VCachePieceMovement { piece: b'N', sequence: 3, ..first });
                assert_eq!(memory.patterns.len(), 3);
                assert_eq!(memory.new_patterns, 3);
                assert_eq!(memory.repeated_patterns, 0);
            }

            #[test]
            fn temporal_queries_expose_recent_changes_and_board_confidence() {
                let mut memory = VCacheTemporalMemory::default();
                let images: Vec<Image> = (0..64).map(|_| Image {
                    width: 2, height: 2, channels: 1, data: vec![5; 4]
                }).collect();
                let first = [(Some('P'), 0.9, 0.4); 64];
                memory.observe(&first, &images, 1);
                let mut second = first;
                second[3] = (Some('N'), 0.95, 0.5);
                memory.observe(&second, &images, 2);
                assert_ne!(memory.recent_change_mask(2) & (1 << 3), 0);
                assert_ne!(memory.frequently_changing_squares(1) & (1 << 3), 0);
                assert_eq!(memory.recent_board_fingerprint_count(board_fingerprint(&{
                    let mut board = [b'P'; 64]; board[3] = b'N'; board
                })), 1);
                assert!(memory.latest_board_confidence() > 0.8);
                assert!(memory.board_history_change_rate() > 0.0);
            }

            #[test]
            fn uncertainty_scheduler_exposes_reason_counts_and_highest_priority() {
                let mut scheduler = VCacheUncertaintyScheduler::default();
                let mut deltas = [VCacheSquareDelta::default(); 64];
                deltas[1].uncertain = true;
                deltas[2].piece_changed = true;
                deltas[2].uncertain = true;
                scheduler.update(&deltas, 4);
                assert_eq!(scheduler.pending_count(), 2);
                assert_eq!(scheduler.pending_for_reason(1), 2);
                assert_eq!(scheduler.highest_priority().map(|candidate| candidate.square), Some(2));
            }

            #[test]
            fn anomaly_detector_can_count_severity_bands() {
                let mut detector = VCacheAnomalyDetector::default();
                detector.squares[0].severity = 1;
                detector.squares[1].severity = 2;
                detector.squares[2].severity = 3;
                assert_eq!(detector.severity_count(1), 3);
                assert_eq!(detector.severity_count(2), 2);
                assert_eq!(detector.highest_severity_mask(3), 1 << 2);
            }

            #[test]
            fn motion_pattern_memory_ranks_corroborated_paths() {
                let mut memory = VCacheMotionPatternMemory::default();
                memory.observe(VCachePieceMovement {
                    from_square: 1, to_square: 18, piece: b'N', sequence: 1,
                    confidence_milli: 950, corroborated: true,
                });
                memory.observe(VCachePieceMovement {
                    from_square: 1, to_square: 18, piece: b'N', sequence: 2,
                    confidence_milli: 950, corroborated: true,
                });
                memory.observe(VCachePieceMovement {
                    from_square: 8, to_square: 16, piece: b'P', sequence: 3,
                    confidence_milli: 600, corroborated: false,
                });
                assert_eq!(memory.most_corroborated().map(|pattern| pattern.from_square), Some(1));
                assert_eq!(memory.recent_pattern_count(2), 2);
            }

            #[test]
            fn temporal_diagnostics_distinguish_empty_and_useful_history() {
                let empty = VCacheTemporalDiagnostics::default();
                assert!(!empty.has_useful_history());
                assert_eq!(empty.appearance_hit_rate(), 0.0);
                assert_eq!(empty.uncertainty_rate(), 0.0);
                let populated = VCacheTemporalDiagnostics {
                    observations: 4,
                    board_history_len: 4,
                    appearance_matches: 3,
                    appearance_misses: 1,
                    uncertain_observations: 32,
                    ..VCacheTemporalDiagnostics::default()
                };
                assert!(populated.has_useful_history());
                assert!((populated.appearance_hit_rate() - 0.75).abs() < f32::EPSILON);
                assert!((populated.uncertainty_rate() - 0.125).abs() < f32::EPSILON);
            }

            #[test]
            fn dimensions_are_checked_before_allocating() {
                assert!(scan_frame(&[], 100, 100, &[], false).is_err());
                assert!(scan_frame(&[0; 10], 160, 160, &[], false).is_err());
            }
        
            #[test]
            fn overlay_mask_inpainting_preserves_square_buffer_dimensions() {
                let mut squares = vec![Image::new(32, 32, 1); 64];
                let arrow = Arrow { from: 12, to: 28, category: 1, promotion: 0 };
                let mut original = Vec::new();
                erase_overlay_mask_from_squares(&mut squares, &[arrow], false, &mut original);
                assert!(squares.iter().all(|s| s.width == 32 && s.height == 32 && s.data.len() == 1024));
            }

            #[test]
            fn recognition_cache_requires_exact_pixels_dimensions_and_versions() {
                let mut cache = SquareRecognitionCache::default();
                let image = Image { width: 4, height: 4, channels: 1, data: vec![17; 16] };
                let result = (Some('N'), 0.95, 0.42);
                let fingerprint = sampled_visual_fingerprint(&image);
                cache.store(3, &image, result, 10, fingerprint);
                assert_eq!(cache.lookup(3, &image, fingerprint, 11), Some(result));

                cache.entries[3][0].model_version += 1;
                assert_eq!(cache.lookup(3, &image, fingerprint, 12), None);
                cache.store(3, &image, result, 13, fingerprint);
                assert_eq!(cache.entries[3].len(), 2);
                cache.entries[3][1].preprocess_version += 1;
                assert_eq!(cache.lookup(3, &image, fingerprint, 14), None);

                let wrong_dimensions = Image { width: 2, height: 8, channels: 1, data: vec![17; 16] };
                assert_eq!(
                    cache.lookup(3, &wrong_dimensions, sampled_visual_fingerprint(&wrong_dimensions), 17),
                    None
                );
                cache.store(4, &image, (Some('P'), f32::NAN, 0.5), 19, fingerprint);
                cache.store(5, &image, (Some('P'), 0.99, f32::INFINITY), 20, fingerprint);
                assert_eq!(cache.lookup(4, &image, fingerprint, 21), None);
                assert_eq!(cache.lookup(5, &image, fingerprint, 22), None);
            }

            #[test]
            fn older_scan_cannot_replace_a_newer_square_cache_entry() {
                let mut cache = SquareRecognitionCache::default();
                let newer = Image { width: 2, height: 2, channels: 1, data: vec![9; 4] };
                let older = Image { width: 2, height: 2, channels: 1, data: vec![8; 4] };
                let newer_result = (Some('Q'), 0.98, 0.6);
                let older_result = (Some('R'), 0.99, 0.7);
                cache.store(0, &newer, newer_result, 20, sampled_visual_fingerprint(&newer));
                cache.store(0, &older, older_result, 10, sampled_visual_fingerprint(&older));
                assert_eq!(
                    cache.lookup(0, &newer, sampled_visual_fingerprint(&newer), 21),
                    Some(newer_result)
                );
                assert_eq!(
                    cache.lookup(0, &older, sampled_visual_fingerprint(&older), 22),
                    None
                );
            }

            #[test]
            fn geometry_change_keeps_exact_pixel_cache_variants() {
                let mut workspace = VisionWorkspace::default();
                let first_geometry = VisionGeometryKey {
                    frame_width: 400, frame_height: 400, left: 0, top: 0,
                    right: 400, bottom: 400, direct_crop: true,
                };
                let next_geometry = VisionGeometryKey { left: 2, top: 1, ..first_geometry };
                let image = Image { width: 2, height: 2, channels: 1, data: vec![9; 4] };
                let fingerprint = sampled_visual_fingerprint(&image);
                workspace.geometry = Some(first_geometry);
                workspace.cache.store(0, &image, (Some('P'), 0.95, 0.5), 1, fingerprint);
                workspace.geometry = Some(next_geometry);
                assert_eq!(
                    workspace.cache.lookup(0, &image, fingerprint, 2),
                    Some((Some('P'), 0.95, 0.5))
                );
                assert_eq!(workspace.cache.bytes, 4);
            }

            #[test]
            fn sampled_fingerprint_is_only_a_filter_and_exact_pixels_still_decide_hits() {
                let mut cache = SquareRecognitionCache::default();
                let image = Image { width: 10, height: 10, channels: 1, data: vec![17; 100] };
                let mut changed = image.clone();
                changed.data[1] = 18;
                let fingerprint = sampled_visual_fingerprint(&image);
                assert_eq!(fingerprint, sampled_visual_fingerprint(&changed));
                cache.store(2, &image, (Some('R'), 0.95, 0.42), 1, fingerprint);
                assert_eq!(
                    cache.lookup(2, &changed, fingerprint, 2),
                    None,
                    "a matching sampled fingerprint must never bypass exact byte validation"
                );
            }

            #[test]
            fn each_square_retains_multiple_exact_crop_variants() {
                let mut cache = SquareRecognitionCache::default();
                let images: Vec<Image> = (1..=9)
                    .map(|value| Image { width: 2, height: 2, channels: 1, data: vec![value; 4] })
                    .collect();
                for (index, image) in images.iter().take(SQUARE_CACHE_MAX_VARIANTS_PER_SQUARE).enumerate() {
                    cache.store(
                        0, image, (Some('P'), 0.90 + index as f32 * 0.01, 0.4),
                        index as u64 + 1, sampled_visual_fingerprint(image)
                    );
                }
                // Refresh the oldest variant so the next store evicts the second-oldest.
                assert!(cache.lookup(0, &images[0], sampled_visual_fingerprint(&images[0]), 10).is_some());
                cache.store(0, &images[8], (Some('N'), 0.99, 0.5), 11, sampled_visual_fingerprint(&images[8]));
                assert_eq!(cache.entries[0].len(), SQUARE_CACHE_MAX_VARIANTS_PER_SQUARE);
                assert!(cache.lookup(0, &images[0], sampled_visual_fingerprint(&images[0]), 12).is_some());
                assert!(cache.lookup(0, &images[1], sampled_visual_fingerprint(&images[1]), 13).is_none());
                for index in 2..=8 {
                    assert!(cache.lookup(0, &images[index], sampled_visual_fingerprint(&images[index]), 14 + index as u64).is_some());
                }
            }

            #[test]
            fn periodic_recognition_batches_eight_squares_without_changing_refresh_cadence() {
                let mut refreshed = [0u32; 64];
                let mut batches = 0usize;
                for sequence in 1..=FULL_RECOGNITION_INTERVAL {
                    let forced: Vec<usize> = (0..64)
                        .filter(|index| should_force_square_recognition(sequence, *index))
                        .collect();
                    if !forced.is_empty() {
                        assert_eq!(forced.len(), FULL_RECOGNITION_GROUP_SIZE);
                        let row_mask = forced.iter().fold(0u8, |mask, index| {
                            mask | (1u8 << (*index / 8))
                        });
                        assert_eq!(row_mask, u8::MAX);
                        batches += 1;
                    }
                    for index in forced { refreshed[index] += 1; }
                }
                assert_eq!(refreshed, [1u32; 64]);
                assert_eq!(batches, FULL_RECOGNITION_GROUP_SIZE);
            }

            #[test]
            fn direct_crop_boundaries_match_ties_to_even_grid_division() {
                let side = 641usize;
                let boundaries: [usize; 9] =
                    std::array::from_fn(|index| rounded_eighth_boundary(index, side));
                assert_eq!(boundaries[0], 0);
                assert_eq!(boundaries[8], side);
                for index in 0..=8 {
                    let expected = ((index * side) as f64 / 8.0).round_ties_even() as usize;
                    assert_eq!(boundaries[index], expected);
                    if index > 0 { assert!(boundaries[index] > boundaries[index - 1]); }
                }
            }

            #[test]
            fn tracked_crop_uses_the_same_fixed_point_grayscale_as_shared_conversion() {
                let color = 0xff123456u32 as i32;
                let argb = vec![color; 8 * 8];
                let mut squares = Vec::new();
                fill_reused_board_squares(&mut squares, &argb, 8, 0, 0, 8);

                let mut rgb_data = Vec::with_capacity(8 * 8 * 3);
                for _ in 0..64 { rgb_data.extend_from_slice(&[0x12, 0x34, 0x56]); }
                let rgb = Image { width: 8, height: 8, channels: 3, data: rgb_data };
                let expected = crate::imaging::to_gray(&rgb);
                for row in 0..8 {
                    for col in 0..8 {
                        assert_eq!(squares[row * 8 + col].data, vec![expected.data[row * 8 + col]]);
                    }
                }
            }

            #[test]
            fn recognition_cache_stays_within_its_memory_budget() {
                let mut cache = SquareRecognitionCache::default();
                let image = Image { width: 400, height: 400, channels: 1, data: vec![4; 400 * 400] };
                for index in 0..64 {
                    cache.store(
                        index, &image, (Some('P'), 0.95, 0.5), index as u64 + 1,
                        sampled_visual_fingerprint(&image)
                    );
                }
                assert!(cache.bytes <= SQUARE_CACHE_MAX_BYTES);
                assert!(cache.entries.iter().flatten().count() <= 64);
            }
        }
        
    }

    
    use std::collections::HashMap;
    use std::sync::{Arc, Mutex, OnceLock};
    
    use arrows::ArrowPublisher;
    use autoplay::AutoPlayGate;
    use engine::EngineCoordinator;
    use frame_diff::FrameDifferenceGate;
    use scheduler::{LiveScheduler, ReconciliationWatchdog};
    use super::duck_fusion::LiveFusionObserver;
    use vision::VisionObservation;
    use state::StateOwner;
    use themes::ThemeBank;

    #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
    pub enum DuckIdlerMode {
        #[default]
        Active,
        BoardAbsent,
        Checkmate,
    }

    impl DuckIdlerMode {
        pub fn as_wire(self) -> &'static str {
            match self {
                Self::Active => "ACTIVE",
                Self::BoardAbsent => "BOARD_ABSENT_IDLE",
                Self::Checkmate => "CHECKMATE_IDLE",
            }
        }
    }

    const ORIENTATION_LOCK_MIN_RECOGNIZED_PIECES: usize = 15;
    const ORIENTATION_LOCK_PIECE_MIN_CONFIDENCE: f32 = 0.84;
    const ORIENTATION_LOCK_PIECE_MIN_MARGIN: f32 = 0.08;
    const ORIENTATION_LOCK_MIN_OVERALL_CONFIDENCE: f32 = 0.82;

    const STARTING_POSITION_BOARD: [u8; 64] = [
        b'R', b'N', b'B', b'Q', b'K', b'B', b'N', b'R',
        b'P', b'P', b'P', b'P', b'P', b'P', b'P', b'P',
        b'.', b'.', b'.', b'.', b'.', b'.', b'.', b'.',
        b'.', b'.', b'.', b'.', b'.', b'.', b'.', b'.',
        b'.', b'.', b'.', b'.', b'.', b'.', b'.', b'.',
        b'.', b'.', b'.', b'.', b'.', b'.', b'.', b'.',
        b'p', b'p', b'p', b'p', b'p', b'p', b'p', b'p',
        b'r', b'n', b'b', b'q', b'k', b'b', b'n', b'r',
    ];

    // This runs against the same live scan already used for the frame; it does not
    // trigger a second capture or vision pass. Unknown squares are tolerated, but every
    // confident square must agree with the exact initial arrangement. A 180-degree
    // transform is also checked because a manual player-side override can normalize it.
    fn starting_layout_matches(observed: &VisionObservation, rotated: bool) -> bool {
        let mut recognized_pieces = 0usize;

        for square in 0..64 {
            let expected = if rotated {
                STARTING_POSITION_BOARD[63 - square]
            } else {
                STARTING_POSITION_BOARD[square]
            };
            let actual = observed.board[square];
            let confidence = observed.square_confidences[square];
            let margin = observed.square_margins[square];
            let confident = confidence.is_finite() && margin.is_finite() &&
                confidence >= ORIENTATION_LOCK_PIECE_MIN_CONFIDENCE &&
                margin >= ORIENTATION_LOCK_PIECE_MIN_MARGIN;

            // Any detected piece must be in its exact starting square. A confidently
            // empty home square also disproves the starting layout; uncertain squares
            // are treated as unobserved rather than empty.
            if actual != expected {
                if actual != b'.' || confident {
                    return false;
                }
                continue;
            }

            if expected != b'.' && confident {
                recognized_pieces += 1;
            }
        }

        recognized_pieces >= ORIENTATION_LOCK_MIN_RECOGNIZED_PIECES
    }

    // This uses the current frame's live vision result; no second capture is triggered.
    fn is_confirmed_starting_position(observed: &VisionObservation) -> bool {
        observed.overall_confidence.is_finite() &&
            observed.overall_confidence >= ORIENTATION_LOCK_MIN_OVERALL_CONFIDENCE &&
            crate::plausible_position(&observed.board) &&
            (starting_layout_matches(observed, false) ||
             starting_layout_matches(observed, true))
    }

    const DUCKIDLER_ABSENT_CONFIRM_FRAMES: u8 = 2;

    #[derive(Clone, Debug, Default)]
    pub struct DuckIdler {
        mode: DuckIdlerMode,
        checkmate_board: Option<[u8; 64]>,
        consecutive_absent_frames: u8,
        orientation_locked: bool,
        locked_player_white: Option<bool>,
    }

    impl DuckIdler {
        pub fn mode(&self) -> DuckIdlerMode { self.mode }

        pub fn orientation_locked(&self) -> bool { self.orientation_locked }

        pub fn locked_player_white(&self) -> Option<bool> { self.locked_player_white }

        pub fn lock_orientation_and_player_color(
            &mut self,
            preferred_side: &str,
            detected_orientation: &str,
        ) {
            self.orientation_locked = true;
            self.locked_player_white = Some(match preferred_side {
                "white" => true,
                "black" => false,
                _ => detected_orientation != "black",
            });
        }

        pub fn release_orientation_and_player_color_lock(&mut self) {
            self.orientation_locked = false;
            self.locked_player_white = None;
        }

        pub fn note_board_seen(&mut self) {
            self.consecutive_absent_frames = 0;
        }

        pub fn note_board_absent(&mut self) -> bool {
            if self.mode == DuckIdlerMode::Checkmate || self.mode == DuckIdlerMode::BoardAbsent {
                return false;
            }
            self.consecutive_absent_frames = self.consecutive_absent_frames.saturating_add(1);
            if self.consecutive_absent_frames < DUCKIDLER_ABSENT_CONFIRM_FRAMES {
                return false;
            }
            self.mode = DuckIdlerMode::BoardAbsent;
            true
        }

        pub fn enter_checkmate(&mut self, generation: u64, fen: String, board: [u8; 64]) -> bool {
            if self.mode != DuckIdlerMode::Active || generation == 0 || fen.is_empty() {
                return false;
            }
            self.mode = DuckIdlerMode::Checkmate;
            self.checkmate_board = Some(board);
            // Release both the view-orientation lock and the player's piece-color lock.
            // The next game must earn a fresh lock from its own starting-position read.
            self.release_orientation_and_player_color_lock();
            true
        }

        pub fn is_new_game_candidate(&self, observed: &VisionObservation) -> bool {
            self.mode == DuckIdlerMode::Checkmate &&
                self.checkmate_board.as_ref().is_some_and(|previous| previous != &observed.board) &&
                is_confirmed_starting_position(observed)
        }

        pub fn activate_after_sync(&mut self) {
            self.mode = DuckIdlerMode::Active;
            self.checkmate_board = None;
        }
    }

    #[cfg(test)]
    mod duck_idler_tests {
        use super::*;

        const START: [u8; 64] = STARTING_POSITION_BOARD;

        #[test]
        fn absent_board_idles_until_existing_recognition_returns_it() {
            let mut idler = DuckIdler::default();
            for _ in 0..(DUCKIDLER_ABSENT_CONFIRM_FRAMES - 1) {
                assert!(!idler.note_board_absent());
                assert_eq!(idler.mode(), DuckIdlerMode::Active);
            }
            assert!(idler.note_board_absent());
            assert_eq!(idler.mode(), DuckIdlerMode::BoardAbsent);
            assert!(!idler.note_board_absent());
            idler.activate_after_sync();
            assert_eq!(idler.mode(), DuckIdlerMode::Active);
        }

        fn vision_observation(board: [u8; 64], confidence: f32) -> VisionObservation {
            VisionObservation {
                board,
                square_confidences: [confidence; 64],
                square_margins: [0.5; 64],
                overall_confidence: confidence,
                grid_score: 1.5,
                orientation: "white".into(),
                left: 0,
                top: 0,
                size: 640,
            }
        }

        #[test]
        fn checkmate_idle_rejects_the_same_board_and_low_confidence_changes() {
            let mut idler = DuckIdler::default();
            assert!(idler.enter_checkmate(9, "terminal-fen".into(), START));
            assert!(!idler.is_new_game_candidate(&vision_observation(START, 0.99)));
            let mut changed = START;
            changed[12] = b'.';
            changed[28] = b'P';
            assert!(!idler.is_new_game_candidate(&vision_observation(changed, 0.89)));
            assert_eq!(idler.mode(), DuckIdlerMode::Checkmate);
        }

        fn partial_starting_observation(piece_count: usize) -> VisionObservation {
            let mut observation = vision_observation(START, 0.95);
            let mut remaining_to_remove = 32usize.saturating_sub(piece_count.min(32));
            for square in 0..64 {
                if remaining_to_remove == 0 { break; }
                if START[square] != b'.' && square != 4 && square != 60 {
                    observation.board[square] = b'.';
                    observation.square_confidences[square] = 0.50;
                    observation.square_margins[square] = 0.02;
                    remaining_to_remove -= 1;
                }
            }
            observation.overall_confidence = 0.82;
            observation
        }

        #[test]
        fn orientation_lock_requires_fifteen_confident_pieces_in_the_exact_start_layout() {
            assert!(is_confirmed_starting_position(&partial_starting_observation(15)));
            assert!(!is_confirmed_starting_position(&partial_starting_observation(14)));

            let mut fifteen_non_kings = partial_starting_observation(17);
            fifteen_non_kings.square_confidences[4] = 0.50;
            fifteen_non_kings.square_margins[4] = 0.02;
            fifteen_non_kings.square_confidences[60] = 0.50;
            fifteen_non_kings.square_margins[60] = 0.02;
            assert!(is_confirmed_starting_position(&fifteen_non_kings));

            let mut moved = vision_observation(START, 0.99);
            moved.board[12] = b'.';
            moved.board[28] = b'P';
            assert!(!is_confirmed_starting_position(&moved));

            let mut manually_rotated = vision_observation([b'.'; 64], 0.99);
            for square in 0..64 {
                manually_rotated.board[square] = START[63 - square];
            }
            assert!(is_confirmed_starting_position(&manually_rotated));
        }

        #[test]
        fn checkmate_idle_nominates_only_a_verified_new_start_for_stateowner_validation() {
            let mut idler = DuckIdler::default();
            assert!(idler.enter_checkmate(11, "mate-fen".into(), [b'.'; 64]));
            assert!(idler.is_new_game_candidate(&partial_starting_observation(15)));
            assert!(!idler.is_new_game_candidate(&partial_starting_observation(14)));
        }

        #[test]
        fn orientation_and_player_color_locks_sleep_until_checkmate() {
            let mut idler = DuckIdler::default();
            idler.lock_orientation_and_player_color("black", "white");
            assert!(idler.orientation_locked());
            assert_eq!(idler.locked_player_white(), Some(false));
            assert!(idler.enter_checkmate(11, "mate-fen".into(), START));
            assert!(!idler.orientation_locked());
            assert_eq!(idler.locked_player_white(), None);
        }

        #[test]
        fn checkmate_requires_a_nonzero_generation_and_nonempty_fen() {
            let mut idler = DuckIdler::default();
            assert!(!idler.enter_checkmate(0, "mate".into(), START));
            assert!(!idler.enter_checkmate(1, String::new(), START));
            assert_eq!(idler.mode(), DuckIdlerMode::Active);
        }
    }

    pub struct LivePipeline {
        pub state: StateOwner,
        pub themes: Arc<Mutex<ThemeBank>>,
        capture_buffer: Arc<Mutex<Vec<i32>>>,
        vision_workspace: Arc<Mutex<vision::VisionWorkspace>>,
        pub scheduler: LiveScheduler,
        pub watchdog: ReconciliationWatchdog,
        pub duck_fusion: LiveFusionObserver,
        pub frame_gate: FrameDifferenceGate,
        pub engine: EngineCoordinator,
        pub move_history: engine::ConfirmedMoveHistory,
        pub arrows: ArrowPublisher,
        pub auto_play: AutoPlayGate,
        pub duck_idler: DuckIdler,
    }
    
    impl Default for LivePipeline {
        fn default() -> Self {
            Self {
                state: StateOwner::default(),
                themes: Arc::new(Mutex::new(ThemeBank::with_builtins())),
                capture_buffer: Arc::new(Mutex::new(Vec::new())),
                vision_workspace: Arc::new(Mutex::new(vision::VisionWorkspace::default())),
                scheduler: LiveScheduler::default(),
                watchdog: ReconciliationWatchdog::default(),
                duck_fusion: LiveFusionObserver::default(),
                frame_gate: FrameDifferenceGate::default(),
                engine: EngineCoordinator::default(),
                move_history: engine::ConfirmedMoveHistory::default(),
                arrows: ArrowPublisher::default(),
                auto_play: AutoPlayGate::default(),
                duck_idler: DuckIdler::default(),
            }
        }
    }
    
    impl LivePipeline {
        pub fn reset(&mut self) {
            self.state.reset();
            self.scheduler = LiveScheduler::default();
            self.watchdog.reset();
            self.duck_fusion.reset();
            self.frame_gate.reset();
            self.engine.invalidate();
            self.move_history = engine::ConfirmedMoveHistory::default();
            self.arrows = ArrowPublisher::default();
            self.auto_play.cancel();
            self.duck_idler = DuckIdler::default();
        }
    
        pub fn invalidate_after_board_change(&mut self) {
            self.engine.invalidate();
            self.auto_play.cancel();
            self.arrows.invalidate_generation(self.state.snapshot.board_generation);
        }
    }
    
    static SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<Mutex<LivePipeline>>>>> = OnceLock::new();
    
    pub fn session(id: i64) -> Option<Arc<Mutex<LivePipeline>>> {
        if id <= 0 { return None; }
        let sessions = SESSIONS.get_or_init(|| Mutex::new(HashMap::new()));
        let mut map = sessions.lock().ok()?;
        Some(map.entry(id).or_insert_with(|| Arc::new(Mutex::new(LivePipeline::default()))).clone())
    }
    
    pub fn theme_bank(id: i64) -> Option<Arc<Mutex<ThemeBank>>> {
        let owner = session(id)?;
        let themes = owner.lock().ok()?.themes.clone();
        Some(themes)
    }
    
    pub fn remove_session(id: i64) {
        if let Some(sessions) = SESSIONS.get() {
            if let Ok(mut map) = sessions.lock() { map.remove(&id); }
        }
    }
    
    #[cfg(test)]
    mod tests {
        use super::*;
        #[test]
        fn reset_clears_frame_gate_and_duckfusion_state() {
            let mut p = LivePipeline::default();
            let previous = super::position::Position::parse(
                "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
            ).unwrap();
            let accepted = previous.apply_uci("e2e4").unwrap();
            p.duck_fusion.begin(2, 10, accepted, Some(previous));
            assert!(p.duck_fusion.diagnostics().contains("duckFusionPending=1"));
            p.reset();
            assert!(p.duck_fusion.diagnostics().contains("duckFusionPending=0"));
        }

        #[test]
        fn capture_buffers_and_vision_workspaces_are_session_scoped() {
            let first = LivePipeline::default();
            let second = LivePipeline::default();
            assert!(!Arc::ptr_eq(&first.capture_buffer, &second.capture_buffer));
            assert!(!Arc::ptr_eq(&first.vision_workspace, &second.vision_workspace));
        }
    }
    
}

mod duck_fusion {
use jni::objects::{JBooleanArray, JClass, JFloatArray, JString};
use jni::sys::{jboolean, jfloat, jstring, JNI_TRUE};
use jni::JNIEnv;

const VALID_PIECES: &[u8] = b".PNBRQKpnbrqk";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum SquareEvidence { Unknown, Agreed(u8) }

fn valid_board(board: &[u8]) -> bool {
    board.len() == 64 && board.iter().all(|piece| VALID_PIECES.contains(piece))
}

fn valid_scores(scores: &[f32]) -> bool {
    scores.len() == 64 && scores.iter().all(|value| value.is_finite() && (0.0..=1.0).contains(value))
}

/// ChessTal emits confidence arrays in FEN rank order (a8..h1); the app board uses a1..h8.
fn fen_index_for_board_square(square: usize) -> usize {
    (7 - square / 8) * 8 + square % 8
}

fn fuse(
    trusted: &[u8],
    primary: &[u8],
    secondary: Option<(&[u8], &[f32], &[f32], &[bool])>,
    confidences: &[f32],
    overall: f32,
    secondary_score: f32,
    black_orientation: bool,
) -> Option<String> {
    if !valid_board(trusted) || !valid_board(primary) || !valid_scores(confidences) ||
        !overall.is_finite() || !(0.65..=1.0).contains(&overall) {
        return None;
    }
    if let Some((board, class_confidence, class_margin, masked_squares)) = secondary {
        if !valid_board(board) || !valid_scores(class_confidence) || !valid_scores(class_margin) ||
            masked_squares.len() != 64 || !secondary_score.is_finite() || secondary_score < 1.0 {
            return None;
        }
    }

    let mut fused = [SquareEvidence::Unknown; 64];
    for visual_index in 0..64usize {
        let row = visual_index / 8;
        let col = visual_index % 8;
        let square = if black_orientation { row * 8 + (7 - col) } else { (7 - row) * 8 + col };
        let primary_piece = primary[square];
        let changed = primary_piece != trusted[square];

        let evidence = if let Some((second, class_confidence, class_margin, masked_squares)) = secondary {
            // Overlay arrows/annotations can contaminate the CNN crop. For affected
            // squares, require very strong direct Vision evidence instead of trusting
            // a potentially occluded secondary classification.
            if masked_squares[visual_index] {
                if changed && confidences[visual_index] < 0.93 {
                    fused[square] = SquareEvidence::Unknown;
                    continue;
                }
            } else {
                if second[square] != primary_piece {
                    fused[square] = SquareEvidence::Unknown;
                    continue;
                }
                if changed {
                    let fen_index = fen_index_for_board_square(square);
                    if confidences[visual_index] < 0.62 ||
                        class_confidence[fen_index] < 0.52 ||
                        class_margin[fen_index] < 0.08 {
                        fused[square] = SquareEvidence::Unknown;
                        continue;
                    }
                }
            }
            SquareEvidence::Agreed(primary_piece)
        } else {
            if changed && confidences[visual_index] < 0.93 {
                fused[square] = SquareEvidence::Unknown;
                continue;
            }
            SquareEvidence::Agreed(primary_piece)
        };
        fused[square] = evidence;
    }

    let mut output = [b'.'; 64];
    for (index, evidence) in fused.iter().enumerate() {
        match evidence {
            SquareEvidence::Unknown => return None,
            SquareEvidence::Agreed(piece) => output[index] = *piece,
        }
    }
    String::from_utf8(output.to_vec()).ok()
}


/// Live DuckFusion consumes observations already produced by ordinary Live Vision frames.
/// It does not capture another image or launch another recognition pass.
use crate::live::position::Position;
use crate::live::vision::VisionObservation;

#[derive(Clone)]
pub struct CorrectionProposal {
    pub expected_generation: u64,
    pub expected_current_board: [u8; 64],
    pub restore_position: Position,
    pub frame_sequence: u64,
}

#[derive(Clone)]
struct PendingLiveFusion {
    expected_generation: u64,
    source_frame_sequence: u64,
    accepted_position: Position,
    previous_position: Option<Position>,
    accepted_agreements: u8,
    rollback_candidate_frames: u8,
    last_observation_sequence: u64,
    last_rollback_sequence: u64,
}

#[derive(Default)]
pub struct LiveFusionObserver {
    pending: Option<PendingLiveFusion>,
    agreements: u64,
    disagreements: u64,
    corrections: u64,
}

impl LiveFusionObserver {
    pub fn begin(
        &mut self,
        generation: u64,
        frame_sequence: u64,
        accepted_position: Position,
        previous_position: Option<Position>,
    ) {
        self.pending = Some(PendingLiveFusion {
            expected_generation: generation,
            source_frame_sequence: frame_sequence,
            accepted_position,
            previous_position,
            accepted_agreements: 0,
            rollback_candidate_frames: 0,
            last_observation_sequence: frame_sequence,
            last_rollback_sequence: 0,
        });
    }

    pub fn observe(
        &mut self,
        sequence: u64,
        current_generation: u64,
        observation: Option<&VisionObservation>,
    ) -> Option<CorrectionProposal> {
        let Some(mut pending) = self.pending.clone() else { return None; };
        if current_generation != pending.expected_generation ||
            sequence <= pending.source_frame_sequence ||
            sequence <= pending.last_observation_sequence ||
            sequence.saturating_sub(pending.source_frame_sequence) > 6 {
            self.pending = None;
            return None;
        }
        let Some(observation) = observation else {
            self.pending = Some(pending);
            return None;
        };
        pending.last_observation_sequence = sequence;

        if observation.overall_confidence.is_finite() &&
            observation.overall_confidence >= 0.84 &&
            observation.board == pending.accepted_position.board {
            pending.accepted_agreements = pending.accepted_agreements.saturating_add(1);
            pending.rollback_candidate_frames = 0;
            self.agreements = self.agreements.saturating_add(1);
            if pending.accepted_agreements >= 2 {
                self.pending = None;
            } else {
                self.pending = Some(pending);
            }
            return None;
        }

        pending.accepted_agreements = 0;
        if let Some(previous) = pending.previous_position.as_ref() {
            if observation.board == previous.board &&
                confirms_prior_position(previous, &pending.accepted_position, observation) {
                if sequence > pending.last_rollback_sequence {
                    pending.rollback_candidate_frames = pending.rollback_candidate_frames.saturating_add(1);
                    pending.last_rollback_sequence = sequence;
                }
                if pending.rollback_candidate_frames >= 2 {
                    self.corrections = self.corrections.saturating_add(1);
                    self.pending = None;
                    return Some(CorrectionProposal {
                        expected_generation: pending.expected_generation,
                        expected_current_board: pending.accepted_position.board,
                        restore_position: previous.clone(),
                        frame_sequence: sequence,
                    });
                }
                self.pending = Some(pending);
                return None;
            }
        }

        pending.rollback_candidate_frames = 0;
        self.disagreements = self.disagreements.saturating_add(1);
        self.pending = Some(pending);
        None
    }

    pub fn reset(&mut self) {
        self.pending = None;
    }

    pub fn diagnostics(&self) -> String {
        format!(
            "duckFusionPending={} duckFusionAgreements={} duckFusionDisagreements={} duckFusionCorrections={}",
            u8::from(self.pending.is_some()), self.agreements, self.disagreements, self.corrections
        )
    }
}

fn confirms_prior_position(
    previous: &Position,
    accepted: &Position,
    observation: &VisionObservation,
) -> bool {
    if !observation.overall_confidence.is_finite() || observation.overall_confidence < 0.84 {
        return false;
    }
    for square in 0..64 {
        if previous.board[square] != accepted.board[square] &&
            (!observation.square_confidences[square].is_finite() ||
             observation.square_confidences[square] < 0.84 ||
             !observation.square_margins[square].is_finite() ||
             observation.square_margins[square] < 0.08) {
            return false;
        }
    }
    let black_orientation = observation.orientation == "black";
    let mut visual_confidences = [0.0f32; 64];
    let mut secondary_confidences = [0.0f32; 64];
    let mut secondary_margins = [0.0f32; 64];
    for visual_index in 0..64usize {
        let row = visual_index / 8;
        let col = visual_index % 8;
        let square = if black_orientation { row * 8 + (7 - col) } else { (7 - row) * 8 + col };
        visual_confidences[visual_index] = observation.square_confidences[square];
    }
    for square in 0..64usize {
        let fen_index = fen_index_for_board_square(square);
        secondary_confidences[fen_index] = observation.square_confidences[square];
        secondary_margins[fen_index] = observation.square_margins[square];
    }
    let masked_squares = [false; 64];
    fuse(
        &previous.board,
        &previous.board,
        Some((&observation.board, &secondary_confidences, &secondary_margins, &masked_squares)),
        &visual_confidences,
        observation.overall_confidence,
        1.0,
        black_orientation,
    ).is_some_and(|fused| fused.as_bytes() == previous.board.as_slice())
}

#[cfg(test)]
mod live_observer_tests {
    use super::*;

    fn observation(board: [u8; 64]) -> VisionObservation {
        VisionObservation {
            board,
            square_confidences: [0.99; 64],
            square_margins: [0.24; 64],
            overall_confidence: 0.95,
            grid_score: 1.0,
            orientation: "white".to_owned(),
            left: 10, top: 10, size: 640,
        }
    }

    #[test]
    fn two_distinct_fused_frames_can_propose_a_trusted_position_restore() {
        let previous = Position::parse(
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        ).unwrap();
        let accepted = previous.apply_uci("e2e4").unwrap();
        let mut fusion = LiveFusionObserver::default();
        fusion.begin(2, 10, accepted.clone(), Some(previous.clone()));
        let observed_previous = observation(previous.board);
        assert!(fusion.observe(11, 2, Some(&observed_previous)).is_none());
        let proposal = fusion.observe(12, 2, Some(&observed_previous)).unwrap();
        assert_eq!(proposal.expected_generation, 2);
        assert_eq!(proposal.expected_current_board, accepted.board);
        assert_eq!(proposal.restore_position.fen(), previous.fen());
        assert_eq!(proposal.frame_sequence, 12);
    }

    #[test]
    fn stale_generation_discards_a_pending_duckfusion_proposal() {
        let previous = Position::parse(
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        ).unwrap();
        let accepted = previous.apply_uci("e2e4").unwrap();
        let mut fusion = LiveFusionObserver::default();
        fusion.begin(2, 10, accepted, Some(previous.clone()));
        let observed_previous = observation(previous.board);
        assert!(fusion.observe(11, 3, Some(&observed_previous)).is_none());
        assert!(fusion.diagnostics().contains("duckFusionPending=0"));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeFuseBoardEvidence(
    mut env: JNIEnv<'_>, _class: JClass,
    trusted_board: JString, primary_board: JString, secondary_board: JString,
    secondary_masked_squares: JBooleanArray,
    secondary_confidences: JFloatArray, secondary_margins: JFloatArray,
    square_confidences: JFloatArray, overall_confidence: jfloat,
    secondary_score: jfloat, black_orientation: jboolean,
) -> jstring {
    let trusted: String = match env.get_string(&trusted_board) { Ok(v) => v.into(), Err(_) => return std::ptr::null_mut() };
    let primary: String = match env.get_string(&primary_board) { Ok(v) => v.into(), Err(_) => return std::ptr::null_mut() };
    let secondary: String = match env.get_string(&secondary_board) { Ok(v) => v.into(), Err(_) => return std::ptr::null_mut() };
    if env.get_array_length(&square_confidences).unwrap_or(-1) != 64 { return std::ptr::null_mut(); }
    let mut confidences = [0.0f32; 64];
    if env.get_float_array_region(&square_confidences, 0, &mut confidences).is_err() { return std::ptr::null_mut(); }

    let result = if secondary.is_empty() {
        if env.get_array_length(&secondary_masked_squares).unwrap_or(-1) != 0 ||
            env.get_array_length(&secondary_confidences).unwrap_or(-1) != 0 ||
            env.get_array_length(&secondary_margins).unwrap_or(-1) != 0 {
            return std::ptr::null_mut();
        }
        fuse(trusted.as_bytes(), primary.as_bytes(), None, &confidences,
            overall_confidence, secondary_score, black_orientation == JNI_TRUE)
    } else {
        if env.get_array_length(&secondary_masked_squares).unwrap_or(-1) != 64 ||
            env.get_array_length(&secondary_confidences).unwrap_or(-1) != 64 ||
            env.get_array_length(&secondary_margins).unwrap_or(-1) != 64 {
            return std::ptr::null_mut();
        }
        let mut masked_raw = [0u8; 64];
        let mut class_confidence = [0.0f32; 64];
        let mut class_margin = [0.0f32; 64];
        if env.get_boolean_array_region(&secondary_masked_squares, 0, &mut masked_raw).is_err() ||
            env.get_float_array_region(&secondary_confidences, 0, &mut class_confidence).is_err() ||
            env.get_float_array_region(&secondary_margins, 0, &mut class_margin).is_err() {
            return std::ptr::null_mut();
        }
        let mut masked = [false; 64];
        for (index, value) in masked_raw.iter().enumerate() {
            masked[index] = *value != 0;
        }
        fuse(trusted.as_bytes(), primary.as_bytes(),
            Some((secondary.as_bytes(), &class_confidence, &class_margin, &masked)),
            &confidences, overall_confidence, secondary_score, black_orientation == JNI_TRUE)
    };
    env.new_string(result.unwrap_or_default()).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn board() -> Vec<u8> {
        b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr".to_vec()
    }
    fn changed_board() -> Vec<u8> {
        let mut moved = board(); moved[12] = b'.'; moved[28] = b'P'; moved
    }
    fn secondary_scores() -> (Vec<f32>, Vec<f32>, [bool; 64]) {
        (vec![0.90; 64], vec![0.35; 64], [false; 64])
    }

    #[test]
    fn accepts_agreement_with_confident_piece_and_empty_classes() {
        let trusted = board(); let moved = changed_board();
        let mut primary = [0.99f32; 64]; primary[52] = 0.90; primary[36] = 0.90;
        let (mut secondary, margins, masked) = secondary_scores();
        secondary[52] = 0.88; secondary[36] = 0.91;
        assert_eq!(fuse(&trusted, &moved, Some((&moved, &secondary, &margins, &masked)),
            &primary, 0.95, 1.2, false).as_deref(), std::str::from_utf8(&moved).ok());
    }

    #[test]
    fn disagreement_including_empty_square_is_unknown() {
        let trusted = board(); let primary = trusted.clone();
        let mut secondary = trusted.clone(); secondary[0] = b'.';
        let confidence = [0.99f32; 64]; let (sec, margin, masked) = secondary_scores();
        assert!(fuse(&trusted, &primary, Some((&secondary, &sec, &margin, &masked)),
            &confidence, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn rejects_low_primary_confidence_on_changed_square() {
        let trusted = board(); let moved = changed_board();
        let mut confidence = [0.99f32; 64]; confidence[52] = 0.61;
        let (sec, margin, masked) = secondary_scores();
        assert!(fuse(&trusted, &moved, Some((&moved, &sec, &margin, &masked)),
            &confidence, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn rejects_low_secondary_probability_and_ambiguous_margin() {
        let trusted = board(); let moved = changed_board();
        let confidence = [0.99f32; 64]; let (mut sec, mut margin, masked) = secondary_scores();
        sec[52] = 0.40;
        assert!(fuse(&trusted, &moved, Some((&moved, &sec, &margin, &masked)),
            &confidence, 0.99, 1.2, false).is_none());
        sec[52] = 0.90; margin[36] = 0.02;
        assert!(fuse(&trusted, &moved, Some((&moved, &sec, &margin, &masked)),
            &confidence, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn primary_only_requires_strong_changed_square_confidence() {
        let trusted = board(); let moved = changed_board();
        let mut confidence = [0.99f32; 64]; confidence[52] = 0.90;
        assert!(fuse(&trusted, &moved, None, &confidence, 0.99, 0.0, false).is_none());
        confidence[52] = 0.94;
        assert!(fuse(&trusted, &moved, None, &confidence, 0.99, 0.0, false).is_some());
    }

    #[test]
    fn black_orientation_maps_visual_and_fen_confidence_indices() {
        let trusted = board(); let moved = changed_board();
        let mut primary = [0.99f32; 64]; primary[11] = 0.90; primary[27] = 0.90;
        let (mut secondary, margins, masked) = secondary_scores();
        secondary[52] = 0.88; secondary[36] = 0.91;
        assert!(fuse(&trusted, &moved, Some((&moved, &secondary, &margins, &masked)),
            &primary, 0.95, 1.2, true).is_some());
    }

    #[test]
    fn capture_transition_checks_the_vacated_and_captured_squares() {
        let mut trusted = board(); trusted[28] = b'p';
        let mut moved = trusted.clone(); moved[12] = b'.'; moved[28] = b'P';
        let mut primary = [0.99f32; 64]; primary[52] = 0.90; primary[36] = 0.90;
        let (mut secondary, margins, masked) = secondary_scores();
        secondary[52] = 0.88; secondary[36] = 0.91;
        assert!(fuse(&trusted, &moved, Some((&moved, &secondary, &margins, &masked)),
            &primary, 0.95, 1.2, false).is_some());
    }

    #[test]
    fn promotion_capture_requires_confident_empty_and_promoted_piece_squares() {
        let mut trusted = board(); trusted[48] = b'P';
        let mut moved = trusted.clone(); moved[48] = b'.'; moved[56] = b'Q';
        let mut primary = [0.99f32; 64]; primary[8] = 0.90; primary[0] = 0.90;
        let (mut secondary, margins, masked) = secondary_scores();
        secondary[8] = 0.88; secondary[0] = 0.91;
        assert!(fuse(&trusted, &moved, Some((&moved, &secondary, &margins, &masked)),
            &primary, 0.95, 1.2, false).is_some());
    }

    #[test]
    fn masked_arrow_square_uses_strict_primary_only_evidence() {
        let trusted = board(); let moved = changed_board();
        let mut secondary = moved.clone(); secondary[12] = b'Q';
        let mut primary = [0.99f32; 64]; primary[52] = 0.94;
        let (sec_conf, sec_margin, mut masked) = secondary_scores();
        masked[52] = true;
        assert!(fuse(&trusted, &moved, Some((&secondary, &sec_conf, &sec_margin, &masked)),
            &primary, 0.99, 1.2, false).is_some());
        primary[52] = 0.90;
        assert!(fuse(&trusted, &moved, Some((&secondary, &sec_conf, &sec_margin, &masked)),
            &primary, 0.99, 1.2, false).is_none());
    }

    #[test]
    fn malformed_board_or_non_finite_confidence_is_rejected() {
        let trusted = board(); let mut primary = trusted.clone(); primary[0] = b'?';
        let confidence = [0.99f32; 64];
        assert!(fuse(&trusted, &primary, None, &confidence, 0.99, 0.0, false).is_none());
        assert!(fuse(&trusted, &trusted, None, &confidence, f32::NAN, 0.0, false).is_none());
    }
}
}
mod wireless_adb {
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jint, jstring};
use jni::JNIEnv;
use libadb::keys::{rsa::rand_core::OsRng, AdbKey, KeyName};
use libadb::pairing;
use libadb::shell::v2;
use libadb::transport::tls::MaybeTls;
use libadb::{Connection, ConnectionConfig, Feature, HostBanner, TlsClientConfig, TlsIdentity, TokioTcp};
use std::future::Future;
use std::time::Duration;
use tokio::net::TcpStream;
use tokio::runtime::Builder;

fn runtime_block_on<F, T>(future: F) -> Result<T, String>
where
    F: Future<Output = Result<T, String>>,
{
    let runtime = Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|error| format!("runtime: {error}"))?;
    runtime.block_on(future)
}

fn load_key(mut der: Vec<u8>) -> Result<AdbKey, String> {
    let mut rng = OsRng;
    let name = KeyName::new("duckchessplus@android")
        .map_err(|error| format!("key name: {error}"));
    let parsed = match name {
        Ok(name) => AdbKey::from_pkcs8_der(&der, &mut rng, name)
            .map_err(|error| format!("invalid saved ADB key: {error}")),
        Err(error) => Err(error),
    };
    der.fill(0);
    parsed
}

async fn pair_impl(host: String, port: u16, code: String, key_der: Vec<u8>) -> Result<(), String> {
    let mut rng = OsRng;
    let name = KeyName::new("duckchessplus@android")
        .map_err(|error| format!("key name: {error}"))?;
    let parsed_key = AdbKey::from_pkcs8_der(&key_der, &mut rng, name)
        .map_err(|error| format!("invalid saved ADB key: {error}"));
    let mut key_der = key_der;
    key_der.fill(0);
    let key = parsed_key?;
    let identity = TlsIdentity::from_key(&key, &mut rng)
        .map_err(|error| format!("TLS identity: {error}"))?;
    let tls = TlsClientConfig::adb(&identity)
        .map_err(|error| format!("TLS config: {error}"))?;
    let tcp = TcpStream::connect((host.as_str(), port))
        .await
        .map_err(|error| format!("pairing port connection: {error}"))?;
    let tcp = tcp;
    tcp.set_nodelay(true).map_err(|error| format!("pairing socket: {error}"))?;
    let mut transport = MaybeTls::plain(TokioTcp::new(tcp));
    pairing::pair(&mut transport, &tls, &key, &code, &mut rng)
        .await
        .map_err(|error| format!("pairing failed: {error:?}"))?;
    Ok(())
}

async fn shell_impl(
    host: String,
    port: u16,
    key_der: Vec<u8>,
    command: String,
) -> Result<String, String> {
    let mut key = load_key(key_der)?;
    let mut rng = OsRng;
    let identity = TlsIdentity::from_key(&key, &mut rng)
        .map_err(|error| format!("TLS identity: {error}"))?;
    let tls = TlsClientConfig::adb(&identity)
        .map_err(|error| format!("TLS config: {error}"))?;
    let tcp = TcpStream::connect((host.as_str(), port))
        .await
        .map_err(|error| format!("ADB connect: {error}"))?;
    let tcp = tcp;
    tcp.set_nodelay(true).map_err(|error| format!("ADB socket: {error}"))?;
    let transport = MaybeTls::plain(TokioTcp::new(tcp));
    let mut connection = Connection::connect_tls(
        transport,
        &mut key,
        HostBanner::Features(&[Feature::ShellV2]),
        ConnectionConfig::embedded(),
        &tls,
    )
    .await
    .map_err(|error| format!("ADB TLS connection: {error:?}"))?;
    let mut receive_buffer = [0u8; 64 * 1024];
    let output = v2::exec(&mut connection, &command, &mut receive_buffer)
        .await
        .map_err(|error| format!("ADB shell: {error:?}"))?;
    Ok(format!(
        "OK\nEXIT={}\nSTDOUT:\n{}\nSTDERR:\n{}",
        output.exit_code,
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    ))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAdbGenerateKey(
    env: JNIEnv<'_>,
    _class: JClass,
) -> jbyteArray {
    let mut rng = OsRng;
    let name = match KeyName::new("duckchessplus@android") {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };
    let key = match AdbKey::generate(&mut rng, name) {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };
    let der = match key.to_pkcs8_der() {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };
    env.byte_array_from_slice(der.as_bytes())
        .map_or(std::ptr::null_mut(), |array| array.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAdbPair(
    mut env: JNIEnv<'_>,
    _class: JClass,
    host: JString,
    port: jint,
    code: JString,
    key_der: JByteArray,
) -> jstring {
    if !(1..=65535).contains(&port) {
        return std::ptr::null_mut();
    }
    let host: String = match env.get_string(&host) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    if host != "127.0.0.1" {
        return env.new_string("ERR:only local ADB pairing is supported")
            .map_or(std::ptr::null_mut(), |value| value.into_raw());
    }
    let code: String = match env.get_string(&code) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let key_der = match env.convert_byte_array(&key_der) { Ok(value) => value, Err(_) => return std::ptr::null_mut() };
    if !code.bytes().all(|value| value.is_ascii_digit()) || code.len() != 6 {
        return env.new_string("ERR:pairing code must be six digits")
            .map_or(std::ptr::null_mut(), |value| value.into_raw());
    }
    let result = runtime_block_on(pair_impl(host, port as u16, code, key_der));
    let message = match result {
        Ok(()) => "OK".to_string(),
        Err(error) => format!("ERR:{error}"),
    };
    env.new_string(message).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

async fn start_helper_with_pairing_retry(
    host: String,
    port: u16,
    key_der: Vec<u8>,
    command: String,
) -> Result<String, String> {
    let mut last_error = String::from("ADB helper launch did not complete");
    for attempt in 0..4u64 {
        match shell_impl(host.clone(), port, key_der.clone(), command.clone()).await {
            Ok(output) => return Ok(output),
            Err(error) => {
                last_error = error;
                if attempt < 3 {
                    tokio::time::sleep(Duration::from_millis(250 * (attempt + 1))).await;
                }
            }
        }
    }
    Err(last_error)
}

fn shell_quote(value: &str) -> String {
    format!("'{}'", value.replace('\'', "'\\''"))
}

fn valid_apk_path(path: &str) -> bool {
    path.starts_with("/data/app/") && path.ends_with("/base.apk") &&
        path.bytes().all(|byte| byte.is_ascii_alphanumeric() || b"/._-+~=".contains(&byte))
}

fn valid_helper_path(path: &str, suffix: &str) -> bool {
    let Some(name) = path.strip_prefix("/data/local/tmp/duckchessplus_") else {
        return false;
    };
    let Some(stem) = name.strip_suffix(suffix) else {
        return false;
    };
    !stem.is_empty() &&
        stem.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
}

fn build_helper_command(
    apk_path: &str,
    app_pid: i32,
    status_path: &str,
    log_path: &str,
    token: &str,
) -> Result<String, String> {
    if !valid_apk_path(apk_path) {
        return Err("APK path is not an installed application base.apk".into());
    }
    if app_pid <= 1 {
        return Err("invalid application PID".into());
    }
    if !valid_helper_path(status_path, ".status") ||
        !valid_helper_path(log_path, ".log") ||
        status_path.trim_end_matches(".status") != log_path.trim_end_matches(".log") {
        return Err("invalid helper status or log path".into());
    }
    if token.len() != 43 ||
        !token.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-') {
        return Err("invalid helper authentication token".into());
    }
    let apk = shell_quote(apk_path);
    let status = shell_quote(status_path);
    let log = shell_quote(log_path);
    let secret = shell_quote(token);
    Ok(format!(
        "old_pids=$(pidof duckchessplus_debug_helper 2>/dev/null); if [ -n \"$old_pids\" ]; then for old_pid in $old_pids; do kill \"$old_pid\" 2>/dev/null; done; i=0; while [ $i -lt 20 ]; do alive=0; for old_pid in $old_pids; do [ -d \"/proc/$old_pid\" ] && alive=1; done; [ \"$alive\" -eq 0 ] && break; sleep 0.1; i=$((i+1)); done; for old_pid in $old_pids; do [ -d \"/proc/$old_pid\" ] && kill -9 \"$old_pid\" 2>/dev/null; done; i=0; while [ $i -lt 10 ]; do alive=0; for old_pid in $old_pids; do [ -d \"/proc/$old_pid\" ] && alive=1; done; [ \"$alive\" -eq 0 ] && break; sleep 0.1; i=$((i+1)); done; for old_pid in $old_pids; do if [ -d \"/proc/$old_pid\" ]; then echo \"ERROR: previous helper did not exit\"; exit 1; fi; done; fi; rm -f {status} {log}; CLASSPATH={apk} nohup app_process /system/bin --nice-name=duckchessplus_debug_helper com.duckchess.live.debug.DetachedHelper {app_pid} {status} {secret} </dev/null >{log} 2>&1 & echo $!; i=0; while [ $i -lt 60 ] && [ ! -s {status} ]; do sleep 0.1; i=$((i+1)); done; if [ -s {status} ]; then cat {status}; else cat {log} 2>/dev/null; fi"
    ))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAdbStartDetachedHelper(
    mut env: JNIEnv<'_>,
    _class: JClass,
    host: JString,
    port: jint,
    key_der: JByteArray,
    apk_path: JString,
    app_pid: jint,
    status_path: JString,
    log_path: JString,
    token: JString,
) -> jstring {
    if !(1..=65535).contains(&port) {
        return std::ptr::null_mut();
    }
    let host: String = match env.get_string(&host) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    if host != "127.0.0.1" {
        return env.new_string("ERR:only local ADB connections are supported")
            .map_or(std::ptr::null_mut(), |value| value.into_raw());
    }
    let apk_path: String = match env.get_string(&apk_path) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let status_path: String = match env.get_string(&status_path) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let log_path: String = match env.get_string(&log_path) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let token: String = match env.get_string(&token) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let key_der = match env.convert_byte_array(&key_der) { Ok(value) => value, Err(_) => return std::ptr::null_mut() };
    let command = match build_helper_command(&apk_path, app_pid, &status_path, &log_path, &token) {
        Ok(value) => value,
        Err(error) => return env.new_string(format!("ERR:{error}"))
            .map_or(std::ptr::null_mut(), |value| value.into_raw()),
    };
    // The pairing server sends its final response before the key is necessarily
    // visible to the TLS server. Retry short TLS handshakes during that hand-off.
    let result = runtime_block_on(start_helper_with_pairing_retry(host, port as u16, key_der, command));
    let message = match result {
        Ok(output) => output,
        Err(error) => format!("ERR:{error}"),
    };
    env.new_string(message).map_or(std::ptr::null_mut(), |value| value.into_raw())
}


#[cfg(test)]
mod tests {
    use super::*;

    const APK: &str = "/data/app/~~ExampleToken==/com.duckchess.plus-AbCdEf/base.apk";
    const STATUS: &str = "/data/local/tmp/duckchessplus_com_duckchess_plus_Ab12cd34.status";
    const LOG: &str = "/data/local/tmp/duckchessplus_com_duckchess_plus_Ab12cd34.log";
    const TOKEN: &str = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ";

    #[test]
    fn test_token_fixture_has_expected_length() {
        assert_eq!(TOKEN.len(), 43);
    }

    #[test]
    fn builds_only_the_fixed_detached_helper_command() {
        let command = build_helper_command(APK, 12345, STATUS, LOG, TOKEN).unwrap();
        assert!(command.contains("app_process /system/bin"));
        assert!(command.contains("com.duckchess.live.debug.DetachedHelper 12345"));
        assert!(command.contains("duckchessplus_debug_helper"));
        assert!(command.contains("old_pids=$(pidof duckchessplus_debug_helper"));
        assert!(command.contains("kill -9 \"$old_pid\""));
        assert!(command.find("pidof duckchessplus_debug_helper").unwrap()
            < command.find("nohup app_process").unwrap());
        assert!(!command.contains("exec "));
    }

    #[test]
    fn rejects_apk_shell_injection() {
        assert!(build_helper_command(
            "/data/app/base.apk; id",
            12345,
            STATUS,
            LOG,
            TOKEN
        ).is_err());
    }

    #[test]
    fn rejects_status_path_traversal_and_mismatched_log_paths() {
        assert!(build_helper_command(
            APK,
            12345,
            "/data/local/tmp/duckchessplus_../victim.status",
            LOG,
            TOKEN
        ).is_err());
        assert!(build_helper_command(
            APK,
            12345,
            STATUS,
            "/data/local/tmp/duckchessplus_other.log",
            TOKEN
        ).is_err());
    }

    #[test]
    fn rejects_bad_app_pid_and_non_random_token() {
        assert!(build_helper_command(APK, 1, STATUS, LOG, TOKEN).is_err());
        assert!(build_helper_command(APK, 12345, STATUS, LOG, "not-a-token").is_err());
    }
}
}
mod board_finder {
//! Board location in busy scenes (Level 2) and the alternation metric.
//!
//! Port of `board_finder.py`. A board has a unique signature: a large region of two
//! alternating solid colors. Find those two colors (k-means), build a +1 / -1 / 0 map
//! and look for the region that responds most strongly to a checkerboard (matched
//! filter). Then refine the grid by maximizing the alternation itself. All of this runs
//! on a reduced image (~220 px) for speed.

use crate::imaging::{Image, mean_std, median, resize_area, round_even, to_gray};

/// The 9 horizontal and 9 vertical grid lines, in pixels.
pub type Grid = ([usize; 9], [usize; 9]);

/// Side (in px) of the reduced image used to locate the board.
const WORK_PX: f64 = 220.0;

/// Background color of a square: median of the medians of its 4 corners (where a piece rarely reaches).
fn cell_background(gray: &Image, y1: usize, y2: usize, x1: usize, x2: usize) -> f64 {
    let ch = ((y2 - y1) / 5).max(1);
    let cw = ((x2 - x1) / 5).max(1);
    let corners = [
        (y1, (y1 + ch).min(y2), x1, (x1 + cw).min(x2)),
        (y1, (y1 + ch).min(y2), x2.saturating_sub(cw).max(x1), x2),
        (y2.saturating_sub(ch).max(y1), y2, x1, (x1 + cw).min(x2)),
        (y2.saturating_sub(ch).max(y1), y2, x2.saturating_sub(cw).max(x1), x2),
    ];
    let mut meds = Vec::with_capacity(4);
    for (ya, yb, xa, xb) in corners {
        let mut px: Vec<f64> = Vec::with_capacity((yb - ya) * (xb - xa));
        for y in ya..yb {
            for x in xa..xb {
                px.push(f64::from(gray.at(x, y, 0)));
            }
        }
        if !px.is_empty() {
            meds.push(median(&mut px));
        }
    }
    if meds.is_empty() { 0.0 } else { median(&mut meds) }
}

/// How much the grid looks like a checkerboard: compares the background colors of even and odd squares.
///
/// On a real board one group is light and the other dark → high score. On a wrong grid
/// (over text or a banner) the two groups look alike → low score.
pub fn checker_score(gray: &Image, grid: &Grid) -> f64 {
    let (h_lines, v_lines) = grid;
    let mut groups: [Vec<f64>; 2] = [Vec::with_capacity(32), Vec::with_capacity(32)];
    for r in 0..8 {
        let (y1, y2) = (h_lines[r], h_lines[r + 1]);
        for f in 0..8 {
            let (x1, x2) = (v_lines[f], v_lines[f + 1]);
            if x2 <= x1 || y2 <= y1 || x2 > gray.width || y2 > gray.height {
                return 0.0;
            }
            groups[(r + f) % 2].push(cell_background(gray, y1, y2, x1, x2));
        }
    }
    let (ma, sa) = mean_std(&groups[0]);
    let (mb, sb) = mean_std(&groups[1]);
    (ma - mb).abs() / (sa + sb + 1.0)
}

/// Small deterministic pseudorandom generator (SplitMix64) for k-means++.
struct SplitMix(u64);

impl SplitMix {
    fn next_f64(&mut self) -> f64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        ((z ^ (z >> 31)) >> 11) as f64 / (1u64 << 53) as f64
    }
}

fn dist2(a: &[f32; 3], b: &[f32; 3]) -> f32 {
    (a[0] - b[0]).powi(2) + (a[1] - b[1]).powi(2) + (a[2] - b[2]).powi(2)
}

/// One k-means run with k-means++ seeding: returns (centers, labels, compactness).
fn kmeans_once(points: &[[f32; 3]], k: usize, rng: &mut SplitMix) -> (Vec<[f32; 3]>, Vec<usize>, f64) {
    // k-means++ seeding: each new center is drawn with probability proportional to distance².
    let mut centers = vec![points[(rng.next_f64() * points.len() as f64) as usize % points.len()]];
    let mut d2: Vec<f32> = points.iter().map(|p| dist2(p, &centers[0])).collect();
    while centers.len() < k {
        let total: f64 = d2.iter().map(|&d| f64::from(d)).sum();
        let mut target = rng.next_f64() * total;
        let mut chosen = points.len() - 1;
        for (i, &d) in d2.iter().enumerate() {
            target -= f64::from(d);
            if target <= 0.0 {
                chosen = i;
                break;
            }
        }
        centers.push(points[chosen]);
        for (d, p) in d2.iter_mut().zip(points) {
            *d = d.min(dist2(p, &centers[centers.len() - 1]));
        }
    }

    // Lloyd iterations (up to 10, or until the centers move less than 1.0).
    let mut labels = vec![0usize; points.len()];
    for _ in 0..10 {
        for (l, p) in labels.iter_mut().zip(points) {
            *l = (0..k).min_by(|&a, &b| dist2(p, &centers[a]).total_cmp(&dist2(p, &centers[b]))).unwrap_or(0);
        }
        let mut sums = vec![[0.0f64; 3]; k];
        let mut counts = vec![0usize; k];
        for (&l, p) in labels.iter().zip(points) {
            counts[l] += 1;
            for c in 0..3 {
                sums[l][c] += f64::from(p[c]);
            }
        }
        let mut max_shift = 0.0f32;
        for j in 0..k {
            if counts[j] == 0 {
                continue;
            }
            let n = counts[j] as f64;
            let new = [(sums[j][0] / n) as f32, (sums[j][1] / n) as f32, (sums[j][2] / n) as f32];
            max_shift = max_shift.max(dist2(&new, &centers[j]).sqrt());
            centers[j] = new;
        }
        if max_shift < 1.0 {
            break;
        }
    }
    for (l, p) in labels.iter_mut().zip(points) {
        *l = (0..k).min_by(|&a, &b| dist2(p, &centers[a]).total_cmp(&dist2(p, &centers[b]))).unwrap_or(0);
    }
    let compactness = labels.iter().zip(points).map(|(&l, p)| f64::from(dist2(p, &centers[l]))).sum();
    (centers, labels, compactness)
}

/// The 2 most common colors in the image (the board squares), by k-means with 4 clusters.
fn two_square_colors(img: &Image) -> ([f32; 3], [f32; 3]) {
    let points: Vec<[f32; 3]> =
        img.data.as_chunks::<3>().0.iter().map(|p| [f32::from(p[0]), f32::from(p[1]), f32::from(p[2])]).collect();
    let mut rng = SplitMix(42);
    // 3 attempts, keeping the lowest compactness (like `attempts=3` in OpenCV).
    let (centers, labels, _) =
        (0..3).map(|_| kmeans_once(&points, 4, &mut rng)).min_by(|a, b| a.2.total_cmp(&b.2)).expect("three attempts");
    let mut counts = [0usize; 4];
    for l in labels {
        counts[l] += 1;
    }
    let mut order = [0usize, 1, 2, 3];
    order.sort_by_key(|&i| std::cmp::Reverse(counts[i]));
    (centers[order[0]], centers[order[1]])
}

/// Map: +1 (color A) / -1 (color B) / 0 (piece, text, background).
fn color_class_map(img: &Image, a: &[f32; 3], b: &[f32; 3]) -> Vec<f64> {
    const THR2: f32 = 30.0 * 30.0;
    img.data
        .as_chunks::<3>()
        .0
        .iter()
        .map(|p| {
            let px = [f32::from(p[0]), f32::from(p[1]), f32::from(p[2])];
            if dist2(&px, b) < THR2 {
                -1.0
            } else if dist2(&px, a) < THR2 {
                1.0
            } else {
                0.0
            }
        })
        .collect()
}

/// Integral image: `s[(y)*(w+1)+x]` = sum of `m` over the rectangle [0,y) × [0,x).
fn integral(m: &[f64], w: usize, h: usize) -> Vec<f64> {
    let mut s = vec![0.0; (w + 1) * (h + 1)];
    for y in 0..h {
        let mut row = 0.0;
        for x in 0..w {
            row += m[y * w + x];
            s[(y + 1) * (w + 1) + x + 1] = s[y * (w + 1) + x + 1] + row;
        }
    }
    s
}

/// Sum over the rectangle [y0, y1) × [x0, x1) from the integral image (bounds clamped to the image).
fn box_sum(s: &[f64], w: usize, h: usize, y0: isize, y1: isize, x0: isize, x1: isize) -> f64 {
    let cy = |v: isize| v.clamp(0, h as isize) as usize;
    let cx = |v: isize| v.clamp(0, w as isize) as usize;
    let (y0, y1, x0, x1) = (cy(y0), cy(y1), cx(x0), cx(x1));
    if y1 <= y0 || x1 <= x0 {
        return 0.0;
    }
    s[y1 * (w + 1) + x1] - s[y0 * (w + 1) + x1] - s[y1 * (w + 1) + x0] + s[y0 * (w + 1) + x0]
}

/// |convolution| of `m` with the 2s × 2s checkerboard kernel (SciPy's "same" mode).
///
/// The kernel is made of 4 blocks of s × s with value ±1, so the convolution is exact
/// with 4 rectangle sums per pixel, without an FFT.
fn checker_response(m: &[f64], w: usize, h: usize, s: usize) -> Vec<f64> {
    let si = integral(m, w, h);
    let s = s as isize;
    let mut out = vec![0.0; w * h];
    for y in 0..h as isize {
        for x in 0..w as isize {
            // Blocks "A" = [p, p+s) and "B" = [p-s, p) on each axis; same type → +1, mixed → -1.
            let aa = box_sum(&si, w, h, y, y + s, x, x + s);
            let bb = box_sum(&si, w, h, y - s, y, x - s, x);
            let ab = box_sum(&si, w, h, y, y + s, x - s, x);
            let ba = box_sum(&si, w, h, y - s, y, x, x + s);
            out[y as usize * w + x as usize] = (aa + bb - ab - ba).abs();
        }
    }
    out
}

/// Fast proxy for the alternation: shrinks the candidate region to 8×8 and compares the parities.
fn fast_cell_score(gray: &Image, ox: f64, oy: f64, s: f64) -> f64 {
    let (x0, y0) = (ox as isize, oy as isize);
    let x1 = round_even(ox + 8.0 * s) as isize;
    let y1 = round_even(oy + 8.0 * s) as isize;
    if x0 < 0 || y0 < 0 || x1 > gray.width as isize || y1 > gray.height as isize || x1 - x0 < 8 || y1 - y0 < 8 {
        return -1.0;
    }
    let crop = gray.crop(x0 as usize, y0 as usize, x1 as usize, y1 as usize);
    let cells = resize_area(&crop, 8, 8);
    let mut groups: [Vec<f64>; 2] = [Vec::with_capacity(32), Vec::with_capacity(32)];
    for r in 0..8 {
        for f in 0..8 {
            groups[(r + f) % 2].push(f64::from(cells.at(f, r, 0)));
        }
    }
    let (ma, sa) = mean_std(&groups[0]);
    let (mb, sb) = mean_std(&groups[1]);
    (ma - mb).abs() / (sa + sb + 1.0)
}

/// Locates the board in a busy scene and returns the grid in image coordinates.
///
/// 1. Coarse: checkerboard matched filter over the color map → square size and position.
/// 2. Fine: maximizes the alternation proxy over origin and square size.
pub fn locate(img: &Image) -> Option<Grid> {
    let (h0, w0) = (img.height, img.width);
    let f = (round_even(h0.max(w0) as f64 / WORK_PX) as usize).max(1);
    let small = resize_area(img, (w0 / f).max(8), (h0 / f).max(8));
    let gray = to_gray(&small);
    let (w, h) = (small.width, small.height);

    // Step 1: coarse location.
    let (ca, cb) = two_square_colors(&small);
    let m = color_class_map(&small, &ca, &cb);
    let mut coarse: Option<(f64, usize, usize, usize)> = None;
    for s in 3..=(h.min(w) / 8) {
        let resp = checker_response(&m, w, h, s);
        let integ = integral(&resp, w, h);
        let win = 8 * s;
        let (wy, wx) = (win.min(h), win.min(w));
        let (step_y, step_x) = ((wy / 10).max(1), (wx / 10).max(1));
        for y in (0..=h - wy).step_by(step_y) {
            for x in (0..=w - wx).step_by(step_x) {
                let total =
                    integ[(y + wy) * (w + 1) + x + wx] - integ[y * (w + 1) + x + wx] - integ[(y + wy) * (w + 1) + x]
                        + integ[y * (w + 1) + x];
                let density = total / (wy * wx) as f64;
                if coarse.is_none_or(|c| density > c.0) {
                    coarse = Some((density, s, x, y));
                }
            }
        }
    }
    let (_, cell, cx, cy) = coarse?;

    // Step 2: fine adjustment (s from 0.8 to 1.2 times the square, in 0.5 steps, like np.arange).
    let start = cell as f64 * 0.8;
    let stop = cell as f64 * 1.2 + 0.5;
    let steps = ((stop - start) / 0.5).ceil() as usize;
    let margin = cell;
    let mut best: Option<(f64, usize, usize, f64)> = None;
    for k in 0..steps {
        let s = start + k as f64 * 0.5;
        for ox in cx.saturating_sub(margin)..=cx + margin {
            for oy in cy.saturating_sub(margin)..=cy + margin {
                let v = fast_cell_score(&gray, ox as f64, oy as f64, s);
                if v > 0.0 && best.is_none_or(|b| v > b.0) {
                    best = Some((v, ox, oy, s));
                }
            }
        }
    }
    let (_, ox, oy, s) = best?;

    let line = |o: usize, i: usize, max: usize| (round_even((o as f64 + i as f64 * s) * f as f64) as usize).min(max);
    let h_lines = std::array::from_fn(|i| line(oy, i, h0));
    let v_lines = std::array::from_fn(|i| line(ox, i, w0));
    Some((h_lines, v_lines))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Synthetic 8×8 board with `cell` px squares, offset by `off` px on a gray background.
    fn synthetic(cell: usize, off: usize, size: usize) -> Image {
        let mut img = Image::new(size, size, 3);
        for y in 0..size {
            for x in 0..size {
                let v = if y >= off && x >= off && y < off + 8 * cell && x < off + 8 * cell {
                    if ((y - off) / cell + (x - off) / cell).is_multiple_of(2) { 230 } else { 90 }
                } else {
                    160
                };
                for c in 0..3 {
                    img.data[(y * size + x) * 3 + c] = v;
                }
            }
        }
        img
    }

    #[test]
    fn checker_score_separates_board_from_noise() {
        let img = to_gray(&synthetic(20, 0, 160));
        let good: Grid = (std::array::from_fn(|i| i * 20), std::array::from_fn(|i| i * 20));
        let shifted: Grid = (std::array::from_fn(|i| 5 + i * 19), std::array::from_fn(|i| 5 + i * 19));
        assert!(checker_score(&img, &good) > 10.0);
        assert!(checker_score(&img, &good) > checker_score(&img, &shifted));
    }

    #[test]
    fn locate_finds_an_offset_board() {
        let img = synthetic(20, 40, 260);
        let (h, v) = locate(&img).expect("board");
        for i in 0..9 {
            assert!((h[i] as isize - (40 + 20 * i) as isize).abs() <= 3, "{h:?}");
            assert!((v[i] as isize - (40 + 20 * i) as isize).abs() <= 3, "{v:?}");
        }
    }
}
}
mod fen {
//! FEN generation (port of `fen_generator.py`).

/// The FEN fields other than piece placement: side to move, castling, en passant and counters.
#[derive(Clone, Debug)]
pub struct FenFields {
    /// Side to move: `"w"` (White) or `"b"` (Black).
    pub active_color: String,
    /// Castling rights (`"KQkq"`, `"Kq"`, `"-"`...).
    pub castling: String,
    /// En passant square (`"e3"`) or `"-"`.
    pub en_passant: String,
    /// Halfmoves since the last capture or pawn move.
    pub halfmove: u32,
    /// Fullmove number.
    pub fullmove: u32,
}

impl Default for FenFields {
    fn default() -> Self {
        Self { active_color: "w".into(), castling: "-".into(), en_passant: "-".into(), halfmove: 0, fullmove: 1 }
    }
}

/// Builds the piece-placement field of the FEN from the 64 squares, a8 to h1.
///
/// `None` is an empty square. Example output: `rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR`.
///
/// # Panics
///
/// If `squares` does not have exactly 64 entries.
pub fn position(squares: &[Option<char>]) -> String {
    assert_eq!(squares.len(), 64, "64 squares are required");
    let mut rows = Vec::with_capacity(8);
    for rank in squares.chunks(8) {
        let mut row = String::new();
        let mut empty = 0;
        for sq in rank {
            match sq {
                None => empty += 1,
                Some(p) => {
                    if empty > 0 {
                        row.push_str(&empty.to_string());
                        empty = 0;
                    }
                    row.push(*p);
                }
            }
        }
        if empty > 0 {
            row.push_str(&empty.to_string());
        }
        rows.push(row);
    }
    rows.join("/")
}

/// The complete FEN: placement, side to move, castling, en passant and counters.
pub fn full(squares: &[Option<char>], fields: &FenFields) -> String {
    format!(
        "{} {} {} {} {} {}",
        position(squares),
        fields.active_color,
        fields.castling,
        fields.en_passant,
        fields.halfmove,
        fields.fullmove
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn start_position() {
        let mut sq = vec![None; 64];
        for (i, p) in "rnbqkbnr".chars().enumerate() {
            sq[i] = Some(p);
            sq[56 + i] = Some(p.to_ascii_uppercase());
            sq[8 + i] = Some('p');
            sq[48 + i] = Some('P');
        }
        assert_eq!(full(&sq, &FenFields::default()), "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w - - 0 1");
    }
}
}
mod imaging {
//! Image primitives: grayscale, cropping and resizing.
//!
//! Reproduces, in pure Rust, the OpenCV operations that the Python ChessTal uses:
//! - `cvtColor(BGR2GRAY)` → [`to_gray`]
//! - `resize(INTER_AREA)` → [`resize_area`] (area average, for SHRINKING)
//! - `resize(INTER_LANCZOS4)` → [`resize_lanczos4`] (8-sample window, for ENLARGING)
//!
//! The formulas follow OpenCV (same coordinate mapping, same weights and final
//! rounding to the nearest integer), so that squares reach the CNN as they did in
//! training.

/// An image with `channels` 8-bit channels, stored row by row (row-major).
#[derive(Clone, Debug)]
pub struct Image {
    /// Width in pixels.
    pub width: usize,
    /// Height in pixels.
    pub height: usize,
    /// Channels per pixel (1 = gray, 3 = color).
    pub channels: usize,
    /// The pixels, `height * width * channels` bytes.
    pub data: Vec<u8>,
}

impl Image {
    /// Creates an image filled with zeros.
    pub fn new(width: usize, height: usize, channels: usize) -> Self {
        Self { width, height, channels, data: vec![0; width * height * channels] }
    }

    /// Converts an image from the `image` crate to 3-channel RGB (alpha is dropped,
    /// as `cv2.imread` does).
    pub fn from_dynamic(img: &image::DynamicImage) -> Self {
        let rgb = img.to_rgb8();
        let (w, h) = rgb.dimensions();
        Self { width: w as usize, height: h as usize, channels: 3, data: rgb.into_raw() }
    }

    /// The value of channel `c` at pixel (x, y).
    #[inline]
    pub fn at(&self, x: usize, y: usize, c: usize) -> u8 {
        self.data[(y * self.width + x) * self.channels + c]
    }

    /// Crops the rectangle [x1, x2) × [y1, y2). The far bounds are clamped to the image.
    pub fn crop(&self, x1: usize, y1: usize, x2: usize, y2: usize) -> Self {
        let x2 = x2.min(self.width);
        let y2 = y2.min(self.height);
        let (w, h) = (x2.saturating_sub(x1), y2.saturating_sub(y1));
        let mut out = Self::new(w, h, self.channels);
        let row = w * self.channels;
        for y in 0..h {
            let src = ((y1 + y) * self.width + x1) * self.channels;
            out.data[y * row..(y + 1) * row].copy_from_slice(&self.data[src..src + row]);
        }
        out
    }
}

/// Converts RGB to gray with the OpenCV weights (0.299 R + 0.587 G + 0.114 B).
pub fn to_gray(img: &Image) -> Image {
    if img.channels == 1 {
        return img.clone();
    }
    let mut out = Image::new(img.width, img.height, 1);
    for (dst, px) in out.data.iter_mut().zip(img.data.chunks_exact(img.channels)) {
        // Same fixed-point arithmetic as OpenCV (14 bits): R*4899 + G*9617 + B*1868.
        let v = u32::from(px[0]) * 4899 + u32::from(px[1]) * 9617 + u32::from(px[2]) * 1868;
        *dst = ((v + (1 << 13)) >> 14) as u8;
    }
    out
}

/// Rounds like Python 3 and `cvRound`: half to the nearest even number.
#[inline]
pub fn round_even(x: f64) -> f64 {
    x.round_ties_even()
}

/// Converts to u8 like OpenCV's `saturate_cast<uchar>`.
#[inline]
fn saturate_u8(x: f64) -> u8 {
    round_even(x).clamp(0.0, 255.0) as u8
}

/// Weights for one dimension: for each output pixel, the list of (source index, weight).
type Taps = Vec<Vec<(usize, f64)>>;

/// Applies separable weights: first horizontally, then vertically (like OpenCV).
fn resample(img: &Image, new_w: usize, new_h: usize, xtaps: &Taps, ytaps: &Taps) -> Image {
    let c = img.channels;
    // Horizontal pass: original height × new width, in floating point.
    let mut tmp = vec![0.0f64; img.height * new_w * c];
    for y in 0..img.height {
        let src_row = &img.data[y * img.width * c..(y + 1) * img.width * c];
        for (x, taps) in xtaps.iter().enumerate() {
            for ch in 0..c {
                let mut acc = 0.0;
                for &(sx, w) in taps {
                    acc += f64::from(src_row[sx * c + ch]) * w;
                }
                tmp[(y * new_w + x) * c + ch] = acc;
            }
        }
    }
    // Vertical pass, rounding only at the end.
    let mut out = Image::new(new_w, new_h, c);
    for (y, taps) in ytaps.iter().enumerate() {
        for x in 0..new_w {
            for ch in 0..c {
                let mut acc = 0.0;
                for &(sy, w) in taps {
                    acc += tmp[(sy * new_w + x) * c + ch] * w;
                }
                out.data[(y * new_w + x) * c + ch] = saturate_u8(acc);
            }
        }
    }
    out
}

/// INTER_AREA weights to shrink `src` pixels to `dst` (each output = average of the covered area).
fn area_taps(src: usize, dst: usize) -> Taps {
    let scale = src as f64 / dst as f64;
    (0..dst)
        .map(|dx| {
            let fsx1 = dx as f64 * scale;
            let fsx2 = fsx1 + scale;
            let cell = scale.min(src as f64 - fsx1);
            let sx1 = fsx1.ceil() as usize;
            let sx2 = (fsx2.floor() as usize).min(src);
            let mut taps = Vec::new();
            if sx1 as f64 - fsx1 > 1e-3 {
                taps.push((sx1 - 1, (sx1 as f64 - fsx1) / cell));
            }
            for sx in sx1..sx2 {
                taps.push((sx, 1.0 / cell));
            }
            if fsx2 - sx2 as f64 > 1e-3 && sx2 < src {
                taps.push((sx2, ((fsx2 - sx2 as f64).min(1.0)).min(cell) / cell));
            }
            taps
        })
        .collect()
}

/// Resizes by area average (INTER_AREA). Use it only to SHRINK an image.
pub fn resize_area(img: &Image, new_w: usize, new_h: usize) -> Image {
    let xt = area_taps(img.width, new_w);
    let yt = area_taps(img.height, new_h);
    resample(img, new_w, new_h, &xt, &yt)
}

/// `sinc(t) * sinc(t / 4)`: the Lanczos kernel with a = 4.
fn lanczos4(t: f64) -> f64 {
    if t.abs() < 1e-12 {
        return 1.0;
    }
    let pt = std::f64::consts::PI * t;
    (pt.sin() / pt) * ((pt / 4.0).sin() / (pt / 4.0))
}

/// INTER_LANCZOS4 weights: 8 samples around the point, without widening the window.
fn lanczos4_taps(src: usize, dst: usize) -> Taps {
    let scale = src as f64 / dst as f64;
    (0..dst)
        .map(|dx| {
            let fx = (dx as f64 + 0.5) * scale - 0.5;
            let sx = fx.floor();
            let frac = fx - sx;
            if frac < f64::from(f32::EPSILON) {
                // Lands exactly on a source pixel: copy it.
                let i = (sx as isize).clamp(0, src as isize - 1) as usize;
                return vec![(i, 1.0)];
            }
            let mut taps: Vec<(usize, f64)> = (0..8)
                .map(|i| {
                    let idx = (sx as isize - 3 + i).clamp(0, src as isize - 1) as usize;
                    (idx, lanczos4(frac + 3.0 - i as f64))
                })
                .collect();
            let sum: f64 = taps.iter().map(|t| t.1).sum();
            for t in &mut taps {
                t.1 /= sum;
            }
            taps
        })
        .collect()
}

/// Resizes with 8-sample Lanczos (INTER_LANCZOS4). Best for ENLARGING.
pub fn resize_lanczos4(img: &Image, new_w: usize, new_h: usize) -> Image {
    let xt = lanczos4_taps(img.width, new_w);
    let yt = lanczos4_taps(img.height, new_h);
    resample(img, new_w, new_h, &xt, &yt)
}

/// Median like `numpy.median` (average of the middle two when the count is even).
pub fn median(values: &mut [f64]) -> f64 {
    if values.is_empty() {
        return f64::NAN;
    }
    values.sort_by(f64::total_cmp);
    let n = values.len();
    if n % 2 == 1 { values[n / 2] } else { (values[n / 2 - 1] + values[n / 2]) / 2.0 }
}

/// Mean and population standard deviation (like `numpy.mean` / `numpy.std`).
pub fn mean_std(values: &[f64]) -> (f64, f64) {
    let n = values.len() as f64;
    let mean = values.iter().sum::<f64>() / n;
    let var = values.iter().map(|v| (v - mean).powi(2)).sum::<f64>() / n;
    (mean, var.sqrt())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn area_halving_is_the_mean_of_each_block() {
        let mut img = Image::new(4, 2, 1);
        img.data = vec![0, 10, 20, 30, 40, 50, 60, 70];
        let out = resize_area(&img, 2, 1);
        assert_eq!(out.data, vec![25, 45]);
    }

    #[test]
    fn gray_matches_opencv_weights() {
        let img = Image { width: 1, height: 1, channels: 3, data: vec![255, 0, 0] };
        assert_eq!(to_gray(&img).data, vec![76]);
    }

    #[test]
    fn lanczos_keeps_a_flat_image_flat() {
        let img = Image { width: 3, height: 3, channels: 1, data: vec![100; 9] };
        let out = resize_lanczos4(&img, 7, 7);
        assert!(out.data.iter().all(|&v| v == 100));
    }

    #[test]
    fn median_even_averages_the_middle() {
        assert_eq!(median(&mut [4.0, 1.0, 3.0, 2.0]), 2.5);
    }
}
}
mod recognizer {
//! Piece recognizer: the ChessTal CNN running on tract (a pure-Rust ONNX engine).
//!
//! The model (`models/modelo_cnn.onnx`) and the class list are embedded in the
//! executable, so there is no extra file to ship.

use tract_onnx::prelude::*;

use crate::imaging::{Image, resize_area, resize_lanczos4};

/// ONNX model exported by `train/export_onnx.py` in the Python ChessTal.
static MODEL_BYTES: &[u8] = include_bytes!("../models/modelo_cnn.onnx");
/// Class names, in the order of the model outputs.
static CLASSES_JSON: &str = include_str!("../models/classes_cnn.json");

/// Side (px) of the square image the CNN takes.
pub const IMG_SIZE: usize = 64;

/// Fixed size of each batch the model takes. The `Reshape` in the exported model does not
/// accept a symbolic batch size in tract, so incomplete batches are padded with zeros.
/// Small batches can run in parallel, one per core: the 64 squares of a board become
/// 8 batches of 8.
pub const BATCH: usize = 8;

type Plan = Arc<TypedRunnableModel>;

/// An error while loading or running the model.
#[derive(Debug)]
pub struct RecognizerError(pub String);

impl std::fmt::Display for RecognizerError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "recognizer: {}", self.0)
    }
}

impl std::error::Error for RecognizerError {}

impl From<TractError> for RecognizerError {
    fn from(e: TractError) -> Self {
        Self(format!("{e:#}"))
    }
}

/// The CNN, loaded and ready to classify squares. Load it once and reuse it.
pub struct PieceRecognizer {
    plan: Plan,
    classes: Vec<String>,
    threads: usize,
}

/// Converts a class name (dataset folder) to its FEN character (`None` = empty square).
pub fn class_to_fen(class: &str) -> Option<char> {
    let mut it = class.chars();
    let (color, piece) = (it.next()?, it.next()?);
    if it.next().is_some() || !matches!(color, 'w' | 'b') || !"pnbrqk".contains(piece) {
        return None; // "empty" and any unexpected name become an empty square
    }
    Some(if color == 'w' { piece.to_ascii_uppercase() } else { piece })
}

impl PieceRecognizer {
    /// Loads the embedded model, using every processor core for inference.
    pub fn new() -> Result<Self, RecognizerError> {
        let threads = std::thread::available_parallelism().map_or(1, usize::from);
        Self::with_threads(threads)
    }

    /// Loads the embedded model with `threads` cores for inference (1 = no parallelism).
    ///
    /// Threads are created per call (scoped), with no global pool, so they do not interfere
    /// with rayon or any other threads of the caller.
    pub fn with_threads(threads: usize) -> Result<Self, RecognizerError> {
        let threads = threads.max(1);
        let classes: Vec<String> =
            serde_json::from_str(CLASSES_JSON).map_err(|e| RecognizerError(format!("classes_cnn.json: {e}")))?;
        let model = tract_onnx::onnx().model_for_read(&mut std::io::Cursor::new(MODEL_BYTES))?;
        // Fixed batch of 64×64 grayscale squares.
        let plan = model
            .with_input_fact(0, f32::fact([BATCH, IMG_SIZE, IMG_SIZE, 1]).into())?
            .into_optimized()?
            .into_runnable()?;
        Ok(Self { plan, classes, threads })
    }

    /// The model classes, in output order.
    pub fn classes(&self) -> &[String] {
        &self.classes
    }

    /// Prepares a grayscale square: 64×64 (area when shrinking, Lanczos when enlarging), values from 0 to 1.
    pub fn preprocess(square: &Image, out: &mut Vec<f32>) {
        let resized = if square.width == 0 || square.height == 0 {
            Image::new(IMG_SIZE, IMG_SIZE, 1)
        } else if square.width >= IMG_SIZE && square.height >= IMG_SIZE {
            resize_area(square, IMG_SIZE, IMG_SIZE)
        } else {
            resize_lanczos4(square, IMG_SIZE, IMG_SIZE)
        };
        out.extend(resized.data.iter().map(|&v| f32::from(v) / 255.0));
    }

    /// Classifies squares and preserves the CNN's per-square top-class probability and margin.
    pub fn classify_indices_with_confidence(
        &self, squares: &[Image]
    ) -> Result<Vec<(usize, f32, f32)>, RecognizerError> {
        if squares.is_empty() { return Ok(Vec::new()); }
        let chunks: Vec<&[Image]> = squares.chunks(BATCH).collect();
        if self.threads == 1 || chunks.len() == 1 {
            let mut result = Vec::with_capacity(squares.len());
            for chunk in chunks {
                result.extend(self.run_batch_with_confidence(chunk)?);
            }
            return Ok(result);
        }
        let per_thread = chunks.len().div_ceil(self.threads);
        let parts: Vec<Result<Vec<(usize, f32, f32)>, RecognizerError>> = std::thread::scope(|scope| {
            let handles: Vec<_> = chunks.chunks(per_thread).map(|group| {
                scope.spawn(move || {
                    let mut out = Vec::new();
                    for chunk in group { out.extend(self.run_batch_with_confidence(chunk)?); }
                    Ok(out)
                })
            }).collect();
            handles.into_iter().map(|h| h.join().unwrap_or_else(|_| {
                Err(RecognizerError("inference thread panicked".into()))
            })).collect()
        });
        let mut result = Vec::with_capacity(squares.len());
        for part in parts { result.extend(part?); }
        Ok(result)
    }

    /// Compatibility API for callers that only need class indices.
    pub fn classify_indices(&self, squares: &[Image]) -> Result<Vec<usize>, RecognizerError> {
        Ok(self.classify_indices_with_confidence(squares)?.into_iter()
            .map(|(index, _, _)| index).collect())
    }

    /// Runs one fixed batch and returns (class index, top probability, top-two margin).
    fn run_batch_with_confidence(
        &self, squares: &[Image]
    ) -> Result<Vec<(usize, f32, f32)>, RecognizerError> {
        let mut data = Vec::with_capacity(BATCH * IMG_SIZE * IMG_SIZE);
        for sq in squares { Self::preprocess(sq, &mut data); }
        data.resize(BATCH * IMG_SIZE * IMG_SIZE, 0.0);
        let input = Tensor::from_shape(&[BATCH, IMG_SIZE, IMG_SIZE, 1], &data)?;
        let out = self.plan.run(tvec!(input.into_tvalue()))?;
        let probs = out[0].to_plain_array_view::<f32>()?;
        let mut result = Vec::with_capacity(squares.len());
        for row in probs.outer_iter().take(squares.len()) {
            let (mut best_index, mut best, mut second) = (0usize, f32::NEG_INFINITY, f32::NEG_INFINITY);
            for (index, score) in row.iter().copied().enumerate() {
                if !score.is_finite() { continue; }
                if score > best {
                    second = best;
                    best = score;
                    best_index = index;
                } else if score > second {
                    second = score;
                }
            }
            if !best.is_finite() || !second.is_finite() {
                return Err(RecognizerError("CNN returned fewer than two finite class scores".into()));
            }
            result.push((best_index, best.clamp(0.0, 1.0), (best - second).clamp(0.0, 1.0)));
        }
        Ok(result)
    }

    /// Classifies squares and returns the class name of each one (e.g. `"wq"`, `"empty"`).
    pub fn classify_names(&self, squares: &[Image]) -> Result<Vec<&str>, RecognizerError> {
        Ok(self.classify_indices(squares)?.into_iter().map(|i| self.classes[i].as_str()).collect())
    }

    /// Classifies borrowed square images (a8..h1), retaining CNN confidence and margin.
    /// This avoids copying cached-recognition misses into a temporary owned image vector.
    pub fn classify_board_refs_with_confidence(
        &self, squares: &[&Image]
    ) -> Result<Vec<(Option<char>, f32, f32)>, RecognizerError> {
        if squares.is_empty() { return Ok(Vec::new()); }
        let mut result = Vec::with_capacity(squares.len());
        for chunk in squares.chunks(BATCH) {
            let mut data = Vec::with_capacity(BATCH * IMG_SIZE * IMG_SIZE);
            for square in chunk { Self::preprocess(square, &mut data); }
            data.resize(BATCH * IMG_SIZE * IMG_SIZE, 0.0);
            let input = Tensor::from_shape(&[BATCH, IMG_SIZE, IMG_SIZE, 1], &data)?;
            let output = self.plan.run(tvec!(input.into_tvalue()))?;
            let probabilities = output[0].to_plain_array_view::<f32>()?;
            for row in probabilities.outer_iter().take(chunk.len()) {
                let (mut best_index, mut best, mut second) = (0usize, f32::NEG_INFINITY, f32::NEG_INFINITY);
                for (index, score) in row.iter().copied().enumerate() {
                    if !score.is_finite() { continue; }
                    if score > best {
                        second = best;
                        best = score;
                        best_index = index;
                    } else if score > second {
                        second = score;
                    }
                }
                if !best.is_finite() || !second.is_finite() {
                    return Err(RecognizerError("CNN returned fewer than two finite class scores".into()));
                }
                let class = self.classes.get(best_index).map(String::as_str).unwrap_or("empty");
                result.push((class_to_fen(class), best.clamp(0.0, 1.0),
                    (best - second).clamp(0.0, 1.0)));
            }
        }
        Ok(result)
    }

    /// Classifies the 64 squares (a8..h1), retaining CNN confidence and class margin.
    pub fn classify_board_with_confidence(
        &self, squares: &[Image]
    ) -> Result<Vec<(Option<char>, f32, f32)>, RecognizerError> {
        Ok(self.classify_indices_with_confidence(squares)?.into_iter()
            .map(|(index, confidence, margin)| {
                let class = self.classes.get(index).map(String::as_str).unwrap_or("empty");
                (class_to_fen(class), confidence, margin)
            }).collect())
    }

    /// Compatibility API for callers that only need FEN square classes.
    pub fn classify_board(&self, squares: &[Image]) -> Result<Vec<Option<char>>, RecognizerError> {
        Ok(self.classify_board_with_confidence(squares)?.into_iter()
            .map(|(piece, _, _)| piece).collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn class_names_map_to_fen() {
        assert_eq!(class_to_fen("wq"), Some('Q'));
        assert_eq!(class_to_fen("bn"), Some('n'));
        assert_eq!(class_to_fen("empty"), None);
    }

    #[test]
    fn model_loads_and_classifies_a_blank_square_as_empty() {
        let rec = PieceRecognizer::new().expect("embedded model");
        assert_eq!(rec.classes().len(), 13);
        let blank = Image { width: 64, height: 64, channels: 1, data: vec![235; 64 * 64] };
        assert_eq!(rec.classify_names(&[blank.clone()]).unwrap(), vec!["empty"]);
        let classified = rec.classify_board_with_confidence(&[blank.clone()]).unwrap();
        assert_eq!(classified[0].0, None);
        assert!(classified[0].1.is_finite() && (0.0..=1.0).contains(&classified[0].1));
        assert!(classified[0].2.is_finite() && (0.0..=1.0).contains(&classified[0].2));
        let borrowed: Vec<&Image> = (0..9).map(|_| &blank).collect();
        let borrowed_results = rec.classify_board_refs_with_confidence(&borrowed).unwrap();
        assert_eq!(borrowed_results.len(), 9);
        assert!(borrowed_results.iter().all(|result| result.0.is_none()));
    }
}
}
mod slicer {
//! Detection of the 8×8 grid and cropping of the 64 squares (port of `slicer.py`).
//!
//! Two-level strategy:
//! - **Level 1** (fast): fits a "comb" of 9 equidistant lines to the color-gradient
//!   profile, assuming that the board fills almost the whole frame.
//! - **Level 2** (fallback): if the color alternation ([`checker_score`]) shows that
//!   Level 1 got it wrong, as is typical of screenshots with banners and text, [`locate`]
//!   searches the scene for the board. Its result is used only if the score improves.

use crate::board_finder::{Grid, checker_score, locate};
use crate::imaging::{Image, resize_lanczos4, round_even, to_gray};

/// Above this alternation score, Level 1 is trusted and Level 2 is not tried.
pub const TRUST_SCORE: f64 = 1.0;

/// Boards smaller than this (on the longest side) are enlarged with Lanczos before cropping.
const MIN_BOARD_PX: usize = 640;

/// Largest border fraction that Level 1 accepts on each side.
const BORDER_FRAC: f64 = 0.08;

/// Which level found the grid.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Level {
    /// Gradient fit (cropped board).
    Gradient,
    /// Scene search (screenshot with a banner, text etc.).
    SceneSearch,
}

/// The sliced board: the working image, the grid and the 64 grayscale squares.
#[derive(Clone, Debug)]
pub struct SlicedBoard {
    /// The image (already enlarged, if it was small) on which the grid was measured.
    pub image: Image,
    /// The 9 horizontal and 9 vertical lines.
    pub grid: Grid,
    /// The level that found the grid.
    pub level: Level,
    /// Alternation score of the chosen grid.
    pub score: f64,
    /// The 64 grayscale squares, a8 to h1 (row by row, top to bottom).
    pub squares: Vec<Image>,
}

/// 1D profile of color changes: `horizontal = true` measures horizontal lines (size h-1).
fn color_gradient(gray: &Image, horizontal: bool) -> Vec<f64> {
    let (w, h) = (gray.width, gray.height);
    let mut profile = if horizontal { vec![0.0; h.saturating_sub(1)] } else { vec![0.0; w.saturating_sub(1)] };
    for y in 0..h {
        for x in 0..w {
            let v = f64::from(gray.at(x, y, 0));
            if horizontal && y + 1 < h {
                profile[y] += (f64::from(gray.at(x, y + 1, 0)) - v).abs();
            } else if !horizontal && x + 1 < w {
                profile[x] += (f64::from(gray.at(x + 1, y, 0)) - v).abs();
            }
        }
    }
    let max = profile.iter().copied().fold(0.0, f64::max);
    if max > 0.0 {
        profile.iter_mut().for_each(|p| *p /= max);
    }
    profile
}

/// Fits 9 equidistant lines to the profile peaks, searching for the edges (a, b).
fn fit_grid_lines(profile: &[f64], dim: usize) -> Option<[usize; 9]> {
    let len = profile.len();
    if len < 16 {
        return None;
    }
    let margin = (round_even(BORDER_FRAC * dim as f64) as usize).max(1);
    let mut best: Option<(f64, [usize; 9])> = None;
    for a in 0..=margin {
        for b in dim.saturating_sub(margin)..=dim {
            let s = (b as f64 - a as f64) / 8.0;
            if s < 2.0 {
                continue;
            }
            let pos: [isize; 9] = std::array::from_fn(|i| round_even(a as f64 + i as f64 * s) as isize);
            let score: f64 = pos.iter().filter(|&&p| p >= 0 && (p as usize) < len).map(|&p| profile[p as usize]).sum();
            if best.is_none_or(|b| score > b.0) {
                best = Some((score, pos.map(|p| p.clamp(0, dim as isize) as usize)));
            }
        }
    }
    best.map(|b| b.1)
}

/// Uniform division into 8 parts (fallback when the fit fails).
fn uniform(dim: usize) -> [usize; 9] {
    std::array::from_fn(|i| round_even(i as f64 * dim as f64 / 8.0) as usize)
}

/// The Level 1 grid.
fn grid_by_gradient(gray: &Image) -> Grid {
    let h = fit_grid_lines(&color_gradient(gray, true), gray.height).unwrap_or_else(|| uniform(gray.height));
    let v = fit_grid_lines(&color_gradient(gray, false), gray.width).unwrap_or_else(|| uniform(gray.width));
    (h, v)
}

/// Chooses the grid with the two-level strategy.
pub fn detect_grid(img: &Image, gray: &Image) -> (Grid, Level, f64) {
    let grid = grid_by_gradient(gray);
    let score = checker_score(gray, &grid);
    if score >= TRUST_SCORE {
        return (grid, Level::Gradient, score);
    }
    if let Some(refined) = locate(img) {
        let score2 = checker_score(gray, &refined);
        if score2 > score {
            return (refined, Level::SceneSearch, score2);
        }
    }
    (grid, Level::Gradient, score)
}

/// Enlarges (Lanczos) images whose longest side is below [`MIN_BOARD_PX`].
fn upscale_if_small(img: &Image) -> Image {
    let longest = img.width.max(img.height);
    if longest >= MIN_BOARD_PX {
        return img.clone();
    }
    let scale = MIN_BOARD_PX as f64 / longest as f64;
    let w = round_even(img.width as f64 * scale) as usize;
    let h = round_even(img.height as f64 * scale) as usize;
    resize_lanczos4(img, w, h)
}

/// Finds the grid and crops the 64 squares of an RGB image.
pub fn slice_board(img: &Image) -> SlicedBoard {
    let image = upscale_if_small(img);
    let gray = to_gray(&image);
    let (grid, level, score) = detect_grid(&image, &gray);
    let (h, v) = &grid;
    let mut squares = Vec::with_capacity(64);
    for r in 0..8 {
        for f in 0..8 {
            squares.push(gray.crop(v[f], h[r], v[f + 1], h[r + 1]));
        }
    }
    SlicedBoard { image, grid, level, score, squares }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gradient_fit_finds_a_full_frame_board() {
        // An 8×8 board with 80 px squares filling the whole frame (640 px).
        let mut img = Image::new(640, 640, 3);
        for y in 0..640 {
            for x in 0..640 {
                let v = if (y / 80 + x / 80) % 2 == 0 { 220 } else { 70 };
                for c in 0..3 {
                    img.data[(y * 640 + x) * 3 + c] = v;
                }
            }
        }
        let board = slice_board(&img);
        assert_eq!(board.level, Level::Gradient);
        assert_eq!(board.squares.len(), 64);
        // The equidistant comb (same algorithm as in Python) finds the dividers within ±2 px.
        for i in 1..8 {
            assert!((board.grid.0[i] as isize - (80 * i) as isize).abs() <= 2, "{:?}", board.grid);
        }
    }
}
}
pub mod chesstal {
    pub use crate::board_finder::Grid;
    pub use crate::fen::FenFields;
    pub use crate::imaging::Image;
    pub use crate::recognizer::{PieceRecognizer, RecognizerError};
    pub use crate::slicer::{Level, SlicedBoard, slice_board};
    use std::path::Path;

    #[derive(Debug)]
    pub enum ScanError { Image(image::ImageError), Recognizer(RecognizerError) }
    impl std::fmt::Display for ScanError {
        fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            match self { Self::Image(e) => write!(f, "image: {e}"), Self::Recognizer(e) => write!(f, "{e}") }
        }
    }
    impl std::error::Error for ScanError {}
    impl From<image::ImageError> for ScanError { fn from(e: image::ImageError) -> Self { Self::Image(e) } }
    impl From<RecognizerError> for ScanError { fn from(e: RecognizerError) -> Self { Self::Recognizer(e) } }

    #[derive(Clone, Debug)]
    pub struct Scan {
        pub squares: Vec<Option<char>>, pub grid: Grid, pub level: Level, pub score: f64,
        pub square_confidences: Vec<f32>, pub square_margins: Vec<f32>,
    }
    impl Scan {
        pub fn position(&self) -> String { crate::fen::position(&self.squares) }
        pub fn fen(&self, fields: &FenFields) -> String { crate::fen::full(&self.squares, fields) }
    }
    #[derive(Default)]
    pub struct AprScratch {
        enhanced_squares: Vec<Image>,
        indexes: Vec<usize>,
    }

    pub(super) fn adaptive_piece_render_into(source: &Image, destination: &mut Image) -> bool {
        if source.channels != 1 || source.width == 0 || source.height == 0 ||
            source.data.len() != source.width.saturating_mul(source.height) {
            return false;
        }
        let mut histogram = [0usize; 256];
        for &value in &source.data { histogram[value as usize] += 1; }
        let total = source.data.len();
        let percentile = |percent: usize| -> u8 {
            let target = total.saturating_sub(1).saturating_mul(percent) / 100;
            let mut seen = 0usize;
            for (value, count) in histogram.iter().enumerate() {
                seen = seen.saturating_add(*count);
                if seen > target { return value as u8; }
            }
            255
        };
        let low = percentile(5) as f32;
        let high = percentile(95) as f32;
        let range = high - low;
        // Very flat tiles have no stable silhouette information to enhance.
        if range < 24.0 { return false; }

        destination.width = source.width;
        destination.height = source.height;
        destination.channels = 1;
        destination.data.resize(source.data.len(), 0);
        let midpoint = (low + high) * 0.5;
        let gain = (192.0 / range).clamp(0.85, 1.25);
        for (input, output) in source.data.iter().zip(destination.data.iter_mut()) {
            *output = (128.0 + (f32::from(*input) - midpoint) * gain)
                .round().clamp(0.0, 255.0) as u8;
        }
        destination.data != source.data
    }

    pub(super) fn should_use_apr_result(
        original: (Option<char>, f32, f32),
        enhanced: (Option<char>, f32, f32),
    ) -> bool {
        if !enhanced.1.is_finite() || !(0.78..=1.0).contains(&enhanced.1) ||
            !enhanced.2.is_finite() || !(0.16..=1.0).contains(&enhanced.2) ||
            enhanced.0.is_some_and(|piece| !b".PNBRQKpnbrqk".contains(&(piece as u8))) {
            return false;
        }
        if !original.1.is_finite() || !original.2.is_finite() { return false; }
        if original.0 == enhanced.0 {
            enhanced.1 >= original.1 + 0.04 || enhanced.2 >= original.2 + 0.04
        } else {
            // A changed class needs a much larger improvement in both confidence signals.
            enhanced.1 >= original.1 + 0.12 && enhanced.2 >= original.2 + 0.08
        }
    }

    pub fn scan_image(
        img: &image::DynamicImage,
        recognizer: &PieceRecognizer
    ) -> Result<Scan, ScanError> {
        scan_image_with_apr(img, recognizer, &mut AprScratch::default(), false)
    }

    /// Secondary-only adaptive contrast pass. It transforms low-confidence grayscale
    /// square crops and never changes the source frame or the primary Live Vision input.
    pub fn scan_image_with_apr(
        img: &image::DynamicImage,
        recognizer: &PieceRecognizer,
        scratch: &mut AprScratch,
        enable_apr: bool,
    ) -> Result<Scan, ScanError> {
        let board = slice_board(&Image::from_dynamic(img));
        let mut classified = recognizer.classify_board_with_confidence(&board.squares)?;

        if enable_apr {
            const APR_MAX_SQUARES: usize = 16;
            let apr_started = std::time::Instant::now();
            scratch.indexes.clear();
            let mut enhanced_count = 0usize;
            for index in 0..classified.len().min(64) {
                if enhanced_count >= APR_MAX_SQUARES { break; }
                let (_, confidence, margin) = classified[index];
                if confidence.is_finite() && margin.is_finite() &&
                    confidence >= 0.82 && margin >= 0.16 {
                    continue;
                }
                if scratch.enhanced_squares.len() <= enhanced_count {
                    scratch.enhanced_squares.push(Image::new(0, 0, 1));
                }
                let destination = &mut scratch.enhanced_squares[enhanced_count];
                if adaptive_piece_render_into(&board.squares[index], destination) {
                    scratch.indexes.push(index);
                    enhanced_count += 1;
                }
            }

            if enhanced_count > 0 {
                crate::vision_performance().apr_candidates.fetch_add(enhanced_count as u64, std::sync::atomic::Ordering::Relaxed);
                let enhanced_images: Vec<&Image> = scratch.enhanced_squares[..enhanced_count].iter().collect();
                match recognizer.classify_board_refs_with_confidence(&enhanced_images) {
                    Ok(enhanced_results) if enhanced_results.len() == enhanced_count => {
                        for (index, candidate) in scratch.indexes.iter().copied().zip(enhanced_results) {
                            if should_use_apr_result(classified[index], candidate) {
                                classified[index] = candidate;
                                crate::vision_performance().apr_accepted.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                            } else {
                                crate::vision_performance().apr_fallbacks.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                            }
                        }
                    }
                    _ => {
                        crate::vision_performance().apr_fallbacks.fetch_add(enhanced_count as u64, std::sync::atomic::Ordering::Relaxed);
                    }
                }
            }
            crate::vision_performance().last_apr_us.store(
                apr_started.elapsed().as_micros() as u64,
                std::sync::atomic::Ordering::Relaxed
            );
        }

        let squares = classified.iter().map(|(piece, _, _)| *piece).collect();
        let square_confidences = classified.iter().map(|(_, confidence, _)| *confidence).collect();
        let square_margins = classified.iter().map(|(_, _, margin)| *margin).collect();
        Ok(Scan { squares, grid: board.grid, level: board.level, score: board.score, square_confidences, square_margins })
    }

    pub fn scan_path(path: impl AsRef<Path>, recognizer: &PieceRecognizer) -> Result<Scan, ScanError> {
        scan_image(&image::open(path)?, recognizer)
    }

    #[cfg(test)]
    mod apr_tests {
        use super::*;

        #[test]
        fn apr_changes_only_a_separate_grayscale_copy() {
            let source = Image {
                width: 16,
                height: 16,
                channels: 1,
                data: (0..256).map(|index| ((index % 64) * 4) as u8).collect(),
            };
            let original = source.data.clone();
            let mut enhanced = Image::new(0, 0, 1);
            assert!(adaptive_piece_render_into(&source, &mut enhanced));
            assert_eq!((enhanced.width, enhanced.height, enhanced.channels), (16, 16, 1));
            assert_ne!(enhanced.data, source.data);
            assert_eq!(source.data, original, "APR must not mutate its source pixels");
        }

        #[test]
        fn apr_skips_uniform_tiles_without_inventing_contrast() {
            let source = Image { width: 32, height: 32, channels: 1, data: vec![128; 32 * 32] };
            let mut enhanced = Image::new(0, 0, 1);
            assert!(!adaptive_piece_render_into(&source, &mut enhanced));
            assert!(enhanced.data.is_empty());
        }

        #[test]
        fn apr_replacement_requires_strong_confidence_and_margin_improvement() {
            let original = (Some('B'), 0.55, 0.09);
            assert!(should_use_apr_result(original, (Some('B'), 0.82, 0.18)));
            assert!(should_use_apr_result(original, (Some('N'), 0.80, 0.18)));
            assert!(!should_use_apr_result(original, (Some('N'), 0.64, 0.13)));
            assert!(!should_use_apr_result(original, (Some('N'), 0.91, 0.15)));
            assert!(!should_use_apr_result(original, (Some('N'), f32::NAN, 0.90)));
        }
    }
}


mod chesstal_bridge {
use image::{DynamicImage, RgbaImage};
use jni::objects::{JClass, JIntArray};
use jni::sys::{jboolean, jint, jstring};
use jni::JNIEnv;
use std::sync::{Mutex, OnceLock};

static RECOGNIZER: OnceLock<Result<Mutex<crate::chesstal::PieceRecognizer>, String>> = OnceLock::new();
static APR_SCRATCH: OnceLock<Mutex<crate::chesstal::AprScratch>> = OnceLock::new();

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeChessTalScan(
    env: JNIEnv<'_>,
    _class: JClass,
    pixels: JIntArray,
    width: jint,
    height: jint,
    rotate_for_white_bottom: jboolean,
) -> jstring {
    if width < 160 || height < 160 || width > 2048 || height > 2048 {
        return std::ptr::null_mut();
    }
    let count = (width as usize).checked_mul(height as usize);
    let Some(count) = count else { return std::ptr::null_mut(); };
    if env.get_array_length(&pixels).unwrap_or(-1) as usize != count {
        return std::ptr::null_mut();
    }

    let recognizer = RECOGNIZER.get_or_init(|| {
        crate::chesstal::PieceRecognizer::with_threads(1)
            .map(Mutex::new)
            .map_err(|error| error.to_string())
    });
    let Ok(recognizer) = recognizer else { return std::ptr::null_mut(); };

    let mut argb = vec![0i32; count];
    if env.get_int_array_region(&pixels, 0, &mut argb).is_err() {
        return std::ptr::null_mut();
    }
    let mut rgba = Vec::with_capacity(count * 4);
    for (index, _) in argb.iter().enumerate() {
        let source = if rotate_for_white_bottom != 0 {
            let x = index % width as usize;
            let y = index / width as usize;
            (height as usize - 1 - y) * width as usize + (width as usize - 1 - x)
        } else {
            index
        };
        let value = argb[source] as u32;
        rgba.push(((value >> 16) & 0xff) as u8);
        rgba.push(((value >> 8) & 0xff) as u8);
        rgba.push((value & 0xff) as u8);
        rgba.push(((value >> 24) & 0xff) as u8);
    }
    let Some(image) = RgbaImage::from_raw(width as u32, height as u32, rgba) else {
        return std::ptr::null_mut();
    };

    let Ok(mut apr_scratch) = APR_SCRATCH.get_or_init(|| Mutex::new(crate::chesstal::AprScratch::default()))
        .lock() else { return std::ptr::null_mut(); };
    let Ok(recognizer) = recognizer.lock() else { return std::ptr::null_mut(); };
    let Ok(scan) = crate::chesstal::scan_image_with_apr(
        &DynamicImage::ImageRgba8(image), &recognizer, &mut apr_scratch, true
    ) else {
        return std::ptr::null_mut();
    };
    let confidence = scan.square_confidences.iter().map(|value| format!("{value:.4}")).collect::<Vec<_>>().join(",");
    let margin = scan.square_margins.iter().map(|value| format!("{value:.4}")).collect::<Vec<_>>().join(",");
    let output = format!("{}|{:.4}|{}|{}", scan.position(), scan.score, confidence, margin);
    env.new_string(output).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

}
mod deep_idle {
use jni::objects::{JClass, JIntArray};
use jni::sys::{jboolean, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

const MIN_WINDOW: usize = 10;
const COLOR_SEPARATION: i32 = 28;
const MAX_CLASS_ERROR_RATIO: f32 = 0.82;
const SAMPLE_OFFSETS: [usize; 2] = [25, 75];

fn sample_square_color(
    pixels: &[i32], stride: usize, left: usize, top: usize,
    size: usize, rank: usize, file: usize,
) -> (i32, i32, i32) {
    let mut red = 0;
    let mut green = 0;
    let mut blue = 0;
    for fy in SAMPLE_OFFSETS {
        let y = ((rank as f32 + fy as f32 / 100.0) * size as f32 / 8.0) as usize;
        let y = top + y.min(size.saturating_sub(1));
        for fx in SAMPLE_OFFSETS {
            let x = ((file as f32 + fx as f32 / 100.0) * size as f32 / 8.0) as usize;
            let x = left + x.min(size.saturating_sub(1));
            let color = pixels[y * stride + x] as u32;
            red += ((color >> 16) & 0xff) as i32;
            green += ((color >> 8) & 0xff) as i32;
            blue += (color & 0xff) as i32;
        }
    }
    (red / 4, green / 4, blue / 4)
}

fn score_window(pixels: &[i32], stride: usize, left: usize, top: usize, size: usize) -> bool {
    let mut even = [0i64; 3];
    let mut odd = [0i64; 3];
    for rank in 0..8 {
        for file in 0..8 {
            let rgb = sample_square_color(pixels, stride, left, top, size, rank, file);
            let target = if (rank + file) & 1 == 0 { &mut even } else { &mut odd };
            target[0] += i64::from(rgb.0);
            target[1] += i64::from(rgb.1);
            target[2] += i64::from(rgb.2);
        }
    }
    let even = [(even[0] / 32) as i32, (even[1] / 32) as i32, (even[2] / 32) as i32];
    let odd = [(odd[0] / 32) as i32, (odd[1] / 32) as i32, (odd[2] / 32) as i32];
    let separation = (even[0] - odd[0]).abs() + (even[1] - odd[1]).abs() + (even[2] - odd[2]).abs();
    if separation < COLOR_SEPARATION { return false; }

    let mut error = 0i64;
    for rank in 0..8 {
        for file in 0..8 {
            let rgb = sample_square_color(pixels, stride, left, top, size, rank, file);
            let expected = if (rank + file) & 1 == 0 { even } else { odd };
            error += i64::from((rgb.0 - expected[0]).abs() + (rgb.1 - expected[1]).abs() + (rgb.2 - expected[2]).abs());
        }
    }
    ((error / 64) as f32) < separation as f32 * MAX_CLASS_ERROR_RATIO
}

fn contains_pattern(pixels: &[i32], width: usize, height: usize) -> bool {
    if width < MIN_WINDOW || height < MIN_WINDOW || pixels.len() < width.saturating_mul(height) {
        return false;
    }
    let max_window = width.min(height);
    let mut window = MIN_WINDOW;
    while window <= max_window {
        let step = (window / 4).max(2);
        let mut top = 0;
        while top + window <= height {
            let mut left = 0;
            while left + window <= width {
                if score_window(pixels, width, left, top, window) { return true; }
                left += step;
            }
            top += step;
        }
        window += 4;
    }
    if (max_window - MIN_WINDOW) % 4 != 0 {
        let window = max_window;
        let step = (window / 4).max(2);
        let mut top = 0;
        while top + window <= height {
            let mut left = 0;
            while left + window <= width {
                if score_window(pixels, width, left, top, window) { return true; }
                left += step;
            }
            top += step;
        }
    }
    false
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeMightContainBoardPattern(
    env: JNIEnv<'_>, _class: JClass, pixels: JIntArray, width: jint, height: jint,
) -> jboolean {
    if width < MIN_WINDOW as jint || height < MIN_WINDOW as jint ||
        width > 512 || height > 512 {
        return JNI_FALSE;
    }
    let count = (width as usize).saturating_mul(height as usize);
    if env.get_array_length(&pixels).unwrap_or(-1) as usize != count {
        return JNI_FALSE;
    }
    let mut data = vec![0i32; count];
    if env.get_int_array_region(&pixels, 0, &mut data).is_err() {
        return JNI_FALSE;
    }
    if contains_pattern(&data, width as usize, height as usize) { JNI_TRUE } else { JNI_FALSE }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_an_alternating_board() {
        let mut pixels = vec![0xffeeeeeeu32 as i32; 64 * 64];
        for y in 0..64 {
            for x in 0..64 {
                if ((x / 8) + (y / 8)) & 1 == 1 {
                    pixels[y * 64 + x] = 0xff333333u32 as i32;
                }
            }
        }
        assert!(contains_pattern(&pixels, 64, 64));
    }

    #[test]
    fn rejects_a_uniform_screen() {
        let pixels = vec![0xff777777u32 as i32; 64 * 64];
        assert!(!contains_pattern(&pixels, 64, 64));
    }
}

}

pub mod live_intelligence {
//! Focused live-operation policies for DuckChess+.
//!
//! This module deliberately does not own Stockfish resources, recognition scheduling,
//! or Kotlin's Android capture lifecycle. It provides small deterministic state machines
//! for board-presence gating, idle probes, overlay revision ordering, unclear-mode entry,
//! and bounded diagnostics. All clocks are supplied by the caller for testability.

use std::sync::{Mutex, OnceLock};

pub const BOARD_PRESENCE_MAX_AGE_MS: i64 = 1_200;
pub const IDLE_PROBE_INTERVAL_MS: i64 = 1_000;
pub const HUD_DRAG_SETTLE_MS: i64 = 450;
pub const UNCLEAR_WINDOW_MS: i64 = 8_000;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct BoardPresenceSnapshot {
    pub present: bool,
    pub confirmed_at_ms: i64,
    pub generation: u64,
}

impl BoardPresenceSnapshot {
    pub fn is_fresh_at(self, now_ms: i64, max_age_ms: i64) -> bool {
        self.present
            && self.confirmed_at_ms > 0
            && now_ms >= self.confirmed_at_ms
            && now_ms.saturating_sub(self.confirmed_at_ms) <= max_age_ms.max(0)
    }
}

#[derive(Debug, Default)]
struct BoardPresenceState {
    snapshot: BoardPresenceSnapshot,
}

impl BoardPresenceState {
    fn update(&mut self, present: bool, now_ms: i64) -> BoardPresenceSnapshot {
        if !present || now_ms <= 0 {
            self.snapshot.present = false;
            self.snapshot.confirmed_at_ms = 0;
            self.snapshot.generation = self.snapshot.generation.saturating_add(1);
            return self.snapshot;
        }

        if !self.snapshot.present || now_ms >= self.snapshot.confirmed_at_ms {
            self.snapshot.present = true;
            self.snapshot.confirmed_at_ms = now_ms;
            self.snapshot.generation = self.snapshot.generation.saturating_add(1);
        }
        self.snapshot
    }

    fn snapshot(&self) -> BoardPresenceSnapshot {
        self.snapshot
    }

    fn reset(&mut self) {
        self.snapshot.present = false;
        self.snapshot.confirmed_at_ms = 0;
        self.snapshot.generation = self.snapshot.generation.saturating_add(1);
    }
}

fn board_presence_state() -> &'static Mutex<BoardPresenceState> {
    static STATE: OnceLock<Mutex<BoardPresenceState>> = OnceLock::new();
    STATE.get_or_init(|| Mutex::new(BoardPresenceState::default()))
}

pub fn set_board_presence(present: bool, now_ms: i64) -> bool {
    let mut state = board_presence_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let was_present = state.snapshot().present;
    let next = state.update(present, now_ms);
    was_present != next.present
}

pub fn board_presence_is_fresh(now_ms: i64, max_age_ms: i64) -> bool {
    board_presence_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .snapshot()
        .is_fresh_at(now_ms, max_age_ms)
}

pub fn reset_board_presence() {
    board_presence_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .reset();
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LiveOperatingMode {
    DeepIdle,
    BoardCandidate,
    ActiveBoard,
    HudDragPause,
    NotificationShadePause,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LiveOperatingInputs {
    pub board_present: bool,
    pub board_confident: bool,
    pub screen_interactive: bool,
    pub keyguard_locked: bool,
    pub own_activity_visible: bool,
    pub hud_dragging: bool,
    pub notification_shade_occluding_board: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LiveOperatingDecision {
    pub mode: LiveOperatingMode,
    pub run_board_vision: bool,
    pub allow_unclear_protection: bool,
    pub decode_frame: bool,
    pub probe_after_ms: i64,
}

pub struct LiveOperatingState {
    mode: LiveOperatingMode,
    last_probe_at_ms: i64,
    last_transition_at_ms: i64,
    transition_count: u64,
}

impl Default for LiveOperatingState {
    fn default() -> Self {
        Self {
            mode: LiveOperatingMode::DeepIdle,
            last_probe_at_ms: 0,
            last_transition_at_ms: 0,
            transition_count: 0,
        }
    }
}

impl LiveOperatingState {
    pub fn mode(&self) -> LiveOperatingMode {
        self.mode
    }

    pub fn transition_count(&self) -> u64 {
        self.transition_count
    }

    pub fn observe(&mut self, now_ms: i64, input: LiveOperatingInputs) -> LiveOperatingDecision {
        let next_mode = if !input.screen_interactive || input.keyguard_locked || input.own_activity_visible {
            LiveOperatingMode::DeepIdle
        } else if input.hud_dragging {
            LiveOperatingMode::HudDragPause
        } else if input.board_present && input.notification_shade_occluding_board {
            LiveOperatingMode::NotificationShadePause
        } else if input.board_present && input.board_confident {
            LiveOperatingMode::ActiveBoard
        } else if input.board_present {
            LiveOperatingMode::BoardCandidate
        } else {
            LiveOperatingMode::DeepIdle
        };

        if next_mode != self.mode {
            self.mode = next_mode;
            self.last_transition_at_ms = now_ms.max(0);
            self.transition_count = self.transition_count.saturating_add(1);
        }

        let active = next_mode == LiveOperatingMode::ActiveBoard;
        let decode_frame = match next_mode {
            LiveOperatingMode::ActiveBoard | LiveOperatingMode::BoardCandidate => true,
            LiveOperatingMode::DeepIdle => {
                if self.last_probe_at_ms <= 0
                    || now_ms < self.last_probe_at_ms
                    || now_ms.saturating_sub(self.last_probe_at_ms) >= IDLE_PROBE_INTERVAL_MS
                {
                    true
                } else {
                    false
                }
            }
            LiveOperatingMode::HudDragPause | LiveOperatingMode::NotificationShadePause => false,
        };

        let probe_after_ms = if decode_frame {
            0
        } else {
            IDLE_PROBE_INTERVAL_MS
                .saturating_sub(now_ms.saturating_sub(self.last_probe_at_ms))
                .clamp(80, IDLE_PROBE_INTERVAL_MS)
        };

        LiveOperatingDecision {
            mode: next_mode,
            run_board_vision: active && !input.notification_shade_occluding_board,
            allow_unclear_protection: active && !input.hud_dragging
                && !input.notification_shade_occluding_board,
            decode_frame,
            probe_after_ms,
        }
    }

    pub fn mark_probe_completed(&mut self, now_ms: i64) {
        self.last_probe_at_ms = now_ms.max(1);
    }

    pub fn reset(&mut self, now_ms: i64) {
        self.mode = LiveOperatingMode::DeepIdle;
        self.last_probe_at_ms = 0;
        self.last_transition_at_ms = now_ms.max(0);
        self.transition_count = self.transition_count.saturating_add(1);
    }
}

fn live_operating_state() -> &'static Mutex<LiveOperatingState> {
    static STATE: OnceLock<Mutex<LiveOperatingState>> = OnceLock::new();
    STATE.get_or_init(|| Mutex::new(LiveOperatingState::default()))
}

pub fn idle_probe_delay_ms(now_ms: i64, board_present: bool, pending_sync: bool) -> i64 {
    let inputs = LiveOperatingInputs {
        board_present: board_present || pending_sync,
        board_confident: board_present,
        screen_interactive: true,
        keyguard_locked: false,
        own_activity_visible: false,
        hud_dragging: false,
        notification_shade_occluding_board: false,
    };
    let decision = live_operating_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .observe(now_ms, inputs);
    if decision.decode_frame { 0 } else { decision.probe_after_ms }
}

pub fn mark_idle_probe_completed(now_ms: i64) {
    live_operating_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .mark_probe_completed(now_ms);
}

pub fn reset_live_operating_state(now_ms: i64) {
    live_operating_state()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .reset(now_ms);
}

fn unclear_activation_gate() -> &'static Mutex<UnclearActivationGate> {
    static GATE: OnceLock<Mutex<UnclearActivationGate>> = OnceLock::new();
    GATE.get_or_init(|| Mutex::new(UnclearActivationGate::default()))
}

pub fn start_unclear_activation_gate(now_ms: i64, board_present: bool) -> UnclearEntryDecision {
    unclear_activation_gate()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .start(now_ms, board_present)
}

pub fn observe_unclear_activation_gate(
    sequence: u64,
    now_ms: i64,
    board_present: bool,
    trusted_key: &str,
    observed_key: &str,
    orientation: u8,
    confidence: f32,
    waiting_for_clear: bool,
) -> bool {
    let mut gate = unclear_activation_gate()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if waiting_for_clear {
        gate.observe_clear_trusted_frame(
            sequence, board_present, observed_key, trusted_key, confidence
        )
    } else {
        gate.observe(
            sequence, now_ms, board_present, observed_key, orientation, confidence
        )
    }
}

pub fn unclear_activation_force_timeout() {
    unclear_activation_gate()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .force_timeout();
}

pub fn reset_unclear_activation_gate() {
    unclear_activation_gate()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .reset();
}

fn live_diagnostics() -> &'static Mutex<LiveDiagnostics> {
    static DIAGNOSTICS: OnceLock<Mutex<LiveDiagnostics>> = OnceLock::new();
    DIAGNOSTICS.get_or_init(|| Mutex::new(LiveDiagnostics::default()))
}

pub fn record_idle_probe(dropped: bool) {
    let mut diagnostics = live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    diagnostics.frame_seen();
    if dropped { diagnostics.frame_dropped_idle(); }
}

pub fn record_board_presence(present: bool) {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .board_presence_changed(present);
}

pub fn record_overlay_update(accepted: bool) {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .overlay_update(accepted);
}

pub fn record_unclear_start() {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .unclear_started();
}

pub fn record_unclear_timeout() {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .unclear_timed_out();
}

pub fn live_diagnostics_snapshot() -> LiveDiagnosticsSnapshot {
    live_diagnostics()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .snapshot()
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OverlayRevision {
    pub generation: u64,
    pub frame_sequence: u64,
    pub position_key: String,
    pub orientation: u8,
}

#[derive(Default)]
pub struct OverlayRevisionLedger {
    current: Option<OverlayRevision>,
    rejected_stale: u64,
    accepted: u64,
}

impl OverlayRevisionLedger {
    pub fn current(&self) -> Option<&OverlayRevision> {
        self.current.as_ref()
    }

    pub fn accepted_count(&self) -> u64 {
        self.accepted
    }

    pub fn rejected_stale_count(&self) -> u64 {
        self.rejected_stale
    }

    pub fn publish(&mut self, next: OverlayRevision) -> bool {
        if next.generation == 0 || next.frame_sequence == 0
            || next.position_key.is_empty() || next.orientation > 1
        {
            self.rejected_stale = self.rejected_stale.saturating_add(1);
            return false;
        }

        if let Some(current) = self.current.as_ref() {
            let older_generation = next.generation < current.generation;
            let older_frame = next.generation == current.generation
                && next.frame_sequence <= current.frame_sequence;
            if older_generation || older_frame {
                self.rejected_stale = self.rejected_stale.saturating_add(1);
                return false;
            }
        }

        self.current = Some(next);
        self.accepted = self.accepted.saturating_add(1);
        true
    }

    pub fn invalidate(&mut self, generation: u64) {
        if self.current.as_ref().is_some_and(|value| value.generation <= generation) {
            self.current = None;
        }
    }

    pub fn matches_position(&self, generation: u64, position_key: &str, orientation: u8) -> bool {
        self.current.as_ref().is_some_and(|current| {
            current.generation == generation
                && current.position_key == position_key
                && current.orientation == orientation
        })
    }
}

fn overlay_revision_ledger() -> &'static Mutex<OverlayRevisionLedger> {
    static LEDGER: OnceLock<Mutex<OverlayRevisionLedger>> = OnceLock::new();
    LEDGER.get_or_init(|| Mutex::new(OverlayRevisionLedger::default()))
}

pub fn accept_overlay_revision(
    generation: u64,
    frame_sequence: u64,
    position_key: &str,
    black_orientation: bool,
) -> bool {
    overlay_revision_ledger()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .publish(OverlayRevision {
            generation,
            frame_sequence,
            position_key: position_key.to_owned(),
            orientation: u8::from(black_orientation),
        })
}

pub fn overlay_revision_matches(
    generation: u64,
    frame_sequence: u64,
    position_key: &str,
    black_orientation: bool,
) -> bool {
    let ledger = overlay_revision_ledger()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    ledger.matches_position(generation, position_key, u8::from(black_orientation))
        && ledger.current().is_some_and(|current| current.frame_sequence == frame_sequence)
}

pub fn invalidate_overlay_revision(generation: u64) {
    overlay_revision_ledger()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .invalidate(generation);
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UnclearEntryDecision {
    RejectedNoBoard,
    Started,
    AlreadyActive,
    Cooldown,
    InvalidClock,
}

#[derive(Default)]
pub struct UnclearActivationGate {
    active: bool,
    started_at_ms: i64,
    last_frame_sequence: u64,
    candidate_key: String,
    candidate_orientation: u8,
    candidate_count: u8,
    waiting_for_clear: bool,
    timed_out_count: u64,
    started_count: u64,
}

impl UnclearActivationGate {
    pub fn is_active(&self) -> bool {
        self.active
    }

    pub fn is_waiting_for_clear(&self) -> bool {
        self.waiting_for_clear
    }

    pub fn start(&mut self, now_ms: i64, board_present: bool) -> UnclearEntryDecision {
        if now_ms <= 0 {
            return UnclearEntryDecision::InvalidClock;
        }
        if !board_present {
            return UnclearEntryDecision::RejectedNoBoard;
        }
        if self.waiting_for_clear {
            return UnclearEntryDecision::Cooldown;
        }
        if self.active {
            return UnclearEntryDecision::AlreadyActive;
        }
        self.active = true;
        self.started_at_ms = now_ms;
        self.last_frame_sequence = 0;
        self.candidate_key.clear();
        self.candidate_count = 0;
        self.started_count = self.started_count.saturating_add(1);
        UnclearEntryDecision::Started
    }

    pub fn observe(
        &mut self,
        sequence: u64,
        now_ms: i64,
        board_present: bool,
        board_key: &str,
        orientation: u8,
        confidence: f32,
    ) -> bool {
        if !self.active || sequence == 0 || now_ms <= 0
            || sequence <= self.last_frame_sequence
        {
            return false;
        }
        self.last_frame_sequence = sequence;
        if !board_present || board_key.is_empty() || orientation > 1
            || !confidence.is_finite() || confidence < 0.90
        {
            self.candidate_key.clear();
            self.candidate_count = 0;
            return false;
        }
        if now_ms.saturating_sub(self.started_at_ms) >= UNCLEAR_WINDOW_MS {
            self.active = false;
            self.waiting_for_clear = true;
            self.started_at_ms = 0;
            self.candidate_key.clear();
            self.candidate_count = 0;
            self.timed_out_count = self.timed_out_count.saturating_add(1);
            return false;
        }
        if self.candidate_key == board_key && self.candidate_orientation == orientation {
            self.candidate_count = self.candidate_count.saturating_add(1);
        } else {
            self.candidate_key.clear();
            self.candidate_key.push_str(board_key);
            self.candidate_orientation = orientation;
            self.candidate_count = 1;
        }
        if self.candidate_count >= 3 {
            self.active = false;
            self.waiting_for_clear = true;
            self.started_at_ms = 0;
            self.candidate_key.clear();
            self.candidate_count = 0;
            return true;
        }
        false
    }

    pub fn observe_clear_trusted_frame(
        &mut self,
        sequence: u64,
        board_present: bool,
        board_key: &str,
        trusted_key: &str,
        confidence: f32,
    ) -> bool {
        if !self.waiting_for_clear || sequence == 0 || sequence <= self.last_frame_sequence {
            return false;
        }
        self.last_frame_sequence = sequence;
        if !board_present || board_key != trusted_key
            || !confidence.is_finite() || confidence < 0.90
        {
            self.candidate_key.clear();
            self.candidate_count = 0;
            return false;
        }
        if self.candidate_key == board_key {
            self.candidate_count = self.candidate_count.saturating_add(1);
        } else {
            self.candidate_key.clear();
            self.candidate_key.push_str(board_key);
            self.candidate_count = 1;
        }
        if self.candidate_count >= 3 {
            self.waiting_for_clear = false;
            self.candidate_key.clear();
            self.candidate_count = 0;
            true
        } else {
            false
        }
    }

    pub fn force_timeout(&mut self) {
        if !self.waiting_for_clear {
            self.timed_out_count = self.timed_out_count.saturating_add(1);
        }
        self.active = false;
        self.waiting_for_clear = true;
        self.started_at_ms = 0;
        self.candidate_key.clear();
        self.candidate_count = 0;
    }

    pub fn timed_out_count(&self) -> u64 {
        self.timed_out_count
    }

    pub fn started_count(&self) -> u64 {
        self.started_count
    }

    pub fn reset(&mut self) {
        self.active = false;
        self.waiting_for_clear = false;
        self.started_at_ms = 0;
        self.last_frame_sequence = 0;
        self.candidate_key.clear();
        self.candidate_count = 0;
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct LiveDiagnosticsSnapshot {
    pub frames_seen: u64,
    pub frames_dropped_idle: u64,
    pub board_presence_acquired: u64,
    pub board_presence_lost: u64,
    pub overlay_updates_accepted: u64,
    pub overlay_updates_rejected: u64,
    pub unclear_entries: u64,
    pub unclear_timeouts: u64,
}

#[derive(Default)]
pub struct LiveDiagnostics {
    counters: LiveDiagnosticsSnapshot,
}

impl LiveDiagnostics {
    pub fn frame_seen(&mut self) {
        self.counters.frames_seen = self.counters.frames_seen.saturating_add(1);
    }

    pub fn frame_dropped_idle(&mut self) {
        self.counters.frames_dropped_idle = self.counters.frames_dropped_idle.saturating_add(1);
    }

    pub fn board_presence_changed(&mut self, present: bool) {
        if present {
            self.counters.board_presence_acquired = self.counters.board_presence_acquired.saturating_add(1);
        } else {
            self.counters.board_presence_lost = self.counters.board_presence_lost.saturating_add(1);
        }
    }

    pub fn overlay_update(&mut self, accepted: bool) {
        if accepted {
            self.counters.overlay_updates_accepted = self.counters.overlay_updates_accepted.saturating_add(1);
        } else {
            self.counters.overlay_updates_rejected = self.counters.overlay_updates_rejected.saturating_add(1);
        }
    }

    pub fn unclear_started(&mut self) {
        self.counters.unclear_entries = self.counters.unclear_entries.saturating_add(1);
    }

    pub fn unclear_timed_out(&mut self) {
        self.counters.unclear_timeouts = self.counters.unclear_timeouts.saturating_add(1);
    }

    pub fn snapshot(&self) -> LiveDiagnosticsSnapshot {
        self.counters
    }

    pub fn reset(&mut self) {
        self.counters = LiveDiagnosticsSnapshot::default();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn active_inputs() -> LiveOperatingInputs {
        LiveOperatingInputs {
            board_present: true,
            board_confident: true,
            screen_interactive: true,
            keyguard_locked: false,
            own_activity_visible: false,
            hud_dragging: false,
            notification_shade_occluding_board: false,
        }
    }

    #[test]
    fn board_presence_requires_recent_positive_confirmation() {
        let snapshot = BoardPresenceSnapshot { present: true, confirmed_at_ms: 500, generation: 2 };
        assert!(snapshot.is_fresh_at(1_000, BOARD_PRESENCE_MAX_AGE_MS));
        assert!(!snapshot.is_fresh_at(1_701, BOARD_PRESENCE_MAX_AGE_MS));
        assert!(!snapshot.is_fresh_at(400, BOARD_PRESENCE_MAX_AGE_MS));
        assert!(!BoardPresenceSnapshot::default().is_fresh_at(500, BOARD_PRESENCE_MAX_AGE_MS));
    }

    #[test]
    fn false_presence_invalidates_old_confirmation() {
        let mut state = BoardPresenceState::default();
        assert!(state.update(true, 100).present);
        let generation = state.snapshot().generation;
        let absent = state.update(false, 200);
        assert!(!absent.present);
        assert_eq!(absent.confirmed_at_ms, 0);
        assert!(absent.generation > generation);
        assert!(!state.snapshot().is_fresh_at(201, BOARD_PRESENCE_MAX_AGE_MS));
    }

    #[test]
    fn older_presence_timestamp_cannot_replace_newer_confirmation() {
        let mut state = BoardPresenceState::default();
        state.update(true, 500);
        let before = state.snapshot();
        state.update(true, 400);
        assert_eq!(state.snapshot().confirmed_at_ms, before.confirmed_at_ms);
        assert_eq!(state.snapshot().generation, before.generation);
    }

    #[test]
    fn idle_state_decodes_only_at_probe_deadline() {
        let mut state = LiveOperatingState::default();
        let absent = LiveOperatingInputs { board_present: false, ..active_inputs() };
        let first = state.observe(1_000, absent);
        assert_eq!(first.mode, LiveOperatingMode::DeepIdle);
        assert!(first.decode_frame);
        // A scheduled probe is not complete until Android actually supplies a frame.
        let still_due = state.observe(1_500, absent);
        assert!(still_due.decode_frame);
        state.mark_probe_completed(1_500);
        let second = state.observe(2_000, absent);
        assert!(!second.decode_frame);
        assert_eq!(second.probe_after_ms, 500);
        let third = state.observe(2_500, absent);
        assert!(third.decode_frame);
    }

    #[test]
    fn live_board_restores_full_vision_without_reducing_engine_resources() {
        let mut state = LiveOperatingState::default();
        let decision = state.observe(1_000, active_inputs());
        assert_eq!(decision.mode, LiveOperatingMode::ActiveBoard);
        assert!(decision.run_board_vision);
        assert!(decision.allow_unclear_protection);
        assert!(decision.decode_frame);
    }

    #[test]
    fn uncertain_board_candidate_does_not_start_expensive_protection() {
        let mut state = LiveOperatingState::default();
        let candidate = LiveOperatingInputs { board_confident: false, ..active_inputs() };
        let decision = state.observe(1_000, candidate);
        assert_eq!(decision.mode, LiveOperatingMode::BoardCandidate);
        assert!(decision.decode_frame);
        assert!(!decision.run_board_vision);
        assert!(!decision.allow_unclear_protection);
    }

    #[test]
    fn locked_screen_and_own_activity_enter_deep_idle() {
        let mut state = LiveOperatingState::default();
        let locked = LiveOperatingInputs { keyguard_locked: true, ..active_inputs() };
        assert_eq!(state.observe(1_000, locked).mode, LiveOperatingMode::DeepIdle);
        let own_app = LiveOperatingInputs { own_activity_visible: true, ..active_inputs() };
        assert_eq!(state.observe(1_100, own_app).mode, LiveOperatingMode::DeepIdle);
    }

    #[test]
    fn hud_drag_pauses_recognition_and_unclear_protection() {
        let mut state = LiveOperatingState::default();
        let dragging = LiveOperatingInputs { hud_dragging: true, ..active_inputs() };
        let decision = state.observe(1_000, dragging);
        assert_eq!(decision.mode, LiveOperatingMode::HudDragPause);
        assert!(!decision.run_board_vision);
        assert!(!decision.allow_unclear_protection);
        assert!(!decision.decode_frame);
    }

    #[test]
    fn notification_shade_only_pauses_when_it_occludes_a_detected_board() {
        let mut state = LiveOperatingState::default();
        let shade = LiveOperatingInputs {
            notification_shade_occluding_board: true,
            ..active_inputs()
        };
        let decision = state.observe(1_000, shade);
        assert_eq!(decision.mode, LiveOperatingMode::NotificationShadePause);
        assert!(!decision.run_board_vision);
        assert!(!decision.allow_unclear_protection);

        let no_board = LiveOperatingInputs {
            board_present: false,
            notification_shade_occluding_board: true,
            ..active_inputs()
        };
        assert_eq!(state.observe(2_000, no_board).mode, LiveOperatingMode::DeepIdle);
    }

    #[test]
    fn operating_state_counts_only_real_transitions() {
        let mut state = LiveOperatingState::default();
        let input = active_inputs();
        state.observe(100, input);
        state.observe(120, input);
        assert_eq!(state.transition_count(), 1);
        state.observe(140, LiveOperatingInputs { hud_dragging: true, ..input });
        assert_eq!(state.transition_count(), 2);
    }

    #[test]
    fn overlay_ledger_accepts_new_generation_and_frame() {
        let mut ledger = OverlayRevisionLedger::default();
        assert!(ledger.publish(OverlayRevision {
            generation: 1, frame_sequence: 10, position_key: "fen-a".into(), orientation: 0
        }));
        assert!(ledger.publish(OverlayRevision {
            generation: 1, frame_sequence: 11, position_key: "fen-b".into(), orientation: 0
        }));
        assert!(ledger.publish(OverlayRevision {
            generation: 2, frame_sequence: 1, position_key: "fen-c".into(), orientation: 1
        }));
        assert!(ledger.matches_position(2, "fen-c", 1));
        assert_eq!(ledger.accepted_count(), 3);
    }

    #[test]
    fn overlay_ledger_rejects_stale_and_invalid_updates() {
        let mut ledger = OverlayRevisionLedger::default();
        assert!(ledger.publish(OverlayRevision {
            generation: 3, frame_sequence: 9, position_key: "fen".into(), orientation: 0
        }));
        assert!(!ledger.publish(OverlayRevision {
            generation: 2, frame_sequence: 99, position_key: "old".into(), orientation: 0
        }));
        assert!(!ledger.publish(OverlayRevision {
            generation: 3, frame_sequence: 9, position_key: "duplicate".into(), orientation: 0
        }));
        assert!(!ledger.publish(OverlayRevision {
            generation: 4, frame_sequence: 1, position_key: String::new(), orientation: 0
        }));
        assert_eq!(ledger.rejected_stale_count(), 3);
    }

    #[test]
    fn overlay_invalidation_is_generation_scoped() {
        let mut ledger = OverlayRevisionLedger::default();
        ledger.publish(OverlayRevision {
            generation: 4, frame_sequence: 8, position_key: "fen".into(), orientation: 0
        });
        ledger.invalidate(3);
        assert!(ledger.current().is_some());
        ledger.invalidate(4);
        assert!(ledger.current().is_none());
    }

    #[test]
    fn unclear_gate_rejects_missing_board_and_bad_clock() {
        let mut gate = UnclearActivationGate::default();
        assert_eq!(gate.start(100, false), UnclearEntryDecision::RejectedNoBoard);
        assert_eq!(gate.start(0, true), UnclearEntryDecision::InvalidClock);
        assert!(!gate.is_active());
    }

    #[test]
    fn unclear_gate_starts_only_once_for_a_present_board() {
        let mut gate = UnclearActivationGate::default();
        assert_eq!(gate.start(100, true), UnclearEntryDecision::Started);
        assert_eq!(gate.start(110, true), UnclearEntryDecision::AlreadyActive);
        assert_eq!(gate.started_count(), 1);
    }

    #[test]
    fn unclear_gate_requires_three_fresh_consistent_frames() {
        let mut gate = UnclearActivationGate::default();
        assert_eq!(gate.start(100, true), UnclearEntryDecision::Started);
        assert!(!gate.observe(1, 120, true, "board-a", 0, 0.99));
        assert!(!gate.observe(1, 130, true, "board-a", 0, 0.99));
        assert!(!gate.observe(2, 140, true, "board-a", 0, 0.99));
        assert!(gate.observe(3, 150, true, "board-a", 0, 0.99));
        assert!(!gate.is_active());
        assert!(gate.is_waiting_for_clear());
    }

    #[test]
    fn unclear_gate_rejects_absence_low_confidence_and_orientation_conflict() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        assert!(!gate.observe(1, 120, false, "board-a", 0, 0.99));
        assert!(!gate.observe(2, 130, true, "board-a", 0, 0.70));
        assert!(!gate.observe(3, 140, true, "board-a", 0, 0.99));
        assert!(!gate.observe(4, 150, true, "board-a", 1, 0.99));
        assert!(!gate.observe(5, 160, true, "board-b", 1, 0.99));
        assert_eq!(gate.candidate_count, 1);
    }

    #[test]
    fn unclear_gate_timeout_enters_cooldown_without_accepting_candidate() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        assert!(!gate.observe(1, 8_100, true, "board-a", 0, 0.99));
        assert!(!gate.is_active());
        assert!(gate.is_waiting_for_clear());
        assert_eq!(gate.timed_out_count(), 1);
        assert_eq!(gate.start(8_200, true), UnclearEntryDecision::Cooldown);
    }

    #[test]
    fn unclear_cooldown_rearms_only_after_three_trusted_frames() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        gate.observe(1, 8_100, true, "candidate", 0, 0.99);
        assert!(!gate.observe_clear_trusted_frame(2, true, "other", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(3, true, "trusted", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(4, true, "trusted", "trusted", 0.99));
        assert!(gate.observe_clear_trusted_frame(5, true, "trusted", "trusted", 0.99));
        assert!(!gate.is_waiting_for_clear());
        assert_eq!(gate.start(8_300, true), UnclearEntryDecision::Started);
    }

    #[test]
    fn unclear_active_gate_consumes_invalid_sequence_without_counting_it() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        assert!(!gate.observe(1, 120, false, "board-a", 0, 0.99));
        assert!(!gate.observe(1, 130, true, "board-a", 0, 0.99));
        assert!(!gate.observe(2, 140, true, "board-a", 0, 0.99));
        assert!(!gate.observe(3, 150, true, "board-a", 0, 0.99));
        assert_eq!(gate.candidate_count, 2);
    }

    #[test]
    fn unclear_cooldown_rejects_duplicate_and_out_of_order_sequences() {
        let mut gate = UnclearActivationGate::default();
        gate.start(100, true);
        assert!(!gate.observe(1, 8_100, true, "candidate", 0, 0.99));
        assert!(gate.is_waiting_for_clear());
        assert!(!gate.observe_clear_trusted_frame(2, true, "trusted", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(2, true, "trusted", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(1, true, "trusted", "trusted", 0.99));
        assert!(!gate.observe_clear_trusted_frame(3, true, "trusted", "trusted", 0.99));
        assert!(gate.observe_clear_trusted_frame(4, true, "trusted", "trusted", 0.99));
    }

    #[test]
    fn diagnostics_counters_saturate_and_reset() {
        let mut diagnostics = LiveDiagnostics::default();
        diagnostics.frame_seen();
        diagnostics.frame_dropped_idle();
        diagnostics.board_presence_changed(true);
        diagnostics.board_presence_changed(false);
        diagnostics.overlay_update(true);
        diagnostics.overlay_update(false);
        diagnostics.unclear_started();
        diagnostics.unclear_timed_out();
        let snapshot = diagnostics.snapshot();
        assert_eq!(snapshot.frames_seen, 1);
        assert_eq!(snapshot.frames_dropped_idle, 1);
        assert_eq!(snapshot.board_presence_acquired, 1);
        assert_eq!(snapshot.board_presence_lost, 1);
        assert_eq!(snapshot.overlay_updates_accepted, 1);
        assert_eq!(snapshot.overlay_updates_rejected, 1);
        assert_eq!(snapshot.unclear_entries, 1);
        assert_eq!(snapshot.unclear_timeouts, 1);
        diagnostics.reset();
        assert_eq!(diagnostics.snapshot(), LiveDiagnosticsSnapshot::default());
    }

    #[test]
    fn board_presence_global_gate_updates_and_expires() {
        reset_board_presence();
        set_board_presence(true, 20_000);
        assert!(board_presence_is_fresh(20_500, BOARD_PRESENCE_MAX_AGE_MS));
        assert!(!board_presence_is_fresh(21_201, BOARD_PRESENCE_MAX_AGE_MS));
        set_board_presence(false, 21_202);
        assert!(!board_presence_is_fresh(21_203, BOARD_PRESENCE_MAX_AGE_MS));
        reset_board_presence();
    }
}

}



#[derive(Default)]
struct LiveBoardObservationGate {
    last_sequence: i64,
    last_timestamp_ns: i64,
    candidate_fen: String,
    candidate_count: u32,
    candidate_timestamp_ns: i64,
}

#[derive(Default)]
struct PieceMotionTrackingState {
    previous_signatures: Vec<f32>,
    previous_occupancy: u64,
    black_orientation: bool,
}

fn piece_motion_tracking_states() -> &'static Mutex<HashMap<i64, PieceMotionTrackingState>> {
    static STATES: OnceLock<Mutex<HashMap<i64, PieceMotionTrackingState>>> = OnceLock::new();
    STATES.get_or_init(|| Mutex::new(HashMap::new()))
}

impl PieceMotionTrackingState {
    fn update(
        &mut self,
        current_signatures: Vec<f32>,
        current_occupancy: u64,
        black_orientation: bool,
    ) -> Vec<MotionTrackCandidate> {
        let tracks = if self.previous_signatures.len() == 64 * VISION_SIG_STRIDE &&
            self.black_orientation == black_orientation {
            estimate_piece_motion_tracks_rust(
                &self.previous_signatures,
                &current_signatures,
                self.previous_occupancy,
                current_occupancy,
                black_orientation,
            )
        } else {
            Vec::new()
        };
        self.previous_signatures = current_signatures;
        self.previous_occupancy = current_occupancy;
        self.black_orientation = black_orientation;
        tracks
    }
}

impl LiveBoardObservationGate {
    fn reset(&mut self) {
        *self = Self::default();
    }

    fn reject_candidate(&mut self) {
        self.candidate_fen.clear();
        self.candidate_count = 0;
        self.candidate_timestamp_ns = 0;
    }

    // 0 = wait for another independent frame, 1 = stable candidate,
    // 2 = observation matches the trusted position, -1 = stale/duplicate,
    // -2 = invalid input.
    fn observe(
        &mut self,
        sequence: i64,
        timestamp_ns: i64,
        current_fen: &str,
        observed_fen: &str,
        required_frames: u32,
    ) -> i32 {
        if sequence <= 0 || timestamp_ns <= 0 || observed_fen.is_empty()
            || !(2..=4).contains(&required_frames) {
            return -2;
        }
        if sequence <= self.last_sequence || timestamp_ns <= self.last_timestamp_ns {
            return -1;
        }

        self.last_sequence = sequence;
        self.last_timestamp_ns = timestamp_ns;

        if observed_fen == current_fen {
            self.candidate_fen.clear();
            self.candidate_count = 0;
            self.candidate_timestamp_ns = 0;
            return 2;
        }

        const MAX_CONFIRMATION_GAP_NS: i64 = 750_000_000;
        let same_recent_candidate = self.candidate_fen == observed_fen
            && self.candidate_timestamp_ns > 0
            && timestamp_ns - self.candidate_timestamp_ns <= MAX_CONFIRMATION_GAP_NS;

        if same_recent_candidate {
            self.candidate_count = self.candidate_count.saturating_add(1);
        } else {
            self.candidate_fen.clear();
            self.candidate_fen.push_str(observed_fen);
            self.candidate_count = 1;
        }
        self.candidate_timestamp_ns = timestamp_ns;

        if self.candidate_count >= required_frames { 1 } else { 0 }
    }
}


#[derive(Default)]
struct UnclearProtectionState {
    active: bool,
    waiting_for_clear: bool,
    started_at_ms: i64,
    last_sequence: i64,
    candidate_board: String,
    candidate_orientation: bool,
    candidate_count: u32,
}

fn unclear_protection_state() -> &'static Mutex<UnclearProtectionState> {
    static STATE: OnceLock<Mutex<UnclearProtectionState>> = OnceLock::new();
    STATE.get_or_init(|| Mutex::new(UnclearProtectionState::default()))
}

impl UnclearProtectionState {
    const WINDOW_MS: i64 = 8_000;

    fn start(&mut self, now_ms: i64) -> i32 {
        if now_ms < 0 { return 0; }
        if self.waiting_for_clear { return 4; }
        if self.active && now_ms.saturating_sub(self.started_at_ms) >= Self::WINDOW_MS {
            self.active = false;
            self.waiting_for_clear = true;
            self.started_at_ms = 0;
            self.candidate_board.clear();
            self.candidate_count = 0;
            return 3;
        }
        if !self.active {
            self.active = true;
            self.started_at_ms = now_ms.max(1);
            self.last_sequence = 0;
            self.candidate_board.clear();
            self.candidate_count = 0;
        }
        1
    }

    fn observe(&mut self, sequence: i64, now_ms: i64, trusted_board: &str,
        observed_board: &str, black_orientation: bool, confidence: f32,
        square_confidences: &[f32]) -> i32 {
        if sequence <= 0 || now_ms < 0 || trusted_board.len() != 64 || observed_board.len() != 64
            || square_confidences.len() != 64 {
            return -1;
        }
        if self.waiting_for_clear {
            if sequence <= self.last_sequence { return -2; }
            self.last_sequence = sequence;
            if observed_board != trusted_board || !confidence.is_finite() || confidence < 0.90 ||
                square_confidences.iter().any(|value| !value.is_finite() || *value < 0.55 || *value > 1.0) ||
                !plausible_position(observed_board.as_bytes()) {
                self.candidate_board.clear();
                self.candidate_count = 0;
                return 4;
            }
            if self.candidate_board == observed_board && self.candidate_orientation == black_orientation {
                self.candidate_count = self.candidate_count.saturating_add(1);
            } else {
                self.candidate_board.clear();
                self.candidate_board.push_str(observed_board);
                self.candidate_orientation = black_orientation;
                self.candidate_count = 1;
            }
            if self.candidate_count >= 3 {
                self.waiting_for_clear = false;
                self.started_at_ms = 0;
                self.candidate_board.clear();
                self.candidate_count = 0;
                return 0;
            }
            return 4;
        }
        if !self.active { return 0; }
        if now_ms.saturating_sub(self.started_at_ms) >= Self::WINDOW_MS {
            self.active = false;
            self.waiting_for_clear = true;
            self.started_at_ms = 0;
            self.candidate_board.clear();
            self.candidate_count = 0;
            return 3;
        }
        if sequence <= self.last_sequence { return -2; }
        self.last_sequence = sequence;
        if !confidence.is_finite() || confidence < 0.90 ||
            square_confidences.iter().any(|value| !value.is_finite() || *value < 0.55 || *value > 1.0) ||
            !plausible_position(observed_board.as_bytes()) {
            self.candidate_board.clear();
            self.candidate_count = 0;
            return 1;
        }
        if self.candidate_board == observed_board && self.candidate_orientation == black_orientation {
            self.candidate_count = self.candidate_count.saturating_add(1);
        } else {
            self.candidate_board.clear();
            self.candidate_board.push_str(observed_board);
            self.candidate_orientation = black_orientation;
            self.candidate_count = 1;
        }
        if self.candidate_count >= 3 {
            // Successful verification is not a timeout cooldown. The caller may
            // immediately reconcile a genuinely changed position, so retaining the
            // pre-verification trusted board here would make every later frame wait
            // forever for the old position to reappear.
            self.active = false;
            self.waiting_for_clear = false;
            self.started_at_ms = 0;
            self.last_sequence = sequence;
            self.candidate_board.clear();
            self.candidate_count = 0;
            return 2;
        }
        1
    }

    fn reset(&mut self) { *self = Self::default(); }
}


#[cfg(test)]
mod unclear_protection_tests {
    use super::*;

    const START_BOARD: &str = "rnbqkbnrpppppppp................................PPPPPPPPRNBQKBNR";

    #[test]
    fn changed_verified_position_rearms_without_waiting_for_old_board() {
        let mut state = UnclearProtectionState::default();
        let mut moved = START_BOARD.as_bytes().to_vec();
        moved[52] = b'.'; // e2
        moved[36] = b'P'; // e4
        let moved = String::from_utf8(moved).unwrap();
        assert_eq!(state.start(100), 1);
        let squares = [0.99f32; 64];
        assert_eq!(state.observe(1, 120, START_BOARD, &moved, false, 0.99, &squares), 1);
        assert_eq!(state.observe(1, 140, START_BOARD, &moved, false, 0.99, &squares), -2);
        assert_eq!(state.observe(2, 160, START_BOARD, &moved, false, 0.99, &squares), 1);
        assert_eq!(state.observe(3, 180, START_BOARD, &moved, false, 0.99, &squares), 2);
        // Successful verification of a changed position must not wait for the old
        // trusted board to reappear after Kotlin commits the newly verified position.
        assert_eq!(state.start(200), 1);
        assert_eq!(state.observe(4, 220, &moved, &moved, false, 0.99, &squares), 1);
    }

    #[test]
    fn eight_second_timeout_waits_for_clear_frame_before_rearming() {
        let mut state = UnclearProtectionState::default();
        assert_eq!(state.start(100), 1);
        assert_eq!(state.start(8_100), 3);
        assert_eq!(state.start(8_200), 4);
        let squares = [0.99f32; 64];
        assert_eq!(state.observe(1, 8_250, START_BOARD, "................................................................", false, 0.99, &squares), 4);
        assert_eq!(state.observe(2, 8_300, START_BOARD, START_BOARD, false, 0.99, &squares), 4);
        assert_eq!(state.observe(3, 8_400, START_BOARD, START_BOARD, false, 0.99, &squares), 4);
        assert_eq!(state.observe(4, 8_500, START_BOARD, START_BOARD, false, 0.99, &squares), 0);
        assert_eq!(state.start(8_600), 1);
    }

    #[test]
    fn low_confidence_or_invalid_board_never_counts_toward_consensus() {
        let mut state = UnclearProtectionState::default();
        assert_eq!(state.start(10), 1);
        let squares = [0.99f32; 64];
        assert_eq!(state.observe(1, 20, START_BOARD, START_BOARD, false, 0.70, &squares), 1);
        assert_eq!(state.observe(2, 30, START_BOARD, "................................................................", false, 0.99, &squares), 1);
        let mut weak_square = squares;
        weak_square[37] = 0.20;
        assert_eq!(state.observe(3, 40, START_BOARD, START_BOARD, false, 0.99, &weak_square), 1);
        assert_eq!(state.observe(4, 50, START_BOARD, START_BOARD, false, 0.99, &squares), 1);
        assert_eq!(state.candidate_count, 1);
    }
}

// A position-changing observation must be independently confirmed on three fresh frames.
fn live_observation_gate() -> &'static Mutex<LiveBoardObservationGate> {
    static GATE: OnceLock<Mutex<LiveBoardObservationGate>> = OnceLock::new();
    GATE.get_or_init(|| Mutex::new(LiveBoardObservationGate::default()))
}

fn live_confirmation_requirements(
    current_board: &[u8],
    observed_board: &[u8],
    square_confidences: &[f32],
    overall_confidence: f32,
    black_orientation: bool,
) -> Option<(u32, f32, u32)> {
    if current_board.len() != 64 || observed_board.len() != 64 || square_confidences.len() != 64 {
        return None;
    }
    let mut changed_squares = 0u32;
    let mut min_changed_confidence = 1.0f32;
    for visual_index in 0..64usize {
        let row = visual_index / 8;
        let col = visual_index % 8;
        let square = if black_orientation { row * 8 + (7 - col) } else { (7 - row) * 8 + col };
        if current_board[square] != observed_board[square] {
            changed_squares += 1;
            let confidence = square_confidences[visual_index];
            let safe = if confidence.is_finite() { confidence.clamp(0.0, 1.0) } else { 0.0 };
            min_changed_confidence = min_changed_confidence.min(safe);
        }
    }
    let safe_overall = if overall_confidence.is_finite() { overall_confidence.clamp(0.0, 1.0) } else { 0.0 };
    if changed_squares == 0 { min_changed_confidence = safe_overall; }
    // Ordinary 2–4-square moves can use two frames only when changed-square and
    // whole-board confidence are both exceptionally high. Ambiguous transitions
    // retain the stricter three-frame requirement.
    // A two-frame fast path can promote a single confident classifier error into a phantom
    // piece. DuckFusion now requires three distinct fresh frames for every changed position.
    let required_frames = 3;
    Some((changed_squares, min_changed_confidence, required_frames))
}

#[cfg(test)]
mod live_confirmation_policy_tests {
    use super::*;

    fn move_fixture() -> (Vec<u8>, Vec<u8>) {
        let mut current = vec![b'.'; 64];
        current[12] = b'P';
        let mut observed = current.clone();
        observed[12] = b'.';
        observed[28] = b'P';
        (current, observed)
    }

    #[test]
    fn clear_ordinary_move_requires_three_fresh_frames() {
        let (current, observed) = move_fixture();
        let confidences = vec![0.98f32; 64];
        let result = live_confirmation_requirements(&current, &observed, &confidences, 0.97, false).unwrap();
        assert_eq!(result.0, 2);
        assert_eq!(result.2, 3);
    }

    #[test]
    fn low_confidence_move_keeps_three_frame_requirement() {
        let (current, observed) = move_fixture();
        let mut confidences = vec![0.98f32; 64];
        // Board-square indices 12 and 28 map to visual-frame indices 52 and 36
        // when White is at the bottom (the orientation used by this fixture).
        confidences[52] = 0.80;
        confidences[36] = 0.80;
        let result = live_confirmation_requirements(&current, &observed, &confidences, 0.97, false).unwrap();
        assert_eq!(result.2, 3);
    }

    #[test]
    fn single_square_or_large_change_keeps_three_frame_requirement() {
        let (current, mut observed) = move_fixture();
        let confidences = vec![0.99f32; 64];
        observed[28] = b'.';
        assert_eq!(live_confirmation_requirements(&current, &observed, &confidences, 0.99, false).unwrap().2, 3);
        observed[12] = b'.';
        for index in [1usize, 2, 3, 4] {
            observed[index] = b'N';
        }
        assert_eq!(live_confirmation_requirements(&current, &observed, &confidences, 0.99, false).unwrap().2, 3);
    }
}


#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeSetBoardPresence(
    _env: JNIEnv<'_>, _class: JClass, present: jboolean, now_elapsed_ms: jlong,
) {
    if live_intelligence::set_board_presence(present == JNI_TRUE, now_elapsed_ms) {
        live_intelligence::record_board_presence(present == JNI_TRUE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeIdleProbeDelayMs(
    _env: JNIEnv<'_>, _class: JClass, now_elapsed_ms: jlong,
    board_present: jboolean, pending_sync: jboolean,
) -> jlong {
    let delay = live_intelligence::idle_probe_delay_ms(
        now_elapsed_ms,
        board_present == JNI_TRUE,
        pending_sync == JNI_TRUE,
    );
    live_intelligence::record_idle_probe(delay > 0);
    delay
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeMarkIdleProbeCompleted(
    _env: JNIEnv<'_>, _class: JClass, now_elapsed_ms: jlong,
) {
    live_intelligence::mark_idle_probe_completed(now_elapsed_ms);
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeResetLiveOperatingState(
    _env: JNIEnv<'_>, _class: JClass, now_elapsed_ms: jlong,
) {
    live_intelligence::reset_live_operating_state(now_elapsed_ms);
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeGetLiveDiagnostics(
    env: JNIEnv<'_>, _class: JClass,
) -> jlongArray {
    let snapshot = live_intelligence::live_diagnostics_snapshot();
    let values = [
        snapshot.frames_seen as jlong,
        snapshot.frames_dropped_idle as jlong,
        snapshot.board_presence_acquired as jlong,
        snapshot.board_presence_lost as jlong,
        snapshot.overlay_updates_accepted as jlong,
        snapshot.overlay_updates_rejected as jlong,
        snapshot.unclear_entries as jlong,
        snapshot.unclear_timeouts as jlong,
    ];
    let output = match env.new_long_array(values.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_long_array_region(&output, 0, &values).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeResetOverlayRevision(
    _env: JNIEnv<'_>, _class: JClass,
) {
    live_intelligence::invalidate_overlay_revision(u64::MAX);
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAcceptOverlayRevision(
    mut env: JNIEnv<'_>, _class: JClass, generation: jlong, frame_sequence: jlong,
    position_key: JString, black_orientation: jboolean,
) -> jboolean {
    if generation <= 0 || frame_sequence <= 0 { return JNI_FALSE; }
    let key: String = match env.get_string(&position_key) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if key.is_empty() { return JNI_FALSE; }
    let accepted = live_intelligence::accept_overlay_revision(
        generation as u64,
        frame_sequence as u64,
        &key,
        black_orientation == JNI_TRUE,
    );
    live_intelligence::record_overlay_update(accepted);
    if accepted { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeStartUnclearProtection(
    _env: JNIEnv<'_>, _class: JClass, now_elapsed_ms: jlong,
) -> jint {
    let board_present = live_intelligence::board_presence_is_fresh(
        now_elapsed_ms, live_intelligence::BOARD_PRESENCE_MAX_AGE_MS
    );
    match live_intelligence::start_unclear_activation_gate(now_elapsed_ms, board_present) {
        live_intelligence::UnclearEntryDecision::RejectedNoBoard
        | live_intelligence::UnclearEntryDecision::InvalidClock => return 0,
        live_intelligence::UnclearEntryDecision::Cooldown => return 4,
        live_intelligence::UnclearEntryDecision::Started => live_intelligence::record_unclear_start(),
        live_intelligence::UnclearEntryDecision::AlreadyActive => {}
    }
    let result = unclear_protection_state().lock().unwrap_or_else(|p| p.into_inner()).start(now_elapsed_ms);
    if result == 3 {
        live_intelligence::unclear_activation_force_timeout();
        live_intelligence::record_unclear_timeout();
    }
    result
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeObserveUnclearProtection(
    mut env: JNIEnv<'_>, _class: JClass, frame_sequence: jlong, now_elapsed_ms: jlong,
    trusted_board: JString, observed_board: JString, black_orientation: jboolean,
    confidence: jfloat, square_confidences: JFloatArray,
) -> jint {
    let trusted: String = match env.get_string(&trusted_board) { Ok(v) => v.into(), Err(_) => return -1 };
    let observed: String = match env.get_string(&observed_board) { Ok(v) => v.into(), Err(_) => return -1 };
    if env.get_array_length(&square_confidences).unwrap_or(-1) != 64 { return -1; }
    let mut squares = [0.0f32; 64];
    if env.get_float_array_region(&square_confidences, 0, &mut squares).is_err() { return -1; }
    let board_present = live_intelligence::board_presence_is_fresh(
        now_elapsed_ms, live_intelligence::BOARD_PRESENCE_MAX_AGE_MS
    );
    let (is_active, waiting_for_clear) = {
        let state = unclear_protection_state().lock().unwrap_or_else(|p| p.into_inner());
        (state.active, state.waiting_for_clear)
    };
    if !board_present {
        return if waiting_for_clear { 4 } else if is_active { 1 } else { 0 };
    }
    let gate_confirmed = live_intelligence::observe_unclear_activation_gate(
        frame_sequence.max(0) as u64,
        now_elapsed_ms,
        true,
        &trusted,
        &observed,
        u8::from(black_orientation == JNI_TRUE),
        confidence,
        waiting_for_clear,
    );
    let result = unclear_protection_state().lock().unwrap_or_else(|p| p.into_inner())
        .observe(frame_sequence, now_elapsed_ms, &trusted, &observed, black_orientation == JNI_TRUE, confidence, &squares);
    if result == 3 {
        live_intelligence::unclear_activation_force_timeout();
        live_intelligence::record_unclear_timeout();
    }
    // The independent gate mirrors the established verifier's three-frame consensus.
    let _ = gate_confirmed;
    result
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeResetUnclearProtection(
    _env: JNIEnv<'_>, _class: JClass,
) {
    unclear_protection_state().lock().unwrap_or_else(|p| p.into_inner()).reset();
    live_intelligence::reset_unclear_activation_gate();
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeConfirmLiveObservation(
    mut env: JNIEnv<'_>,
    _class: JClass,
    frame_sequence: jlong,
    capture_timestamp_ns: jlong,
    current_board: JString,
    observed_board: JString,
    square_confidences: JFloatArray,
    overall_confidence: jfloat,
    black_orientation: jboolean,
) -> jintArray {
    let current: String = match env.get_string(&current_board) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let observed: String = match env.get_string(&observed_board) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    if env.get_array_length(&square_confidences).unwrap_or(-1) != 64 { return std::ptr::null_mut(); }
    let mut confidences = vec![0.0f32; 64];
    if env.get_float_array_region(&square_confidences, 0, &mut confidences).is_err() { return std::ptr::null_mut(); }
    let Some((changed_squares, min_confidence, required_frames)) = live_confirmation_requirements(
        current.as_bytes(), observed.as_bytes(), &confidences, overall_confidence, black_orientation == JNI_TRUE
    ) else { return std::ptr::null_mut(); };
    let mut gate = live_observation_gate().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    let decision = gate.observe(frame_sequence, capture_timestamp_ns, &current, &observed, required_frames);
    let values = [decision, changed_squares as jint, required_frames as jint, min_confidence.to_bits() as jint];
    let output = match env.new_int_array(values.len() as i32) { Ok(array) => array, Err(_) => return std::ptr::null_mut() };
    if env.set_int_array_region(&output, 0, &values).is_err() { return std::ptr::null_mut(); }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeResetLiveObservationGate(
    _env: JNIEnv<'_>,
    _class: JClass,
) {
    let mut gate = live_observation_gate().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    gate.reset();
}


#[derive(Default, Clone, Copy)]
struct NativeEngineRecoveryState {
    failure_count: u32,
    retry_at_ms: i64,
}

fn native_engine_recovery_states() -> &'static Mutex<HashMap<i64, NativeEngineRecoveryState>> {
    static STATES: OnceLock<Mutex<HashMap<i64, NativeEngineRecoveryState>>> = OnceLock::new();
    STATES.get_or_init(|| Mutex::new(HashMap::new()))
}

fn native_engine_retry_delay_ms(failure_count: u32) -> i64 {
    let exponent = failure_count.saturating_sub(1).min(5);
    (1_000i64.saturating_mul(1i64 << exponent)).min(30_000)
}

fn record_native_engine_failure(state: &mut NativeEngineRecoveryState, now_elapsed_ms: i64) -> (u32, i64) {
    state.failure_count = state.failure_count.saturating_add(1).min(6);
    let delay_ms = native_engine_retry_delay_ms(state.failure_count);
    state.retry_at_ms = now_elapsed_ms.saturating_add(delay_ms);
    (state.failure_count, state.retry_at_ms)
}

fn native_engine_selection_key(
    configured_mode: &str,
    engine_version: &str,
    thinking_level: &str,
) -> Option<String> {
    if configured_mode.len() > 16 || engine_version.is_empty() || engine_version.len() > 32 ||
        thinking_level.len() > 16 || !configured_mode.is_ascii() || !engine_version.is_ascii() ||
        !thinking_level.is_ascii() {
        return None;
    }
    let (selected_mode, _, _, _) =
        native_engine_selection_policy(configured_mode, thinking_level, -1);
    let mut key = format!("{selected_mode}:{engine_version}");
    match thinking_level {
        "maximum" => key.push_str(":maximum"),
        "ultra" => key.push_str(":ultra"),
        _ => {}
    }
    Some(key)
}

fn update_native_engine_selection_state(
    states: &mut HashMap<i64, String>,
    session_id: i64,
    configured_mode: &str,
    engine_version: &str,
    thinking_level: &str,
) -> Option<bool> {
    if session_id <= 0 { return None; }
    let key = native_engine_selection_key(configured_mode, engine_version, thinking_level)?;
    let changed = states.get(&session_id).map_or(true, |current| current != &key);
    states.insert(session_id, key);
    Some(changed)
}

fn native_engine_selection_states() -> &'static Mutex<HashMap<i64, String>> {
    static STATES: OnceLock<Mutex<HashMap<i64, String>>> = OnceLock::new();
    STATES.get_or_init(|| Mutex::new(HashMap::new()))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeUpdateEngineSelection(
    mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
    configured_mode: JString<'_>, engine_version: JString<'_>, thinking_level: JString<'_>,
) -> jint {
    if session_id <= 0 { return -1; }
    let configured_mode: String = match env.get_string(&configured_mode) {
        Ok(value) => value.into(),
        Err(_) => return -1,
    };
    let engine_version: String = match env.get_string(&engine_version) {
        Ok(value) => value.into(),
        Err(_) => return -1,
    };
    let thinking_level: String = match env.get_string(&thinking_level) {
        Ok(value) => value.into(),
        Err(_) => return -1,
    };
    let Ok(mut states) = native_engine_selection_states().lock() else { return -1; };
    match update_native_engine_selection_state(
        &mut states, session_id, &configured_mode, &engine_version, &thinking_level
    ) {
        Some(true) => 1,
        Some(false) => 0,
        None => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeClearEngineSelection(
    _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
) -> jboolean {
    if session_id <= 0 { return JNI_FALSE; }
    let Ok(mut states) = native_engine_selection_states().lock() else { return JNI_FALSE; };
    states.remove(&session_id);
    JNI_TRUE
}

fn native_engine_selection_policy(configured_mode:&str,thinking_level:&str,_requested_hash_mb:i32)->(String,bool,String,i32) {
    let mode=if configured_mode=="full" {"full"} else {"lite"};
    let uses_history=thinking_level=="ultra";
    let label=match thinking_level {
        "fast"=>"Fast","balanced"=>"Balanced","maximum"=>"Maximum","ultra"=>"Ultra",_=>"Analysis"
    };
    let ceiling=match thinking_level {
        "maximum"=>Some(878),"ultra"=>Some(1_024),_=>None
    }.unwrap_or(-1);
    (mode.to_owned(),uses_history,label.to_owned(),ceiling)
}

fn native_resource_profile_for_level(
    thinking_level: &str, total_ram_mb: i32, available_ram_mb: i32,
    available_cores: i32, low_memory: bool, power_save: bool, thermal_status: i32
) -> (i32, i32) {
    match thinking_level {
        "fast" => (1, 16),
        "maximum" | "ultra" => {
            let (threads, hash) = compute_native_engine_resource_profile(
                total_ram_mb, available_ram_mb, available_cores,
                low_memory, power_save, thermal_status
            );
            (threads, cap_native_engine_hash_mb(thinking_level, -1, hash))
        }
        _ => (available_cores.clamp(1, 16).min(2), 32),
    }
}

#[cfg(test)]
mod engine_resource_profile_policy_tests {
    use super::*;

    #[test]
    fn fast_and_balanced_preserve_their_fixed_profiles_in_rust() {
        let cores = 8;
        assert_eq!(native_resource_profile_for_level(
            "fast", 8_192, 8_192, cores, false, false, 0
        ), (1, 16));
        assert_eq!(native_resource_profile_for_level(
            "balanced", 8_192, 8_192, cores, false, false, 0
        ), (2, 32));
        assert_eq!(native_resource_profile_for_level(
            "balanced", 8_192, 8_192, 1, false, false, 0
        ), (1, 32));
    }
}

#[cfg(test)]
mod engine_selection_state_tests {
    use super::*;

    #[test]
    fn rust_owns_engine_selection_identity_and_reports_only_real_changes() {
        let mut states = HashMap::new();
        assert_eq!(update_native_engine_selection_state(&mut states, 7, "full", "stable", "balanced"), Some(true));
        assert_eq!(update_native_engine_selection_state(&mut states, 7, "full", "stable", "balanced"), Some(false));
        assert_eq!(update_native_engine_selection_state(&mut states, 7, "full", "pr", "balanced"), Some(true));
        assert_eq!(update_native_engine_selection_state(&mut states, 7, "full", "pr", "ultra"), Some(true));
        assert_eq!(update_native_engine_selection_state(&mut states, 8, "lite", "stable", "balanced"), Some(true));
        assert_eq!(states.get(&7).map(String::as_str), Some("full:pr:ultra"));
        assert_eq!(states.get(&8).map(String::as_str), Some("lite:stable"));
        assert_eq!(update_native_engine_selection_state(&mut states, 0, "full", "stable", "maximum"), None);
    }
}

#[cfg(test)]
mod engine_selection_policy_tests {
    use super::*;
    #[test]
    fn rust_policy_preserves_backend_history_labels_and_hash_caps() {
        assert_eq!(native_engine_selection_policy("full","ultra",-1),
            ("full".to_owned(),true,"Ultra".to_owned(),1_024));
        assert_eq!(native_engine_selection_policy("unexpected","maximum",1024),
            ("lite".to_owned(),false,"Maximum".to_owned(),878));
        assert_eq!(native_engine_selection_policy("lite","maximum",512).3,878);
        assert_eq!(native_engine_selection_policy("full","ultra",512).3,1_024);
        assert_eq!(native_engine_selection_policy("lite","balanced",512).3,-1);
    }
}

fn cap_native_engine_hash_mb(thinking_level: &str, _requested_hash_mb: i32, computed_hash_mb: i32) -> i32 {
    match thinking_level {
        // Stockfish Hash is configured once at the fixed level-specific size.
        // Device pressure must not repeatedly resize this table during analysis.
        "maximum" => 878,
        "ultra" => 1_024,
        _ => computed_hash_mb,
    }
}

fn compute_native_engine_resource_profile(
    total_ram_mb: i32,
    available_ram_mb: i32,
    available_cores: i32,
    low_memory: bool,
    power_save: bool,
    thermal_status: i32,
) -> (i32, i32) {
    let total = total_ram_mb.max(512);
    let available = if available_ram_mb > 0 { available_ram_mb } else { total };
    let cores = available_cores.clamp(1, 16);

    // Preserve headroom for Android capture, Rust vision, and the overlay.
    let mut threads = cores.min(8);
    if low_memory || power_save { threads = threads.min((cores / 2).max(1)); }
    if thermal_status >= 2 { threads = threads.min(((cores * 3) / 4).max(1)); }
    if thermal_status >= 3 { threads = threads.min(3); }
    if thermal_status >= 4 { threads = 1; }

    let mut max_hash_mb = if total <= 4_096 { 512 }
        else if total <= 6_144 { 768 }
        else { 1_024 };
    if low_memory { max_hash_mb = max_hash_mb.min(256); }
    if power_save { max_hash_mb = max_hash_mb.min(512); }
    if thermal_status >= 3 { max_hash_mb = max_hash_mb.min(512); }
    if thermal_status >= 4 { max_hash_mb = max_hash_mb.min(384); }

    let total_reserve_mb = 512.max(total / 4);
    let free_reserve_mb = 384.max(total / 8);
    let physical_ceiling = (total - total_reserve_mb)
        .min(available - free_reserve_mb).max(32).min(max_hash_mb);

    let mut ram_fraction = 0.40f32;
    if low_memory { ram_fraction = ram_fraction.min(0.16); }
    if power_save { ram_fraction = ram_fraction.min(0.28); }
    if thermal_status >= 2 { ram_fraction = ram_fraction.min(0.32); }
    if thermal_status >= 3 { ram_fraction = ram_fraction.min(0.24); }
    if thermal_status >= 4 { ram_fraction = ram_fraction.min(0.16); }
    let target_hash_mb = (total as f32 * ram_fraction) as i32;
    let hash_mb = ((target_hash_mb / 64) * 64).max(32).min(physical_ceiling);
    (threads, hash_mb)
}


#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRecordEngineRecoveryFailure(
    env: JNIEnv<'_>, _class: JClass, session_id: jlong, now_elapsed_ms: jlong,
) -> jlongArray {
    if session_id <= 0 || now_elapsed_ms < 0 { return std::ptr::null_mut(); }
    let (count, retry_at) = {
        let mut states = native_engine_recovery_states().lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        record_native_engine_failure(states.entry(session_id).or_default(), now_elapsed_ms)
    };
    let values = [count as jlong, retry_at as jlong];
    let output = match env.new_long_array(2) { Ok(a) => a, Err(_) => return std::ptr::null_mut() };
    if env.set_long_array_region(&output, 0, &values).is_err() { return std::ptr::null_mut(); }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeGetEngineRecoveryState(
    mut env: JNIEnv<'_>, _class: JClass, session_id: jlong,
) -> jlongArray {
    if session_id <= 0 { return std::ptr::null_mut(); }
    let (failure_count, retry_at_ms) = {
        let states = native_engine_recovery_states().lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        states.get(&session_id)
            .map(|state| (state.failure_count, state.retry_at_ms))
            .unwrap_or((0, 0))
    };
    let values = [failure_count as jlong, retry_at_ms as jlong];
    let output = match env.new_long_array(2) { Ok(array) => array, Err(_) => return std::ptr::null_mut() };
    if env.set_long_array_region(&output, 0, &values).is_err() { return std::ptr::null_mut(); }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeShouldRetryEngine(
    _env: JNIEnv<'_>, _class: JClass, session_id: jlong, now_elapsed_ms: jlong,
) -> jboolean {
    if session_id <= 0 || now_elapsed_ms < 0 { return JNI_FALSE; }
    let states = native_engine_recovery_states().lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    match states.get(&session_id) {
        Some(state) if now_elapsed_ms < state.retry_at_ms => JNI_FALSE,
        _ => JNI_TRUE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRemainingEngineRetryMs(
    _env: JNIEnv<'_>, _class: JClass, session_id: jlong, now_elapsed_ms: jlong,
) -> jlong {
    if session_id <= 0 || now_elapsed_ms < 0 { return 0; }
    let states = native_engine_recovery_states().lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    states.get(&session_id).map(|s| s.retry_at_ms.saturating_sub(now_elapsed_ms).max(0)).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeResetEngineRecovery(
    _env: JNIEnv<'_>, _class: JClass, session_id: jlong,
) {
    if session_id <= 0 { return; }
    native_engine_recovery_states().lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner()).remove(&session_id);
}


#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeReadCoreLogs(
    env: JNIEnv<'_>, _class: JClass, clear: jboolean,
) -> jstring {
    let mut logs = core_log_buffer().lock().unwrap_or_else(|p| p.into_inner());
    let output = logs.iter().cloned().collect::<Vec<_>>().join("\\n");
    if clear == JNI_TRUE { logs.clear(); }
    env.new_string(output).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeBeginEngineRequest(
    mut env:JNIEnv<'_>,_class:JClass,session_id:jlong,fen:JString,minimum_generation:jlong
)->jlong {
    let fen:String=match env.get_string(&fen){Ok(v)=>v.into(),Err(_)=>return 0};
    core_log(&format!("engine.request.begin session={} min_generation={} fen={}", session_id, minimum_generation, fen));
    let generation = live::engine::begin_stockfish_request(session_id,&fen,minimum_generation.max(0) as u64).unwrap_or(0) as jlong;
    core_log(&format!("engine.request.accepted session={} generation={}", session_id, generation));
    generation
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeIsCurrentEngineRequest(
    _env:JNIEnv<'_>,_class:JClass,session_id:jlong,request_generation:jlong
)->jboolean {
    match live::engine::is_current_stockfish_request(session_id,request_generation.max(0) as u64) {
        Some(true)=>JNI_TRUE,
        _=>JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeInvalidateEngineRequest(
    _env:JNIEnv<'_>,_class:JClass,session_id:jlong
)->jlong {
    let generation = live::engine::invalidate_stockfish_request(session_id).unwrap_or(0) as jlong;
    core_log(&format!("engine.request.invalidate session={} generation={}", session_id, generation));
    generation
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeClearEngineRequest(
    _env:JNIEnv<'_>,_class:JClass,session_id:jlong
) {
    live::engine::clear_stockfish_request(session_id);
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeEngineSelectionPolicy(
    mut env:JNIEnv<'_>,_class:JClass,configured_mode:JString,thinking_level:JString,requested_hash:jint
)->jstring {
    let mode:String=match env.get_string(&configured_mode){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let level:String=match env.get_string(&thinking_level){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let (selected,history,label,ceiling)=native_engine_selection_policy(&mode,&level,requested_hash);
    env.new_string(format!("{}\n{}\n{}\n{}",selected,if history {"1"} else {"0"},label,ceiling))
        .map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeComputeEngineResourceProfile(
    mut env: JNIEnv<'_>, _class: JClass, total_ram_mb: jint, available_ram_mb: jint,
    available_cores: jint, low_memory: jboolean, power_save: jboolean, thermal_status: jint,
    thinking_level: JString<'_>, requested_hash_mb: jint,
) -> jintArray {
    let level: String = match env.get_string(&thinking_level) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let (threads, mut hash_mb) = native_resource_profile_for_level(
        &level, total_ram_mb, available_ram_mb, available_cores,
        low_memory == JNI_TRUE, power_save == JNI_TRUE, thermal_status,
    );
    hash_mb = cap_native_engine_hash_mb(&level, requested_hash_mb, hash_mb);
    let values = [threads as jint, hash_mb as jint];
    let output = match env.new_int_array(2) { Ok(a) => a, Err(_) => return std::ptr::null_mut() };
    if env.set_int_array_region(&output, 0, &values).is_err() { return std::ptr::null_mut(); }
    output.into_raw()
}

fn live_transition_has_no_material_gain(current: &[u8], observed: &[u8]) -> bool {
    if current.len() != 64 || observed.len() != 64 { return false; }
    let (mut cw, mut cb, mut ow, mut ob) = (0usize, 0usize, 0usize, 0usize);
    let (mut wk, mut bk) = (0usize, 0usize);
    for i in 0..64 {
        for piece in [current[i], observed[i]] { if piece != b'.' && !b"PNBRQKpnbrqk".contains(&piece) { return false; } }
        if current[i] != b'.' { if current[i].is_ascii_uppercase() { cw += 1; } else { cb += 1; } }
        if observed[i] != b'.' {
            if observed[i].is_ascii_uppercase() { ow += 1; } else { ob += 1; }
            if observed[i] == b'K' { wk += 1; } if observed[i] == b'k' { bk += 1; }
        }
    }
    wk == 1 && bk == 1 && ow <= cw && ob <= cb
}

fn clear_ray(board: &[u8], from: usize, to: usize) -> bool {
    let sf = (from % 8) as i32;
    let sr = (from / 8) as i32;
    let tf = (to % 8) as i32;
    let tr = (to / 8) as i32;
    let df = (tf - sf).signum();
    let dr = (tr - sr).signum();
    let (mut f, mut r) = (sf + df, sr + dr);
    while r != tr || f != tf {
        if board[(r * 8 + f) as usize] != b'.' { return false; }
        f += df;
        r += dr;
    }
    true
}

fn geometry(board: &[u8], piece: u8, from: usize, to: usize) -> bool {
    if board.len() != 64 || from >= 64 || to >= 64 || from == to { return false; }
    let sf = (from % 8) as i32;
    let sr = (from / 8) as i32;
    let tf = (to % 8) as i32;
    let tr = (to / 8) as i32;
    let dx = (tf - sf).abs();
    let dy = (tr - sr).abs();
    let white = piece.is_ascii_uppercase();
    match piece.to_ascii_lowercase() {
        b'p' => {
            if sr == 0 || sr == 7 { return false; }
            let dir = if white { 1 } else { -1 };
            let start = if white { 1 } else { 6 };
            (tr - sr == dir && dx <= 1) ||
                (sr == start && tr - sr == 2 * dir && dx == 0 && clear_ray(board, from, to))
        }
        b'n' => (dx == 1 && dy == 2) || (dx == 2 && dy == 1),
        b'b' => dx == dy && dx > 0 && clear_ray(board, from, to),
        b'r' => ((dx == 0) != (dy == 0)) && clear_ray(board, from, to),
        b'q' => ((dx == dy && dx > 0) || ((dx == 0) != (dy == 0))) && clear_ray(board, from, to),
        b'k' => {
            (dx <= 1 && dy <= 1 && dx + dy > 0) ||
            (white && ((from == 4 && (to == 2 || to == 6 || to == 7)) ||
                       (from == 7 && to == 4))) ||
            (!white && ((from == 60 && (to == 58 || to == 62 || to == 63)) ||
                        (from == 63 && to == 60)))
        }
        _ => false,
    }
}


fn plausible_position(board: &[u8]) -> bool {
    if board.len() != 64 { return false; }
    let (mut wk, mut bk, mut wk_sq, mut bk_sq) = (0usize, 0usize, 0usize, 0usize);
    let (mut wp, mut bp, mut white_total, mut black_total) = (0usize, 0usize, 0usize, 0usize);
    let (mut wn, mut wb, mut wr, mut wq) = (0usize, 0usize, 0usize, 0usize);
    let (mut bn, mut bb, mut br, mut bq) = (0usize, 0usize, 0usize, 0usize);

    for (sq, piece) in board.iter().copied().enumerate() {
        if piece == b'.' { continue; }
        if !b"PNBRQKpnbrqk".contains(&piece) { return false; }
        let white = piece.is_ascii_uppercase();
        if white { white_total += 1; } else { black_total += 1; }
        match piece {
            b'K' => { wk += 1; wk_sq = sq; }
            b'k' => { bk += 1; bk_sq = sq; }
            b'P' => { let rank = sq / 8; if rank == 0 || rank == 7 { return false; } wp += 1; }
            b'p' => { let rank = sq / 8; if rank == 0 || rank == 7 { return false; } bp += 1; }
            b'N' => wn += 1, b'B' => wb += 1, b'R' => wr += 1, b'Q' => wq += 1,
            b'n' => bn += 1, b'b' => bb += 1, b'r' => br += 1, b'q' => bq += 1,
            _ => {}
        }
    }
    if wk != 1 || bk != 1 || wp > 8 || bp > 8 || white_total > 16 || black_total > 16 { return false; }
    let white_promoted = wn.saturating_sub(2) + wb.saturating_sub(2) + wr.saturating_sub(2) + wq.saturating_sub(1);
    let black_promoted = bn.saturating_sub(2) + bb.saturating_sub(2) + br.saturating_sub(2) + bq.saturating_sub(1);
    if wp + white_promoted > 8 || bp + black_promoted > 8 { return false; }
    let rank_dist = (wk_sq / 8).abs_diff(bk_sq / 8);
    let file_dist = (wk_sq % 8).abs_diff(bk_sq % 8);
    rank_dist.max(file_dist) >= 2
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRejectLiveObservationCandidate(
    _env: JNIEnv<'_>, _class: JClass,
) {
    let mut gate = live_observation_gate().lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    gate.reject_candidate();
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeCanAcceptLiveTransition(
    mut env: JNIEnv<'_>, _class: JClass, current_board: JString, observed_board: JString,
) -> jboolean {
    let current: String = match env.get_string(&current_board) { Ok(v) => v.into(), Err(_) => return JNI_FALSE };
    let observed: String = match env.get_string(&observed_board) { Ok(v) => v.into(), Err(_) => return JNI_FALSE };
    if live_transition_has_no_material_gain(current.as_bytes(), observed.as_bytes()) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeIsPlausiblePosition(
    mut env: JNIEnv<'_>,
    _class: JClass,
    board: JString,
) -> jboolean {
    let board: String = match env.get_string(&board) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if plausible_position(board.as_bytes()) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeMatchesMoveGeometry(
    mut env: JNIEnv<'_>,
    _class: JClass,
    board: JString,
    piece: jchar,
    from: jint,
    to: jint,
) -> jboolean {
    let board: String = match env.get_string(&board) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    let bytes = board.as_bytes();
    if bytes.len() != 64 || from < 0 || to < 0 { return JNI_FALSE; }
    if geometry(bytes, piece as u8, from as usize, to as usize) { JNI_TRUE } else { JNI_FALSE }
}


fn attack_map(board: &[u8], by_white: bool) -> u64 {
    if board.len() != 64 { return 0; }
    let mut attacks = 0u64;
    const KNIGHTS: [(i32, i32); 8] = [(-2,-1),(-2,1),(-1,-2),(-1,2),(1,-2),(1,2),(2,-1),(2,1)];
    const KING: [(i32, i32); 8] = [(-1,-1),(-1,0),(-1,1),(0,-1),(0,1),(1,-1),(1,0),(1,1)];
    const RAYS: [(i32, i32); 8] = [(-1,0),(1,0),(0,-1),(0,1),(-1,-1),(-1,1),(1,-1),(1,1)];
    for (sq, piece) in board.iter().copied().enumerate() {
        if piece == b'.' || piece.is_ascii_uppercase() != by_white { continue; }
        let rank = (sq / 8) as i32;
        let file = (sq % 8) as i32;
        match piece.to_ascii_lowercase() {
            b'p' => {
                let dr = if by_white { 1 } else { -1 };
                for df in [-1, 1] {
                    let r = rank + dr; let f = file + df;
                    if (0..8).contains(&r) && (0..8).contains(&f) { attacks |= 1u64 << (r * 8 + f); }
                }
            }
            b'n' | b'k' => {
                let deltas: &[(i32,i32)] = if piece.to_ascii_lowercase() == b'n' { &KNIGHTS } else { &KING };
                for (dr, df) in deltas {
                    let r = rank + dr; let f = file + df;
                    if (0..8).contains(&r) && (0..8).contains(&f) { attacks |= 1u64 << (r * 8 + f); }
                }
            }
            b'b' | b'r' | b'q' => {
                for (idx, (dr, df)) in RAYS.iter().enumerate() {
                    let diagonal = idx >= 4;
                    if piece.to_ascii_lowercase() == b'b' && !diagonal { continue; }
                    if piece.to_ascii_lowercase() == b'r' && diagonal { continue; }
                    let mut r = rank + dr; let mut f = file + df;
                    while (0..8).contains(&r) && (0..8).contains(&f) {
                        let target = (r * 8 + f) as usize;
                        attacks |= 1u64 << target;
                        if board[target] != b'.' { break; }
                        r += dr; f += df;
                    }
                }
            }
            _ => {}
        }
    }
    attacks
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAttackMap(
    mut env: JNIEnv<'_>, _class: JClass, board: JString, by_white: jboolean,
) -> jlong {
    let board: String = match env.get_string(&board) { Ok(value) => value.into(), Err(_) => return 0 };
    attack_map(board.as_bytes(), by_white == JNI_TRUE) as jlong
}


const RECOGNITION_CLASSES: &[u8; 13] = b".PNBRQKpnbrqk";
const START_MATERIAL: [(u8, usize); 5] = [(b'q', 1), (b'r', 2), (b'b', 2), (b'n', 2), (b'p', 8)];

fn class_index(piece: u8) -> Option<usize> {
    RECOGNITION_CLASSES.iter().position(|candidate| *candidate == piece)
}

fn army_counts(board: &[u8; 64], white: bool) -> [usize; 6] {
    let mut counts = [0usize; 6]; // total, pawns, knights, bishops, rooks, queens
    for piece in board.iter().copied() {
        if piece == b'.' || piece.is_ascii_uppercase() != white { continue; }
        counts[0] += 1;
        match piece.to_ascii_lowercase() {
            b'p' => counts[1] += 1,
            b'n' => counts[2] += 1,
            b'b' => counts[3] += 1,
            b'r' => counts[4] += 1,
            b'q' => counts[5] += 1,
            _ => {}
        }
    }
    counts
}

fn army_overflow(c: &[usize; 6]) -> bool {
    let promoted_excess = c[2].saturating_sub(2)
        + c[3].saturating_sub(2)
        + c[4].saturating_sub(2)
        + c[5].saturating_sub(1);
    c[0] > 16 || c[1] > 8 || c[1] + promoted_excess > 8
}

fn material_count(c: &[usize; 6], piece: u8) -> usize {
    match piece {
        b'p' => c[1],
        b'n' => c[2],
        b'b' => c[3],
        b'r' => c[4],
        b'q' => c[5],
        _ => 0,
    }
}

// Port of DuckVisionEngine's material-conservation repair. The prototype-distance matrix
// is square-major and follows RECOGNITION_CLASSES, allowing the Kotlin vision code to keep
// its existing classifier while moving the constrained candidate selection into Rust.
fn repair_material_overflow(board: &[u8], costs: &[f32]) -> Option<[u8; 64]> {
    if board.len() != 64 || costs.len() != 64 * RECOGNITION_CLASSES.len() {
        return None;
    }
    if !board.iter().all(|p| RECOGNITION_CLASSES.contains(p)) {
        return None;
    }

    let mut work = [b'.'; 64];
    work.copy_from_slice(board);

    for _ in 0..6 {
        let white_counts = army_counts(&work, true);
        let black_counts = army_counts(&work, false);
        let white_over = army_overflow(&white_counts);
        let black_over = army_overflow(&black_counts);
        if white_over == black_over {
            break; // Nothing to repair, or both armies are ambiguous.
        }

        let source_white = white_over;
        let source_counts = if source_white { white_counts } else { black_counts };
        let target_counts = if source_white { black_counts } else { white_counts };
        let can_cross = target_counts[0] < 16;

        let mut best_square: Option<usize> = None;
        let mut best_piece = b'.';
        let mut best_score = f32::MAX;

        for square in 0..64 {
            let current = work[square];
            if current == b'.'
                || current.is_ascii_uppercase() != source_white
                || current.to_ascii_lowercase() == b'k'
            {
                continue;
            }
            let current_index = class_index(current)?;
            let current_cost = costs[square * 13 + current_index];
            let back_rank = square / 8 == 0 || square / 8 == 7;

            for (lower, starting_count) in START_MATERIAL.iter().copied() {
                if lower == b'p' && back_rank {
                    continue;
                }

                if can_cross {
                    let candidate = if source_white { lower } else { lower.to_ascii_uppercase() };
                    let missing = material_count(&target_counts, lower) < starting_count;
                    let idx = class_index(candidate)?;
                    let delta = costs[square * 13 + idx] - current_cost;
                    let score = delta + if missing { 0.0 } else { 1000.0 };
                    if score.is_finite() && score < best_score {
                        best_score = score;
                        best_square = Some(square);
                        best_piece = candidate;
                    }
                }

                if source_counts[0] <= 16 && lower != current.to_ascii_lowercase() {
                    let candidate = if source_white { lower.to_ascii_uppercase() } else { lower };
                    let missing = material_count(&source_counts, lower) < starting_count;
                    if missing {
                        let idx = class_index(candidate)?;
                        let delta = costs[square * 13 + idx] - current_cost;
                        if delta.is_finite() && delta < best_score {
                            best_score = delta;
                            best_square = Some(square);
                            best_piece = candidate;
                        }
                    }
                }
            }
        }

        match best_square {
            Some(square) => work[square] = best_piece,
            None => break,
        }
    }

    Some(work)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAnalyzePosition(
    mut env: JNIEnv<'_>,
    _class: JClass,
    board: JString,
) -> jlongArray {
    let board: String = match env.get_string(&board) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let bytes = board.as_bytes();
    if bytes.len() != 64 {
        return std::ptr::null_mut();
    }

    // One JNI crossing now supplies both attack maps and the structural recognition verdict.
    let (white_mask, black_mask) = {
        let mut white = 0u64;
        let mut black = 0u64;
        for (sq, piece) in bytes.iter().copied().enumerate() {
            if piece == b'.' { continue; }
            if piece.is_ascii_uppercase() { white |= 1u64 << sq; } else { black |= 1u64 << sq; }
        }
        (white, black)
    };
    let mut masks = [0u64; 6];
    let (mut wk, mut bk) = (-1i64, -1i64);
    for (sq, piece) in bytes.iter().copied().enumerate() {
        let bit = 1u64 << sq;
        match piece.to_ascii_lowercase() {
            b'p' => masks[0] |= bit, b'n' => masks[1] |= bit, b'b' => masks[2] |= bit,
            b'r' => masks[3] |= bit, b'q' => masks[4] |= bit,
            b'k' => { masks[5] |= bit; if piece == b'K' { wk = sq as i64; } else { bk = sq as i64; } },
            _ => {}
        }
    }
    let values = [
        attack_map(bytes, true) as jlong, attack_map(bytes, false) as jlong,
        if plausible_position(bytes) { 1 } else { 0 },
        white_mask as jlong, black_mask as jlong, (white_mask | black_mask) as jlong,
        masks[0] as jlong, masks[1] as jlong, masks[2] as jlong,
        masks[3] as jlong, masks[4] as jlong, masks[5] as jlong, wk as jlong, bk as jlong,
    ];
    let output = match env.new_long_array(values.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_long_array_region(&output, 0, &values).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRepairMaterialOverflow(
    mut env: JNIEnv<'_>,
    _class: JClass,
    board: JString,
    costs: JFloatArray,
) -> jstring {
    let board: String = match env.get_string(&board) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let expected_len = 64 * RECOGNITION_CLASSES.len();
    if board.as_bytes().len() != 64 || env.get_array_length(&costs).unwrap_or(-1) as usize != expected_len {
        return std::ptr::null_mut();
    }

    let mut raw_costs = vec![0.0f32; expected_len];
    if env.get_float_array_region(&costs, 0, &mut raw_costs).is_err() {
        return std::ptr::null_mut();
    }
    let repaired = match repair_material_overflow(board.as_bytes(), &raw_costs) {
        Some(value) => value,
        None => return std::ptr::null_mut(),
    };
    match std::str::from_utf8(&repaired) {
        Ok(value) => match env.new_string(value) {
            Ok(output) => output.into_raw(),
            Err(_) => std::ptr::null_mut(),
        },
        Err(_) => std::ptr::null_mut(),
    }
}


const LAB_F_LUT_SIZE: usize = 4096;

static SRGB_TO_LINEAR_LUT: OnceLock<[f32; 256]> = OnceLock::new();
static LAB_F_LUT: OnceLock<[f32; LAB_F_LUT_SIZE + 1]> = OnceLock::new();

fn srgb_to_linear(channel: u8) -> f32 {
    // Initialize once, then use the same 256-entry sRGB transfer lookup as Kotlin.
    SRGB_TO_LINEAR_LUT.get_or_init(|| {
        std::array::from_fn(|index| {
            let value = index as f64 / 255.0;
            if value <= 0.04045 { (value / 12.92) as f32 }
            else { (((value + 0.055) / 1.055).powf(2.4)) as f32 }
        })
    })[channel as usize]
}

fn lab_curve(value: f32) -> f32 {
    if value <= 0.0 { return 16.0 / 116.0; }
    if value >= 1.0 { return value.cbrt(); }

    // Match CieLabConverter.F_LUT: floor(value * 4096), then use the cached LUT entry.
    let index = ((value * LAB_F_LUT_SIZE as f32) as usize).min(LAB_F_LUT_SIZE);
    LAB_F_LUT.get_or_init(|| {
        std::array::from_fn(|i| {
            let t = i as f64 / LAB_F_LUT_SIZE as f64;
            if t > 0.008856 { t.cbrt() as f32 }
            else { (7.787 * t + 16.0 / 116.0) as f32 }
        })
    })[index]
}

fn argb_to_lab(argb: i32) -> [f32; 3] {
    let pixel = argb as u32;
    let r = srgb_to_linear(((pixel >> 16) & 0xff) as u8);
    let g = srgb_to_linear(((pixel >> 8) & 0xff) as u8);
    let b = srgb_to_linear((pixel & 0xff) as u8);

    // Match CieLabConverter's D65 sRGB -> XYZ normalization and OpenCV-compatible scaling.
    let x = (0.412453 * r + 0.357580 * g + 0.180423 * b) / 0.950456;
    let y = 0.212671 * r + 0.715160 * g + 0.072169 * b;
    let z = (0.019334 * r + 0.119193 * g + 0.950227 * b) / 1.088754;
    let fx = lab_curve(x);
    let fy = lab_curve(y);
    let fz = lab_curve(z);
    let l_star = if y > 0.008856 { 116.0 * fy - 16.0 } else { 903.3 * y };
    let a_star = 500.0 * (fx - fy);
    let b_star = 200.0 * (fy - fz);
    [
        (l_star * 2.55).clamp(0.0, 255.0),
        (a_star + 128.0).clamp(0.0, 255.0),
        (b_star + 128.0).clamp(0.0, 255.0),
    ]
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRgbToLabBatch(
    env: JNIEnv<'_>,
    _class: JClass,
    pixels: JIntArray,
) -> jfloatArray {
    let count = match env.get_array_length(&pixels) {
        Ok(value) if value > 0 => value as usize,
        _ => return std::ptr::null_mut(),
    };
    let mut raw = vec![0i32; count];
    if env.get_int_array_region(&pixels, 0, &mut raw).is_err() {
        return std::ptr::null_mut();
    }

    let mut labs = vec![0.0f32; count * 3];
    for (index, pixel) in raw.into_iter().enumerate() {
        let lab = argb_to_lab(pixel);
        let offset = index * 3;
        labs[offset] = lab[0];
        labs[offset + 1] = lab[1];
        labs[offset + 2] = lab[2];
    }

    let output = match env.new_float_array(labs.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_float_array_region(&output, 0, &labs).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}



#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRgbToLumaBatch(
    env: JNIEnv<'_>,
    _class: JClass,
    pixels: JIntArray,
) -> jfloatArray {
    let count = match env.get_array_length(&pixels) {
        Ok(value) if value > 0 && value as usize <= 4_000_000 => value as usize,
        _ => return std::ptr::null_mut(),
    };
    let mut raw = vec![0i32; count];
    if env.get_int_array_region(&pixels, 0, &mut raw).is_err() {
        return std::ptr::null_mut();
    }

    let mut luma = vec![0.0f32; count];
    for (index, pixel) in raw.into_iter().enumerate() {
        let red = ((pixel >> 16) & 0xff) as f32;
        let green = ((pixel >> 8) & 0xff) as f32;
        let blue = (pixel & 0xff) as f32;
        luma[index] = (0.299 * red + 0.587 * green + 0.114 * blue) / 255.0;
    }

    let output = match env.new_float_array(luma.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_float_array_region(&output, 0, &luma).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

fn for_each_argb_row(
    bytes: &[u8], width: usize, height: usize, pixel_stride: usize, row_stride: usize,
    mut emit: impl FnMut(usize, &[i32]) -> bool,
) -> bool {
    if width == 0 || height == 0 || width > 4096 || height > 4096 ||
        pixel_stride < 4 || pixel_stride > 64 || row_stride < width * pixel_stride ||
        row_stride > 262_144 || (height - 1) * row_stride + (width - 1) * pixel_stride + 4 > bytes.len() {
        return false;
    }
    let mut row = vec![0i32; width];
    for y in 0..height {
        for (x, out) in row.iter_mut().enumerate() {
            let o = y * row_stride + x * pixel_stride;
            *out = u32::from_be_bytes([bytes[o + 3], bytes[o], bytes[o + 1], bytes[o + 2]]) as i32;
        }
        if !emit(y, &row) { return false; }
    }
    true
}

#[cfg(test)]
fn pack_rgba_to_argb(
    bytes: &[u8], width: usize, height: usize, pixel_stride: usize, row_stride: usize
) -> Option<Vec<i32>> {
    let mut pixels = Vec::new();
    for_each_argb_row(bytes, width, height, pixel_stride, row_stride, |_, row| {
        pixels.extend_from_slice(row);
        true
    }).then_some(pixels)
}

#[cfg(test)]
mod rgba_capture_tests {
    use super::pack_rgba_to_argb;

    #[test]
    fn matches_channel_by_channel_reference_on_padded_frames() {
        let (w, h, ps, rs) = (37usize, 23usize, 4usize, 37 * 4 + 24);
        let bytes: Vec<u8> = (0..rs * h).map(|i| (i * 131 + i / 7) as u8).collect();
        let mut expected = Vec::new();
        for y in 0..h {
            for x in 0..w {
                let o = y * rs + x * ps;
                let c = |k: usize| bytes[o + k] as i32;
                expected.push((c(3) << 24) | (c(0) << 16) | (c(1) << 8) | c(2));
            }
        }
        assert_eq!(pack_rgba_to_argb(&bytes, w, h, ps, rs).unwrap(), expected);
    }

    #[test]
    fn packs_rgba_and_preserves_alpha() {
        let input = [0x11, 0x22, 0x33, 0x44, 0xaa, 0xbb, 0xcc, 0xdd];
        let output = pack_rgba_to_argb(&input, 2, 1, 4, 8).unwrap();
        assert_eq!(output, vec![0x44112233u32 as i32, 0xddaabbccu32 as i32]);
    }

    #[test]
    fn respects_row_and_pixel_stride_padding() {
        let input = [
            1, 2, 3, 4, 99, 99, 5, 6, 7, 8,
            99, 99, 9, 10, 11, 12, 99, 99, 13, 14, 15, 16
        ];
        let output = pack_rgba_to_argb(&input, 2, 2, 6, 12).unwrap();
        assert_eq!(output, vec![
            0x04010203, 0x08050607, 0x0c090a0b, 0x100d0e0f
        ]);
    }

    #[test]
    fn rejects_truncated_or_oversized_frames() {
        assert!(pack_rgba_to_argb(&[1, 2, 3], 1, 1, 4, 4).is_none());
        assert!(pack_rgba_to_argb(&[], 4097, 1, 4, 16_388).is_none());
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativePackArgbInto(
    env: JNIEnv<'_>, _class: JClass<'_>, buffer: jni::objects::JByteBuffer<'_>,
    width: jint, height: jint, pixel_stride: jint, row_stride: jint, output: JIntArray<'_>,
) -> jboolean {
    if width <= 0 || height <= 0 || pixel_stride <= 0 || row_stride <= 0 { return 0; }
    let (width, height) = (width as usize, height as usize);
    if width > 4096 || height > 4096 { return 0; }
    match env.get_array_length(&output) {
        Ok(length) if length as usize == width * height => {}
        _ => return 0,
    }
    let (Ok(address), Ok(capacity)) =
        (env.get_direct_buffer_address(&buffer), env.get_direct_buffer_capacity(&buffer)) else { return 0; };
    if address.is_null() { return 0; }
    // SAFETY: the Java caller keeps the Image (and so this direct buffer) open for the whole call.
    let bytes = unsafe { std::slice::from_raw_parts(address, capacity) };
    for_each_argb_row(bytes, width, height, pixel_stride as usize, row_stride as usize, |y, row| {
        env.set_int_array_region(&output, (y * width) as i32, row).is_ok()
    }) as jboolean
}


fn duck_idler_transition(previous_idle: bool, mode: &str, board_detected: bool) -> Option<[i32; 6]> {
    let idle = match mode {
        "ACTIVE" => false,
        "BOARD_ABSENT_IDLE" | "CHECKMATE_IDLE" => true,
        _ => return None,
    };
    let entering_idle = idle && !previous_idle;
    let checkmate_idle = idle && mode == "CHECKMATE_IDLE" && board_detected;
    Some([
        idle as i32,
        entering_idle as i32,
        checkmate_idle as i32,
        (idle && (entering_idle || !board_detected)) as i32,
        (idle && !checkmate_idle) as i32,
        (!idle) as i32,
    ])
}

#[cfg(test)]
mod duck_idler_transition_policy_tests {
    use super::duck_idler_transition;

    #[test]
    fn entering_checkmate_idle_preserves_board_and_clears_pending_sync() {
        assert_eq!(duck_idler_transition(false, "CHECKMATE_IDLE", true), Some([1, 1, 1, 1, 0, 0]));
    }

    #[test]
    fn repeated_idle_without_board_clears_board_rectangle_without_reentering() {
        assert_eq!(duck_idler_transition(true, "BOARD_ABSENT_IDLE", false), Some([1, 0, 0, 1, 1, 0]));
    }

    #[test]
    fn active_mode_resets_idle_probe_state() {
        assert_eq!(duck_idler_transition(true, "ACTIVE", true), Some([0, 0, 0, 0, 0, 1]));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeDuckIdlerTransition(
    mut env: JNIEnv<'_>, _class: JClass<'_>, previous_idle: jboolean,
    mode: JString<'_>, board_detected: jboolean,
) -> jintArray {
    let mode: String = match env.get_string(&mode) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(decision) = duck_idler_transition(
        previous_idle == JNI_TRUE, &mode, board_detected == JNI_TRUE
    ) else { return std::ptr::null_mut(); };
    let output = match env.new_int_array(decision.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_int_array_region(&output, 0, &decision).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

// --- Rust primary board locator -------------------------------------------------
// Port of BoardDetector.locateBoard: multi-scale checkerboard separation,
// four-edge parity, internal grid harmonics, fine median scoring and full-res snap.
#[derive(Clone, Copy, Debug)]
struct BoardCandidate {
    weighted: f32,
    raw: f32,
    between: f32,
    x: usize,
    y: usize,
    size: usize,
}
#[derive(Clone, Copy)]
struct BoardEval { score: f32, raw: f32, between: f32 }

fn rect_sum(img: &[f32], stride: usize, x1: usize, y1: usize, x2: usize, y2: usize) -> f32 {
    img[y2 * stride + x2] - img[y1 * stride + x2] - img[y2 * stride + x1] + img[y1 * stride + x1]
}
fn median32(values: &[f32; 32]) -> f32 {
    let mut v = *values;
    v.sort_by(f32::total_cmp);
    0.5 * (v[15] + v[16])
}
fn int_clamp(v: i32, lo: i32, hi: i32) -> usize {
    v.clamp(lo, hi) as usize
}
fn resize_nearest(src: &[i32], sw: usize, sh: usize, dw: usize, dh: usize) -> Vec<i32> {
    let xr = sw as f32 / dw as f32;
    let yr = sh as f32 / dh as f32;
    let mut dst = vec![0; dw * dh];
    for y in 0..dh {
        let sy = ((y as f32 * yr) as usize).min(sh - 1);
        for x in 0..dw {
            let sx = ((x as f32 * xr) as usize).min(sw - 1);
            dst[y * dw + x] = src[sy * sw + sx];
        }
    }
    dst
}
fn eval_board_box(
    bx: usize, by: usize, bs: usize, sw: usize, sh: usize, stride: usize,
    ri: &[f32], gi: &[f32], bi: &[f32], gxi: &[f32], gyi: &[f32], use_median: bool,
) -> BoardEval {
    let cell = bs as f32 / 8.0;
    let inset = (cell * 0.14).round().max(1.0) as i32;
    let (mut light_r, mut light_g, mut light_b) = ([0.0f32;32], [0.0f32;32], [0.0f32;32]);
    let (mut dark_r, mut dark_g, mut dark_b) = ([0.0f32;32], [0.0f32;32], [0.0f32;32]);
    let (mut tile_r, mut tile_g, mut tile_b) = ([0.0f32;64], [0.0f32;64], [0.0f32;64]);
    let (mut li, mut di) = (0usize, 0usize);
    for r in 0..8 {
        let y1 = int_clamp((by as f32 + r as f32 * cell + inset as f32).round() as i32, 0, sh as i32 - 1);
        let y2 = int_clamp((by as f32 + (r + 1) as f32 * cell - inset as f32).round() as i32, y1 as i32 + 1, sh as i32);
        for c in 0..8 {
            let x1 = int_clamp((bx as f32 + c as f32 * cell + inset as f32).round() as i32, 0, sw as i32 - 1);
            let x2 = int_clamp((bx as f32 + (c + 1) as f32 * cell - inset as f32).round() as i32, x1 as i32 + 1, sw as i32);
            let area = ((x2 - x1) * (y2 - y1)).max(1) as f32;
            let mr = rect_sum(ri,stride,x1,y1,x2,y2) / area;
            let mg = rect_sum(gi,stride,x1,y1,x2,y2) / area;
            let mb = rect_sum(bi,stride,x1,y1,x2,y2) / area;
            let idx = r * 8 + c;
            tile_r[idx] = mr; tile_g[idx] = mg; tile_b[idx] = mb;
            if ((r + c) & 1) == 0 {
                light_r[li]=mr; light_g[li]=mg; light_b[li]=mb; li+=1;
            } else {
                dark_r[di]=mr; dark_g[di]=mg; dark_b[di]=mb; di+=1;
            }
        }
    }
    let (fc0,fc1,fc2,sc0,sc1,sc2,w_comb) = if use_median {
        let fc0=median32(&light_r); let fc1=median32(&light_g); let fc2=median32(&light_b);
        let sc0=median32(&dark_r); let sc1=median32(&dark_g); let sc2=median32(&dark_b);
        let mut d0=[0.0f32;32]; let mut d1=[0.0f32;32];
        for i in 0..32 {
            d0[i]=((light_r[i]-fc0).powi(2)+(light_g[i]-fc1).powi(2)+(light_b[i]-fc2).powi(2)).sqrt();
            d1[i]=((dark_r[i]-sc0).powi(2)+(dark_g[i]-sc1).powi(2)+(dark_b[i]-sc2).powi(2)).sqrt();
        }
        d0.sort_by(f32::total_cmp); d1.sort_by(f32::total_cmp);
        let med=0.5*(0.5*(d0[15]+d0[16])+0.5*(d1[15]+d1[16]));
        let p75=0.5*(d0[24]+d1[24]);
        (fc0,fc1,fc2,sc0,sc1,sc2,0.6*med+0.4*p75)
    } else {
        let mut sums=[0.0f32;6];
        for i in 0..32 {
            sums[0]+=light_r[i]; sums[1]+=light_g[i]; sums[2]+=light_b[i];
            sums[3]+=dark_r[i]; sums[4]+=dark_g[i]; sums[5]+=dark_b[i];
        }
        let fc0=sums[0]/32.0; let fc1=sums[1]/32.0; let fc2=sums[2]/32.0;
        let sc0=sums[3]/32.0; let sc1=sums[4]/32.0; let sc2=sums[5]/32.0;
        let (mut v0,mut v1)=(0.0f32,0.0f32);
        for i in 0..32 {
            v0+=(light_r[i]-fc0).powi(2)+(light_g[i]-fc1).powi(2)+(light_b[i]-fc2).powi(2);
            v1+=(dark_r[i]-sc0).powi(2)+(dark_g[i]-sc1).powi(2)+(dark_b[i]-sc2).powi(2);
        }
        (fc0,fc1,fc2,sc0,sc1,sc2,0.5*((v0/32.0).sqrt()+(v1/32.0).sqrt()))
    };
    let between=((fc0-sc0).powi(2)+(fc1-sc1).powi(2)+(fc2-sc2).powi(2)).sqrt();
    let (dr0,dg0,db0)=(fc0-sc0,fc1-sc1,fc2-sc2);
    let denom=between*between+1e-5;
    let mut row_parity=[0.0f32;2];
    for (slot,r) in [0usize,7usize].iter().enumerate() {
        let (mut er,mut eg,mut eb,mut or0,mut og,mut ob)=(0.0f32,0.0f32,0.0f32,0.0f32,0.0f32,0.0f32);
        for c in 0..8 {
            let idx=*r*8+c;
            if ((*r+c)&1)==0 { er+=tile_r[idx];eg+=tile_g[idx];eb+=tile_b[idx]; }
            else { or0+=tile_r[idx];og+=tile_g[idx];ob+=tile_b[idx]; }
        }
        row_parity[slot]=(((er-or0)*0.25)*dr0+((eg-og)*0.25)*dg0+((eb-ob)*0.25)*db0)/denom;
    }
    let mut col_parity=[0.0f32;2];
    for (slot,c) in [0usize,7usize].iter().enumerate() {
        let (mut er,mut eg,mut eb,mut or0,mut og,mut ob)=(0.0f32,0.0f32,0.0f32,0.0f32,0.0f32,0.0f32);
        for r in 0..8 {
            let idx=r*8+*c;
            if ((r+*c)&1)==0 { er+=tile_r[idx];eg+=tile_g[idx];eb+=tile_b[idx]; }
            else { or0+=tile_r[idx];og+=tile_g[idx];ob+=tile_b[idx]; }
        }
        col_parity[slot]=(((er-or0)*0.25)*dr0+((eg-og)*0.25)*dg0+((eb-ob)*0.25)*db0)/denom;
    }
    let min_edge=row_parity[0].min(row_parity[1]).min(col_parity[0]).min(col_parity[1]);
    let edge_factor=(min_edge/0.22).clamp(0.04,1.0).powi(2);
    let (yt,yb,xl,xr)=(by.max(0), (by+bs).min(sh), bx.max(0),(bx+bs).min(sw));
    let (mut v_band,mut h_band)=(0.0f32,0.0f32);
    for k in 1..=7 {
        let vx=((bx as f32+k as f32*cell).round() as i32).clamp(1,sw as i32-2) as usize;
        let vy=((by as f32+k as f32*cell).round() as i32).clamp(1,sh as i32-2) as usize;
        v_band+=rect_sum(gxi,stride,vx-1,yt,vx+1,yb)/(((yb-yt)*2).max(1) as f32);
        h_band+=rect_sum(gyi,stride,xl,vy-1,xr,vy+1)/(((xr-xl)*2).max(1) as f32);
    }
    v_band/=7.0; h_band/=7.0;
    let total_gx=rect_sum(gxi,stride,bx,by,bx+bs-1,by+bs)/((bs*(bs-1)).max(1) as f32);
    let total_gy=rect_sum(gyi,stride,bx,by,bx+bs,by+bs-1)/(((bs-1)*bs).max(1) as f32);
    let grid_ratio=(0.5*(v_band/(total_gx+2.0)+h_band/(total_gy+2.0))).clamp(0.5,2.5);
    let raw=(between/(5.0+w_comb))*edge_factor;
    BoardEval{score:raw*grid_ratio,raw,between}
}
fn snap_1d(profile:&[f32], approx_start:usize, approx_size:usize, max_len:usize, inv_scale:f32)->(f32,f32) {
    if profile.is_empty() { return (approx_start as f32,approx_size as f32); }
    let mut smooth=vec![0.0f32;profile.len()];
    for i in 0..profile.len() {
        let prev=if i>0 {profile[i-1]} else {profile[i]};
        let next=if i+1<profile.len() {profile[i+1]} else {profile[i]};
        smooth[i]=0.25*prev+0.5*profile[i]+0.25*next;
    }
    let cell0=approx_size as f32/8.0;
    let rad_pos=10usize.max((inv_scale*3.0).round().max(0.0) as usize);
    let rad_cell=2.0f32.max(inv_scale*0.65);
    let start_min=approx_start.saturating_sub(rad_pos);
    let start_max=(max_len.saturating_sub(80)).min(approx_start.saturating_add(rad_pos));
    let cell_min=16.0f32.max(cell0-rad_cell);
    let cell_max=(max_len as f32/8.0).min(cell0+rad_cell);
    let (mut best_score,mut best_start,mut best_size)=(-1.0f32,approx_start as f32,approx_size as f32);
    let mut cell_size=cell_min;
    while cell_size<=cell_max+0.01 {
        for s in start_min..=start_max {
            if s as f32+8.0*cell_size>max_len as f32+2.0 {break;}
            let first=(s as f32+cell_size).round() as usize;
            let last=(s as f32+7.0*cell_size).round() as usize;
            if first<1 || last>=smooth.len().saturating_sub(1) {continue;}
            let mut peak=0.0f32;
            for k in 1..=7 {let idx=(s as f32+k as f32*cell_size).round() as usize;if idx<smooth.len(){peak+=smooth[idx];}}
            let idx0=s.min(smooth.len()-1);
            let idx8=((s as f32+8.0*cell_size).round() as usize).min(smooth.len()-1);
            let avg=(peak+0.35*(smooth[idx0]+smooth[idx8]))/7.7;
            if avg>best_score {best_score=avg;best_start=s as f32;best_size=cell_size*8.0;}
        }
        cell_size+=0.25;
    }
    (best_start,best_size)
}
fn snap_board_full_res(pixels:&[i32],w:usize,h:usize,left0:usize,top0:usize,size0:usize,inv_scale:f32)->(usize,usize,usize) {
    let margin=12usize.max((size0 as f32*0.05).round().max(0.0) as usize);
    let rx1=left0.saturating_sub(margin); let ry1=top0.saturating_sub(margin);
    let rx2=(left0+size0+margin).min(w); let ry2=(top0+size0+margin).min(h);
    let rw=rx2.saturating_sub(rx1); let rh=ry2.saturating_sub(ry1);
    if rw<80 || rh<80 {return(left0,top0,size0);}
    let mut roi=vec![0.0f32;rw*rh];
    for y in 0..rh {for x in 0..rw {
        let c=pixels[(ry1+y)*w+rx1+x] as u32;
        roi[y*rw+x]=0.299*((c>>16)&255) as f32+0.587*((c>>8)&255) as f32+0.114*(c&255) as f32;
    }}
    let sy1=top0.saturating_sub(ry1); let sy2=(top0+size0).saturating_sub(ry1).min(rh);
    let sx1=left0.saturating_sub(rx1); let sx2=(left0+size0).saturating_sub(rx1).min(rw);
    let mut prof_x=vec![0.0f32;rw]; let mut prof_y=vec![0.0f32;rh];
    if sy2>sy1 && rw>1 {for x in 0..rw-1 {let mut sum=0.0f32;for y in sy1..sy2 {
        let dl=(roi[y*rw+x+1]-roi[y*rw+x]).abs();
        let c1=pixels[(ry1+y)*w+rx1+x] as u32;let c2=pixels[(ry1+y)*w+rx1+x+1] as u32;
        let dc=(((c2>>16)&255) as i32-((c1>>16)&255) as i32).abs().max((((c2>>8)&255) as i32-((c1>>8)&255) as i32).abs()).max(((c2&255) as i32-(c1&255) as i32).abs()) as f32;
        sum+=40.0f32.min(dl.max(0.65*dc));
    }prof_x[x]=sum/(sy2-sy1) as f32;}}
    if sx2>sx1 && rh>1 {for y in 0..rh-1 {let mut sum=0.0f32;for x in sx1..sx2 {
        let dl=(roi[(y+1)*rw+x]-roi[y*rw+x]).abs();
        let c1=pixels[(ry1+y)*w+rx1+x] as u32;let c2=pixels[(ry1+y+1)*w+rx1+x] as u32;
        let dc=(((c2>>16)&255) as i32-((c1>>16)&255) as i32).abs().max((((c2>>8)&255) as i32-((c1>>8)&255) as i32).abs()).max(((c2&255) as i32-(c1&255) as i32).abs()) as f32;
        sum+=40.0f32.min(dl.max(0.65*dc));
    }prof_y[y]=sum/(sx2-sx1) as f32;}}
    let sx=snap_1d(&prof_x,left0-rx1,size0,rw,inv_scale);
    let sy=snap_1d(&prof_y,top0-ry1,size0,rh,inv_scale);
    let final_size=160usize.max((0.5*(sx.1+sy.1)).round().max(0.0) as usize);
    let final_left=((rx1 as f32+sx.0).round().max(0.0) as usize).min(w.saturating_sub(final_size));
    let final_top=((ry1 as f32+sy.0).round().max(0.0) as usize).min(h.saturating_sub(final_size));
    let clamped=final_size.min(w-final_left).min(h-final_top);
    (final_left,final_top,clamped)
}
fn locate_board_rust(pixels:&[i32],orig_w:usize,orig_h:usize)->Option<(usize,usize,usize,f32)> {
    if orig_w<160 || orig_h<160 || orig_w.checked_mul(orig_h)? > pixels.len() || orig_w>8192 || orig_h>8192 {return None;}
    let max_dim=orig_w.max(orig_h);
    let scale=1.0f32.min(224.0/max_dim as f32);
    let (sw,sh,sp)=if scale<1.0 {
        let sw=44usize.max((orig_w as f32*scale).round() as usize);
        let sh=44usize.max((orig_h as f32*scale).round() as usize);
        (sw,sh,resize_nearest(pixels,orig_w,orig_h,sw,sh))
    } else {(orig_w,orig_h,pixels[..orig_w*orig_h].to_vec())};
    let min_side=sw.min(sh); if min_side<44{return None;}
    let stride=sw+1; let total=(sh+1)*stride;
    let (mut ri,mut gi,mut bi,mut gxi,mut gyi)=(vec![0.0f32;total],vec![0.0f32;total],vec![0.0f32;total],vec![0.0f32;total],vec![0.0f32;total]);
    let mut gray=vec![0.0f32;sw*sh];
    for y in 0..sh {
        let (mut rr,mut gr,mut br,mut gxr,mut gyr)=(0.0f32,0.0f32,0.0f32,0.0f32,0.0f32);
        for x in 0..sw {
            let c=sp[y*sw+x] as u32;let r=((c>>16)&255) as f32;let g=((c>>8)&255) as f32;let b=(c&255) as f32;
            let lum=0.299*r+0.587*g+0.114*b;gray[y*sw+x]=lum;
            let gx=if x>0 {let cp=sp[y*sw+x-1] as u32;let dl=(lum-gray[y*sw+x-1]).abs();let dc=(r-((cp>>16)&255) as f32).abs().max((g-((cp>>8)&255) as f32).abs()).max((b-(cp&255) as f32).abs());dl.max(0.65*dc)} else {0.0};
            let gy=if y>0 {let cu=sp[(y-1)*sw+x] as u32;let dl=(lum-gray[(y-1)*sw+x]).abs();let dc=(r-((cu>>16)&255) as f32).abs().max((g-((cu>>8)&255) as f32).abs()).max((b-(cu&255) as f32).abs());dl.max(0.65*dc)} else {0.0};
            rr+=r;gr+=g;br+=b;gxr+=gx;gyr+=gy;
            let idx=(y+1)*stride+x+1;let pidx=y*stride+x+1;
            ri[idx]=ri[pidx]+rr;gi[idx]=gi[pidx]+gr;bi[idx]=bi[pidx]+br;gxi[idx]=gxi[pidx]+gxr;gyi[idx]=gyi[pidx]+gyr;
        }
    }
    let size_step=4usize.max((min_side as f32/40.0).round() as usize);
    let min_cand=44usize.max((min_side as f32*0.35).round() as usize);
    let mut sizes=Vec::new();let mut cur=min_cand;
    while cur<=min_side {sizes.push(cur);cur=cur.saturating_add(size_step);if cur==usize::MAX{break;}}
    if sizes.last().copied()!=Some(min_side){sizes.push(min_side);}
    let mut top=Vec::<BoardCandidate>::new();
    for size in sizes {
        let pos_step=3usize.max((size as f32/14.0).round() as usize);
        let mut best:Option<BoardCandidate>=None;
        let mut y=0usize;
        loop {
            let mut x=0usize;
            loop {
                let e=eval_board_box(x,y,size,sw,sh,stride,&ri,&gi,&bi,&gxi,&gyi,false);
                let weighted=e.score*(size as f32/min_side as f32).powf(1.2);
                if best.map_or(true,|b|weighted>b.weighted){best=Some(BoardCandidate{weighted,raw:e.raw,between:e.between,x,y,size});}
                if x==sw-size{break;}x=(x+pos_step).min(sw-size);
            }
            if y==sh-size{break;}y=(y+pos_step).min(sh-size);
        }
        if let Some(c)=best{top.push(c);}
    }
    if top.is_empty(){return None;}
    top.sort_by(|a,b|b.weighted.total_cmp(&a.weighted));
    let mut best_fine:Option<BoardCandidate>=None;
    for c in top.iter().take(3) {
        let pr=4usize.max((c.size as f32/12.0).round() as usize);
        let sr=4usize.max(size_step*2);
        let s_start=44usize.max(c.size.saturating_sub(sr));
        let s_end=min_side.min(c.size.saturating_add(sr));
        let mut coarse=Vec::<BoardCandidate>::new();let mut cs=s_start;
        while cs<=s_end {
            let y_min=c.y.saturating_sub(pr);let y_max=(sh-cs).min(c.y.saturating_add(pr));
            let x_min=c.x.saturating_sub(pr);let x_max=(sw-cs).min(c.x.saturating_add(pr));
            let mut cy=y_min;
            loop {let mut cx=x_min;loop {
                let e=eval_board_box(cx,cy,cs,sw,sh,stride,&ri,&gi,&bi,&gxi,&gyi,false);
                let ws=e.score*(cs as f32/min_side as f32).sqrt();
                coarse.push(BoardCandidate{weighted:ws,raw:e.raw,between:e.between,x:cx,y:cy,size:cs});
                if cx>=x_max{break;}cx=(cx+2).min(x_max);
            }if cy>=y_max{break;}cy=(cy+2).min(y_max);}
            cs+=2;
        }
        coarse.sort_by(|a,b|b.weighted.total_cmp(&a.weighted));
        for sub in coarse.iter().take(20) {
            let e=eval_board_box(sub.x,sub.y,sub.size,sw,sh,stride,&ri,&gi,&bi,&gxi,&gyi,true);
            let ws=e.score*(sub.size as f32/min_side as f32).sqrt();
            if best_fine.map_or(true,|b|ws>b.weighted){best_fine=Some(BoardCandidate{weighted:ws,raw:e.raw,between:e.between,x:sub.x,y:sub.y,size:sub.size});}
        }
    }
    let fine=best_fine?;
    if fine.raw<1.35 || fine.between<15.0{return None;}
    let mut polished=fine;
    let ps0=44usize.max(fine.size.saturating_sub(2));let ps1=min_side.min(fine.size+2);
    for ps in ps0..=ps1 {
        let py0=fine.y.saturating_sub(2);let py1=(sh-ps).min(fine.y+2);
        let px0=fine.x.saturating_sub(2);let px1=(sw-ps).min(fine.x+2);
        for py in py0..=py1 {for px in px0..=px1 {
            let e=eval_board_box(px,py,ps,sw,sh,stride,&ri,&gi,&bi,&gxi,&gyi,true);
            let ws=e.score*(ps as f32/min_side as f32).sqrt();
            if ws>polished.weighted{polished=BoardCandidate{weighted:ws,raw:e.raw,between:e.between,x:px,y:py,size:ps};}
        }}
    }
    if polished.raw<1.35 || polished.between<15.0{return None;}
    let inv_scale=orig_w as f32/sw as f32;
    let left0=(polished.x as f32*inv_scale).round().max(0.0) as usize;
    let top0=(polished.y as f32*inv_scale).round().max(0.0) as usize;
    let size0=160usize.max((polished.size as f32*inv_scale).round() as usize).min(orig_w-left0).min(orig_h-top0);
    let (left,top,size)=snap_board_full_res(pixels,orig_w,orig_h,left0,top0,size0,inv_scale);
    if size==0{return None;}
    Some((left,top,size,polished.raw))
}

#[derive(Clone, Copy)]
struct TrackedBoardGeometry {
    width: usize,
    height: usize,
    left: usize,
    top: usize,
    size: usize,
    confidence: f32,
}

static TRACKED_BOARD_GEOMETRY: OnceLock<Mutex<Option<TrackedBoardGeometry>>> = OnceLock::new();
static TRACKED_BOARD_CALLS: AtomicU64 = AtomicU64::new(0);
const FULL_BOARD_RELOCALIZE_INTERVAL: u64 = 120;

fn should_force_full_localization(call: u64) -> bool {
    call > 0 && call % FULL_BOARD_RELOCALIZE_INTERVAL == 0
}

/// Shared predictive locator used by both the live scan path and the standalone JNI locator.
/// Every cache hit is validated against the newest frame; failed validation always triggers
/// the full multiscale detector before any geometry is returned.
fn invalidate_tracked_board_rust() {
    if let Some(cache) = TRACKED_BOARD_GEOMETRY.get() {
        // Invalidation is also opportunistic: never make board-state synchronization
        // wait for V-Caching. A retained entry is still checked against the next
        // frame before it can be reused, and periodic full localization remains active.
        if let Ok(mut cached) = cache.try_lock() {
            *cached = None;
        } else {
            vision_performance().board_cache_lock_bypasses.fetch_add(1, Ordering::Relaxed);
        }
    }
}

fn locate_board_tracked_rust(
    pixels: &[i32], width: usize, height: usize
) -> Option<(usize, usize, usize, f32)> {
    let call = TRACKED_BOARD_CALLS.fetch_add(1, Ordering::Relaxed).wrapping_add(1).max(1);
    let force_full = should_force_full_localization(call);
    let cache = TRACKED_BOARD_GEOMETRY.get_or_init(|| Mutex::new(None));
    // V-Caching is strictly opportunistic: never wait for the geometry-cache mutex.
    // A contended or poisoned cache is bypassed and the normal locator runs immediately.
    if let Ok(mut cached) = cache.try_lock() {
        if !force_full {
            if let Some(previous) = *cached {
                if previous.width == width && previous.height == height &&
                    verify_cached_region_rust(
                        pixels, width, height, previous.left, previous.top, previous.size
                    ) {
                        vision_performance().board_track_hits.fetch_add(1, Ordering::Relaxed);
                        return Some((previous.left, previous.top, previous.size, previous.confidence));
                }
            }
        }
        *cached = None;
    } else {
        vision_performance().board_cache_lock_bypasses.fetch_add(1, Ordering::Relaxed);
    }

    vision_performance().board_track_full_searches.fetch_add(1, Ordering::Relaxed);
    let found = locate_board_rust(pixels, width, height);
    // Store only if the cache is immediately available. Never wait after fresh work.
    if let Some((left, top, size, confidence)) = found {
        if let Ok(mut cached) = cache.try_lock() {
            *cached = Some(TrackedBoardGeometry {
                width, height, left, top, size, confidence
            });
        } else {
            vision_performance().board_cache_lock_bypasses.fetch_add(1, Ordering::Relaxed);
        }
    }
    found
}

#[cfg(test)]
mod tracked_board_tests {
    use super::*;

    #[test]
    fn periodic_localization_is_forced_after_tracking_hits() {
        assert!(!should_force_full_localization(119));
        assert!(should_force_full_localization(120));
        assert!(should_force_full_localization(240));
        assert!(!should_force_full_localization(241));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeLocateBoard(
    env: JNIEnv<'_>, _class: JClass, pixels: JIntArray, width: jint, height: jint,
) -> jni::sys::jintArray {
    if width < 160 || height < 160 {return std::ptr::null_mut();}
    let (w,h)=(width as usize,height as usize);
    let expected=match w.checked_mul(h) {Some(n) if n<=32_000_000=>n,_=>return std::ptr::null_mut()};
    if (env.get_array_length(&pixels).unwrap_or(-1) as usize) < expected {return std::ptr::null_mut();}
    // Keep the retained native frame buffer bounded; larger one-off captures use a temporary.
    const MAX_REUSED_LOCATOR_BYTES: usize = 8 * 1024 * 1024;
    static FRAME_BUFFER: OnceLock<Mutex<Vec<i32>>> = OnceLock::new();
    let frame_lock = FRAME_BUFFER.get_or_init(|| Mutex::new(Vec::new()));
    let result = if expected.saturating_mul(std::mem::size_of::<i32>()) <= MAX_REUSED_LOCATOR_BYTES {
        if let Ok(mut raw) = frame_lock.try_lock() {
            raw.resize(expected, 0);
            if env.get_int_array_region(&pixels, 0, &mut raw[..expected]).is_err() {
                return std::ptr::null_mut();
            }
            locate_board_tracked_rust(&raw[..expected], w, h)
        } else {
            // Bypass the reusable frame buffer immediately when it is busy.
            vision_performance().frame_buffer_lock_bypasses.fetch_add(1, Ordering::Relaxed);
            let mut raw = vec![0i32; expected];
            if env.get_int_array_region(&pixels, 0, &mut raw).is_err() {
                return std::ptr::null_mut();
            }
            locate_board_tracked_rust(&raw, w, h)
        }
    } else {
        let mut raw = vec![0i32; expected];
        if env.get_int_array_region(&pixels, 0, &mut raw).is_err() {
            return std::ptr::null_mut();
        }
        locate_board_tracked_rust(&raw, w, h)
    };
    let values:Vec<jint>=match result {
        Some((x,y,size,confidence))=>vec![x as jint,y as jint,size as jint,confidence.to_bits() as i32],
        None=>Vec::new(),
    };
    let output=match env.new_int_array(values.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_int_array_region(&output,0,&values).is_err(){return std::ptr::null_mut();}
    output.into_raw()
}


const TILE_OFFSETS_RUST: [f32; 6] = [0.18,0.31,0.44,0.56,0.69,0.82];
const STRIP_NEAR_RUST: [f32; 2] = [0.09,0.17];
const STRIP_FAR_RUST: [f32; 2] = [0.83,0.91];
const STRIP_CROSS_RUST: [f32; 4] = [0.24,0.41,0.59,0.76];

fn median_slice_rust(values:&mut [f32])->f32 {
    values.sort_by(f32::total_cmp);
    let mid=values.len()/2;
    if values.len()%2==0 {0.5*(values[mid-1]+values[mid])} else {values[mid]}
}
fn sample_rgb_offsets(
    pixels:&[i32],w:usize,h:usize,left:usize,top:usize,cell:f32,row:usize,col:usize,
    ys:&[f32],xs:&[f32]
)->[f32;3] {
    let mut sum=[0.0f32;3];
    for oy in ys { for ox in xs {
        let py=((top as f32+row as f32*cell+oy*cell) as usize).min(h-1);
        let px=((left as f32+col as f32*cell+ox*cell) as usize).min(w-1);
        let p=pixels[py*w+px] as u32;
        sum[0]+=((p>>16)&255) as f32;sum[1]+=((p>>8)&255) as f32;sum[2]+=(p&255) as f32;
    }}
    let scale=1.0/(ys.len()*xs.len()) as f32;
    [sum[0]*scale,sum[1]*scale,sum[2]*scale]
}
fn edge_parity_rust(
    rr:&[f32;64],gg:&[f32;64],bb:&[f32;64],r0:f32,g0:f32,b0:f32,denom:f32,
    row:Option<usize>,col:Option<usize>
)->f32 {
    let (mut er,mut eg,mut eb,mut or0,mut og,mut ob)=(0.0f32,0.0f32,0.0f32,0.0f32,0.0f32,0.0f32);
    for i in 0..8 {
        let idx=if let Some(r)=row {r*8+i} else {i*8+col.unwrap_or(0)};
        let r=idx/8;let c=idx%8;
        if ((r+c)&1)==0 {er+=rr[idx];eg+=gg[idx];eb+=bb[idx];}
        else {or0+=rr[idx];og+=gg[idx];ob+=bb[idx];}
    }
    (((er-or0)*0.25)*r0+((eg-og)*0.25)*g0+((eb-ob)*0.25)*b0)/denom
}
fn strip_parity_rust(
    pixels:&[i32],w:usize,h:usize,left:usize,top:usize,cell:f32,
    horizontal:bool,offsets:&[f32],r0:f32,g0:f32,b0:f32,denom:f32
)->f32 {
    let mut even=[0.0f32;3];let mut odd=[0.0f32;3];
    for r in 0..8 {for c in 0..8 {
        let v=if horizontal {
            sample_rgb_offsets(pixels,w,h,left,top,cell,r,c,offsets,&STRIP_CROSS_RUST)
        } else {
            sample_rgb_offsets(pixels,w,h,left,top,cell,r,c,&STRIP_CROSS_RUST,offsets)
        };
        let target=if ((r+c)&1)==0 {&mut even} else {&mut odd};
        for k in 0..3 {target[k]+=v[k];}
    }}
    let dr=(even[0]-odd[0])/32.0;let dg=(even[1]-odd[1])/32.0;let db=(even[2]-odd[2])/32.0;
    (dr*r0+dg*g0+db*b0)/denom
}
fn verify_cached_region_rust(pixels:&[i32],w:usize,h:usize,left:usize,top:usize,size:usize)->bool {
    if w<160 || h<160 || w.checked_mul(h).map_or(true,|n|n>pixels.len()) ||
       size<120 || left.checked_add(size).map_or(true,|v|v>w) || top.checked_add(size).map_or(true,|v|v>h) {return false;}
    let cell=size as f32/8.0;
    let mut tr=[0.0f32;64];let mut tg=[0.0f32;64];let mut tb=[0.0f32;64];
    let (mut lr,mut lg,mut lb,mut dr,mut dg,mut db)=([0.0f32;32],[0.0f32;32],[0.0f32;32],[0.0f32;32],[0.0f32;32],[0.0f32;32]);
    let(mut li,mut di)=(0usize,0usize);
    for r in 0..8 {for c in 0..8 {
        let v=sample_rgb_offsets(pixels,w,h,left,top,cell,r,c,&TILE_OFFSETS_RUST,&TILE_OFFSETS_RUST);
        let idx=r*8+c;tr[idx]=v[0];tg[idx]=v[1];tb[idx]=v[2];
        if ((r+c)&1)==0 {lr[li]=v[0];lg[li]=v[1];lb[li]=v[2];li+=1;}
        else {dr[di]=v[0];dg[di]=v[1];db[di]=v[2];di+=1;}
    }}
    let fc0=median32(&lr);let fc1=median32(&lg);let fc2=median32(&lb);
    let sc0=median32(&dr);let sc1=median32(&dg);let sc2=median32(&db);
    let (r0,g0,b0)=(fc0-sc0,fc1-sc1,fc2-sc2);
    let between=(r0*r0+g0*g0+b0*b0).sqrt();
    if between<14.0{return false;}
    let mut d0=[0.0f32;32];let mut d1=[0.0f32;32];
    for i in 0..32 {
        d0[i]=((lr[i]-fc0).powi(2)+(lg[i]-fc1).powi(2)+(lb[i]-fc2).powi(2)).sqrt();
        d1[i]=((dr[i]-sc0).powi(2)+(dg[i]-sc1).powi(2)+(db[i]-sc2).powi(2)).sqrt();
    }
    d0.sort_by(f32::total_cmp);d1.sort_by(f32::total_cmp);
    let med=0.5*(0.5*(d0[15]+d0[16])+0.5*(d1[15]+d1[16]));
    let p75=0.5*(d0[24]+d1[24]);
    let w_comb=0.6*med+0.4*p75;
    let denom=between*between+1e-5;

    // Piece-resistant background samples: near strip plus the two central side strips.
    let near=[0.09f32,0.17f32];let side_y=[0.32f32,0.50f32];let side_x=[0.09f32,0.91f32];
    let mut br=[0.0f32;64];let mut bg=[0.0f32;64];let mut bb=[0.0f32;64];
    for r in 0..8 {for c in 0..8 {
        let a=sample_rgb_offsets(pixels,w,h,left,top,cell,r,c,&near,&STRIP_CROSS_RUST);
        let b=sample_rgb_offsets(pixels,w,h,left,top,cell,r,c,&side_y,&side_x);
        let idx=r*8+c;
        br[idx]=(a[0]*8.0+b[0]*4.0)/12.0;
        bg[idx]=(a[1]*8.0+b[1]*4.0)/12.0;
        bb[idx]=(a[2]*8.0+b[2]*4.0)/12.0;
    }}
    let edge0=edge_parity_rust(&tr,&tg,&tb,r0,g0,b0,denom,Some(0),None)
        .max(edge_parity_rust(&br,&bg,&bb,r0,g0,b0,denom,Some(0),None));
    let edge7=edge_parity_rust(&tr,&tg,&tb,r0,g0,b0,denom,Some(7),None)
        .max(edge_parity_rust(&br,&bg,&bb,r0,g0,b0,denom,Some(7),None));
    let col0=edge_parity_rust(&tr,&tg,&tb,r0,g0,b0,denom,None,Some(0))
        .max(edge_parity_rust(&br,&bg,&bb,r0,g0,b0,denom,None,Some(0)));
    let col7=edge_parity_rust(&tr,&tg,&tb,r0,g0,b0,denom,None,Some(7))
        .max(edge_parity_rust(&br,&bg,&bb,r0,g0,b0,denom,None,Some(7)));
    let min_edge=edge0.min(edge7).min(col0).min(col7);
    if min_edge<0.22{return false;}
    let edge_factor=(min_edge/0.22).clamp(0.04,1.0).powi(2);
    let raw=(between/(5.0+w_comb))*edge_factor;
    if raw<1.18{return false;}
    let top_strip=strip_parity_rust(pixels,w,h,left,top,cell,true,&STRIP_NEAR_RUST,r0,g0,b0,denom);
    let bottom_strip=strip_parity_rust(pixels,w,h,left,top,cell,true,&STRIP_FAR_RUST,r0,g0,b0,denom);
    let left_strip=strip_parity_rust(pixels,w,h,left,top,cell,false,&STRIP_NEAR_RUST,r0,g0,b0,denom);
    let right_strip=strip_parity_rust(pixels,w,h,left,top,cell,false,&STRIP_FAR_RUST,r0,g0,b0,denom);
    top_strip.min(bottom_strip).min(left_strip).min(right_strip)>=0.22
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeVerifyCachedRegion(
    env:JNIEnv<'_>,_class:JClass,pixels:JIntArray,width:jint,height:jint,left:jint,top:jint,size:jint
)->jboolean {
    if width<160 || height<160 || left<0 || top<0 || size<120{return JNI_FALSE;}
    let(w,h)=(width as usize,height as usize);
    let count=match w.checked_mul(h){Some(n) if n<=32_000_000=>n,_=>return JNI_FALSE};
    if (env.get_array_length(&pixels).unwrap_or(-1) as usize)<count{return JNI_FALSE;}
    let(x,y,s)=(left as usize,top as usize,size as usize);
    if x.checked_add(s).map_or(true,|v|v>w) || y.checked_add(s).map_or(true,|v|v>h){return JNI_FALSE;}
    let mut raw=vec![0i32;count];
    if env.get_int_array_region(&pixels,0,&mut raw).is_err(){return JNI_FALSE;}
    if verify_cached_region_rust(&raw,w,h,x,y,s){JNI_TRUE}else{JNI_FALSE}
}


fn apply_for_legal_check(board:&[u8;64],from:usize,to:usize,promotion:u8,ep_square:i32,white:bool)->[u8;64] {
    let mut next=*board;
    let moving=next[from];
    let captured=next[to];
    if moving.to_ascii_lowercase()==b'p' && to as i32==ep_square && captured==b'.' {
        let cap=if white {to as i32-8} else {to as i32+8};
        if (0..64).contains(&cap){next[cap as usize]=b'.';}
    }
    if moving==b'K' && from==4 {
        if to==6 {next[7]=b'.';next[5]=b'R';}
        else if to==2 {next[0]=b'.';next[3]=b'R';}
    } else if moving==b'k' && from==60 {
        if to==62 {next[63]=b'.';next[61]=b'r';}
        else if to==58 {next[56]=b'.';next[59]=b'r';}
    }
    next[from]=b'.';
    next[to]=if promotion!=0 {
        if white {promotion.to_ascii_uppercase()} else {promotion.to_ascii_lowercase()}
    } else {moving};
    next
}
fn in_check_board(board:&[u8;64],white:bool)->bool {
    let king=if white {b'K'} else {b'k'};
    let Some(sq)=board.iter().position(|p|*p==king) else {return true;};
    (attack_map(board,!white)&(1u64<<sq))!=0
}
fn push_promotions(out:&mut Vec<(usize,usize,u8)>,from:usize,to:usize) {
    for p in [b'q',b'r',b'b',b'n'] {out.push((from,to,p));}
}
fn legal_moves(board:&[u8],white:bool,castling:i32,ep_square:i32)->Vec<(usize,usize,u8)> {
    if board.len()!=64 || !board.iter().all(|p|b".PNBRQKpnbrqk".contains(p)){return Vec::new();}
    let mut raw=[b'.';64];raw.copy_from_slice(board);
    let mut pseudo=Vec::<(usize,usize,u8)>::with_capacity(64);
    const KNIGHTS:[(i32,i32);8]=[(-2,-1),(-2,1),(-1,-2),(-1,2),(1,-2),(1,2),(2,-1),(2,1)];
    const ORTHO:[(i32,i32);4]=[(-1,0),(1,0),(0,-1),(0,1)];
    const DIAG:[(i32,i32);4]=[(-1,-1),(-1,1),(1,-1),(1,1)];
    for from in 0..64 {
        let piece=raw[from];
        if piece==b'.' || piece.is_ascii_uppercase()!=white {continue;}
        let r=(from/8) as i32;let f=(from%8) as i32;
        match piece.to_ascii_lowercase() {
            b'p'=>{
                let dir=if white {1} else {-1};let start=if white {1} else {6};let promo=if white {7} else {0};
                let r1=r+dir;
                if (0..8).contains(&r1) {
                    let one=(r1*8+f) as usize;
                    if raw[one]==b'.' {
                        if r1==promo {push_promotions(&mut pseudo,from,one);}
                        else {
                            pseudo.push((from,one,0));
                            if r==start {
                                let two=((r+2*dir)*8+f) as usize;
                                if raw[two]==b'.' {pseudo.push((from,two,0));}
                            }
                        }
                    }
                    for df in [-1,1] {
                        let nf=f+df;if !(0..8).contains(&nf){continue;}
                        let to=(r1*8+nf) as usize;let target=raw[to];
                        if target!=b'.' && target.is_ascii_uppercase()!=white {
                            if r1==promo {push_promotions(&mut pseudo,from,to);} else {pseudo.push((from,to,0));}
                        } else if to as i32==ep_square {pseudo.push((from,to,0));}
                    }
                }
            }
            b'n'=>for (dr,df) in KNIGHTS {
                let nr=r+dr;let nf=f+df;
                if (0..8).contains(&nr)&&(0..8).contains(&nf) {
                    let to=(nr*8+nf) as usize;let target=raw[to];
                    if target==b'.'||target.is_ascii_uppercase()!=white {pseudo.push((from,to,0));}
                }
            },
            b'b'|b'r'|b'q'=>{
                let mut dirs=Vec::with_capacity(8);
                if piece.to_ascii_lowercase()!=b'r'{dirs.extend_from_slice(&DIAG);}
                if piece.to_ascii_lowercase()!=b'b'{dirs.extend_from_slice(&ORTHO);}
                for (dr,df) in dirs {
                    let(mut nr,mut nf)=(r+dr,f+df);
                    while (0..8).contains(&nr)&&(0..8).contains(&nf) {
                        let to=(nr*8+nf) as usize;let target=raw[to];
                        if target==b'.' {pseudo.push((from,to,0));}
                        else {if target.is_ascii_uppercase()!=white {pseudo.push((from,to,0));}break;}
                        nr+=dr;nf+=df;
                    }
                }
            }
            b'k'=>{
                for dr in -1..=1 {for df in -1..=1 {
                    if dr==0&&df==0{continue;}
                    let nr=r+dr;let nf=f+df;
                    if (0..8).contains(&nr)&&(0..8).contains(&nf) {
                        let to=(nr*8+nf) as usize;let target=raw[to];
                        if target==b'.'||target.is_ascii_uppercase()!=white {pseudo.push((from,to,0));}
                    }
                }}
                let enemy_attacks=attack_map(&raw,!white);
                if white && from==4 {
                    if castling&1!=0 && raw[5]==b'.'&&raw[6]==b'.'&&raw[7]==b'R'
                        && (enemy_attacks&(1u64<<4))==0&&(enemy_attacks&(1u64<<5))==0&&(enemy_attacks&(1u64<<6))==0 {
                        pseudo.push((4,6,0));
                    }
                    if castling&2!=0 && raw[3]==b'.'&&raw[2]==b'.'&&raw[1]==b'.'&&raw[0]==b'R'
                        && (enemy_attacks&(1u64<<4))==0&&(enemy_attacks&(1u64<<3))==0&&(enemy_attacks&(1u64<<2))==0 {
                        pseudo.push((4,2,0));
                    }
                } else if !white && from==60 {
                    if castling&4!=0 && raw[61]==b'.'&&raw[62]==b'.'&&raw[63]==b'r'
                        && (enemy_attacks&(1u64<<60))==0&&(enemy_attacks&(1u64<<61))==0&&(enemy_attacks&(1u64<<62))==0 {
                        pseudo.push((60,62,0));
                    }
                    if castling&8!=0 && raw[59]==b'.'&&raw[58]==b'.'&&raw[57]==b'.'&&raw[56]==b'r'
                        && (enemy_attacks&(1u64<<60))==0&&(enemy_attacks&(1u64<<59))==0&&(enemy_attacks&(1u64<<58))==0 {
                        pseudo.push((60,58,0));
                    }
                }
            }
            _=>{}
        }
    }
    pseudo.into_iter().filter(|(from,to,promo)|{
        let next=apply_for_legal_check(&raw,*from,*to,*promo,ep_square,white);
        !in_check_board(&next,white)
    }).collect()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeLegalMoves(
    mut env:JNIEnv<'_>,_class:JClass,board:JString,white:jboolean,castling:jint,ep_square:jint
)->jni::sys::jintArray {
    let board:String=match env.get_string(&board){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let result=legal_moves(board.as_bytes(),white==JNI_TRUE,castling,ep_square);
    let mut values=Vec::<jint>::with_capacity(result.len()*3);
    for (from,to,promotion) in result {values.push(from as jint);values.push(to as jint);values.push(promotion as jint);}
    let out=match env.new_int_array(values.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_int_array_region(&out,0,&values).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}


fn center_modal_occluded_rust(pixels:&[i32],w:usize,h:usize,left:usize,top:usize,size:usize)->bool {
    if w<160 || h<160 || w.checked_mul(h).map_or(true,|n|n>pixels.len()) ||
       size<120 || left.checked_add(size).map_or(true,|v|v>w) || top.checked_add(size).map_or(true,|v|v>h) {return false;}
    let cell=size as f32/8.0;
    let(mut tr,mut tg,mut tb)=([0.0f32;64],[0.0f32;64],[0.0f32;64]);
    for r in 0..8 {for c in 0..8 {
        let v=sample_rgb_offsets(pixels,w,h,left,top,cell,r,c,&TILE_OFFSETS_RUST,&TILE_OFFSETS_RUST);
        let idx=r*8+c;tr[idx]=v[0];tg[idx]=v[1];tb[idx]=v[2];
    }}
    let(mut oe_r,mut oe_g,mut oe_b,mut oo_r,mut oo_g,mut oo_b)=([0.0f32;14],[0.0f32;14],[0.0f32;14],[0.0f32;14],[0.0f32;14],[0.0f32;14]);
    let(mut ie_r,mut ie_g,mut ie_b,mut io_r,mut io_g,mut io_b)=([0.0f32;8],[0.0f32;8],[0.0f32;8],[0.0f32;8],[0.0f32;8],[0.0f32;8]);
    let(mut oe,mut oo,mut ie,mut io)=(0usize,0usize,0usize,0usize);
    for r in 0..8 {for c in 0..8 {
        let idx=r*8+c;let even=((r+c)&1)==0;
        if r==0||r==7||c==0||c==7 {
            if even {oe_r[oe]=tr[idx];oe_g[oe]=tg[idx];oe_b[oe]=tb[idx];oe+=1;}
            else {oo_r[oo]=tr[idx];oo_g[oo]=tg[idx];oo_b[oo]=tb[idx];oo+=1;}
        } else if (2..=5).contains(&r)&&(2..=5).contains(&c) {
            if even {ie_r[ie]=tr[idx];ie_g[ie]=tg[idx];ie_b[ie]=tb[idx];ie+=1;}
            else {io_r[io]=tr[idx];io_g[io]=tg[idx];io_b[io]=tb[idx];io+=1;}
        }
    }}
    let (oer,oeg,oeb)=(median_slice_rust(&mut oe_r[..oe]),median_slice_rust(&mut oe_g[..oe]),median_slice_rust(&mut oe_b[..oe]));
    let (oor,oog,oob)=(median_slice_rust(&mut oo_r[..oo]),median_slice_rust(&mut oo_g[..oo]),median_slice_rust(&mut oo_b[..oo]));
    let (dr0,dg0,db0)=(oer-oor,oeg-oog,oeb-oob);
    let outer_between=(dr0*dr0+dg0*dg0+db0*db0).sqrt();
    if outer_between<14.0{return false;}
    let denom=outer_between*outer_between+1e-5;
    let pair_parity=|idx_a:usize,idx_b:usize,a_even:bool|->f32 {
        let(even_idx,odd_idx)=if a_even {(idx_a,idx_b)} else {(idx_b,idx_a)};
        let dr=tr[even_idx]-tr[odd_idx];let dg=tg[even_idx]-tg[odd_idx];let db=tb[even_idx]-tb[odd_idx];
        (dr*dr0+dg*dg0+db*db0)/denom
    };
    let(mut outer_hits,mut outer_pairs)=(0usize,0usize);
    for c in 0..7 {
        if pair_parity(c,c+1,(c&1)==0)>=0.22{outer_hits+=1;}
        if pair_parity(56+c,56+c+1,((7+c)&1)==0)>=0.22{outer_hits+=1;}
        outer_pairs+=2;
    }
    for r in 0..7 {
        if pair_parity(r*8,(r+1)*8,(r&1)==0)>=0.22{outer_hits+=1;}
        if pair_parity(r*8+7,(r+1)*8+7,((r+7)&1)==0)>=0.22{outer_hits+=1;}
        outer_pairs+=2;
    }
    if outer_hits < (outer_pairs as f32*0.46) as usize{return false;}
    let (ier,ieg,ieb)=(median_slice_rust(&mut ie_r[..ie]),median_slice_rust(&mut ie_g[..ie]),median_slice_rust(&mut ie_b[..ie]));
    let (ior,iog,iob)=(median_slice_rust(&mut io_r[..io]),median_slice_rust(&mut io_g[..io]),median_slice_rust(&mut io_b[..io]));
    let inner_ratio=((ier-ior)*dr0+(ieg-iog)*dg0+(ieb-iob)*db0)/denom;
    let(mut inner_hits,mut inner_pairs)=(0usize,0usize);
    for r in 2..=5 {for c in 2..=4 {
        if pair_parity(r*8+c,r*8+c+1,((r+c)&1)==0)>=0.25{inner_hits+=1;}
        inner_pairs+=1;
    }}
    for r in 2..=4 {for c in 2..=5 {
        if pair_parity(r*8+c,(r+1)*8+c,((r+c)&1)==0)>=0.25{inner_hits+=1;}
        inner_pairs+=1;
    }}
    let inner_fraction=inner_hits as f32/inner_pairs.max(1) as f32;
    inner_ratio<0.24 && inner_fraction<0.30
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeIsCenterModalOccluded(
    env:JNIEnv<'_>,_class:JClass,pixels:JIntArray,width:jint,height:jint,left:jint,top:jint,size:jint
)->jboolean {
    if width<160||height<160||left<0||top<0||size<120{return JNI_FALSE;}
    let(w,h)=(width as usize,height as usize);
    let count=match w.checked_mul(h){Some(n) if n<=32_000_000=>n,_=>return JNI_FALSE};
    if (env.get_array_length(&pixels).unwrap_or(-1) as usize)<count{return JNI_FALSE;}
    let(x,y,s)=(left as usize,top as usize,size as usize);
    if x.checked_add(s).map_or(true,|v|v>w)||y.checked_add(s).map_or(true,|v|v>h){return JNI_FALSE;}
    let mut raw=vec![0i32;count];
    if env.get_int_array_region(&pixels,0,&mut raw).is_err(){return JNI_FALSE;}
    if center_modal_occluded_rust(&raw,w,h,x,y,s){JNI_TRUE}else{JNI_FALSE}
}


fn apply_position_move(
    board:&[u8],white:bool,castling:i32,ep_square:i32,halfmove:i32,fullmove:i32,
    from:usize,to:usize,promotion:u8
)->Option<([u8;64],bool,i32,i32,i32,i32)> {
    if board.len()!=64||from>=64||to>=64||from==to{return None;}
    let mut next=[b'.';64];next.copy_from_slice(board);
    let moving=next[from];if moving==b'.'||moving.is_ascii_uppercase()!=white{return None;}
    let captured=next[to];
    let is_pawn=moving.to_ascii_lowercase()==b'p';
    let is_ep=is_pawn&&to as i32==ep_square&&captured==b'.';
    if is_ep {
        let cap=if white {to as i32-8}else{to as i32+8};
        if !(0..64).contains(&cap){return None;}
        next[cap as usize]=b'.';
    }
    if moving==b'K'&&from==4 {
        if to==6 {next[7]=b'.';next[5]=b'R';}
        else if to==2 {next[0]=b'.';next[3]=b'R';}
    } else if moving==b'k'&&from==60 {
        if to==62 {next[63]=b'.';next[61]=b'r';}
        else if to==58 {next[56]=b'.';next[59]=b'r';}
    }
    let next_ep=if is_pawn&&(to as i32-from as i32).abs()==16 {((from+to)/2) as i32}else{-1};
    next[from]=b'.';
    next[to]=if promotion!=0 {
        if white {promotion.to_ascii_uppercase()}else{promotion.to_ascii_lowercase()}
    }else{moving};
    let mut next_castle=castling;
    if moving==b'K'{next_castle&=!(1|2);}
    if moving==b'k'{next_castle&=!(4|8);}
    if from==0||to==0{next_castle&=!2;}
    if from==7||to==7{next_castle&=!1;}
    if from==56||to==56{next_castle&=!8;}
    if from==63||to==63{next_castle&=!4;}
    let reset_clock=is_pawn||captured!=b'.'||is_ep;
    let next_half=if reset_clock{0}else{halfmove.clamp(0,1000).saturating_add(1).min(1000)};
    let clamped_full=fullmove.clamp(1,10000);
    let next_full=if white{clamped_full}else{clamped_full.saturating_add(1).min(10000)};
    Some((next,!white,next_castle,next_ep,next_half,next_full))
}
fn parse_fen_compatible_rust(fen: &str) -> Option<([u8;64],bool,i32,i32,i32,i32)> {
    if fen.len() > 160 { return None; }
    let trimmed=fen.trim();
    if trimmed.is_empty() { return None; }
    let parts:Vec<&str>=trimmed.split_whitespace().collect();
    let placement=*parts.first()?;
    let rows:Vec<&str>=placement.split('/').collect();
    if rows.len()!=8 { return None; }
    let mut board=[b'.';64];
    for (fen_row,row) in rows.iter().enumerate() {
        let mut file=0usize;
        for ch in row.bytes() {
            if (b'1'..=b'8').contains(&ch) {
                file+= (ch-b'0') as usize;
                if file>8 { return None; }
            } else if b"PNBRQKpnbrqk".contains(&ch) {
                if file>=8 { return None; }
                board[(7-fen_row)*8+file]=ch;
                file+=1;
            } else { return None; }
        }
        if file!=8 { return None; }
    }
    let white=parts.get(1).map_or(true,|v|*v!="b");
    let mut castle=0;
    if let Some(rights)=parts.get(2) { for c in rights.chars() {
        match c {'K'=>castle|=1,'Q'=>castle|=2,'k'=>castle|=4,'q'=>castle|=8,_=>{}}
    }}
    let raw_ep=parts.get(3).filter(|v|**v!="-").and_then(|v|crate::live::position::parse_square(v)).unwrap_or(-1);
    let ep=if (white && (40..=47).contains(&raw_ep)) || (!white && (16..=23).contains(&raw_ep)) {raw_ep} else {-1};
    let half=parts.get(4).and_then(|v|v.parse::<i32>().ok()).unwrap_or(0).clamp(0,1000);
    let full=parts.get(5).and_then(|v|v.parse::<i32>().ok()).unwrap_or(1).clamp(1,10000);
    Some((board,white,castle,ep,half,full))
}


fn alien_black_non_queen_attacks(position:&crate::live::position::Position,sq:usize)->bool {
    let board=&position.board;
    let r=(sq/8) as i32; let f=(sq%8) as i32;
    for (dr,df) in [(-1,-1),(-1,1)] {
        let nr=r+dr; let nf=f+df;
        if (0..8).contains(&nr) && (0..8).contains(&nf) &&
            board[(nr*8+nf) as usize]==b'p' { return true; }
    }
    for (dr,df) in [(-2,-1),(-2,1),(-1,-2),(-1,2),(1,-2),(1,2),(2,-1),(2,1)] {
        let nr=r+dr; let nf=f+df;
        if (0..8).contains(&nr) && (0..8).contains(&nf) &&
            board[(nr*8+nf) as usize]==b'n' { return true; }
    }
    for dr in -1..=1 { for df in -1..=1 {
        if dr==0 && df==0 {continue;}
        let nr=r+dr; let nf=f+df;
        if (0..8).contains(&nr) && (0..8).contains(&nf) &&
            board[(nr*8+nf) as usize]==b'k' { return true; }
    }}
    for (dr,df,piece) in [(-1,0,b'r'),(1,0,b'r'),(0,-1,b'r'),(0,1,b'r'),
        (-1,-1,b'b'),(-1,1,b'b'),(1,-1,b'b'),(1,1,b'b')] {
        let mut nr=r+dr; let mut nf=f+df;
        while (0..8).contains(&nr) && (0..8).contains(&nf) {
            let p=board[(nr*8+nf) as usize];
            if p!=b'.' { if p==piece {return true;} break; }
            nr+=dr; nf+=df;
        }
    }
    false
}
fn alien_safe_launchpad(before:&crate::live::position::Position,uci:&str)->bool {
    let Some(after)=before.apply_uci(uci) else{return false;};
    let Some(to)=crate::live::position::parse_square(&uci[2..4]) else{return false;};
    let dst=to as usize;
    if crate::attack_map(&after.board,false)&(1u64<<dst)==0 {return true;}
    !alien_black_non_queen_attacks(&after,dst) &&
        (crate::attack_map(&after.board,true)&(1u64<<dst)!=0)
}
fn alien_safe_setup(before:&crate::live::position::Position,uci:&str)->bool {
    let Some(from)=crate::live::position::parse_square(&uci[0..2]) else{return false;};
    let Some(to)=crate::live::position::parse_square(&uci[2..4]) else{return false;};
    let moved=before.board[from as usize];
    let captured=before.board[to as usize];
    let Some(after)=before.apply_uci(uci) else{return false;};
    let dst=to as usize;
    if crate::attack_map(&after.board,false)&(1u64<<dst)==0 {return true;}
    if moved==b'P' {return captured!=b'.' || crate::attack_map(&after.board,true)&(1u64<<dst)!=0;}
    if alien_black_non_queen_attacks(&after,dst) {
        // A pawn attack is always disallowed for minor-piece setup moves.
        let r=(dst/8) as i32; let f=(dst%8) as i32;
        for df in [-1,1] {let nr=r+1;let nf=f+df;if (0..8).contains(&nf) && nr<8 && after.board[(nr*8+nf) as usize]==b'p' {return false;}}
    }
    captured!=b'.' || crate::attack_map(&after.board,true)&(1u64<<dst)!=0 ||
        !alien_black_non_queen_attacks(&after,dst)
}


fn fallback_piece_value(piece:u8)->i32 {
    match piece.to_ascii_lowercase() {b'p'=>100,b'n'=>320,b'b'=>330,b'r'=>500,b'q'=>900,_=>0}
}

fn fallback_insufficient_material(position:&crate::live::position::Position)->bool {
    let mut minors=Vec::new();
    for (square,piece) in position.board.iter().copied().enumerate() {
        match piece.to_ascii_lowercase() {
            b'.'|b'k'=>{},
            b'b'|b'n'=>minors.push((piece.to_ascii_lowercase(),square)),
            _=>return false,
        }
    }
    if minors.len()<=1 {return true;}
    if !minors.iter().all(|(piece,_)|*piece==b'b') {return false;}
    let bishop_colour=((minors[0].1/8)+(minors[0].1%8))%2;
    minors.iter().all(|(_,square)|((*square/8)+(*square%8))%2==bishop_colour)
}

fn fallback_is_rule_draw(position:&crate::live::position::Position)->bool {
    if fallback_insufficient_material(position) {return true;}
    if position.halfmove<100 {return false;}
    // Checkmate takes precedence over the fifty-move claim condition.
    if position.legal_uci().is_empty() && fallback_position_in_check(position) {return false;}
    true
}
fn fallback_pst_bonus(kind:u8,sq:usize)->i32 {
    const PAWN:[i32;64]=[
        0,0,0,0,0,0,0,0, 5,10,10,-20,-20,10,10,5, 5,-5,-10,0,0,-10,-5,5,
        0,0,0,22,22,0,0,0, 5,5,12,26,26,12,5,5, 10,10,20,30,30,20,10,10,
        50,50,50,50,50,50,50,50, 0,0,0,0,0,0,0,0
    ];
    const KNIGHT:[i32;64]=[
        -50,-40,-30,-30,-30,-30,-40,-50, -40,-20,0,5,5,0,-20,-40,
        -30,5,12,16,16,12,5,-30, -30,0,16,22,22,16,0,-30,
        -30,5,16,22,22,16,5,-30, -30,0,12,16,16,12,0,-30,
        -40,-20,0,0,0,0,-20,-40, -50,-40,-30,-30,-30,-30,-40,-50
    ];
    let rank=sq/8;let file=sq%8;
    let center=(3.5f32-file as f32).abs()+(3.5f32-rank as f32).abs();
    match kind {
        b'p'=>PAWN[sq],
        b'n'=>KNIGHT[sq],
        b'b'=>14-(center*4.0) as i32,
        b'r'=>if rank==6 {22} else if file==3 || file==4 {8} else {0},
        b'q'=>10-(center*3.0) as i32,
        b'k'=>if rank==0 && (file==6 || file==2) {24} else if rank>1 {-20} else {0},
        _=>0
    }
}
fn fallback_evaluate(position:&crate::live::position::Position)->i32 {
    let mut white_score=0;
    for sq in 0..64 {
        let piece=position.board[sq];if piece==b'.' {continue;}
        let white=piece.is_ascii_uppercase();
        let pst_sq=if white {sq} else {(7-(sq/8))*8+(sq%8)};
        let value=fallback_piece_value(piece)+fallback_pst_bonus(piece.to_ascii_lowercase(),pst_sq);
        if white {white_score+=value;} else {white_score-=value;}
    }
    if position.white_to_move {white_score} else {-white_score}
}
fn fallback_move_order_score(position:&crate::live::position::Position,uci:&str)->i32 {
    let from=crate::live::position::parse_square(&uci[0..2]).unwrap_or(-1);
    let to=crate::live::position::parse_square(&uci[2..4]).unwrap_or(-1);
    if from<0 || to<0 {return 0;}
    let captured=position.board[to as usize];
    let moving=position.board[from as usize];
    let capture=if captured!=b'.' {fallback_piece_value(captured)*12-fallback_piece_value(moving)} else {0};
    capture+if uci.len()==5 {800} else {0}
}
fn fallback_position_in_check(position:&crate::live::position::Position)->bool {
    let king=if position.white_to_move {b'K'} else {b'k'};
    position.board.iter().position(|piece|*piece==king).map_or(true,|square|
        crate::attack_map(&position.board,!position.white_to_move)&(1u64<<square)!=0)
}

fn fallback_quiescence_moves(position:&crate::live::position::Position)->Vec<String> {
    let legal=position.legal_uci();
    // Stand-pat is illegal while checked: every legal evasion, including quiet
    // king moves and interpositions, must be searched before leaving quiescence.
    if fallback_position_in_check(position) { return legal; }
    legal.into_iter().filter(|uci| {
        let to=crate::live::position::parse_square(&uci[2..4]).unwrap_or(-1);
        to>=0 && (position.board[to as usize]!=b'.' || uci.len()==5)
    }).collect()
}

fn fallback_quiesce(position:&crate::live::position::Position,alpha0:i32,beta:i32,q_depth:i32,deadline:std::time::Instant)->i32 {
    let stand=fallback_evaluate(position);
    if std::time::Instant::now()>=deadline {return stand;}
    let in_check=fallback_position_in_check(position);
    if q_depth<=0 {
        // A checkmated leaf must retain its terminal score even at the quiescence horizon.
        return if in_check && position.legal_uci().is_empty() {-95_000} else {stand};
    }
    let mut alpha=if in_check {alpha0} else {alpha0.max(stand)};
    if !in_check && stand>=beta {return beta;}
    let mut moves=fallback_quiescence_moves(position);
    if in_check && moves.is_empty() {return -95_000-q_depth;}
    moves.sort_by_key(|uci| std::cmp::Reverse({
        let from=crate::live::position::parse_square(&uci[0..2]).unwrap_or(-1);
        let to=crate::live::position::parse_square(&uci[2..4]).unwrap_or(-1);
        if from<0 || to<0 {0} else {
            fallback_piece_value(position.board[to as usize])*10-fallback_piece_value(position.board[from as usize])
        }
    }));
    let mut best=if in_check {-100_000} else {stand};
    for uci in moves {
        let Some(next)=position.apply_uci(&uci) else{continue;};
        let score=-fallback_quiesce(&next,-beta,-alpha,q_depth-1,deadline);
        if score>=beta {return beta;}
        if score>alpha {alpha=score;}
        if score>best {best=score;}
        if std::time::Instant::now()>=deadline {break;}
    }
    if in_check {best} else {alpha}
}
fn fallback_negamax(position:&crate::live::position::Position,depth:i32,alpha0:i32,beta:i32,deadline:std::time::Instant)->i32 {
    if fallback_is_rule_draw(position) {return 0;}
    if std::time::Instant::now()>=deadline {return fallback_evaluate(position);}
    if depth<=0 {return fallback_quiesce(position,alpha0,beta,3,deadline);}
    let mut moves=position.legal_uci();
    if moves.is_empty() {
        let king=if position.white_to_move {b'K'} else {b'k'};
        let checked=position.board.iter().position(|p|*p==king).map_or(false,|sq|
            crate::attack_map(&position.board,!position.white_to_move)&(1u64<<sq)!=0);
        return if checked {-95_000-depth} else {0};
    }
    moves.sort_by_key(|uci|std::cmp::Reverse(fallback_move_order_score(position,uci)));
    let mut alpha=alpha0;let mut best=-100_000;
    for uci in moves {
        let Some(next)=position.apply_uci(&uci) else{continue;};
        let score=-fallback_negamax(&next,depth-1,-beta,-alpha,deadline);
        best=best.max(score);alpha=alpha.max(score);
        if alpha>=beta || std::time::Instant::now()>=deadline {break;}
    }
    best
}
fn fallback_tactical_search_json(fen:&str,movetime_ms:i32,multipv:i32)->Option<String> {
    let position=crate::live::position::Position::parse(fen)?;
    let mut legal=position.legal_uci();
    if legal.is_empty() || fallback_is_rule_draw(&position) {
        return Some(serde_json::json!({"depth":0,"lines":[]}).to_string());
    }
    let deadline=std::time::Instant::now()+std::time::Duration::from_millis(movetime_ms.clamp(100,1200) as u64);
    let depth=if movetime_ms>=600 {4} else {3};
    legal.sort_by_key(|uci|std::cmp::Reverse(fallback_move_order_score(&position,uci)));
    let mut scored:Vec<(String,i32,String)>=Vec::new();
    for uci in legal {
        if std::time::Instant::now()>=deadline && !scored.is_empty() {break;}
        let Some(next)=position.apply_uci(&uci) else{continue;};
        let score=-fallback_negamax(&next,depth-1,-100_000,100_000,deadline);
        let san=san_for_uci(&position,&uci)?;
        scored.push((uci,score,san));
    }
    scored.sort_by(|a,b|b.1.cmp(&a.1));
    let sign=if position.white_to_move {1} else {-1};
    let lines:Vec<serde_json::Value>=scored.iter().take(multipv.clamp(1,6) as usize).enumerate().map(|(index,(uci,score,san))| {
        let white_cp=*score*sign;
        let (score_type,score_value)=if white_cp.abs()>90_000 {
            ("MATE",if white_cp>0 {1} else {-1})
        } else {("CP",white_cp)};
        serde_json::json!({"rank":index+1,"move":uci,"san":san,"score_type":score_type,
            "score_value":score_value,"depth":depth,"pv":[uci]})
    }).collect();
    Some(serde_json::json!({"depth":depth,"lines":lines}).to_string())
}

fn san_for_uci(position:&crate::live::position::Position,uci:&str)->Option<String> {
    if uci.len()!=4 && uci.len()!=5 || !uci.is_ascii() {return None;}
    let from=crate::live::position::parse_square(&uci[0..2])? as usize;
    let to=crate::live::position::parse_square(&uci[2..4])? as usize;
    let promotion=if uci.len()==5 {uci.as_bytes()[4].to_ascii_lowercase()} else {0};
    if promotion!=0 && !b"qrbn".contains(&promotion) {return None;}
    let moving=position.board[from];
    if moving==b'.' {return None;}
    let after=position.apply_uci(uci)?;
    let kind=moving.to_ascii_lowercase();
    let is_capture=position.board[to]!=b'.' || (kind==b'p' && to as i32==position.ep_square);
    if kind==b'k' && (to as i32%8-from as i32%8).abs()==2 {
        let mut san=if to%8==6 {"O-O".to_owned()} else {"O-O-O".to_owned()};
        let king=if after.white_to_move {b'K'} else {b'k'};
        let attacker=!after.white_to_move;
        if let Some(ksq)=after.board.iter().position(|p|*p==king) {
            if crate::attack_map(&after.board,attacker)&(1u64<<ksq)!=0 {
                san.push(if crate::legal_moves(&after.board,after.white_to_move,after.castling,after.ep_square).is_empty() {'#'} else {'+'});
            }
        }
        return Some(san);
    }
    let mut san=String::new();
    if kind==b'p' {
        if is_capture {san.push((b'a'+(from%8) as u8) as char);san.push('x');}
        san.push_str(&crate::live::position::square_name(to as i32)?);
        if promotion!=0 {san.push('=');san.push(promotion.to_ascii_uppercase() as char);}
    } else {
        san.push(kind.to_ascii_uppercase() as char);
        let peers:Vec<usize>=position.legal_uci().iter().filter_map(|candidate| {
            if candidate.len()<4 || candidate[2..4]!=uci[2..4] || candidate[0..2]==uci[0..2] {return None;}
            let peer_from=crate::live::position::parse_square(&candidate[0..2])? as usize;
            (position.board[peer_from]==moving).then_some(peer_from)
        }).collect();
        if !peers.is_empty() {
            let file=from%8;let rank=from/8;
            let same_file=peers.iter().any(|sq|sq%8==file);
            let same_rank=peers.iter().any(|sq|sq/8==rank);
            if !same_file {san.push((b'a'+file as u8) as char);}
            else if !same_rank {san.push((b'1'+rank as u8) as char);}
            else {san.push((b'a'+file as u8) as char);san.push((b'1'+rank as u8) as char);}
        }
        if is_capture {san.push('x');}
        san.push_str(&crate::live::position::square_name(to as i32)?);
    }
    let king=if after.white_to_move {b'K'} else {b'k'};
    if let Some(ksq)=after.board.iter().position(|p|*p==king) {
        if crate::attack_map(&after.board,!after.white_to_move)&(1u64<<ksq)!=0 {
            san.push(if crate::legal_moves(&after.board,after.white_to_move,after.castling,after.ep_square).is_empty() {'#'} else {'+'});
        }
    }
    Some(san)
}

fn classify_opening_guidance(position:&crate::live::position::Position,uci:&str,opening_key:&str)->(bool,String) {
    if opening_key=="alien_gambit" {
        let from=crate::live::position::parse_square(&uci[0..2]).unwrap_or(-1);
        let to=crate::live::position::parse_square(&uci[2..4]).unwrap_or(-1);
        let piece=if from>=0 {position.board[from as usize]} else {b'.'};
        let brilliant=["g5f7","e5f7","g5e6","e1e6","c1h6","c4f7"].contains(&uci) ||
            (piece==b'N' && (to==53 || to==44)) ||
            (uci=="c4e6" && position.board[44]==b'p');
        if brilliant {(true,"Alien Gambit · Forced Knight Sacrifice!!".into())}
        else {(false,"Alien Gambit guidance".into())}
    } else {(false,"In opening book".into())}
}

fn alien_guidance(position:&crate::live::position::Position)->Option<(String,bool,String)> {
    if !position.white_to_move || position.fullmove>12 {return None;}
    let board=&position.board;
    let occupied=board.iter().filter(|p|**p!=b'.').count();
    if occupied<26 {return None;}
    let legal=position.legal_uci();
    if legal.is_empty(){return None;}
    let legal_set:std::collections::HashSet<&str>=legal.iter().map(String::as_str).collect();
    let white_knights=board.iter().filter(|p|**p==b'N').count();
    let black_king=board.iter().position(|p|*p==b'k').unwrap_or(usize::MAX);
    let sacrifice_pending=white_knights>=2 && occupied>=27 &&
        (black_king==60 || board[53]==b'p');
    let guidance="Alien Gambit guidance".to_owned();
    if !sacrifice_pending {
        if white_knights==1 && position.fullmove<=10 && board[6]==b'N' &&
            crate::attack_map(board,false)&(1u64<<4)==0 && legal_set.contains("g1f3") &&
            alien_safe_setup(position,"g1f3") {
            return Some(("g1f3".into(),false,guidance));
        }
        return None;
    }
    if let Some(uci)=legal.iter().find(|u| {
        let from=crate::live::position::parse_square(&u[0..2]).unwrap_or(-1);
        let to=crate::live::position::parse_square(&u[2..4]).unwrap_or(-1);
        from>=0 && to==53 && board[from as usize]==b'N'
    }) {
        return Some((uci.clone(),true,"Alien Gambit · Forced Knight Sacrifice f7!!".into()));
    }
    if board[38]==b'N' {
        if legal_set.contains("g5e6") {return Some(("g5e6".into(),true,"Alien Gambit · Forced Knight Sacrifice e6!!".into()));}
        if legal_set.contains("g5h7") && board[55]!=b'.' {
            return Some(("g5h7".into(),true,"Alien Gambit · Forced Knight Sacrifice h7!!".into()));
        }
    }
    let in_check=board.iter().position(|p|*p==b'K').map_or(true,|sq|
        crate::attack_map(board,false)&(1u64<<sq)!=0);
    if in_check && (board[38]==b'N' || board[36]==b'N') {
        for pref in ["c1d2","c2c3","b1c3","f1e2","d1d2"] {
            if legal_set.contains(pref) {return Some((pref.into(),false,guidance.clone()));}
        }
        if let Some(mv)=legal.iter().find(|u| {
            let from=crate::live::position::parse_square(&u[0..2]).unwrap_or(-1);
            from!=38 && from!=36
        }) {return Some((mv.clone(),false,guidance.clone()));}
    }
    for pref in ["e4g5","f3g5","h3g5","f3e5","c4e5","d3e5","g4e5"] {
        if legal_set.contains(pref) {
            let from=crate::live::position::parse_square(&pref[0..2]).unwrap_or(-1);
            if from>=0 && board[from as usize]==b'N' && alien_safe_launchpad(position,pref) {
                return Some((pref.into(),false,"Alien Gambit guidance · Position the Knight to threaten a sacrifice on f7".into()));
            }
        }
    }
    if let Some(mv)=legal.iter().find(|u| {
        let from=crate::live::position::parse_square(&u[0..2]).unwrap_or(-1);
        let to=crate::live::position::parse_square(&u[2..4]).unwrap_or(-1);
        from>=0 && to>=0 && board[from as usize]==b'N' && (to==38 || to==36) &&
            alien_safe_launchpad(position,u)
    }) {
        return Some((mv.clone(),false,"Alien Gambit guidance · Position the Knight to threaten a sacrifice on f7".into()));
    }
    if legal_set.contains("e2e4") && alien_safe_setup(position,"e2e4") {
        return Some(("e2e4".into(),false,guidance.clone()));
    }
    for pref in ["c3e4","d2e4","f3e4"] {
        if legal_set.contains(pref) {
            let from=crate::live::position::parse_square(&pref[0..2]).unwrap_or(-1);
            if from>=0 && board[from as usize]==b'N' && alien_safe_setup(position,pref) {
                return Some((pref.into(),false,guidance.clone()));
            }
        }
    }
    if board[11]==b'P' && board[35]==b'p' && legal_set.contains("e4d5") {
        return Some(("e4d5".into(),false,guidance.clone()));
    }
    for pref in ["d2d4","g1f3","b1c3","f1c4","d2d3","b1d2","f1d3"] {
        if legal_set.contains(pref) && alien_safe_setup(position,pref) {
            return Some((pref.into(),false,guidance.clone()));
        }
    }
    for uci in &legal {
        let from=crate::live::position::parse_square(&uci[0..2]).unwrap_or(-1);
        let to=crate::live::position::parse_square(&uci[2..4]).unwrap_or(-1);
        if from>=0 && to>=0 && board[from as usize]==b'N' && (to==43 || to==45) {
            if let Some(after)=position.apply_uci(uci) {
                if crate::attack_map(&after.board,true)&(1u64 << (if after.white_to_move {4}else{60}))!=0 {
                    return Some((uci.clone(),true,"Alien Gambit · Forced Knight sacrifice!!".into()));
                }
            }
        }
    }
    if let Some(uci)=legal.iter().find(|u| {
        let from=crate::live::position::parse_square(&u[0..2]).unwrap_or(-1);
        let to=crate::live::position::parse_square(&u[2..4]).unwrap_or(-1);
        from>=0 && to>=0 && board[from as usize]==b'N' && (to==36 || to==38)
    }) {
        return Some((uci.clone(),true,"Alien Gambit · Forced Knight sacrifice!!".into()));
    }
    None
}

fn keep_single_alien_arrow(position:&crate::live::position::Position,has_suggestions:bool)->bool {
    has_suggestions && position.white_to_move && position.fullmove<=10 &&
        position.board.iter().filter(|piece|**piece!=b'.').count()>=24
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeShouldKeepAlienSingleArrow(
    mut env:JNIEnv<'_>,_class:JClass,fen:JString,has_suggestions:jboolean
)->jboolean {
    let fen:String=match env.get_string(&fen){Ok(value)=>value.into(),Err(_)=>return JNI_FALSE};
    if fen.len()>160 {return JNI_FALSE;}
    let Some(position)=crate::live::position::Position::parse(&fen) else{return JNI_FALSE;};
    if keep_single_alien_arrow(&position,has_suggestions==JNI_TRUE) {JNI_TRUE} else {JNI_FALSE}
}


fn opening_catalogue_lines(white:bool,key:&str)->Option<&'static str> {
    match (white,key) {
        (true, "italian") => Some("e2e4 e7e5 g1f3 b8c6 f1c4 f8c5 c2c3 g8f6 d2d4\ne2e4 e7e5 g1f3 b8c6 f1c4 f8c5 d2d3 g8f6 e1g1\ne2e4 e7e5 g1f3 b8c6 f1c4 g8f6 d2d3 f8c5 c2c3\ne2e4 e7e5 g1f3 b8c6 f1c4 g8f6 f3g5 d7d5 e4d5\ne2e4 e7e5 g1f3 d7d6 f1c4 f8e7 d2d4\ne2e4 e7e5 g1f3 b8c6 f1c4 f8e7 d2d4"),
        (true, "ruy_lopez") => Some("e2e4 e7e5 g1f3 b8c6 f1b5 a7a6 b5a4 g8f6 e1g1 f8e7 f1e1\ne2e4 e7e5 g1f3 b8c6 f1b5 a7a6 b5a4 d7d6 c2c3\ne2e4 e7e5 g1f3 b8c6 f1b5 g8f6 e1g1 f6e4 d2d4\ne2e4 e7e5 g1f3 b8c6 f1b5 d7d6 d2d4\ne2e4 e7e5 g1f3 b8c6 f1b5 f8c5 c2c3"),
        (true, "queens_gambit") => Some("d2d4 d7d5 c2c4 e7e6 b1c3 g8f6 c1g5 f8e7 e2e3\nd2d4 d7d5 c2c4 e7e6 b1c3 g8f6 c4d5 e6d5 c1g5\nd2d4 d7d5 c2c4 c7c6 g1f3 g8f6 b1c3\nd2d4 d7d5 c2c4 c7c6 b1c3 g8f6 g1f3\nd2d4 d7d5 c2c4 d5c4 g1f3 g8f6 e2e3\nd2d4 d7d5 c2c4 d5c4 e2e3 g8f6 f1c4\nd2d4 g8f6 c2c4 e7e6 b1c3\nd2d4 g8f6 c2c4 g7g6 b1c3"),
        (true, "london") => Some("d2d4 d7d5 c1f4 g8f6 e2e3 e7e6 g1f3 f8d6 f4g3\nd2d4 d7d5 c1f4 c7c5 e2e3 b8c6 c2c3\nd2d4 d7d5 c1f4 c7c5 c2c3 b8c6 e2e3\nd2d4 g8f6 c1f4 g7g6 e2e3 f8g7 g1f3\nd2d4 g8f6 c1f4 e7e6 e2e3 d7d5 g1f3\nd2d4 g8f6 c1f4 d7d5 e2e3"),
        (true, "english") => Some("c2c4 e7e5 b1c3 g8f6 g2g3 f8b4 f1g2\nc2c4 e7e5 b1c3 b8c6 g2g3 g7g6 f1g2\nc2c4 c7c5 b1c3 b8c6 g2g3 g7g6 f1g2\nc2c4 g8f6 b1c3 e7e6 g1f3\nc2c4 e7e6 b1c3 d7d5 d2d4"),
        (true, "vienna") => Some("e2e4 e7e5 b1c3 g8f6 f1c4 f6e4 d1h5\ne2e4 e7e5 b1c3 g8f6 f2f4 d7d5 f4e5\ne2e4 e7e5 b1c3 b8c6 f1c4 f8c5 d1g4\ne2e4 e7e5 b1c3 f8c5 f1c4 g8f6 d2d3"),
        (true, "scotch") => Some("e2e4 e7e5 g1f3 b8c6 d2d4 e5d4 f3d4 f8c5 c1e3\ne2e4 e7e5 g1f3 b8c6 d2d4 e5d4 f3d4 f8c5 d4c6\ne2e4 e7e5 g1f3 b8c6 d2d4 e5d4 f3d4 g8f6 d4c6"),
        (true, "kings_gambit") => Some("e2e4 e7e5 f2f4 e5f4 g1f3 g7g5\ne2e4 e7e5 f2f4 e5f4 f1c4 g8f6"),
        (true, "evans_gambit") => Some("e2e4 e7e5 g1f3 b8c6 f1c4 f8c5 b2b4 c5b4\ne2e4 e7e5 g1f3 b8c6 f1c4 f8c5 b2b4 c5b6 d2d4"),
        (true, "four_knights") => Some("e2e4 e7e5 g1f3 b8c6 b1c3 g8f6 f1b5 f8b4\ne2e4 e7e5 g1f3 b8c6 b1c3 g8f6 d2d4 e5d4"),
        (true, "ponziani") => Some("e2e4 e7e5 g1f3 b8c6 c2c3 g8f6\ne2e4 e7e5 g1f3 b8c6 c2c3 f8c5"),
        (true, "alapin") => Some("e2e4 c7c5 c2c3 g8f6 e4e5 f6d5\ne2e4 c7c5 c2c3 d7d5 e4d5 d8d5"),
        (true, "smith_morra") => Some("e2e4 c7c5 d2d4 c5d4 c2c3 d4c3 b1c3 b8c6\ne2e4 c7c5 d2d4 c5d4 c2c3 d4c3 b1c3 d7d6"),
        (true, "grand_prix") => Some("e2e4 c7c5 b1c3 d7d6 f2f4 g8f6\ne2e4 c7c5 b1c3 b8c6 f2f4 g7g6"),
        (true, "catalan") => Some("d2d4 g8f6 c2c4 e7e6 g2g3 d7d5 f1g2 f8e7\nd2d4 g8f6 c2c4 e7e6 g2g3 d7d5 f1g2 d5c4"),
        (true, "jobava_london") => Some("d2d4 g8f6 b1c3 d7d5 c1f4 c7c6\nd2d4 g8f6 b1c3 e7e6 c1f4 d7d5"),
        (true, "trompowsky") => Some("d2d4 g8f6 c1g5 d7d5 e2e3 c7c5\nd2d4 g8f6 c1g5 f6e4 g5h4 d7d5"),
        (true, "reti") => Some("g1f3 d7d5 c2c4 d5d4 b2b4 g8f6\ng1f3 d7d5 c2c4 e7e6 g2g3 g8f6"),
        (true, "kia") => Some("g1f3 d7d5 g2g3 g8f6 f1g2 e7e6\ng1f3 g8f6 g2g3 g7g6 f1g2 f8g7"),
        (true, "nimzo_larsen") => Some("b2b3 d7d5 c1b2 g8f6 g1f3 e7e6\nb2b3 e7e5 c1b2 b8c6 g1f3 f8d6"),
        (true, "colle_system") => Some("d2d4 d7d5 g1f3 g8f6 e2e3 e7e6 f1d3 c7c5 c2c3 b8c6 b1d2\nd2d4 g8f6 g1f3 d7d5 e2e3 c7c5 c2c3 b8c6 f1d3\nd2d4 d7d5 g1f3 c7c5 e2e3 b8c6 c2c3 g8f6 f1d3"),
        (true, "alien_gambit") => Some("e2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 e7e6 f1c4 c6c5 f3e5 f7g8 e1g1 b8c6 e5g6 c5d4 f1e1 f8d6 e1e6 c8e6 c4e6 g8h7 d1d3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 e7e6 f1c4 f8d6 e1g1 h8e8 f3e5 f7g8 f1e1\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 e7e6 f1c4 b8d7 e1g1 f8d6 f1e1 h8e8 f3e5 f7g8 c1f4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8g4 f3e5 f7g8 e5g4 f6g4 d1g4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8g4 f3e5 f7e8 e5g4 f6g4 d1g4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8g4 f3e5 f7e6 f1c4 f6d5 d1g4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8f5 f3e5 f7g8 f1c4 e7e6 g2g4 f5e4 c4e6 g8h7 g4g5\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8f5 f3e5 f7g8 f1c4 e7e6 g2g4 f5h7 c4e6\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8f5 f3e5 f7g8 f1c4 g8h7 d1d3 d8c8 c4f7\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8f5 f3e5 f7g8 f1c4 f6d5 e1g1 e7e6 d1h5\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8f5 f3e5 f7e8 f1c4 e7e6 g2g4 f5h7 c4e6\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8f5 f3e5 f7e6 f1c4 f6d5 e1g1\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 b8d7 f1d3 e7e6 e1g1 f8d6 f1e1 h8f8 f3e5 f7g8 c2c4 d6e5 d4e5 f6d5 d1h5 d8e8 c1h6\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 b8d7 f1d3 e7e6 e1g1 f8d6 f1e1 h8e8 f3e5 f7g8 c2c4 d6e5 d4e5\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 f7g8 f1c4 e7e6 e1g1\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 f7g8 f1c4 f6d5 f3e5\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 f7e8 f3e5 b8d7 f1d3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 g7g6 f3e5 f7g7 f1c4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 d8d5 f3e5 f7g8 f1c4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c6c5 f1c4 e7e6 f3e5 f7g8 e1g1\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 c8e6 f3e5 f7g8 f1d3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 c8f5 g5f7 e8f7 g1f3 b8d7 f1c4 e7e6 e1g1\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 c8g4 g5f7 g4d1 f7d8 e8d8 e1d1\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 c8g4 g5f7 e8f7 g1f3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 e7e6 g5f7 e8f7 g1f3 f8d6 f1d3 h8e8 f3e5 f7g8 e1g1\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 b8d7 g5f7 e8f7 g1f3 e7e6 f1c4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 g7g6 g5f7 e8f7 f1c4 f7g7 g1f3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 c6c5 g5f7 e8f7 f1c4 e7e6 g1f3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 d8d5 g5f7 d5f7 g1f3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 d8a5 c1d2 a5d5 g5f7 d5f7 g1f3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 d8a5 c1d2 h7h6 g5f7 e8f7 f1c4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 c8f5 e4g5 h7h6 g5f7 e8f7 g1f3 b8d7 f1c4 e7e6 e1g1\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 c8f5 e4g5 g8f6 g5f7 e8f7 g1f3 e7e6 f3e5 f7g8 f1c4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 c8f5 e4g5 e7e6 g5f7 e8f7 g1f3 g8f6 f3e5 f7g8 f1c4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 c8f5 e4g5 b8d7 g5f7 e8f7 f1c4 e7e6 g1f3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 c8f5 e4g5 f5g6 g5f7 g6f7 g1f3 g8f6 f1d3\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 b8d7 e4g5 g8f6 g5f7 e8f7 g1f3 e7e6 f1c4\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 b8d7 e4g5 h7h6 g5e6 f7e6 d1h5 g7g6 h5g6\ne2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 b8d7 e4g5 e7e6 g5f7 e8f7 g1f3 g8f6 f3g5 f7g8 f1c4\ne2e4 c7c6 d2d4 d7d5 b1d2 d5e4 d2e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3\ne2e4 e7e6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3 f8d6 f1d3\ne2e4 e7e6 d2d4 d7d5 b1c3 d5e4 c3e4 b8d7 e4g5 g8f6 g5f7 e8f7 g1f3\ne2e4 e7e6 d2d4 d7d5 b1c3 g8f6 e4e5 f6d7 g1f3 c7c5 f3g5 h7h6 g5f7 e8f7 f1d3\ne2e4 e7e6 d2d4 d7d5 b1c3 f8b4 g1f3 d5e4 f3g5 g8f6 g5f7 e8f7 f1c4\ne2e4 e7e6 d2d4 d7d5 b1c3 f8b4 g1f3 g8f6 f3g5 h7h6 g5f7 e8f7 f1d3\ne2e4 e7e5 g1f3 b8c6 f1c4 g8f6 f3g5 d7d5 e4d5 f6d5 g5f7 e8f7 d1f3 f7e6 b1c3\ne2e4 e7e5 g1f3 b8c6 f1c4 g8f6 f3g5 d7d5 e4d5 c6a5 g5f7 e8f7 c4b3\ne2e4 e7e5 g1f3 b8c6 f1c4 g8f6 f3g5 f8c5 g5f7 c5f2 e1f2 f6e4 f2g1\ne2e4 e7e5 g1f3 b8c6 f1c4 g8f6 f3g5 h7h6 g5f7 d8e7 f7h8\ne2e4 e7e5 g1f3 b8c6 f1c4 f8c5 d2d3 g8f6 f3g5 e8g8 g5f7 f8f7 c4f7 g8f7\ne2e4 e7e5 g1f3 b8c6 f1c4 f8c5 d2d3 d7d6 f3g5 g8h6 g5f7 h6f7 c4f7 e8f7\ne2e4 e7e5 g1f3 g8f6 f3e5 d7d6 e5f7 e8f7 f1c4 c8e6 c4e6 f7e6 d2d4\ne2e4 e7e5 g1f3 g8f6 f3e5 b8c6 e5f7 e8f7 f1c4\ne2e4 e7e5 g1f3 g8f6 f3e5 f6e4 e5f7 d8e7 f7h8\ne2e4 e7e5 g1f3 d7d6 d2d4 e5d4 f3g5 g8f6 g5f7 e8f7 f1c4\ne2e4 e7e5 g1f3 d7d6 d2d4 g8f6 f3g5 h7h6 g5f7 e8f7 f1c4\ne2e4 c7c5 g1f3 b8c6 d2d4 c5d4 f3g5 h7h6 g5f7 e8f7 f1c4 e7e6 e1g1\ne2e4 c7c5 g1f3 b8c6 d2d4 c5d4 f3g5 g8f6 g5f7 e8f7 f1c4 e7e6 e1g1\ne2e4 c7c5 g1f3 b8c6 d2d4 c5d4 f3g5 e7e6 g5f7 e8f7 f1d3\ne2e4 c7c5 g1f3 d7d6 d2d4 c5d4 f3g5 g8f6 g5f7 e8f7 f1c4 e7e6 e1g1\ne2e4 c7c5 g1f3 d7d6 d2d4 c5d4 f3g5 h7h6 g5f7 e8f7 f1c4\ne2e4 c7c5 g1f3 e7e6 d2d4 c5d4 f3g5 h7h6 g5f7 e8f7 f1d3\ne2e4 c7c5 g1f3 e7e6 d2d4 c5d4 f3g5 g8f6 g5f7 e8f7 f1d3\ne2e4 d7d5 e4d5 d8d5 b1c3 d5a5 d2d4 g8f6 g1f3 c7c6 f3g5 h7h6 g5f7 e8f7 f1c4\ne2e4 d7d5 e4d5 d8d5 b1c3 d5d8 d2d4 g8f6 g1f3 c7c6 f3g5 h7h6 g5f7 e8f7 f1c4\ne2e4 d7d5 e4d5 g8f6 b1c3 f6d5 g1f3 c8f5 f3g5 h7h6 g5f7 e8f7 f1c4\ne2e4 d7d6 d2d4 g8f6 b1c3 g7g6 g1f3 f8g7 f3g5 h7h6 g5f7 e8f7 f1c4\ne2e4 g7g6 d2d4 f8g7 g1f3 d7d6 f3g5 h7h6 g5f7 e8f7 f1c4\ne2e4 g8f6 b1c3 d7d5 e4d5 f6d5 g1f3 c8f5 f3g5 h7h6 g5f7 e8f7 f1c4\ne2e4 b8c6 d2d4 d7d5 b1c3 d5e4 c3e4 g8f6 e4g5 h7h6 g5f7 e8f7 g1f3"),
        (true, "bongcloud") => Some("e2e4 e7e5 e1e2\ne2e4 c7c5 e1e2\ne2e4 e7e6 e1e2\ne2e4 c7c6 e1e2\ne2e4 d7d5 e1e2\ne2e4 g8f6 e1e2\ne2e4 b8c6 e1e2\ne2e4 g7g6 e1e2\ne2e4 d7d6 e1e2\ne2e4 e7e5 e1e2 b8c6 e2e3 g8f6 d2d3\ne2e4 e7e5 e1e2 g8f6 e2e3 b8c6 d2d3\ne2e4 e7e5 e1e2 d7d5 e4d5 d8d5 e2e1"),
        (true, "dog_gambit") => Some("c2c3 e7e5 b1a3\nc2c3 d7d5 b1a3\nc2c3 c7c5 b1a3\nc2c3 e7e6 b1a3\nc2c3 c7c6 b1a3\nc2c3 g8f6 b1a3\nc2c3 g7g6 b1a3\nc2c3 d7d6 b1a3\nc2c3 b8c6 b1a3\nc2c3 e7e5 b1a3 d7d5 a3c2 g8f6 d2d4\nc2c3 e7e5 b1a3 g8f6 a3c2 b8c6 d2d4\nc2c3 e7e5 b1a3 b8c6 a3c2 g8f6 d2d4\nc2c3 d7d5 b1a3 e7e5 a3c2 g8f6 d2d4\nc2c3 d7d5 b1a3 g8f6 a3c2 c7c5 d2d4\nc2c3 c7c5 b1a3 b8c6 a3c2 g8f6 d2d4\nc2c3 g8f6 b1a3 d7d5 a3c2 c7c5 d2d4\nc2c3 g8f6 b1a3 e7e5 a3c2 b8c6 d2d4"),
        (false, "sicilian") => Some("e2e4 c7c5 g1f3 d7d6 d2d4 c5d4 f3d4 g8f6 b1c3 a7a6\ne2e4 c7c5 g1f3 b8c6 d2d4 c5d4 f3d4 g8f6\ne2e4 c7c5 b1c3 b8c6 g2g3 g7g6"),
        (false, "french") => Some("e2e4 e7e6 d2d4 d7d5 b1c3 g8f6\ne2e4 e7e6 d2d4 d7d5 e4e5 c7c5\ne2e4 e7e6 d2d4 d7d5 e4d5 e6d5"),
        (false, "caro_kann") => Some("e2e4 c7c6 d2d4 d7d5 b1c3 d5e4 c3e4 c8f5\ne2e4 c7c6 d2d4 d7d5 e4e5 c8f5\ne2e4 c7c6 d2d4 d7d5 e4d5 c6d5"),
        (false, "kings_indian") => Some("d2d4 g8f6 c2c4 g7g6 b1c3 f8g7 e2e4 d7d6 g1f3 e8g8\nc2c4 g8f6 b1c3 g7g6 d2d4 f8g7"),
        (false, "queens_gambit_declined") => Some("d2d4 d7d5 c2c4 e7e6 b1c3 g8f6 c1g5 f8e7 e2e3 e8g8\nd2d4 d7d5 g1f3 g8f6 c2c4 e7e6"),
        (false, "scandinavian") => Some("e2e4 d7d5 e4d5 d8d5 b1c3 d5a5\ne2e4 d7d5 e4d5 g8f6"),
        (false, "pirc") => Some("e2e4 d7d6 d2d4 g8f6 b1c3 g7g6 g1f3 f8g7"),
        (false, "sicilian_najdorf") => Some("e2e4 c7c5 g1f3 d7d6 d2d4 c5d4 f3d4 g8f6 b1c3 a7a6\ne2e4 c7c5 g1f3 d7d6 d2d4 c5d4 f3d4 g8f6 b1c3 e7e5"),
        (false, "sicilian_dragon") => Some("e2e4 c7c5 g1f3 d7d6 d2d4 c5d4 f3d4 g8f6 b1c3 g7g6 c1e3 f8g7\ne2e4 c7c5 g1f3 d7d6 d2d4 c5d4 f3d4 g8f6 b1c3 g7g6 f1e2 f8g7"),
        (false, "accelerated_dragon") => Some("e2e4 c7c5 g1f3 b8c6 d2d4 c5d4 f3d4 g7g6 b1c3 f8g7\ne2e4 c7c5 g1f3 b8c6 d2d4 c5d4 f3d4 g7g6 c2c4 f8g7"),
        (false, "petrov") => Some("e2e4 e7e5 g1f3 g8f6 f3e5 d7d6\ne2e4 e7e5 g1f3 g8f6 f3e5 d8e7"),
        (false, "philidor") => Some("e2e4 e7e5 g1f3 d7d6 d2d4 e5d4\ne2e4 e7e5 g1f3 d7d6 f1c4 c7c6"),
        (false, "stafford") => Some("e2e4 e7e5 g1f3 g8f6 f3e5 b8c6 e5c6 d7c6\ne2e4 e7e5 g1f3 g8f6 f3e5 b8c6 d2d4 d7d6"),
        (false, "alekhine") => Some("e2e4 g8f6 e4e5 f6d5 d2d4 d7d6\ne2e4 g8f6 e4e5 f6d5 g1f3 d7d6"),
        (false, "modern") => Some("e2e4 g7g6 d2d4 f8g7 b1c3 d7d6\ne2e4 g7g6 d2d4 f8g7 g1f3 d7d6"),
        (false, "slav") => Some("d2d4 d7d5 c2c4 c7c6 g1f3 g8f6\nd2d4 d7d5 c2c4 c7c6 b1c3 g8f6"),
        (false, "queens_gambit_accepted") => Some("d2d4 d7d5 c2c4 d5c4 e2e3 g8f6\nd2d4 d7d5 c2c4 d5c4 g1f3 g8f6"),
        (false, "nimzo_indian") => Some("d2d4 g8f6 c2c4 e7e6 b1c3 f8b4 e2e3 e8g8\nd2d4 g8f6 c2c4 e7e6 b1c3 f8b4 a2a3 b4c3"),
        (false, "grunfeld") => Some("d2d4 g8f6 c2c4 g7g6 b1c3 d7d5 c4d5 f6d5\nd2d4 g8f6 c2c4 g7g6 b1c3 d7d5 e2e4 d5e4"),
        (false, "dutch") => Some("d2d4 f7f5 c2c4 g8f6 b1c3 e7e6\nd2d4 f7f5 g1f3 g8f6 g2g3 e7e6"),
        (false, "budapest") => Some("d2d4 g8f6 c2c4 e7e5 d4e5 f6g4\nd2d4 g8f6 c2c4 e7e5 d4e5 f6e4"),
        _ => None,
    }
}

static OPENING_BOOK_CACHE: OnceLock<Mutex<HashMap<String, HashMap<String, String>>>> = OnceLock::new();

fn preferred_opening_move(fen:&str,lines:&str)->Option<String> {
    use crate::live::position::Position;
    if lines.len()>1_000_000 { return None; }
    let current=Position::parse(fen)?;
    let target=format!("{} {}",current.placement(),if current.white_to_move {"w"} else {"b"});
    let cache=OPENING_BOOK_CACHE.get_or_init(||Mutex::new(HashMap::new()));
    let mut books=cache.lock().ok()?;
    if !books.contains_key(lines) {
        let mut book=HashMap::new();
        for line in lines.lines().take(512) {
            let mut pos=Position::parse("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1")?;
            for movement in line.split_whitespace().take(128) {
                let key=format!("{} {}",pos.placement(),if pos.white_to_move {"w"} else {"b"});
                let Some(next)=pos.apply_uci(movement) else { break; };
                book.entry(key).or_insert_with(||movement.to_owned());
                pos=next;
            }
        }
        books.insert(lines.to_owned(),book);
    }
    let movement=books.get(lines)?.get(&target)?.clone();
    current.apply_uci(&movement).map(|_|movement)
}

fn move_quality_tracking_decision(
    user_move_index:i32,move_count:usize,analysis_matches_position:bool,has_evaluation:bool,
    board_changed:bool,duckfusion_correction:bool,status:&str,pending_after_matches:bool,
    submitted_generation_matches:bool
)->(bool,bool) {
    let user_made_move=user_move_index>=0;
    let should_start=user_made_move && move_count==1 && user_move_index==0 &&
        analysis_matches_position && has_evaluation;
    let preserve_pending=!user_made_move && !duckfusion_correction && board_changed &&
        status=="ACCEPTED_MOVE" && move_count==1 && pending_after_matches &&
        submitted_generation_matches;
    (should_start,preserve_pending)
}

#[cfg(test)]
mod move_quality_tracking_tests {
    use super::*;
    #[test]
    fn rust_move_quality_tracking_starts_only_for_single_confirmed_player_move() {
        assert_eq!(move_quality_tracking_decision(0,1,true,true,true,false,"ACCEPTED_MOVE",false,false),(true,false));
        assert_eq!(move_quality_tracking_decision(1,2,true,true,true,false,"ACCEPTED_MOVE",false,false),(false,false));
        assert_eq!(move_quality_tracking_decision(0,1,false,true,true,false,"ACCEPTED_MOVE",false,false),(false,false));
        assert_eq!(move_quality_tracking_decision(0,1,true,false,true,false,"ACCEPTED_MOVE",false,false),(false,false));
    }

    #[test]
    fn rust_move_quality_tracking_preserves_only_one_matching_opponent_reply() {
        assert_eq!(move_quality_tracking_decision(-1,1,false,false,true,false,"ACCEPTED_MOVE",true,true),(false,true));
        assert_eq!(move_quality_tracking_decision(-1,2,false,false,true,false,"ACCEPTED_MOVE",true,true),(false,false));
        assert_eq!(move_quality_tracking_decision(-1,1,false,false,true,true,"ACCEPTED_MOVE",true,true),(false,false));
        assert_eq!(move_quality_tracking_decision(-1,1,false,false,true,false,"ACCEPTED_DUCKFUSION_CORRECTION",true,true),(false,false));
    }
}

fn accepted_position_status(white_to_move:bool,player_is_white:bool,thinking_level:&str)->String {
    let player_turn=white_to_move==player_is_white;
    let live=thinking_level=="maximum" || thinking_level=="ultra";
    if !player_turn {
        if live {"Opponent's turn · Live search".to_owned()} else {"Opponent's turn · Monitoring".to_owned()}
    } else if live {"Live search".to_owned()} else {"Analyzing".to_owned()}
}

fn classify_user_move_ownership(previous_fen:&str,moves:&str,player_side:&str,orientation:&str,duckfusion_correction:bool)->Option<(bool,i32)> {
    if moves.len()>2048 || !moves.is_ascii() {return None;}
    let previous=crate::live::position::Position::parse(previous_fen)?;
    let player_is_white=match player_side {
        "white"=>true,
        "black"=>false,
        _=>orientation!="black"
    };
    let mut mover_is_white=previous.white_to_move;
    let mut user_move_index=-1;
    if !duckfusion_correction {
        for (index,move_uci) in moves.split_whitespace().enumerate().take(128) {
            if move_uci.len()!=4 && move_uci.len()!=5 {return None;}
            if user_move_index<0 && mover_is_white==player_is_white {
                user_move_index=index as i32;
            }
            mover_is_white=!mover_is_white;
        }
    }
    Some((player_is_white,user_move_index))
}

#[cfg(test)]
mod live_user_move_ownership_tests {
    use super::*;
    #[test]
    fn rust_accepted_position_status_preserves_turn_and_thinking_level_rules() {
        assert_eq!(accepted_position_status(true,true,"balanced"),"Analyzing");
        assert_eq!(accepted_position_status(true,true,"ultra"),"Live search");
        assert_eq!(accepted_position_status(false,true,"maximum"),"Opponent's turn · Live search");
        assert_eq!(accepted_position_status(false,true,"fast"),"Opponent's turn · Monitoring");
    }

    #[test]
    fn rust_classifies_player_moves_for_manual_and_auto_sides() {
        let start="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        assert_eq!(classify_user_move_ownership(start,"e2e4 e7e5","white","white",false),Some((true,0)));
        assert_eq!(classify_user_move_ownership(start,"e2e4 e7e5","black","white",false),Some((false,1)));
        assert_eq!(classify_user_move_ownership(start,"e2e4 e7e5","auto","black",false),Some((false,1)));
        assert_eq!(classify_user_move_ownership(start,"e2e4 e7e5","white","white",true),Some((true,-1)));
    }
}

fn is_valid_chess_position(board:&str,white_to_move:bool)->bool {
    if board.len()!=64 || !board.is_ascii() {return false;}
    let mut cells=[b'.';64];cells.copy_from_slice(board.as_bytes());
    if cells.iter().filter(|p|**p==b'K').count()!=1 || cells.iter().filter(|p|**p==b'k').count()!=1 {return false;}
    if cells[..8].iter().chain(cells[56..].iter()).any(|p|*p==b'P'||*p==b'p') {return false;}
    let opponent_king=if white_to_move {b'k'} else {b'K'};
    let Some(square)=cells.iter().position(|p|*p==opponent_king) else{return false;};
    crate::attack_map(&cells,white_to_move)&(1u64<<square)==0
}

#[cfg(test)]
mod position_validity_tests {
    use super::*;
    #[test]
    fn rust_position_validity_checks_kings_back_rank_pawns_and_previous_check() {
        let start="RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        assert!(is_valid_chess_position(start,true));
        let checked=crate::live::position::Position::parse(
            "4k3/8/8/8/8/8/4R3/4K3 w - - 0 1"
        ).unwrap();
        let checked_board=String::from_utf8(checked.board.to_vec()).unwrap();
        assert!(!is_valid_chess_position(&checked_board,true));
        let no_black_king="RNBQKBNRPPPPPPPP................................pppppppprnbq.bnr";
        assert!(!is_valid_chess_position(no_black_king,true));
    }
}

fn format_fen_from_board(board:&str,white:bool,castling:i32,ep_square:i32,halfmove:i32,fullmove:i32)->Option<String> {
    if board.len()!=64 || !board.is_ascii() || !board.bytes().all(|p|b".PNBRQKpnbrqk".contains(&p)) {return None;}
    let mut cells=[b'.';64];
    cells.copy_from_slice(board.as_bytes());
    let position=crate::live::position::Position {
        board:cells,
        white_to_move:white,
        castling:castling&15,
        ep_square:if (0..64).contains(&ep_square) {ep_square} else {-1},
        halfmove:halfmove.clamp(0,1000),
        fullmove:fullmove.clamp(1,10000)
    };
    Some(position.fen())
}

fn position_key_from_board(board:&str,white:bool)->Option<String> {
    if board.len()!=64 || !board.is_ascii() || !board.bytes().all(|p| b".PNBRQKpnbrqk".contains(&p)) { return None; }
    let bytes=board.as_bytes();
    let mut placement=String::new();
    for rank in (0..8).rev() {
        if rank!=7 { placement.push('/'); }
        let mut empty=0usize;
        for file in 0..8 {
            let piece=bytes[rank*8+file];
            if piece==b'.' { empty+=1; }
            else {
                if empty>0 { placement.push(char::from(b'0'+empty as u8)); empty=0; }
                placement.push(piece as char);
            }
        }
        if empty>0 { placement.push(char::from(b'0'+empty as u8)); }
    }
    placement.push(' ');
    placement.push(if white {'w'} else {'b'});
    Some(placement)
}

#[cfg(test)]
mod opening_lookup_tests {
    use super::*;
    #[test]
    fn rust_opening_lookup_replays_lines_and_checks_current_legality() {
        let start="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        assert_eq!(preferred_opening_move(start,"e2e4 e7e5\ne2e4 c7c5"),Some("e2e4".to_owned()));
        let after="rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq e6 0 2";
        assert_eq!(preferred_opening_move(after,"e2e4 e7e5 g1f3"),Some("g1f3".to_owned()));
        assert_eq!(preferred_opening_move(start,"e2e5"),None);
    }

    #[test]
    fn rust_opening_classification_preserves_alien_sacrifice_labels() {
        let start="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        let position=crate::live::position::Position::parse(start).unwrap();
        assert_eq!(classify_opening_guidance(&position,"e2e4","alien_gambit"),
            (false,"Alien Gambit guidance".to_owned()));
        assert_eq!(classify_opening_guidance(&position,"e2e4","italian"),
            (false,"In opening book".to_owned()));
        let mut after=position;
        for uci in ["e2e4","c7c6","d2d4","d7d5","b1c3","d5e4","c3e4","g8f6","e4g5","h7h6"] {
            after=after.apply_uci(uci).unwrap();
        }
        assert_eq!(classify_opening_guidance(&after,"g5f7","alien_gambit"),
            (true,"Alien Gambit · Forced Knight Sacrifice!!".to_owned()));
    }

    #[test]
    fn alien_gambit_rust_guidance_launches_and_forces_the_knight_sacrifice() {
        let start="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        let mut position=crate::live::position::Position::parse(start).unwrap();
        for uci in ["e2e4","c7c6","d2d4","d7d5","b1c3","d5e4","c3e4","g8f6"] {
            position=position.apply_uci(uci).unwrap();
        }
        let launch=alien_guidance(&position).expect("Alien Gambit launch guidance");
        assert_eq!(launch.0,"e4g5");
        position=position.apply_uci("e4g5").unwrap();
        position=position.apply_uci("h7h6").unwrap();
        let sacrifice=alien_guidance(&position).expect("mandatory sacrifice guidance");
        assert_eq!(sacrifice.0,"g5f7");
        assert!(sacrifice.1);
    }

    #[test]
    fn rust_san_formats_basic_moves_and_checkmate() {
        let start="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        let position=crate::live::position::Position::parse(start).unwrap();
        assert_eq!(san_for_uci(&position,"e2e4").as_deref(),Some("e4"));
        let after_e4=position.apply_uci("e2e4").unwrap();
        assert_eq!(san_for_uci(&after_e4,"e7e5").as_deref(),Some("e5"));
        let mut fool=position;
        for uci in ["f2f3","e7e5","g2g4"] {fool=fool.apply_uci(uci).unwrap();}
        assert_eq!(san_for_uci(&fool,"d8h4").as_deref(),Some("Qh4#"));
    }

    #[test]
    fn rust_quiescence_preserves_checkmate_at_the_search_horizon() {
        let checkmate=crate::live::position::Position::parse(
            "7k/6Q1/6K1/8/8/8/8/8 b - - 0 1"
        ).unwrap();
        let deadline=std::time::Instant::now()+std::time::Duration::from_secs(1);
        assert_eq!(fallback_quiesce(&checkmate, -100_000, 100_000, 0, deadline), -95_000);
    }

    #[test]
    fn rust_tactical_fallback_recognizes_rule_draw_positions() {
        let bare_kings=crate::live::position::Position::parse(
            "4k3/8/8/8/8/8/8/4K3 w - - 0 1"
        ).unwrap();
        assert!(fallback_insufficient_material(&bare_kings));
        let bishop_same_colour=crate::live::position::Position::parse(
            "4k3/8/8/8/8/8/2B5/4K3 w - - 0 1"
        ).unwrap();
        assert!(fallback_insufficient_material(&bishop_same_colour));
        let two_knights=crate::live::position::Position::parse(
            "4k3/8/8/8/8/8/2N1N3/4K3 w - - 0 1"
        ).unwrap();
        assert!(!fallback_insufficient_material(&two_knights));
        let fifty_move=crate::live::position::Position::parse(
            "4k3/8/8/8/8/8/8/4K3 w - - 100 51"
        ).unwrap();
        assert!(fallback_is_rule_draw(&fifty_move));
        let checkmate=crate::live::position::Position::parse(
            "7k/6Q1/6K1/8/8/8/8/8 b - - 100 51"
        ).unwrap();
        assert!(fallback_position_in_check(&checkmate));
        assert!(checkmate.legal_uci().is_empty());
        assert!(!fallback_is_rule_draw(&checkmate));
    }

    #[test]
    fn rust_quiescence_searches_quiet_check_evasions_instead_of_stand_pat() {
        let checked=crate::live::position::Position::parse(
            "4k3/8/8/8/8/8/4R3/4K3 b - - 0 1"
        ).unwrap();
        assert!(fallback_position_in_check(&checked));
        let evasions=fallback_quiescence_moves(&checked);
        assert!(!evasions.is_empty());
        assert!(evasions.iter().all(|uci| {
            let to=crate::live::position::parse_square(&uci[2..4]).unwrap();
            checked.board[to as usize]==b'.' && uci.len()==4
        }));
        assert_eq!(evasions.len(),checked.legal_uci().len());
    }

    #[test]
    fn rust_tactical_fallback_returns_legal_ranked_lines() {
        let start="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        let raw=fallback_tactical_search_json(start,100,2).unwrap();
        let result:serde_json::Value=serde_json::from_str(&raw).unwrap();
        let lines=result["lines"].as_array().unwrap();
        assert!(!lines.is_empty());
        assert!(lines.len()<=2);
        let position=crate::live::position::Position::parse(start).unwrap();
        for line in lines {
            let movement=line["move"].as_str().unwrap();
            assert!(position.apply_uci(movement).is_some());
            assert!(!line["san"].as_str().unwrap().is_empty());
        }
    }

    #[test]
    fn rust_catalogue_preserves_every_white_and_black_opening_line_as_legal() {
        let start="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        let white_keys=["italian","ruy_lopez","queens_gambit","london","english","vienna","scotch","kings_gambit","evans_gambit","four_knights","ponziani","alapin","smith_morra","grand_prix","catalan","jobava_london","trompowsky","reti","kia","nimzo_larsen","colle_system","alien_gambit","bongcloud","dog_gambit"];
        let black_keys=["sicilian","french","caro_kann","kings_indian","queens_gambit_declined","scandinavian","pirc","sicilian_najdorf","sicilian_dragon","accelerated_dragon","petrov","philidor","stafford","alekhine","modern","slav","queens_gambit_accepted","nimzo_indian","grunfeld","dutch","budapest"];
        assert_eq!(white_keys.len(),24);
        assert_eq!(black_keys.len(),21);
        let white_line_count:usize=white_keys.iter().map(|key|
            opening_catalogue_lines(true,key).unwrap().lines().count()).sum();
        let black_line_count:usize=black_keys.iter().map(|key|
            opening_catalogue_lines(false,key).unwrap().lines().count()).sum();
        assert_eq!(white_line_count,165);
        assert_eq!(black_line_count,44);
        for (white,keys) in [(true,white_keys.as_slice()),(false,black_keys.as_slice())] {
            for key in keys {
                let lines=opening_catalogue_lines(white,key).expect("catalogue key");
                assert!(!lines.is_empty(),"empty catalogue for {key}");
                for line in lines.lines() {
                    let mut position=crate::live::position::Position::parse(start).unwrap();
                    for uci in line.split_whitespace() {
                        position=position.apply_uci(uci).unwrap_or_else(||panic!("illegal {uci} in {key}"));
                    }
                }
            }
        }
    }
}


#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeFallbackTacticalSearch(
    mut env:JNIEnv<'_>,_class:JClass,fen:JString,movetime_ms:jint,multipv:jint
)->jstring {
    let fen:String=match env.get_string(&fen){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if fen.len()>160 {return std::ptr::null_mut();}
    core_log(&format!("engine.tactical_fallback.start movetime_ms={} multipv={} fen={}", movetime_ms, multipv, fen));
    let Some(result)=fallback_tactical_search_json(&fen,movetime_ms,multipv) else { core_log("engine.tactical_fallback.no_result"); return std::ptr::null_mut(); };
    core_log("engine.tactical_fallback.complete");
    env.new_string(result).map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeSanForMove(
    mut env:JNIEnv<'_>,_class:JClass,fen:JString,uci:JString
)->jstring {
    let fen:String=match env.get_string(&fen){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let uci:String=match env.get_string(&uci){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if fen.len()>160 || uci.len()>5 || !uci.is_ascii() {return std::ptr::null_mut();}
    let Some(position)=crate::live::position::Position::parse(&fen) else{return std::ptr::null_mut();};
    let Some(san)=san_for_uci(&position,&uci) else{return std::ptr::null_mut();};
    env.new_string(san).map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeClassifyOpeningGuidance(
    mut env:JNIEnv<'_>,_class:JClass,fen:JString,uci:JString,opening_key:JString
)->jstring {
    let fen:String=match env.get_string(&fen){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let uci:String=match env.get_string(&uci){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let key:String=match env.get_string(&opening_key){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if fen.len()>160 || !uci.is_ascii() || (uci.len()!=4 && uci.len()!=5) || key.len()>64 {return std::ptr::null_mut();}
    let Some(position)=crate::live::position::Position::parse(&fen) else{return std::ptr::null_mut();};
    let (brilliant,reason)=classify_opening_guidance(&position,&uci,&key);
    env.new_string(format!("{}\n{}",if brilliant {"BRILLIANT"} else {"BEST"},reason))
        .map_or(std::ptr::null_mut(),|value|value.into_raw())
}

const WHITE_OPENING_DISPLAY_ENTRIES: &[(&str, &str)] = &[
    ("", "None (Default)"),
    ("italian", "Italian Game (1.e4 e5 2.Nf3 Nc6 3.Bc4)"),
    ("ruy_lopez", "Ruy Lopez (1.e4 e5 2.Nf3 Nc6 3.Bb5)"),
    ("queens_gambit", "Queen's Gambit (1.d4 d5 2.c4)"),
    ("london", "London System (1.d4 ... 2.Bf4 3.e3)"),
    ("english", "English Opening (1.c4)"),
    ("vienna", "Vienna Game (1.e4 e5 2.Nc3)"),
    ("scotch", "Scotch Game (1.e4 e5 2.Nf3 Nc6 3.d4)"),
    ("kings_gambit", "King's Gambit (1.e4 e5 2.f4)"),
    ("evans_gambit", "Evans Gambit (1.e4 e5 2.Nf3 Nc6 3.Bc4 Bc5 4.b4)"),
    ("four_knights", "Four Knights — Four Knights (1.e4 e5 2.Nf3 Nc6 3.Nc3 Nf6)"),
    ("ponziani", "Ponziani Opening (1.e4 e5 2.Nf3 Nc6 3.c3)"),
    ("alapin", "Sicilian Alapin (1.e4 c5 2.c3)"),
    ("smith_morra", "Smith-Morra Gambit (1.e4 c5 2.d4 cxd4 3.c3)"),
    ("grand_prix", "Grand Prix Attack (1.e4 c5 2.Nc3 ... 3.f4)"),
    ("catalan", "Catalan Opening (1.d4 Nf6 2.c4 e6 3.g3)"),
    ("jobava_london", "Jobava London (1.d4 ... 2.Nc3 3.Bf4)"),
    ("trompowsky", "Trompowsky Attack (1.d4 Nf6 2.Bg5)"),
    ("reti", "Réti Opening (1.Nf3 d5 2.c4)"),
    ("kia", "King's Indian Attack (1.Nf3 ... 2.g3 3.Bg2)"),
    ("nimzo_larsen", "Nimzo-Larsen Attack (1.b3)"),
    ("colle_system", "Colle System (1.d4 d5 2.Nf3 Nf6 3.e3)"),
    ("alien_gambit", "Alien Gambit — Forced Knight Sacrifice (Ng5 → Nxf7!!)"),
    ("bongcloud", "Bongcloud — Troll (1.e4 ... 2.Ke2)"),
    ("dog_gambit", "Dog Gambit — Troll (1.c3 ... 2.Na3 3.Nc2)"),
];

const BLACK_OPENING_DISPLAY_ENTRIES: &[(&str, &str)] = &[
    ("", "None (Default)"),
    ("sicilian", "Sicilian Defense (1.e4 c5)"),
    ("french", "French Defense (1.e4 e6 2...d5)"),
    ("caro_kann", "Caro-Kann Defense (1.e4 c6 2...d5)"),
    ("kings_indian", "King's Indian Defense (1...Nf6 2...g6 3...Bg7)"),
    ("queens_gambit_declined", "Queen's Gambit Declined (1.d4 d5 2...e6)"),
    ("scandinavian", "Scandinavian Defense (1.e4 d5)"),
    ("pirc", "Pirc Defense (1...d6 2...Nf6 3...g6)"),
    ("sicilian_najdorf", "Sicilian Najdorf (1.e4 c5 ... 5...a6)"),
    ("sicilian_dragon", "Sicilian Dragon — Dragon (1.e4 c5 ... 5...g6)"),
    ("accelerated_dragon", "Accelerated Dragon — Accelerated Dragon (1.e4 c5 2.Nf3 Nc6 3.d4 cxd4 4.Nxd4 g6)"),
    ("petrov", "Petrov — Petrov Defense (1.e4 e5 2.Nf3 Nf6)"),
    ("philidor", "Philidor Defense (1.e4 e5 2.Nf3 d6)"),
    ("stafford", "Stafford Gambit (1.e4 e5 2.Nf3 Nf6 3.Nxe5 Nc6)"),
    ("alekhine", "Alekhine Defense (1.e4 Nf6)"),
    ("modern", "Modern Defense (1.e4 g6 2.d4 Bg7)"),
    ("slav", "Slav Defense (1.d4 d5 2.c4 c6)"),
    ("queens_gambit_accepted", "Queen's Gambit Accepted (1.d4 d5 2.c4 dxc4)"),
    ("nimzo_indian", "Nimzo-Indian Defense (1.d4 Nf6 2.c4 e6 3.Nc3 Bb4)"),
    ("grunfeld", "Grünfeld Defense (1.d4 Nf6 2.c4 g6 3.Nc3 d5)"),
    ("dutch", "Dutch Defense — Dutch Defense (1.d4 f5)"),
    ("budapest", "Budapest Gambit (1.d4 Nf6 2.c4 e5)"),
];

fn opening_display_entries_json(white: bool) -> String {
    let entries = if white {
        WHITE_OPENING_DISPLAY_ENTRIES
    } else {
        BLACK_OPENING_DISPLAY_ENTRIES
    };
    let warning_keys = ["alien_gambit", "bongcloud", "dog_gambit"];
    serde_json::Value::Array(entries.iter().map(|(key, label)| {
        serde_json::json!({
            "key": key,
            "label": label,
            "warning": warning_keys.contains(key)
        })
    }).collect()).to_string()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeOpeningEntries(
    mut env: JNIEnv<'_>, _class: JClass<'_>, white: jboolean
) -> jstring {
    env.new_string(opening_display_entries_json(white == JNI_TRUE))
        .map_or(std::ptr::null_mut(), |value| value.into_raw())
}

fn opening_preference_payload(
    fen: &str,
    opening_key: &str,
    mode: &str,
    has_suggestions: bool,
) -> Option<String> {
    use crate::live::position::Position;
    if fen.len() > 160 || opening_key.len() > 64 || !fen.is_ascii() || !opening_key.is_ascii() ||
        (mode != "candidate" && mode != "apply") {
        return None;
    }
    let position = Position::parse(fen)?;
    let candidate_mode = mode == "candidate";
    let mut movement: Option<String> = None;
    let mut brilliant = false;
    let mut reason: Option<String> = None;

    if !opening_key.is_empty() && position.fullmove <= 16 {
        if let Some(lines) = opening_catalogue_lines(position.white_to_move, opening_key) {
            if let Some(book_move) = preferred_opening_move(fen, lines) {
                let (is_brilliant, guidance_reason) =
                    classify_opening_guidance(&position, &book_move, opening_key);
                movement = Some(book_move);
                brilliant = is_brilliant;
                reason = Some(guidance_reason);
            }
        }
    }

    if movement.is_none() && opening_key == "alien_gambit" && position.white_to_move &&
        (!candidate_mode || position.fullmove <= 16) {
        if let Some((guided_move, is_brilliant, guidance_reason)) = alien_guidance(&position) {
            movement = Some(guided_move);
            brilliant = is_brilliant;
            reason = Some(guidance_reason);
        }
    }

    let force_single = !candidate_mode && movement.is_none() &&
        opening_key == "alien_gambit" &&
        keep_single_alien_arrow(&position, has_suggestions);
    let san = movement.as_deref().and_then(|uci| san_for_uci(&position, uci));

    Some(serde_json::json!({
        "move": movement,
        "san": san,
        "brilliant": brilliant,
        "reason": reason,
        "force_single": force_single
    }).to_string())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeOpeningPreference(
    mut env: JNIEnv<'_>, _class: JClass<'_>, fen: JString<'_>,
    opening_key: JString<'_>, mode: JString<'_>, has_suggestions: jboolean
) -> jstring {
    let fen: String = match env.get_string(&fen) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let opening_key: String = match env.get_string(&opening_key) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let mode: String = match env.get_string(&mode) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(payload) = opening_preference_payload(
        &fen, &opening_key, &mode, has_suggestions == JNI_TRUE
    ) else { return std::ptr::null_mut(); };
    env.new_string(payload).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAlienGambitGuidance(
    mut env:JNIEnv<'_>,_class:JClass,fen:JString
)->jstring {
    let fen:String=match env.get_string(&fen){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if fen.len()>160 {return std::ptr::null_mut();}
    let Some(position)=crate::live::position::Position::parse(&fen) else{return std::ptr::null_mut();};
    let Some((uci,brilliant,reason))=alien_guidance(&position) else{return std::ptr::null_mut();};
    let encoded=format!("{}\n{}\n{}",uci,if brilliant {"BRILLIANT"} else {"BEST"},reason);
    env.new_string(encoded).map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeOpeningLines(
    mut env:JNIEnv<'_>,_class:JClass,white:jboolean,key:JString
)->jstring {
    let key:String=match env.get_string(&key){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let Some(lines)=opening_catalogue_lines(white==JNI_TRUE,&key) else{return std::ptr::null_mut();};
    env.new_string(lines).map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativePreferredOpeningMove(
    mut env:JNIEnv<'_>,_class:JClass,fen:JString,lines:JString
)->jstring {
    let fen:String=match env.get_string(&fen){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let lines:String=match env.get_string(&lines){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let Some(movement)=preferred_opening_move(&fen,&lines) else { return std::ptr::null_mut(); };
    env.new_string(movement).map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeMoveQualityTrackingDecision(
    mut env:JNIEnv<'_>,_class:JClass,user_move_index:jint,move_count:jint,
    analysis_matches_position:jboolean,has_evaluation:jboolean,board_changed:jboolean,
    duckfusion_correction:jboolean,status:JString,pending_after_matches:jboolean,
    submitted_generation_matches:jboolean
)->jstring {
    let status:String=match env.get_string(&status){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if status.len()>64 || move_count<0 || move_count>128 {return std::ptr::null_mut();}
    let (start,preserve)=move_quality_tracking_decision(
        user_move_index,move_count as usize,analysis_matches_position==JNI_TRUE,
        has_evaluation==JNI_TRUE,board_changed==JNI_TRUE,duckfusion_correction==JNI_TRUE,
        &status,pending_after_matches==JNI_TRUE,submitted_generation_matches==JNI_TRUE
    );
    env.new_string(format!("{}\n{}",if start {"1"} else {"0"},if preserve {"1"} else {"0"}))
        .map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeAcceptedPositionStatus(
    mut env:JNIEnv<'_>,_class:JClass,white_to_move:jboolean,player_is_white:jboolean,thinking_level:JString
)->jstring {
    let level:String=match env.get_string(&thinking_level){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if level.len()>16 {return std::ptr::null_mut();}
    let status=accepted_position_status(white_to_move==JNI_TRUE,player_is_white==JNI_TRUE,&level);
    env.new_string(status).map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeClassifyUserMoves(
    mut env:JNIEnv<'_>,_class:JClass,previous_fen:JString,moves:JString,player_side:JString,
    orientation:JString,duckfusion_correction:jboolean
)->jstring {
    let previous_fen:String=match env.get_string(&previous_fen){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let moves:String=match env.get_string(&moves){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let player_side:String=match env.get_string(&player_side){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let orientation:String=match env.get_string(&orientation){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if previous_fen.len()>160 || player_side.len()>16 || orientation.len()>16 {return std::ptr::null_mut();}
    let Some((player_white,index))=classify_user_move_ownership(
        &previous_fen,&moves,&player_side,&orientation,duckfusion_correction==JNI_TRUE
    ) else{return std::ptr::null_mut();};
    env.new_string(format!("{}\n{}",if player_white {"1"} else {"0"},index))
        .map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeIsValidPosition(
    mut env:JNIEnv<'_>,_class:JClass,board:JString,white:jboolean
)->jboolean {
    let board:String=match env.get_string(&board){Ok(v)=>v.into(),Err(_)=>return JNI_FALSE};
    if is_valid_chess_position(&board,white==JNI_TRUE) {JNI_TRUE} else {JNI_FALSE}
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeFormatFen(
    mut env:JNIEnv<'_>,_class:JClass,board:JString,white:jboolean,castling:jint,
    ep_square:jint,halfmove:jint,fullmove:jint
)->jstring {
    let board:String=match env.get_string(&board){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let Some(fen)=format_fen_from_board(&board,white==JNI_TRUE,castling,ep_square,halfmove,fullmove) else {
        return std::ptr::null_mut();
    };
    env.new_string(fen).map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativePositionKey(
    mut env:JNIEnv<'_>,_class:JClass,board:JString,white:jboolean
)->jstring {
    let board:String=match env.get_string(&board){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if board.len()!=64 || !board.is_ascii() || !board.bytes().all(|p| b".PNBRQKpnbrqk".contains(&p)) {
        return std::ptr::null_mut();
    }
    let Some(key)=position_key_from_board(&board,white==JNI_TRUE) else { return std::ptr::null_mut(); };
    env.new_string(key).map_or(std::ptr::null_mut(),|value|value.into_raw())
}

#[cfg(test)]
mod opening_preference_tests {
    use super::opening_preference_payload;

    const START: &str = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    #[test]
    fn opening_display_metadata_is_rust_owned_and_preserves_the_android_menu() {
        let white: serde_json::Value =
            serde_json::from_str(&super::opening_display_entries_json(true)).unwrap();
        let black: serde_json::Value =
            serde_json::from_str(&super::opening_display_entries_json(false)).unwrap();
        assert_eq!(white.as_array().unwrap().len(), 25);
        assert_eq!(black.as_array().unwrap().len(), 22);
        assert_eq!(white[1]["key"], "italian");
        assert_eq!(white[22]["key"], "alien_gambit");
        assert_eq!(black[1]["key"], "sicilian");
        assert_eq!(black[0]["label"], "None (Default)");
        let warnings = white.as_array().unwrap().iter()
            .chain(black.as_array().unwrap().iter())
            .filter(|entry| entry["warning"] == true)
            .map(|entry| entry["key"].as_str().unwrap())
            .collect::<Vec<_>>();
        assert_eq!(warnings, vec!["alien_gambit", "bongcloud", "dog_gambit"]);
    }

    #[test]
    fn opening_preference_returns_the_native_book_move() {
        let payload = opening_preference_payload(START, "italian", "apply", false).unwrap();
        let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(value["move"], "e2e4");
        assert_eq!(value["reason"], "In opening book");
        assert_eq!(value["force_single"], false);
    }

    #[test]
    fn empty_opening_has_no_native_preference() {
        let payload = opening_preference_payload(START, "", "apply", true).unwrap();
        let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert!(value["move"].is_null());
        assert_eq!(value["force_single"], false);
    }

    #[test]
    fn invalid_fen_is_rejected_instead_of_using_a_kotlin_decision_path() {
        assert!(opening_preference_payload("not-a-fen", "italian", "apply", true).is_none());
    }
}

#[cfg(test)]
mod position_key_tests {
    use super::*;
    #[test]
    fn rust_fen_formatter_preserves_position_metadata() {
        let board="RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        assert_eq!(format_fen_from_board(board,true,15,-1,0,1).as_deref(),
            Some("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"));
        assert_eq!(format_fen_from_board(board,false,0,20,17,8).as_deref(),
            Some("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR b - e3 17 8"));
        assert!(format_fen_from_board("invalid",true,0,-1,0,1).is_none());
    }

    #[test]
    fn position_key_uses_board_and_side_only() {
        let board="RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        assert_eq!(position_key_from_board(board,true).as_deref(),
            Some("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w"));
        assert_eq!(position_key_from_board(board,false).as_deref(),
            Some("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR b"));
        assert!(position_key_from_board("invalid",true).is_none());
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeParseFen(
    mut env:JNIEnv<'_>,_class:JClass,fen:JString
)->jni::sys::jlongArray {
    let fen:String=match env.get_string(&fen){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let Some((board,white,castle,ep,half,full))=parse_fen_compatible_rust(&fen) else {return std::ptr::null_mut();};
    let mut values=Vec::<jlong>::with_capacity(69);
    values.extend(board.iter().map(|p|*p as jlong));
    values.push(if white {1}else{0}); values.push(castle as jlong);
    values.push(ep as jlong); values.push(half as jlong); values.push(full as jlong);
    let out=match env.new_long_array(69){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_long_array_region(&out,0,&values).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}

#[cfg(test)]
mod compatible_fen_parser_tests {
    use super::*;
    #[test]
    fn parses_standard_and_partial_fen_like_kotlin() {
        let (board,white,castle,ep,half,full)=parse_fen_compatible_rust(
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        ).unwrap();
        assert_eq!(board[4],b'K'); assert!(white); assert_eq!(castle,15);
        assert_eq!(ep,-1); assert_eq!(half,0); assert_eq!(full,1);
        let (_,white,castle,ep,half,full)=parse_fen_compatible_rust(
            "8/8/8/8/8/8/8/8 b Kxq e3 invalid 0"
        ).unwrap();
        assert!(!white); assert_eq!(castle,9); assert_eq!(ep,20);
        assert_eq!(half,0); assert_eq!(full,1);
    }
    #[test]
    fn rejects_invalid_rank_width_and_piece_tokens() {
        assert!(parse_fen_compatible_rust("9/8/8/8/8/8/8/8").is_none());
        assert!(parse_fen_compatible_rust("8/8/8/8/8/8/8/7X").is_none());
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeApplyMove(
    mut env:JNIEnv<'_>,_class:JClass,board:JString,white:jboolean,castling:jint,ep_square:jint,
    halfmove:jint,fullmove:jint,from:jint,to:jint,promotion:jchar
)->jlongArray {
    let board:String=match env.get_string(&board){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    if from<0||to<0{return std::ptr::null_mut();}
    let Some((next,next_white,next_castle,next_ep,next_half,next_full))=
        apply_position_move(board.as_bytes(),white==JNI_TRUE,castling,ep_square,halfmove,fullmove,from as usize,to as usize,promotion as u8) else {
            return std::ptr::null_mut();
        };
    let mut values=Vec::<jlong>::with_capacity(69);
    values.extend(next.iter().map(|p|*p as jlong));
    values.push(if next_white{1}else{0});
    values.push(next_castle as jlong);values.push(next_ep as jlong);
    values.push(next_half as jlong);values.push(next_full as jlong);
    let out=match env.new_long_array(values.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_long_array_region(&out,0,&values).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}


#[derive(Clone)]
struct ExactSearchNode {
    board:[u8;64],
    white:bool,
    castle:i32,
    ep:i32,
    moves:Vec<(usize,usize,u8)>,
}
fn color_masks(board:&[u8;64])->(u64,u64) {
    let(mut white,mut black)=(0u64,0u64);
    for (sq,p) in board.iter().copied().enumerate() {
        if p==b'.'{continue;}
        if p.is_ascii_uppercase(){white|=1u64<<sq;}else{black|=1u64<<sq;}
    }
    (white,black)
}
fn find_exact_paths(
    board:&[u8],white:bool,castle:i32,ep:i32,target:&[u8],max_plies:usize
)->Vec<Vec<(usize,usize,u8)>> {
    if board.len()!=64 || target.len()!=64 ||
       !board.iter().all(|p|b".PNBRQKpnbrqk".contains(p)) ||
       !target.iter().all(|p|b".PNBRQKpnbrqk".contains(p)) {return Vec::new();}
    let mut current=[b'.';64];current.copy_from_slice(board);
    let mut target_board=[b'.';64];target_board.copy_from_slice(target);
    let (target_white,target_black)=color_masks(&target_board);
    let mut frontier=vec![ExactSearchNode{board:current,white,castle,ep,moves:Vec::new()}];
    let depth_limit=max_plies.clamp(1,4);
    for depth in 1..=depth_limit {
        let rem=depth_limit-depth;
        let mut next=Vec::<ExactSearchNode>::with_capacity(4500);
        let mut found=Vec::<Vec<(usize,usize,u8)>>::new();
        'nodes: for parent in frontier.iter() {
            for mv in legal_moves(&parent.board,parent.white,parent.castle,parent.ep) {
                let Some((next_board,next_white,next_castle,next_ep,_,_))=
                    apply_position_move(&parent.board,parent.white,parent.castle,parent.ep,0,1,mv.0,mv.1,mv.2) else {continue;};
                let (w,b)=color_masks(&next_board);
                let diff=((w^target_white).count_ones()+(b^target_black).count_ones()) as usize;
                let mut path=parent.moves.clone();path.push(mv);
                if diff==0 && next_board==target_board {
                    found.push(path);
                    if found.len()>=512 {break 'nodes;}
                } else if rem>0 && diff<=4*rem && next.len()<4500 {
                    next.push(ExactSearchNode{board:next_board,white:next_white,castle:next_castle,ep:next_ep,moves:path});
                }
            }
        }
        if !found.is_empty(){return found;}
        frontier=next;
        if frontier.is_empty(){break;}
    }
    Vec::new()
}
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeFindExactPaths(
    mut env:JNIEnv<'_>,_class:JClass,board:JString,white:jboolean,castle:jint,ep:jint,target:JString,max_plies:jint
)->jni::sys::jintArray {
    let board:String=match env.get_string(&board){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let target:String=match env.get_string(&target){Ok(v)=>v.into(),Err(_)=>return std::ptr::null_mut()};
    let paths=find_exact_paths(board.as_bytes(),white==JNI_TRUE,castle,ep,target.as_bytes(),max_plies.max(1) as usize);
    let mut values=Vec::<jint>::new();
    values.push(paths.len() as jint);
    for path in paths {
        values.push(path.len() as jint);
        for (from,to,promo) in path {
            values.push(from as jint);values.push(to as jint);values.push(promo as jint);
        }
    }
    let out=match env.new_int_array(values.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_int_array_region(&out,0,&values).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}

fn score_legal_visual_candidate(
    candidate: &[u8; 64],
    observed: &[u8],
    white_mask: u64,
    black_mask: u64,
    costs: &[f32],
) -> Option<f32> {
    if costs.len() != 64 * RECOGNITION_CLASSES.len() || white_mask & black_mask != 0 {
        return None;
    }
    let occupied = white_mask | black_mask;
    let mut changed = 0usize;
    let mut score = 0.0f32;
    for square in 0..64 {
        let expected = candidate[square];
        if expected != observed[square] { changed += 1; }
        let bit = 1u64 << square;
        let is_occupied = occupied & bit != 0;
        let observed_piece = observed[square];
        // Occupancy/color evidence and the raw piece labels must agree before any correction.
        if (observed_piece != b'.') != is_occupied { return None; }
        if observed_piece != b'.' &&
            (white_mask & bit != 0) != observed_piece.is_ascii_uppercase() {
            return None;
        }
        if expected == b'.' {
            if is_occupied { return None; }
            continue;
        }
        if !is_occupied { return None; }
        let white_piece = expected.is_ascii_uppercase();
        if (white_mask & bit != 0) != white_piece { return None; }
        let class = class_index(expected)?;
        let expected_cost = costs[square * 13 + class];
        if !expected_cost.is_finite() || expected_cost >= f32::MAX / 2.0 { return None; }
        let mut best_cost = f32::MAX;
        for class_slot in 1..13 {
            let piece = RECOGNITION_CLASSES[class_slot];
            if piece.is_ascii_uppercase() != white_piece { continue; }
            let cost = costs[square * 13 + class_slot];
            if cost.is_finite() && cost < best_cost { best_cost = cost; }
        }
        if best_cost >= f32::MAX / 2.0 { return None; }
        let relative_gap = (expected_cost - best_cost).max(0.0) / (best_cost.abs() + 0.02);
        // A legal continuation may resolve a genuinely ambiguous piece class, but it must
        // never override a visually decisive classification.
        if expected != observed[square] && relative_gap > 0.85 { return None; }
        score += relative_gap.min(4.0);
    }
    if changed == 0 || changed > 8 { return None; }
    let mean_gap = score / changed as f32;
    if mean_gap > 0.70 { return None; }
    Some(mean_gap + changed as f32 * 0.005)
}

fn select_legal_visual_position(
    board: &[u8],
    white: bool,
    castle: i32,
    ep: i32,
    observed: &[u8],
    white_mask: u64,
    black_mask: u64,
    costs: &[f32],
    motion_hints: &[i32],
    max_plies: usize,
) -> Option<[u8; 64]> {
    if board.len() != 64 || observed.len() != 64 || costs.len() != 64 * 13 ||
       !board.iter().all(|p| b".PNBRQKpnbrqk".contains(p)) ||
       !observed.iter().all(|p| b".PNBRQKpnbrqk".contains(p)) ||
       white_mask & black_mask != 0 || motion_hints.len() % 3 != 0 {
        return None;
    }
    if board == observed { return None; }
    // Preserve a visually exact observation whenever the legal path search can explain it.
    if !find_exact_paths(board, white, castle, ep, observed, max_plies).is_empty() {
        return None;
    }
    let mut current = [b'.'; 64];
    current.copy_from_slice(board);
    let mut frontier = vec![ExactSearchNode {
        board: current, white, castle, ep, moves: Vec::new()
    }];
    let mut best: Option<(f32, [u8; 64])> = None;
    let depth_limit = max_plies.clamp(1, 2);
    for depth in 1..=depth_limit {
        let mut next = Vec::<ExactSearchNode>::with_capacity(1024);
        for parent in frontier.iter() {
            for mv in legal_moves(&parent.board, parent.white, parent.castle, parent.ep) {
                let Some((next_board, next_white, next_castle, next_ep, _, _)) =
                    apply_position_move(&parent.board, parent.white, parent.castle, parent.ep,
                        0, 1, mv.0, mv.1, mv.2) else { continue; };
                if next_board.as_slice() == observed { return None; }
                let mut path = parent.moves.clone();
                path.push(mv);
                if let Some(mut score) = score_legal_visual_candidate(
                    &next_board, observed,
                    white_mask, black_mask, costs
                ) {
                    let mut motion_bonus = 0.0f32;
                    for (from, to, _) in path.iter() {
                        for hint in motion_hints.chunks_exact(3) {
                            if hint[0] == *from as i32 && hint[1] == *to as i32 {
                                motion_bonus = motion_bonus.max((hint[2].clamp(0, 1000) as f32 / 1000.0) * 0.08);
                            }
                        }
                    }
                    score += (depth.saturating_sub(1) as f32) * 0.04;
                    score = (score - motion_bonus).max(0.0);
                    if best.as_ref().map_or(true, |(best_score, _)| score < *best_score) {
                        best = Some((score, next_board));
                    }
                }
                if depth < depth_limit && next.len() < 4500 {
                    next.push(ExactSearchNode {
                        board: next_board, white: next_white, castle: next_castle,
                        ep: next_ep, moves: path
                    });
                }
            }
        }
        frontier = next;
        if frontier.is_empty() { break; }
    }
    best.map(|(_, board)| board)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeSelectLegalVisualPosition(
    mut env: JNIEnv<'_>, _class: JClass,
    current_board: JString, white_to_move: jboolean, castling: jint, ep_square: jint,
    observed_board: JString, white_mask: jlong, black_mask: jlong,
    class_costs: JFloatArray, motion_hints: JIntArray, max_plies: jint,
) -> jstring {
    let current: String = match env.get_string(&current_board) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let observed: String = match env.get_string(&observed_board) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    if current.len() != 64 || observed.len() != 64 ||
       env.get_array_length(&class_costs).unwrap_or(-1) != 64 * 13 {
        return std::ptr::null_mut();
    }
    let hint_len = env.get_array_length(&motion_hints).unwrap_or(-1);
    if hint_len < 0 || hint_len > 12 || hint_len % 3 != 0 { return std::ptr::null_mut(); }
    let mut costs = vec![f32::MAX; 64 * 13];
    let mut hints = vec![0i32; hint_len as usize];
    if env.get_float_array_region(&class_costs, 0, &mut costs).is_err() ||
       (!hints.is_empty() && env.get_int_array_region(&motion_hints, 0, &mut hints).is_err()) {
        return std::ptr::null_mut();
    }
    let Some(selected) = select_legal_visual_position(
        current.as_bytes(), white_to_move == JNI_TRUE, castling, ep_square,
        observed.as_bytes(), white_mask as u64, black_mask as u64,
        &costs, &hints, max_plies.max(1) as usize
    ) else { return std::ptr::null_mut(); };
    match std::str::from_utf8(&selected) {
        Ok(value) => match env.new_string(value) { Ok(output) => output.into_raw(), Err(_) => std::ptr::null_mut() },
        Err(_) => std::ptr::null_mut(),
    }
}

const VISION_BOARD_SIZE:usize=384;
const VISION_STEP:usize=48;
const VISION_SIG:usize=36;
const VISION_SIG_AREA:usize=VISION_SIG*VISION_SIG;
const VISION_SIG_STRIDE:usize=VISION_SIG_AREA*2;
const VISION_CANONICAL_PIXELS:usize=VISION_BOARD_SIZE*VISION_BOARD_SIZE;

fn median_values(values:&mut [f32])->f32 {
    if values.is_empty(){return 0.0;}
    values.sort_by(f32::total_cmp);
    let mid=values.len()/2;
    if values.len()%2==0 {0.5*(values[mid-1]+values[mid])} else {values[mid]}
}
fn vision_sample_background(
    canonical:&[i32],mask:&[u8],square:usize,out_bgr:&mut [f32;3],
    bbuf:&mut [f32],gbuf:&mut [f32],rbuf:&mut [f32]
)->usize {
    let y0=(square/8)*VISION_STEP;
    let x0=(square%8)*VISION_STEP;
    let top_dy_start=(3*VISION_STEP)/48;
    let top_dy_end=(6*VISION_STEP)/48;
    let top_dx_start=(10*VISION_STEP)/48;
    let top_dx_end=(37*VISION_STEP)/48;
    let side_dy_start=(12*VISION_STEP)/48;
    let side_dy_end=(30*VISION_STEP)/48;
    let left_dx_start=(3*VISION_STEP)/48;
    let left_dx_end=(6*VISION_STEP)/48;
    let right_dx_start=(41*VISION_STEP)/48;
    let right_dx_end=(44*VISION_STEP)/48;
    let mut collect=|ignore_mask:bool|->usize {
        let mut count=0usize;
        for dy in top_dy_start..=top_dy_end {
            let row=(y0+dy)*VISION_BOARD_SIZE+x0;
            for dx in top_dx_start..=top_dx_end {
                let idx=row+dx;
                if !ignore_mask&&!mask.is_empty()&&mask[idx]!=0{continue;}
                let c=canonical[idx] as u32;
                bbuf[count]=(c&255) as f32;gbuf[count]=((c>>8)&255) as f32;rbuf[count]=((c>>16)&255) as f32;
                count+=1;
            }
        }
        for dy in side_dy_start..=side_dy_end {
            let row=(y0+dy)*VISION_BOARD_SIZE+x0;
            for dx in left_dx_start..=left_dx_end {
                let idx=row+dx;
                if !ignore_mask&&!mask.is_empty()&&mask[idx]!=0{continue;}
                let c=canonical[idx] as u32;
                bbuf[count]=(c&255) as f32;gbuf[count]=((c>>8)&255) as f32;rbuf[count]=((c>>16)&255) as f32;
                count+=1;
            }
            for dx in right_dx_start..=right_dx_end {
                let idx=row+dx;
                if !ignore_mask&&!mask.is_empty()&&mask[idx]!=0{continue;}
                let c=canonical[idx] as u32;
                bbuf[count]=(c&255) as f32;gbuf[count]=((c>>8)&255) as f32;rbuf[count]=((c>>16)&255) as f32;
                count+=1;
            }
        }
        count
    };
    let mut n=collect(false);
    let unmasked=n;
    if n<6&&!mask.is_empty(){n=collect(true);}
    if n==0 {out_bgr[0]=128.0;out_bgr[1]=128.0;out_bgr[2]=128.0;return 0;}
    out_bgr[0]=median_values(&mut bbuf[..n]);
    out_bgr[1]=median_values(&mut gbuf[..n]);
    out_bgr[2]=median_values(&mut rbuf[..n]);
    unmasked
}
fn vision_extract_color_features(
    canonical:&[i32],signature_data:&[f32],mask:&[u8]
)->Option<[f32;256]> {
    if canonical.len()!=VISION_CANONICAL_PIXELS || signature_data.len()!=64*VISION_SIG_STRIDE ||
       (!mask.is_empty()&&mask.len()!=VISION_CANONICAL_PIXELS){return None;}
    let mut labs=vec![0.0f32;VISION_CANONICAL_PIXELS*3];
    for (i,p) in canonical.iter().copied().enumerate() {
        let lab=argb_to_lab(p);
        labs[i*3]=lab[0];labs[i*3+1]=lab[1];labs[i*3+2]=lab[2];
    }
    let mut output=[0.0f32;256];
    let margin=std::cmp::max(5,VISION_STEP/6);
    let center_px=(VISION_STEP-1) as f32*0.5;
    let dot_inner_r2=(6.8*VISION_STEP as f32/48.0).powi(2);
    let ring_min_r2=(8.5*VISION_STEP as f32/48.0).powi(2);
    let ring_max_r2=(16.5*VISION_STEP as f32/48.0).powi(2);
    let sig_center=(VISION_SIG-1) as f32*0.5;
    let max_scan_pts=(VISION_SIG-8)*(VISION_SIG-8);
    for idx in 0..64 {
        let y0=(idx/8)*VISION_STEP;
        let x0=(idx%8)*VISION_STEP;
        let sig_base=idx*VISION_SIG_STRIDE;
        let sig=&signature_data[sig_base..sig_base+VISION_SIG_STRIDE];
        let mut bg_bgr=[0.0f32;3];
        let mut bg_b=vec![0.0f32;320];let mut bg_g=vec![0.0f32;320];let mut bg_r=vec![0.0f32;320];
        vision_sample_background(canonical,mask,idx,&mut bg_bgr,&mut bg_b,&mut bg_g,&mut bg_r);
        let bg_rgb=((bg_bgr[2].round().clamp(0.0,255.0) as u32)<<16)|
            ((bg_bgr[1].round().clamp(0.0,255.0) as u32)<<8)|
            (bg_bgr[0].round().clamp(0.0,255.0) as u32);
        let bg_lab=argb_to_lab(bg_rgb as i32);
        let mut lab_buf=vec![0.0f32;VISION_STEP*VISION_STEP*3];
        let mut diffs=Vec::<f32>::with_capacity(VISION_STEP*VISION_STEP);
        let(mut center_total,mut center_fg,mut ring_total,mut ring_fg,mut ring_strong_fg)=(0usize,0usize,0usize,0usize,0usize);
        for dy in 0..VISION_STEP {
            let gy=y0+dy;let rdy=dy as f32-center_px;
            for dx in 0..VISION_STEP {
                let gx=x0+dx;
                let off=(dy*VISION_STEP+dx)*3;
                let p_off=(gy*VISION_BOARD_SIZE+gx)*3;
                lab_buf[off]=labs[p_off];lab_buf[off+1]=labs[p_off+1];lab_buf[off+2]=labs[p_off+2];
                let pix_idx=gy*VISION_BOARD_SIZE+gx;
                if !mask.is_empty()&&mask[pix_idx]!=0{continue;}
                let dl=lab_buf[off]-bg_lab[0];let da=lab_buf[off+1]-bg_lab[1];let db=lab_buf[off+2]-bg_lab[2];
                let de=(dl*dl+da*da+db*db).sqrt();
                if dy>=margin&&dy<VISION_STEP-margin&&dx>=margin&&dx<VISION_STEP-margin{diffs.push(de);}
                let rdx=dx as f32-center_px;let r2=rdx*rdx+rdy*rdy;
                if r2<=dot_inner_r2 {
                    center_total+=1;if de>=12.0{center_fg+=1;}
                } else if r2>=ring_min_r2&&r2<=ring_max_r2 {
                    ring_total+=1;if de>=12.0{ring_fg+=1;}if de>=18.0{ring_strong_fg+=1;}
                }
            }
        }
        diffs.sort_by(f32::total_cmp);
        let p80=if diffs.is_empty(){0.0}else{diffs[((diffs.len() as f32*0.80) as usize).min(diffs.len()-1)]};
        let mut edge_sum=0.0f32;
        for k in VISION_SIG_AREA..VISION_SIG_STRIDE{edge_sum+=sig[k];}
        let mut raw_occ=p80*0.02+(edge_sum/VISION_SIG_AREA as f32)*2.5;
        if center_total>=32&&ring_total>=120&&center_fg>=6 {
            let ring_frac=ring_fg as f32/ring_total as f32;
            if ring_frac<0.035&&ring_strong_fg<=4 {
                let mut re=0.0f32;let mut rc=0usize;
                for sy in 3..VISION_SIG-3 {let sdy=sy as f32-sig_center;
                    for sx in 3..VISION_SIG-3 {let sdx=sx as f32-sig_center;let sr2=sdx*sdx+sdy*sdy;
                        if sr2>=48.0&&sr2<=185.0 {re+=sig[VISION_SIG_AREA+sy*VISION_SIG+sx];rc+=1;}
                    }
                }
                if rc>0&&(re/(rc as f32))<0.035{raw_occ=raw_occ.min(0.02);}
            }
        }
        output[idx]=raw_occ;

        let mut inner_edges=Vec::<f32>::with_capacity(max_scan_pts);
        for sy in 4..VISION_SIG-4 {for sx in 4..VISION_SIG-4 {
            inner_edges.push(sig[VISION_SIG_AREA+sy*VISION_SIG+sx]);
        }}
        inner_edges.sort_by(f32::total_cmp);
        let p82=if inner_edges.is_empty(){0.0}else{inner_edges[((inner_edges.len() as f32*0.82) as usize).min(inner_edges.len()-1)]};
        let threshold=0.14f32.max(p82*0.55);
        let(mut scan_l,mut scan_a,mut scan_b,mut scan_diff)=(Vec::<f32>::with_capacity(max_scan_pts),Vec::<f32>::with_capacity(max_scan_pts),Vec::<f32>::with_capacity(max_scan_pts),Vec::<f32>::with_capacity(max_scan_pts));
        for sy in 4..VISION_SIG-4 {
            let mut first=-1i32;let mut last=-1i32;
            for sx in 4..VISION_SIG-4 {
                if sig[VISION_SIG_AREA+sy*VISION_SIG+sx]>=threshold {
                    if first<0{first=sx as i32;}last=sx as i32;
                }
            }
            if first<0||last-first<5{continue;}
            let dy=(((sy as f32+0.5)*VISION_STEP as f32/VISION_SIG as f32) as usize).min(VISION_STEP-1);
            for sx in (first as usize+2)..(last as usize-1) {
                let dx=(((sx as f32+0.5)*VISION_STEP as f32/VISION_SIG as f32) as usize).min(VISION_STEP-1);
                let pix_idx=(y0+dy)*VISION_BOARD_SIZE+x0+dx;
                if !mask.is_empty()&&mask[pix_idx]!=0{continue;}
                let off=(dy*VISION_STEP+dx)*3;
                let l=lab_buf[off];let a=lab_buf[off+1];let b=lab_buf[off+2];
                let dl=l-bg_lab[0];let da=a-bg_lab[1];let db=b-bg_lab[2];
                scan_l.push(l);scan_a.push(a);scan_b.push(b);scan_diff.push((dl*dl+da*da+db*db).sqrt());
            }
        }
        let scan_count=scan_l.len();
        let mut med_scan=p80;
        if scan_count>0 {
            let mut tmp=scan_diff.clone();
            med_scan=median_values(&mut tmp);
        }
        let fg_thr=12.0f32.max(0.32*p80.min(med_scan));
        let mut fg_l=Vec::<f32>::with_capacity(max_scan_pts);
        let mut fg_a=Vec::<f32>::with_capacity(max_scan_pts);
        let mut fg_b=Vec::<f32>::with_capacity(max_scan_pts);
        if med_scan>=12.0 {
            for i in 0..scan_count {
                if scan_diff[i]>=fg_thr {fg_l.push(scan_l[i]);fg_a.push(scan_a[i]);fg_b.push(scan_b[i]);}
            }
        }
        let fg_count=fg_l.len();
        if fg_count<6||(scan_count>=16&&fg_count<(scan_count as f32*0.45) as usize) {
            if scan_count>=10 {
                fg_l=scan_l.clone();fg_a=scan_a.clone();fg_b=scan_b.clone();
            } else {
                fg_l.clear();fg_a.clear();fg_b.clear();
                let p_start=(14*VISION_STEP)/48;let p_end=(34*VISION_STEP)/48;
                for dy in (p_start..p_end).step_by(2) {for dx in (p_start..p_end).step_by(2) {
                    let pix_idx=(y0+dy)*VISION_BOARD_SIZE+x0+dx;
                    if !mask.is_empty()&&mask[pix_idx]!=0{continue;}
                    let off=(dy*VISION_STEP+dx)*3;let l=lab_buf[off];let a=lab_buf[off+1];let b=lab_buf[off+2];
                    let dl=l-bg_lab[0];let da=a-bg_lab[1];let db=b-bg_lab[2];
                    if (dl*dl+da*da+db*db).sqrt()>=12.0 {fg_l.push(l);fg_a.push(a);fg_b.push(b);}
                }}
                if fg_l.len()<6 {
                    fg_l.clear();fg_a.clear();fg_b.clear();
                    for dy in (p_start..p_end).step_by(2) {for dx in (p_start..p_end).step_by(2) {
                        let off=(dy*VISION_STEP+dx)*3;fg_l.push(lab_buf[off]);fg_a.push(lab_buf[off+1]);fg_b.push(lab_buf[off+2]);
                    }}
                }
            }
        }
        // Match Kotlin's stable insertion sort by lightness.
        for i in 1..fg_l.len() {
            let kl=fg_l[i];let ka=fg_a[i];let kb=fg_b[i];let mut j=i as isize-1;
            while j>=0&&fg_l[j as usize]>kl {
                let k=j as usize;fg_l[k+1]=fg_l[k];fg_a[k+1]=fg_a[k];fg_b[k+1]=fg_b[k];j-=1;
            }
            let k=(j+1) as usize;fg_l[k]=kl;fg_a[k]=ka;fg_b[k]=kb;
        }
        let n=fg_l.len();
        if n>0 {
            let lo=((n as f32*0.45) as usize).min(n-1);
            let hi=((n as f32*0.78) as usize).max(lo+1).clamp(lo+1,n.max(1));
            let(mut sl,mut sa,mut sb)=(0.0f32,0.0f32,0.0f32);
            for k in lo..hi {sl+=fg_l[k];sa+=fg_a[k];sb+=fg_b[k];}
            let den=(hi-lo).max(1) as f32;
            output[64+idx*3]=sl/den;output[64+idx*3+1]=sa/den;output[64+idx*3+2]=sb/den;
        }
    }
    Some(output)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeExtractBoardColorFeatures(
    mut env:JNIEnv<'_>,_class:JClass,canonical:JIntArray,signatures:JObjectArray,arrow_mask:JBooleanArray
)->jfloatArray {
    if (env.get_array_length(&canonical).unwrap_or(-1) as usize)!=VISION_CANONICAL_PIXELS ||
       (env.get_array_length(&signatures).unwrap_or(-1) as usize)!=64 {return std::ptr::null_mut();}
    let mut pixels=vec![0i32;VISION_CANONICAL_PIXELS];
    if env.get_int_array_region(&canonical,0,&mut pixels).is_err(){return std::ptr::null_mut();}
    let mut signature_data=vec![0.0f32;64*VISION_SIG_STRIDE];
    for i in 0..64 {
        let obj=match env.get_object_array_element(&signatures,i as i32){Ok(v)=>v,Err(_)=>return std::ptr::null_mut()};
        let sig=JFloatArray::from(obj);
        if (env.get_array_length(&sig).unwrap_or(-1) as usize)!=VISION_SIG_STRIDE{return std::ptr::null_mut();}
        let start=i*VISION_SIG_STRIDE;
        if env.get_float_array_region(&sig,0,&mut signature_data[start..start+VISION_SIG_STRIDE]).is_err(){return std::ptr::null_mut();}
    }
    let mask_len=env.get_array_length(&arrow_mask).unwrap_or(-1);
    if mask_len!=0&&mask_len as usize!=VISION_CANONICAL_PIXELS{return std::ptr::null_mut();}
    let mut mask=vec![0u8;mask_len.max(0) as usize];
    if !mask.is_empty()&&env.get_boolean_array_region(&arrow_mask,0,&mut mask).is_err(){return std::ptr::null_mut();}
    let Some(result)=vision_extract_color_features(&pixels,&signature_data,&mask) else{return std::ptr::null_mut();};
    let out=match env.new_float_array(result.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_float_array_region(&out,0,&result).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}


fn classify_two_army_colors(
    fill_labs:&[f32],occupied:&[i32],cal_white:f32,cal_black:f32
)->[f32;128] {
    let mut output=[0.0f32;128];
    if fill_labs.len()!=192||occupied.len()<2||occupied.iter().any(|i|*i<0||*i>=64){return output;}
    let sparse=occupied.len()<6&&cal_white.is_finite()&&cal_black.is_finite()&&(cal_white-cal_black)>=24.0;
    let (mut dark,mut light)=if sparse {
        ([cal_black,128.0,128.0],[cal_white,128.0,128.0])
    } else {
        let mut dark_i=occupied[0] as usize;let mut light_i=dark_i;
        for vi in occupied.iter().map(|i|*i as usize) {
            if fill_labs[vi*3]<fill_labs[dark_i*3]{dark_i=vi;}
            if fill_labs[vi*3]>fill_labs[light_i*3]{light_i=vi;}
        }
        (
            [fill_labs[dark_i*3],fill_labs[dark_i*3+1],fill_labs[dark_i*3+2]],
            [fill_labs[light_i*3],fill_labs[light_i*3+1],fill_labs[light_i*3+2]]
        )
    };
    let prior=if sparse{1.5f32}else{0.0};
    for _ in 0..8 {
        let(mut sum_d,mut sum_l)=([0.0f32;3],[0.0f32;3]);
        let(mut weight_d,mut weight_l)=(0.0f32,0.0f32);
        if prior>0.0 {
            sum_d=[cal_black*prior,128.0*prior,128.0*prior];
            sum_l=[cal_white*prior,128.0*prior,128.0*prior];
            weight_d=prior;weight_l=prior;
        }
        for vi in occupied.iter().map(|i|*i as usize) {
            let l=fill_labs[vi*3];let a=fill_labs[vi*3+1];let b=fill_labs[vi*3+2];
            let chroma=if a>154.0{0.18}else{1.0};
            let dd=(l-dark[0]).powi(2)+chroma*((a-dark[1]).powi(2)+(b-dark[2]).powi(2));
            let dl=(l-light[0]).powi(2)+chroma*((a-light[1]).powi(2)+(b-light[2]).powi(2));
            let eff_a=if a>154.0{128.0+(a-128.0)*0.25}else{a};
            if dd<=dl {
                sum_d[0]+=l;sum_d[1]+=eff_a;sum_d[2]+=b;weight_d+=1.0;
            } else {
                sum_l[0]+=l;sum_l[1]+=eff_a;sum_l[2]+=b;weight_l+=1.0;
            }
        }
        if weight_d>0.0 {for k in 0..3{dark[k]=sum_d[k]/weight_d;}}
        if weight_l>0.0 {for k in 0..3{light[k]=sum_l[k]/weight_l;}}
    }
    if dark[0]>light[0]{std::mem::swap(&mut dark,&mut light);}
    let separation=light[0]-dark[0];
    let min_sep=if sparse{28.0}else{36.0};
    if separation<min_sep{return output;}
    let sep_factor=((separation-26.0)/40.0).clamp(0.0,1.0);
    for vi in occupied.iter().map(|i|*i as usize) {
        let l=fill_labs[vi*3];let a=fill_labs[vi*3+1];let b=fill_labs[vi*3+2];
        let chroma=if a>154.0{0.18}else{1.0};
        let dw=((l-light[0]).powi(2)+chroma*((a-light[1]).powi(2)+(b-light[2]).powi(2))).sqrt();
        let db=((l-dark[0]).powi(2)+chroma*((a-dark[1]).powi(2)+(b-dark[2]).powi(2))).sqrt();
        let label=if dw<=db{1.0}else{-1.0};
        let margin=(db-dw).abs()/dw.max(db).max(1e-6);
        output[vi*2]=label;
        output[vi*2+1]=((0.35+0.65*margin)*sep_factor).clamp(0.0,1.0);
    }
    output
}
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeClassifyTwoArmyColors(
    env:JNIEnv<'_>,_class:JClass,fill_labs:JFloatArray,occupied:JIntArray,cal_white:jfloat,cal_black:jfloat
)->jfloatArray {
    if (env.get_array_length(&fill_labs).unwrap_or(-1) as usize)!=192{return std::ptr::null_mut();}
    let n=env.get_array_length(&occupied).unwrap_or(-1);
    if n<2||n>64{return std::ptr::null_mut();}
    let mut labs=vec![0.0f32;192];
    let mut indices=vec![0i32;n as usize];
    if env.get_float_array_region(&fill_labs,0,&mut labs).is_err()||
       env.get_int_array_region(&occupied,0,&mut indices).is_err(){return std::ptr::null_mut();}
    let result=classify_two_army_colors(&labs,&indices,cal_white,cal_black);
    let out=match env.new_float_array(result.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_float_array_region(&out,0,&result).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}


fn rgb_luma_rust(argb:i32)->f32 {
    let p=argb as u32;
    (0.299*((p>>16)&255) as f32+0.587*((p>>8)&255) as f32+0.114*(p&255) as f32)/255.0
}
fn compute_square_signature_rust(gray:&[f32],side:usize)->Option<[f32;2592]> {
    if side<8||gray.len()!=side*side{return None;}
    const K:[f32;5]=[0.0545,0.2442,0.4026,0.2442,0.0545];
    let mut tmp=vec![0.0f32;side*side];
    let mut blurred=vec![0.0f32;side*side];
    for y in 0..side {let row=y*side;for x in 0..side {
        let mut acc=0.0f32;
        for k in -2isize..=2 {
            let sx=(x as isize+k).clamp(0,side as isize-1) as usize;
            acc+=gray[row+sx]*K[(k+2) as usize];
        }
        tmp[row+x]=acc;
    }}
    for y in 0..side {for x in 0..side {
        let mut acc=0.0f32;
        for k in -2isize..=2 {
            let sy=(y as isize+k).clamp(0,side as isize-1) as usize;
            acc+=tmp[sy*side+x]*K[(k+2) as usize];
        }
        blurred[y*side+x]=acc;
    }}
    let mut signed=vec![0.0f32;side*side];
    let mut edge=vec![0.0f32;side*side];
    for i in 0..side*side {
        let raw=gray[i]-blurred[i];
        let lc=if raw.abs()<=0.012{0.0}else{raw};
        signed[i]=(lc*4.0+0.5).clamp(0.0,1.0);
        edge[i]=(lc.abs()*4.0).clamp(0.0,1.0);
    }
    let mut output=[0.0f32;2592];
    let ratio=side as f32/36.0;
    for dy in 0..36 {let sy=((dy as f32*ratio) as usize).min(side-1);
        for dx in 0..36 {let sx=((dx as f32*ratio) as usize).min(side-1);
            let src=sy*side+sx;let dst=dy*36+dx;
            output[dst]=signed[src];output[1296+dst]=edge[src];
        }
    }
    Some(output)
}
fn extract_all_signatures_rust(canonical:&[i32],mask:&[u8])->Option<Vec<f32>> {
    if canonical.len()!=384*384||(!mask.is_empty()&&mask.len()!=canonical.len()){return None;}
    let side=44usize;
    let mut out=vec![0.0f32;64*2592];
    let(mut bg_b,mut bg_g,mut bg_r)=(vec![0.0f32;320],vec![0.0f32;320],vec![0.0f32;320]);
    let mut bg=[0.0f32;3];
    let mut gray=vec![0.0f32;side*side];
    for idx in 0..64 {
        let n=vision_sample_background(canonical,mask,idx,&mut bg,&mut bg_b,&mut bg_g,&mut bg_r);
        let _=n;
        let bg_luma=(0.299*bg[2]+0.587*bg[1]+0.114*bg[0])/255.0;
        let y0=(idx/8)*48;let x0=(idx%8)*48;
        for dy in 0..side {for dx in 0..side {
            let gy=y0+2+dy;let gx=x0+2+dx;let pidx=gy*384+gx;
            gray[dy*side+dx]=if !mask.is_empty()&&mask[pidx]!=0{bg_luma}else{rgb_luma_rust(canonical[pidx])};
        }}
        let signature=compute_square_signature_rust(&gray,side)?;
        let start=idx*2592;
        out[start..start+2592].copy_from_slice(&signature);
    }
    Some(out)
}
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeExtractAllSignatures(
    env:JNIEnv<'_>,_class:JClass,canonical:JIntArray,arrow_mask:JBooleanArray
)->jfloatArray {
    if (env.get_array_length(&canonical).unwrap_or(-1) as usize)!=384*384{return std::ptr::null_mut();}
    let mask_len=env.get_array_length(&arrow_mask).unwrap_or(-1);
    if mask_len!=0&&mask_len as usize!=384*384{return std::ptr::null_mut();}
    // Signature extraction is serialized with recognition. Keep reusable JNI input
    // buffers so the 384x384 canonical frame and optional arrow mask do not allocate
    // fresh vectors on every live update.
    static SIGNATURE_INPUT: OnceLock<Mutex<(Vec<i32>, Vec<u8>)>> = OnceLock::new();
    let input_lock = SIGNATURE_INPUT.get_or_init(|| Mutex::new((Vec::new(), Vec::new())));
    let result = {
        let mut input = input_lock.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        input.0.resize(384*384, 0);
        input.1.resize(mask_len.max(0) as usize, 0);
        if env.get_int_array_region(&canonical,0,&mut input.0).is_err() ||
            (!input.1.is_empty()&&env.get_boolean_array_region(&arrow_mask,0,&mut input.1).is_err()) {
            return std::ptr::null_mut();
        }
        let Some(result)=extract_all_signatures_rust(&input.0,&input.1) else{return std::ptr::null_mut();};
        result
    };
    let out=match env.new_float_array(result.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_float_array_region(&out,0,&result).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}


fn square_mask_fraction_rust(mask:&[u8],vis:usize)->f32 {
    if mask.len()!=384*384{return 0.0;}
    let y0=(vis/8)*48;let x0=(vis%8)*48;
    let(mut masked,mut total)=(0usize,0usize);
    for dy in (4..44).step_by(2) {let row=(y0+dy)*384+x0;
        for dx in (4..44).step_by(2){total+=1;if mask[row+dx]!=0{masked+=1;}}
    }
    if total>0{masked as f32/total as f32}else{0.0}
}
fn build_mask36_rust(mask:&[u8],vis:usize)->[u8;1296] {
    let y0=(vis/8)*48+2;let x0=(vis%8)*48+2;
    let mut out=[0u8;1296];
    let ratio=44.0f32/36.0;
    for dy in 0..36 {
        let sy=((dy as f32*ratio) as usize).min(43);
        let sy_min=sy.saturating_sub(1);let sy_max=(sy+1).min(43);
        for dx in 0..36 {
            let sx=((dx as f32*ratio) as usize).min(43);
            let sx_min=sx.saturating_sub(1);let sx_max=(sx+1).min(43);
            let mut hit=false;
            'neighbors: for ny in sy_min..=sy_max {
                let row=(y0+ny)*384+x0;
                for nx in sx_min..=sx_max {
                    if mask[row+nx]!=0{hit=true;break 'neighbors;}
                }
            }
            out[dy*36+dx]=if hit{1}else{0};
        }
    }
    out
}
fn shift_mse_rust(a:&[f32],b:&[f32],dy:i32,dx:i32)->f32 {
    let(mut ch0,mut ch1)=(0.0f32,0.0f32);
    for y in 0..30usize {
        let a0=((y as i32+3+dy) as usize)*36+(3+dx) as usize;
        let b0=(y+3)*36+3;
        let a1=1296+a0;let b1=1296+b0;
        for x in 0..30usize {
            let d0=a[a0+x]-b[b0+x];let d1=a[a1+x]-b[b1+x];
            ch0+=d0*d0;ch1+=d1*d1;
        }
    }
    (0.28*ch0+0.72*ch1)/900.0
}
fn shift_search_mse_rust(a:&[f32],b:&[f32])->f32 {
    let mut best=shift_mse_rust(a,b,0,0);
    if best<=0.008{return best;}
    let(mut best_dy,mut best_dx)=(0i32,0i32);
    for dy in [-2,0,2] {for dx in [-2,0,2] {
        if dy==0&&dx==0{continue;}
        let d=shift_mse_rust(a,b,dy,dx);
        if d<best{best=d;best_dy=dy;best_dx=dx;}
    }}
    for oy in -1..=1 {for ox in -1..=1 {
        if oy==0&&ox==0{continue;}
        let sy=(best_dy+oy).clamp(-3,3);
        let sx=(best_dx+ox).clamp(-3,3);
        let d=shift_mse_rust(a,b,sy,sx);
        if d<best{best=d;}
    }}
    best
}
#[derive(Clone, Copy)]
struct MotionTrackCandidate {
    from_visual: usize,
    to_visual: usize,
    cost: f32,
    confidence: f32,
}

fn unique_motion_candidate(
    candidates: &[MotionTrackCandidate],
    selected: MotionTrackCandidate,
    compare_from: bool,
) -> bool {
    let mut best_cost = f32::MAX;
    let mut second_cost = f32::MAX;
    let mut best_matches = 0usize;
    let mut selected_index = usize::MAX;
    for (index, candidate) in candidates.iter().enumerate() {
        let same_group = if compare_from {
            candidate.from_visual == selected.from_visual
        } else {
            candidate.to_visual == selected.to_visual
        };
        if !same_group { continue; }
        if candidate.cost < best_cost {
            second_cost = best_cost;
            best_cost = candidate.cost;
            best_matches = 1;
            selected_index = index;
        } else if candidate.cost == best_cost {
            best_matches += 1;
        } else if candidate.cost < second_cost {
            second_cost = candidate.cost;
        }
    }
    // An exact tie is ambiguous even when it is shared by multiple repeated pieces.
    if best_matches != 1 { return false; }
    let selected_position = candidates.iter().position(|candidate|
        candidate.from_visual == selected.from_visual &&
        candidate.to_visual == selected.to_visual
    );
    if selected_position != Some(selected_index) { return false; }
    if second_cost == f32::MAX { return true; }
    second_cost - best_cost >= 0.008f32.max(best_cost * 0.12)
}

fn estimate_piece_motion_tracks_rust(
    previous_signatures: &[f32],
    current_signatures: &[f32],
    previous_occupancy: u64,
    current_occupancy: u64,
    black_orientation: bool,
) -> Vec<MotionTrackCandidate> {
    const STRIDE: usize = VISION_SIG_STRIDE;
    if previous_signatures.len() != 64 * STRIDE || current_signatures.len() != 64 * STRIDE {
        return Vec::new();
    }

    let mut emptied = Vec::with_capacity(4);
    let mut filled_or_changed = Vec::with_capacity(8);
    for visual_index in 0..64usize {
        let row = visual_index / 8;
        let col = visual_index % 8;
        let square = if black_orientation {
            row * 8 + (7 - col)
        } else {
            (7 - row) * 8 + col
        };
        let bit = 1u64 << square;
        let was_occupied = (previous_occupancy & bit) != 0;
        let is_occupied = (current_occupancy & bit) != 0;
        let start = visual_index * STRIDE;
        let end = start + STRIDE;
        if was_occupied && !is_occupied {
            emptied.push(visual_index);
        } else if is_occupied {
            let difference = shift_search_mse_rust(
                &previous_signatures[start..end],
                &current_signatures[start..end],
            );
            if !was_occupied || difference >= 0.012 {
                filled_or_changed.push(visual_index);
            }
        }
    }

    let mut candidates = Vec::with_capacity(emptied.len() * filled_or_changed.len());
    for from_visual in emptied {
        let from_start = from_visual * STRIDE;
        let from_end = from_start + STRIDE;
        for &to_visual in &filled_or_changed {
            if from_visual == to_visual { continue; }
            let to_start = to_visual * STRIDE;
            let to_end = to_start + STRIDE;
            let cost = shift_search_mse_rust(
                &previous_signatures[from_start..from_end],
                &current_signatures[to_start..to_end],
            );
            if cost.is_finite() && cost <= 0.20 {
                let confidence = (1.0 / (1.0 + cost * 18.0)).clamp(0.0, 1.0);
                if confidence >= 0.30 {
                    candidates.push(MotionTrackCandidate {
                        from_visual,
                        to_visual,
                        cost,
                        confidence,
                    });
                }
            }
        }
    }

    let mut clear_candidates: Vec<MotionTrackCandidate> = candidates.iter().copied()
        .filter(|candidate|
            unique_motion_candidate(&candidates, *candidate, true) &&
            unique_motion_candidate(&candidates, *candidate, false)
        )
        .collect();
    clear_candidates.sort_by(|a, b|
        b.confidence.partial_cmp(&a.confidence).unwrap_or(std::cmp::Ordering::Equal)
    );

    let mut used_from = [false; 64];
    let mut used_to = [false; 64];
    let mut tracks = Vec::with_capacity(4);
    for candidate in clear_candidates {
        if used_from[candidate.from_visual] || used_to[candidate.to_visual] { continue; }
        used_from[candidate.from_visual] = true;
        used_to[candidate.to_visual] = true;
        tracks.push(candidate);
        if tracks.len() == 4 { break; }
    }
    tracks
}

fn masked_shift_search_mse_rust(a:&[f32],b:&[f32],mask:&[u8;1296])->f32 {
    let mut best=f32::MAX;
    for dy in -2..=2 {for dx in -2..=2 {
        let(mut ch0,mut ch1,mut count)=(0.0f32,0.0f32,0usize);
        for y in 0..30usize {
            let a0=((y as i32+3+dy) as usize)*36+(3+dx) as usize;
            let b0=(y+3)*36+3;
            let a1=1296+a0;let b1=1296+b0;
            for x in 0..30usize {
                if mask[a0+x]!=0{continue;}
                let d0=a[a0+x]-b[b0+x];let d1=a[a1+x]-b[b1+x];
                ch0+=d0*d0;ch1+=d1*d1;count+=1;
            }
        }
        if count>=60 {
            let d=(0.28*ch0+0.72*ch1)/count as f32;
            if d<best{best=d;}
        }
    }}
    if best<f32::MAX{best}else{shift_search_mse_rust(a,b)}
}
const AMBIGUOUS_MARGIN:f32=0.08;
const AMBIGUOUS_CONFIDENCE:f32=0.5;
const PIECE_CACHE_VARIANTS_PER_SQUARE: usize = 4;

#[derive(Clone)]
struct CachedPieceSquare {
    key: u64,
    label: u8,
    confidence: f32,
    distances: [f32; 13],
    last_used: u64,
}

#[derive(Clone)]
struct PieceClassificationCache {
    model_key: u64,
    squares: [Vec<CachedPieceSquare>; 64],
    clock: u64,
}

impl PieceClassificationCache {
    fn new(model_key: u64) -> Self {
        Self {
            model_key,
            squares: std::array::from_fn(|_| Vec::with_capacity(PIECE_CACHE_VARIANTS_PER_SQUARE)),
            clock: 0,
        }
    }

    fn lookup(&mut self, visual_square: usize, key: u64) -> Option<CachedPieceSquare> {
        self.clock = self.clock.wrapping_add(1).max(1);
        let bucket = self.squares.get_mut(visual_square)?;
        let entry = bucket.iter_mut().find(|entry| entry.key == key)?;
        entry.last_used = self.clock;
        Some(entry.clone())
    }

    fn store(&mut self, visual_square: usize, mut entry: CachedPieceSquare) {
        if visual_square >= 64 || entry.label == 0 ||
            !entry.confidence.is_finite() || !(0.0..=1.0).contains(&entry.confidence) ||
            entry.distances.iter().any(|distance| !distance.is_finite() && *distance != f32::MAX) {
            return;
        }
        self.clock = self.clock.wrapping_add(1).max(1);
        entry.last_used = self.clock;
        let bucket = &mut self.squares[visual_square];
        if let Some(existing) = bucket.iter_mut().find(|cached| cached.key == entry.key) {
            *existing = entry;
            return;
        }
        if bucket.len() >= PIECE_CACHE_VARIANTS_PER_SQUARE {
            if let Some(victim) = bucket.iter().enumerate()
                .min_by_key(|(_, cached)| cached.last_used)
                .map(|(index, _)| index) {
                bucket.remove(victim);
            }
        }
        bucket.push(entry);
    }

    /// Merge only variants touched by this scan. The shared cache lock is never held
    /// while prototype distances are computed, and concurrent scans cannot erase each
    /// other's newly learned visual states.
    fn merge_touched(&mut self, other: &Self, since_clock: u64) {
        if self.model_key != other.model_key { return; }
        for visual_square in 0..64 {
            for candidate in other.squares[visual_square].iter()
                .filter(|entry| entry.last_used > since_clock) {
                let mut entry = candidate.clone();
                self.clock = self.clock.wrapping_add(1).max(1);
                entry.last_used = self.clock;
                let bucket = &mut self.squares[visual_square];
                if let Some(existing) = bucket.iter_mut().find(|cached| cached.key == entry.key) {
                    *existing = entry;
                    continue;
                }
                if bucket.len() >= PIECE_CACHE_VARIANTS_PER_SQUARE {
                    if let Some(victim) = bucket.iter().enumerate()
                        .min_by_key(|(_, cached)| cached.last_used)
                        .map(|(index, _)| index) {
                        bucket.remove(victim);
                    }
                }
                bucket.push(entry);
            }
        }
    }
}

static PIECE_CLASSIFICATION_CACHE: OnceLock<Mutex<Option<PieceClassificationCache>>> = OnceLock::new();

fn cache_hash(mut hash: u64, value: u64) -> u64 {
    hash ^= value;
    hash.wrapping_mul(1099511628211)
}
fn classifier_model_key(codes: &[i32], counts: &[i32], prototypes: &[f32]) -> u64 {
    let mut hash = 1469598103934665603u64;
    for value in codes.iter().chain(counts.iter()) {
        hash = cache_hash(hash, *value as u32 as u64);
    }
    for value in prototypes {
        hash = cache_hash(hash, value.to_bits() as u64);
    }
    hash
}
fn classifier_square_key(
    model_key: u64, signature: &[f32], mask: &[u8], visual_index: usize, square: usize,
    white_bb: u64, black_bb: u64, occupied_bb: u64,
    black_orientation: bool, mask_allowed: bool,
) -> u64 {
    let mut hash = cache_hash(model_key, visual_index as u64);
    hash = cache_hash(hash, square as u64);
    let bit = 1u64 << square;
    let state = ((white_bb & bit != 0) as u64)
        | (((black_bb & bit != 0) as u64) << 1)
        | (((occupied_bb & bit != 0) as u64) << 2)
        | ((black_orientation as u64) << 3)
        | ((mask_allowed as u64) << 4)
        | (((occupied_bb == 0) as u64) << 5);
    hash = cache_hash(hash, state);
    for value in signature { hash = cache_hash(hash, value.to_bits() as u64); }
    if !mask.is_empty() {
        let y0 = (visual_index / 8) * 48;
        let x0 = (visual_index % 8) * 48;
        for y in y0..y0 + 48 {
            for x in x0..x0 + 48 {
                hash = cache_hash(hash, mask[y * 384 + x] as u64);
            }
        }
    }
    hash
}

fn classify_piece_signatures_rust(
    signatures:&[f32],class_codes:&[i32],counts:&[i32],prototypes:&[f32],
    mask:&[u8],white_bb:u64,black_bb:u64,occ_bb:u64,black_orientation:bool,mask_allowed:bool
)->Option<Vec<f32>> {
    const SIG_LEN:usize=2592;
    const CLASSES:usize=13;
    const MAX_PER:usize=8;
    if signatures.len()!=64*SIG_LEN||class_codes.len()!=CLASSES||counts.len()!=CLASSES||
       prototypes.len()!=CLASSES*MAX_PER*SIG_LEN||
       (!mask.is_empty()&&mask.len()!=384*384)||
       counts.iter().any(|c|*c<0||*c as usize>MAX_PER){return None;}
    let all:Vec<usize>=(0..CLASSES).filter(|c|counts[*c]>0&&class_codes[*c]!=0).collect();
    if all.is_empty(){return None;}
    let mut white=Vec::new();let mut black=Vec::new();
    for c in &all {
        let ch=class_codes[*c] as u8;
        if ch!=b'.'&&ch.is_ascii_uppercase(){white.push(*c);}
        else if ch!=b'.'&&ch.is_ascii_lowercase(){black.push(*c);}
    }
    let model_key = classifier_model_key(class_codes, counts, prototypes);
    let cache = PIECE_CLASSIFICATION_CACHE.get_or_init(|| Mutex::new(None));
    // Snapshot the small bounded cache and release its mutex before the expensive
    // per-prototype distance calculations below.
    // Cache contention must never hold up classification. If the snapshot cannot be
    // copied immediately, bypass V-Caching for this call and compute every square fresh.
    let (previous, cache_available) = match cache.try_lock() {
        Ok(cache_guard) => (
            cache_guard.as_ref()
                .filter(|entry| entry.model_key == model_key)
                .cloned(),
            true,
        ),
        Err(_) => {
            vision_performance().piece_cache_lock_bypasses.fetch_add(1, Ordering::Relaxed);
            (None, false)
        }
    };
    let mut next_cache = previous.unwrap_or_else(|| PieceClassificationCache::new(model_key));
    let base_cache_clock = next_cache.clock;
    let mut result=vec![0.0f32;1+64+64+64*13+1];
    result[1+64+64..1+64+64+64*13].fill(f32::MAX);
    let mut conf_sum=0.0f32;
    let mut cache_hits=0usize;
    for vis in 0..64 {
        let row=vis/8;let col=vis%8;
        let sq=if black_orientation {row*8+(7-col)} else {(7-row)*8+col};
        let signature=&signatures[vis*SIG_LEN..(vis+1)*SIG_LEN];
        let key=classifier_square_key(model_key,signature,mask,vis,sq,white_bb,black_bb,occ_bb,black_orientation,mask_allowed);
        if cache_available {
            if let Some(entry) = next_cache.lookup(vis, key) {
            result[1+vis]=entry.label as f32;
            result[1+64+vis]=entry.confidence;
            let offset=1+64+64+vis*13;
            result[offset..offset+13].copy_from_slice(&entry.distances);
            conf_sum+=entry.confidence;
                cache_hits+=1;
                continue;
            }
        }

        let bit=1u64<<sq;
        let mask_frac=if mask.is_empty(){0.0}else{square_mask_fraction_rust(mask,vis)};
        let candidates:Vec<usize>;
        let mut use_mask=false;
        let restrict_to_army=if mask_allowed {occ_bb!=0&&mask_frac<0.88}else{occ_bb!=0};
        let empty_gate=if mask_allowed {
            restrict_to_army&&(occ_bb&bit)==0
        } else {
            (occ_bb&bit)==0
        };
        let mut label=b'.';
        let confidence: f32;
        let mut distances=[f32::MAX;13];
        if empty_gate {
            confidence=if mask_allowed{0.94}else{0.8};
        } else {
            if restrict_to_army {
                if (white_bb&bit)!=0&&!white.is_empty(){candidates=white.clone();use_mask=mask_allowed;}
                else if (black_bb&bit)!=0&&!black.is_empty(){candidates=black.clone();use_mask=mask_allowed;}
                else{candidates=all.clone();}
            } else {candidates=all.clone();}
            let mask36=if mask_allowed&&use_mask&&!mask.is_empty()&&mask_frac>=0.08&&mask_frac<=0.88 {
                Some(build_mask36_rust(mask,vis))
            } else {None};
            let(mut best_class,mut best_dist,mut second_dist)=(b'.',f32::MAX,f32::MAX);
            for c in candidates {
                let base=c*MAX_PER*SIG_LEN;
                let mut class_min=f32::MAX;
                for proto_i in 0..counts[c] as usize {
                    let start=base+proto_i*SIG_LEN;
                    let p=&prototypes[start..start+SIG_LEN];
                    let d=if let Some(ref m)=mask36{masked_shift_search_mse_rust(signature,p,m)}else{shift_search_mse_rust(signature,p)};
                    if d<class_min{class_min=d;}
                }
                let candidate_label=class_codes[c] as u8;
                if candidate_label!=b'.' { distances[c]=class_min; }
                if class_min<best_dist {
                    second_dist=best_dist;best_dist=class_min;best_class=candidate_label;
                } else if class_min<second_dist {second_dist=class_min;}
            }
            label=best_class;
            let margin=if second_dist>1e-6&&second_dist<f32::MAX{((second_dist-best_dist)/second_dist).max(0.0)}else{1.0};
            let absolute=1.0/(1.0+best_dist*12.0);
            confidence=if mask_allowed {
                (0.7*margin+0.3*absolute).clamp(0.0,1.0)
            } else if second_dist<f32::MAX&&margin<AMBIGUOUS_MARGIN {
                (1.0/(1.0+best_dist*10.0)).clamp(0.0,AMBIGUOUS_CONFIDENCE)
            } else {
                (1.0/(1.0+best_dist*10.0)).clamp(0.0,1.0)
            };
        }
        result[1+vis]=label as f32;
        result[1+64+vis]=confidence;
        let offset=1+64+64+vis*13;
        result[offset..offset+13].copy_from_slice(&distances);
        conf_sum+=confidence;
        if cache_available {
            next_cache.store(vis, CachedPieceSquare { key, label, confidence, distances, last_used: 0 });
        }
    }
    result[0]=conf_sum;
    result[1+64+64+64*13]=cache_hits as f32;
    if cache_available {
        // Publish cache updates only when the shared cache is immediately available.
        // Dropping a cache write under contention is always preferable to delaying vision.
        if let Ok(mut cache_guard) = cache.try_lock() {
            match cache_guard.as_mut() {
                Some(shared) if shared.model_key == model_key => {
                    shared.merge_touched(&next_cache, base_cache_clock);
                }
                _ => *cache_guard = Some(next_cache),
            }
        } else {
            vision_performance().piece_cache_lock_bypasses.fetch_add(1, Ordering::Relaxed);
        }
    }
    Some(result)
}
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeUpdatePieceMotionTracks(
    mut env: JNIEnv<'_>,
    _class: JClass,
    session_id: jlong,
    current_signatures: JObjectArray,
    current_occupancy: jlong,
    black_orientation: jboolean,
) -> jintArray {
    const STRIDE: usize = VISION_SIG_STRIDE;
    if env.get_array_length(&current_signatures).unwrap_or(-1) != 64 {
        return std::ptr::null_mut();
    }

    // Only the newest signatures cross JNI. Rust retains the prior trusted visual sample,
    // halving per-frame signature transfer and keeping the temporal matcher state native.
    let mut current = vec![0.0f32; 64 * STRIDE];
    for index in 0..64usize {
        let object = match env.get_object_array_element(&current_signatures, index as i32) {
            Ok(value) => value,
            Err(_) => return std::ptr::null_mut(),
        };
        let signature = JFloatArray::from(object);
        if env.get_array_length(&signature).unwrap_or(-1) as usize != STRIDE {
            return std::ptr::null_mut();
        }
        let offset = index * STRIDE;
        if env.get_float_array_region(&signature, 0, &mut current[offset..offset + STRIDE]).is_err() {
            return std::ptr::null_mut();
        }
    }

    let black = black_orientation == JNI_TRUE;
    let occupancy = current_occupancy as u64;
    let mut states = piece_motion_tracking_states().lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let tracks = states.entry(session_id).or_default().update(current, occupancy, black);

    let mut values = [0i32; 13];
    values[0] = tracks.len() as i32;
    for (index, track) in tracks.iter().enumerate() {
        let offset = 1 + index * 3;
        values[offset] = track.from_visual as i32;
        values[offset + 1] = track.to_visual as i32;
        values[offset + 2] = track.confidence.to_bits() as i32;
    }
    let output = match env.new_int_array(values.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_int_array_region(&output, 0, &values).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeResetPieceMotionTracker(
    _env: JNIEnv<'_>,
    _class: JClass,
    session_id: jlong,
) {
    let mut states = piece_motion_tracking_states().lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    states.remove(&session_id);
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeClassifyPieceSignatures(
    env:JNIEnv<'_>,_class:JClass,signatures:JFloatArray,class_codes:JIntArray,counts:JIntArray,
    prototypes:JFloatArray,arrow_mask:JBooleanArray,white_bb:jlong,black_bb:jlong,occ_bb:jlong,black_orientation:jboolean,mask_allowed:jboolean
)->jfloatArray {
    let expected_sig=64*2592;let expected_proto=13*8*2592;
    if (env.get_array_length(&signatures).unwrap_or(-1) as usize)!=expected_sig||
       (env.get_array_length(&class_codes).unwrap_or(-1) as usize)!=13||
       (env.get_array_length(&counts).unwrap_or(-1) as usize)!=13||
       (env.get_array_length(&prototypes).unwrap_or(-1) as usize)!=expected_proto{return std::ptr::null_mut();}
    let mask_len=env.get_array_length(&arrow_mask).unwrap_or(-1);
    if mask_len!=0&&mask_len as usize!=384*384{return std::ptr::null_mut();}
    let mut sig=vec![0.0f32;expected_sig];
    let mut codes=vec![0i32;13];let mut ncounts=vec![0i32;13];
    let mut proto=vec![0.0f32;expected_proto];
    let mut mask=vec![0u8;mask_len.max(0) as usize];
    if env.get_float_array_region(&signatures,0,&mut sig).is_err()||
       env.get_int_array_region(&class_codes,0,&mut codes).is_err()||
       env.get_int_array_region(&counts,0,&mut ncounts).is_err()||
       env.get_float_array_region(&prototypes,0,&mut proto).is_err()||
       (!mask.is_empty()&&env.get_boolean_array_region(&arrow_mask,0,&mut mask).is_err()){return std::ptr::null_mut();}
    let Some(result)=classify_piece_signatures_rust(&sig,&codes,&ncounts,&proto,&mask,white_bb as u64,black_bb as u64,occ_bb as u64,black_orientation==JNI_TRUE,mask_allowed==JNI_TRUE) else{return std::ptr::null_mut();};
    let out=match env.new_float_array(result.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_float_array_region(&out,0,&result).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}

#[cfg(test)]
mod tests {
    struct ChessPositionForTest;
    impl ChessPositionForTest {
        fn start_board() -> [u8; 64] {
            *b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr"
        }
    }
    fn uncalibrated_confidence(first: f32, second: f32) -> f32 {
        let length = 2592;
        let signatures = vec![0.0f32; 64 * length];
        let mut codes = vec![0i32; 13];
        let mut counts = vec![0i32; 13];
        let mut prototypes = vec![0.0f32; 13 * 8 * length];
        for (class, (code, value)) in [(b'P', first), (b'B', second)].into_iter().enumerate() {
            codes[class] = code as i32;
            counts[class] = 1;
            prototypes[class * 8 * length..class * 8 * length + length].fill(value);
        }
        let result = super::classify_piece_signatures_rust(
            &signatures, &codes, &counts, &prototypes, &[], 1, 0, 1, false, false,
        ).unwrap();
        result[1 + 64 + 56]
    }

    #[test]
    fn tied_uncalibrated_classes_are_not_confident() {
        assert!(uncalibrated_confidence(0.1, 0.1) <= 0.5);
    }

    #[test]
    fn separated_uncalibrated_classes_stay_confident() {
        assert!(uncalibrated_confidence(0.05, 0.9) > 0.9);
    }

    use super::*;

    #[test]
    fn persistent_motion_state_requires_a_baseline_and_resets_on_orientation_change() {
        let stride = VISION_SIG_STRIDE;
        let mut state = PieceMotionTrackingState::default();
        let mut first = vec![0.0f32; 64 * stride];
        first[48 * stride..49 * stride].fill(0.25);
        assert!(state.update(first, 1u64 << 8, false).is_empty());
        assert_eq!(state.previous_signatures.len(), 64 * stride);

        let mut second = vec![0.0f32; 64 * stride];
        second[40 * stride..41 * stride].fill(0.25);
        let tracks = state.update(second, 1u64 << 16, false);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].from_visual, 48);
        assert_eq!(tracks[0].to_visual, 40);

        let mut rotated = vec![0.0f32; 64 * stride];
        rotated[40 * stride..41 * stride].fill(0.25);
        assert!(state.update(rotated, 1u64 << 47, true).is_empty());
    }

    #[test]
    fn persistent_motion_state_isolated_between_vision_sessions() {
        let stride = VISION_SIG_STRIDE;
        let mut sessions: HashMap<i64, PieceMotionTrackingState> = HashMap::new();
        let mut first_frame = vec![0.0f32; 64 * stride];
        first_frame[48 * stride..49 * stride].fill(0.25);
        assert!(sessions.entry(101).or_default()
            .update(first_frame, 1u64 << 8, false).is_empty());

        let mut second_frame = vec![0.0f32; 64 * stride];
        second_frame[40 * stride..41 * stride].fill(0.25);
        // A different session sees this as its first frame, not as a move from session 101.
        assert!(sessions.entry(202).or_default()
            .update(second_frame.clone(), 1u64 << 16, false).is_empty());

        let tracks = sessions.entry(101).or_default()
            .update(second_frame, 1u64 << 16, false);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].from_visual, 48);
        assert_eq!(tracks[0].to_visual, 40);
    }

    #[test]
    fn rust_motion_tracker_finds_a_unique_vacated_to_filled_signature_match() {
        let stride = VISION_SIG_STRIDE;
        let mut previous = vec![0.0f32; 64 * stride];
        let mut current = vec![0.0f32; 64 * stride];
        let from_visual = 48usize;
        let to_visual = 40usize;
        previous[from_visual * stride..(from_visual + 1) * stride].fill(0.25);
        current[to_visual * stride..(to_visual + 1) * stride].fill(0.25);
        let previous_occupancy = 1u64 << 8;  // visual 48 with White orientation
        let current_occupancy = 1u64 << 16; // visual 40 with White orientation

        let tracks = estimate_piece_motion_tracks_rust(
            &previous, &current, previous_occupancy, current_occupancy, false
        );
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].from_visual, from_visual);
        assert_eq!(tracks[0].to_visual, to_visual);
        assert!(tracks[0].confidence >= 0.99);
    }

    #[test]
    fn rust_motion_tracker_rejects_repeated_piece_ambiguity() {
        let stride = VISION_SIG_STRIDE;
        let mut previous = vec![0.0f32; 64 * stride];
        let mut current = vec![0.0f32; 64 * stride];
        for from in [48usize, 49usize] {
            previous[from * stride..(from + 1) * stride].fill(0.25);
        }
        for to in [40usize, 41usize] {
            current[to * stride..(to + 1) * stride].fill(0.25);
        }
        let previous_occupancy = (1u64 << 8) | (1u64 << 9);
        let current_occupancy = (1u64 << 16) | (1u64 << 17);

        let tracks = estimate_piece_motion_tracks_rust(
            &previous, &current, previous_occupancy, current_occupancy, false
        );
        assert!(tracks.is_empty());
    }

    #[test]
    fn rust_motion_tracker_maps_black_orientation_squares() {
        let stride = VISION_SIG_STRIDE;
        let mut previous = vec![0.0f32; 64 * stride];
        let mut current = vec![0.0f32; 64 * stride];
        previous[48 * stride..49 * stride].fill(0.25);
        current[40 * stride..41 * stride].fill(0.25);
        let previous_occupancy = 1u64 << 55; // visual 48 with Black orientation
        let current_occupancy = 1u64 << 47;  // visual 40 with Black orientation

        let tracks = estimate_piece_motion_tracks_rust(
            &previous, &current, previous_occupancy, current_occupancy, true
        );
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].from_visual, 48);
        assert_eq!(tracks[0].to_visual, 40);
    }

    #[test]
    fn live_confirmation_uses_the_least_confident_changed_square() {
        let current = [b'.'; 64];
        let mut observed = [b'.'; 64];
        observed[56] = b'P';
        let mut confidences = [0.90f32; 64];
        let clear = live_confirmation_requirements(&current, &observed, &confidences, 0.90, false).unwrap();
        assert_eq!(clear.0, 1);
        assert!((clear.1 - 0.90).abs() < 1e-6);
        assert_eq!(clear.2, 3);
        confidences[0] = 0.68;
        let uncertain = live_confirmation_requirements(&current, &observed, &confidences, 0.90, false).unwrap();
        assert_eq!(uncertain.0, 1);
        assert!((uncertain.1 - 0.68).abs() < 1e-6);
        assert_eq!(uncertain.2, 3);
    }

    #[test]
    fn live_confirmation_maps_confidence_by_board_orientation() {
        let current = [b'.'; 64];
        let mut observed = [b'.'; 64];
        observed[7] = b'p';
        let mut confidences = [0.90f32; 64];
        confidences[0] = 0.60;
        let black = live_confirmation_requirements(&current, &observed, &confidences, 0.90, true).unwrap();
        assert_eq!(black.0, 1);
        assert_eq!(black.2, 3);
        let white = live_confirmation_requirements(&current, &observed, &confidences, 0.90, false).unwrap();
        assert_eq!(white.0, 1);
        assert_eq!(white.2, 3);
    }

    #[test]
    fn live_confirmation_uses_overall_confidence_when_board_is_unchanged() {
        let board = [b'.'; 64];
        let confidences = [0.10f32; 64];
        let result = live_confirmation_requirements(&board, &board, &confidences, 0.80, false).unwrap();
        assert_eq!(result.0, 0);
        assert!((result.1 - 0.80).abs() < 1e-6);
        assert_eq!(result.2, 3);
    }

    #[test]
    fn live_observation_requires_distinct_monotonic_frames() {
        let mut gate = LiveBoardObservationGate::default();
        assert_eq!(gate.observe(10, 1_000, "old", "new", 2), 0);
        assert_eq!(gate.observe(10, 1_000, "old", "new", 2), -1);
        assert_eq!(gate.observe(9, 1_100, "old", "new", 2), -1);
        assert_eq!(gate.observe(11, 2_000, "old", "new", 2), 1);
    }

    #[test]
    fn live_observation_resets_for_current_or_changed_candidate() {
        let mut gate = LiveBoardObservationGate::default();
        assert_eq!(gate.observe(1, 100, "old", "candidate-a", 2), 0);
        assert_eq!(gate.observe(2, 200, "old", "old", 2), 2);
        assert_eq!(gate.observe(3, 300, "old", "candidate-a", 2), 0);
        assert_eq!(gate.observe(4, 400, "old", "candidate-b", 2), 0);
        assert_eq!(gate.observe(5, 500, "old", "candidate-b", 2), 1);
    }

    #[test]
    fn rejected_candidate_must_reconfirm_without_resetting_frame_order() {
        let mut gate = LiveBoardObservationGate::default();
        assert_eq!(gate.observe(1, 100, "old", "new", 3), 0);
        assert_eq!(gate.observe(2, 200, "old", "new", 3), 0);
        gate.reject_candidate();
        assert_eq!(gate.observe(3, 300, "old", "new", 3), 0);
        assert_eq!(gate.observe(4, 400, "old", "new", 3), 0);
        assert_eq!(gate.observe(5, 500, "old", "new", 3), 1);
        assert_eq!(gate.observe(4, 600, "old", "new", 3), -1);
    }

    #[test]
    fn live_observation_requires_a_fresh_confirmation_window() {
        let mut gate = LiveBoardObservationGate::default();
        assert_eq!(gate.observe(1, 100, "old", "new", 2), 0);
        assert_eq!(gate.observe(2, 1_000_000_101, "old", "new", 2), 0);
        assert_eq!(gate.observe(3, 1_000_000_201, "old", "new", 2), 1);
    }

    fn position_masks(board: &[u8; 64]) -> (u64, u64) {
        let mut white = 0u64;
        let mut black = 0u64;
        for (square, piece) in board.iter().copied().enumerate() {
            if piece == b'.' { continue; }
            if piece.is_ascii_uppercase() { white |= 1u64 << square; }
            else { black |= 1u64 << square; }
        }
        (white, black)
    }

    fn class_costs_for(board: &[u8; 64], ambiguous_square: Option<(usize, u8, f32)>) -> Vec<f32> {
        let mut costs = vec![f32::MAX; 64 * 13];
        for square in 0..64 {
            let piece = board[square];
            if piece == b'.' { continue; }
            let index = super::class_index(piece).unwrap();
            costs[square * 13 + index] = 0.020;
        }
        if let Some((square, alternate, alternate_cost)) = ambiguous_square {
            let alternate_index = super::class_index(alternate).unwrap();
            costs[square * 13 + alternate_index] = alternate_cost;
        }
        costs
    }

    #[test]
    fn legal_visual_tracker_repairs_ambiguous_piece_using_move_legality() {
        let current = ChessPositionForTest::start_board();
        let mut expected = current;
        expected[12] = b'.'; // e2
        expected[28] = b'P'; // e4
        let mut observed = expected;
        observed[28] = b'N'; // visually ambiguous: recognizer's top class is wrong
        let (white, black) = position_masks(&expected);
        let costs = class_costs_for(&expected, Some((28, b'N', 0.019)));
        let selected = super::select_legal_visual_position(
            &current, true, 15, -1, &observed, white, black, &costs,
            &[12, 28, 950], 2
        ).expect("legal e2-e4 should resolve the ambiguous destination piece");
        assert_eq!(selected, expected);
    }

    #[test]
    fn legal_visual_tracker_does_not_override_a_decisive_visual_class() {
        let current = ChessPositionForTest::start_board();
        let mut expected = current;
        expected[12] = b'.';
        expected[28] = b'P';
        let mut observed = expected;
        observed[28] = b'N';
        let (white, black) = position_masks(&expected);
        // N is overwhelmingly more likely than P, so move legality cannot force a relabel.
        let costs = class_costs_for(&expected, Some((28, b'N', 0.001)));
        let mut decisive = costs.clone();
        decisive[28 * 13 + super::class_index(b'P').unwrap()] = 0.50;
        decisive[28 * 13 + super::class_index(b'N').unwrap()] = 0.001;
        assert!(super::select_legal_visual_position(
            &current, true, 15, -1, &observed, white, black, &decisive, &[12, 28, 1000], 2
        ).is_none());
    }

    #[test]
    fn legal_visual_tracker_does_not_force_an_illegal_teleport() {
        let current = ChessPositionForTest::start_board();
        let mut observed = current;
        observed[8] = b'.';
        observed[40] = b'P'; // a2 -> a6 is not a legal move
        let (white, black) = position_masks(&observed);
        let costs = class_costs_for(&observed, None);
        assert!(super::select_legal_visual_position(
            &current, true, 15, -1, &observed, white, black, &costs, &[], 2
        ).is_none());
    }

    #[test]
    fn legal_path_search_covers_special_moves() {
        // White kingside castling.
        let mut castle = [b'.'; 64];
        castle[4] = b'K'; castle[7] = b'R'; castle[60] = b'k';
        let mut castle_after = castle;
        castle_after[4] = b'.'; castle_after[7] = b'.';
        castle_after[6] = b'K'; castle_after[5] = b'R';
        assert!(!super::find_exact_paths(&castle, true, 1, -1, &castle_after, 1).is_empty());

        // A normal capture removes the captured unit from the destination square.
        let mut capture = [b'.'; 64];
        capture[4] = b'K'; capture[60] = b'k'; capture[0] = b'R'; capture[56] = b'n';
        let mut captured = capture;
        captured[0] = b'.'; captured[56] = b'R';
        assert!(!super::find_exact_paths(&capture, true, 0, -1, &captured, 1).is_empty());

        // En passant: e5xd6 removes the pawn from d5.
        let mut ep = [b'.'; 64];
        ep[4] = b'K'; ep[60] = b'k'; ep[36] = b'P'; ep[35] = b'p';
        let mut ep_after = ep;
        ep_after[36] = b'.'; ep_after[43] = b'P'; ep_after[35] = b'.';
        assert!(!super::find_exact_paths(&ep, true, 0, 43, &ep_after, 1).is_empty());

        // Promotion is represented as a legal move to the back rank.
        let mut promotion = [b'.'; 64];
        promotion[4] = b'K'; promotion[60] = b'k'; promotion[48] = b'P';
        let mut promoted = promotion;
        promoted[48] = b'.'; promoted[56] = b'Q';
        assert!(!super::find_exact_paths(&promotion, true, 0, -1, &promoted, 1).is_empty());
    }

    #[test]
    fn classifier_cache_key_changes_with_visual_evidence() {
        let model = 123u64;
        let a = vec![0.1f32; 2592];
        let b = vec![0.2f32; 2592];
        let first = super::classifier_square_key(model, &a, &[], 0, 0, 1, 0, 1, false, false);
        let same = super::classifier_square_key(model, &a, &[], 0, 0, 1, 0, 1, false, false);
        let changed = super::classifier_square_key(model, &b, &[], 0, 0, 1, 0, 1, false, false);
        assert_eq!(first, same);
        assert_ne!(first, changed);
    }

    #[test]
    fn piece_cache_retains_multiple_exact_visual_states_per_square() {
        let mut cache = super::PieceClassificationCache::new(77);
        for key in 1..=4 {
            cache.store(12, super::CachedPieceSquare {
                key, label: b'P', confidence: 0.95,
                distances: [0.2; 13], last_used: 0,
            });
        }
        for key in 1..=4 {
            assert_eq!(cache.lookup(12, key).map(|entry| entry.label), Some(b'P'));
        }
        assert_eq!(cache.squares[12].len(), super::PIECE_CACHE_VARIANTS_PER_SQUARE);
    }

    #[test]
    fn piece_cache_evicts_only_the_least_recently_used_square_variant() {
        let mut cache = super::PieceClassificationCache::new(77);
        for key in 1..=4 {
            cache.store(7, super::CachedPieceSquare {
                key, label: b'N', confidence: 0.93,
                distances: [0.3; 13], last_used: 0,
            });
        }
        assert!(cache.lookup(7, 1).is_some());
        cache.store(7, super::CachedPieceSquare {
            key: 5, label: b'B', confidence: 0.96,
            distances: [0.1; 13], last_used: 0,
        });
        assert!(cache.lookup(7, 1).is_some());
        assert!(cache.lookup(7, 2).is_none());
        assert!(cache.lookup(7, 3).is_some());
        assert!(cache.lookup(7, 4).is_some());
        assert!(cache.lookup(7, 5).is_some());
    }

    #[test]
    fn concurrent_piece_cache_merge_preserves_variants_learned_by_both_scans() {
        let mut shared = super::PieceClassificationCache::new(91);
        shared.store(2, super::CachedPieceSquare {
            key: 10, label: b'P', confidence: 0.94,
            distances: [0.2; 13], last_used: 0,
        });
        let mut scan_snapshot = shared.clone();
        let base_clock = scan_snapshot.clock;
        assert!(scan_snapshot.lookup(2, 10).is_some());
        scan_snapshot.store(2, super::CachedPieceSquare {
            key: 11, label: b'N', confidence: 0.96,
            distances: [0.1; 13], last_used: 0,
        });
        // A second scan updates the shared cache while the first scan classifies.
        shared.store(2, super::CachedPieceSquare {
            key: 12, label: b'B', confidence: 0.95,
            distances: [0.15; 13], last_used: 0,
        });
        shared.merge_touched(&scan_snapshot, base_clock);
        assert!(shared.lookup(2, 10).is_some());
        assert!(shared.lookup(2, 11).is_some());
        assert!(shared.lookup(2, 12).is_some());
    }

    #[test]
    fn knight_is_l_shape_only() {
        let mut board = [b'.'; 64];
        board[1] = b'N';
        assert!(geometry(&board, b'N', 1, 18));
        assert!(!geometry(&board, b'N', 1, 17));
    }
    #[test]
    fn validates_plausible_starting_position() {
        let board = b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        assert!(plausible_position(board));
    }
    #[test]
    fn rejects_missing_king_and_adjacent_kings() {
        let mut missing = [b'.'; 64];
        missing[4] = b'K';
        assert!(!plausible_position(&missing));
        let mut adjacent = [b'.'; 64];
        adjacent[4] = b'K';
        adjacent[12] = b'k';
        assert!(!plausible_position(&adjacent));
    }

    #[test]
    fn attack_map_covers_pawns_knights_kings_and_slider_blockers() {
        let mut board = [b'.'; 64];
        board[0] = b'K';
        board[8] = b'P';
        board[18] = b'N';
        board[24] = b'R';
        board[32] = b'p';
        let map = attack_map(&board, true);
        assert_ne!(map & (1u64 << 17), 0);
        assert_ne!(map & (1u64 << 1), 0);
        assert_ne!(map & (1u64 << 33), 0);
        assert_ne!(map & (1u64 << 32), 0);
        assert_eq!(map & (1u64 << 40), 0);
    }

    #[test]
    fn sliders_cannot_jump_pieces() {
        let mut board = [b'.'; 64];
        board[0] = b'B';
        board[9] = b'P';
        assert!(!geometry(&board, b'B', 0, 18));
    }

    #[test]
    fn fused_position_analysis_matches_individual_maps() {
        let mut board = [b'.'; 64];
        board[4] = b'K';
        board[60] = b'k';
        board[8] = b'P';
        board[48] = b'p';
        let white = attack_map(&board, true);
        let black = attack_map(&board, false);
        assert_ne!(white, black);
        assert!(plausible_position(&board));
    }

    #[test]
    fn lab_conversion_has_expected_neutral_and_primary_ranges() {
        let black = argb_to_lab(0xff000000u32 as i32);
        let white = argb_to_lab(0xffffffffu32 as i32);
        let red = argb_to_lab(0xffff0000u32 as i32);
        assert!(black[0] < 1.0 && (black[1] - 128.0).abs() < 1.0 && (black[2] - 128.0).abs() < 1.0);
        assert!(white[0] > 254.0 && (white[1] - 128.0).abs() < 1.0 && (white[2] - 128.0).abs() < 1.0);
        assert!(red[0] > 120.0 && red[1] > 170.0 && red[2] > 150.0);
    }

    #[test]
    fn repairs_misread_black_queen_as_white_bishop() {
        let board = b"RNBQKBNRPPPPPPPP................................pppppppprnbBkbnr";
        assert_eq!(board.len(), 64);
        let mut costs = vec![0.30f32; 64 * 13];
        for (sq, piece) in board.iter().copied().enumerate() {
            let idx = class_index(piece).unwrap();
            costs[sq * 13 + idx] = 0.02;
        }
        let d8 = 59usize;
        costs[d8 * 13 + class_index(b'B').unwrap()] = 0.050;
        costs[d8 * 13 + class_index(b'q').unwrap()] = 0.056;

        let repaired = repair_material_overflow(board, &costs).unwrap();
        assert_eq!(repaired[d8], b'q');
        assert_eq!(repaired.iter().filter(|p| p.is_ascii_uppercase()).count(), 16);
        assert_eq!(repaired.iter().filter(|p| p.is_ascii_lowercase()).count(), 16);
    }

    #[test]
    fn rust_board_locator_finds_centered_checkerboard() {
        let (w, h) = (240usize, 240usize);
        let mut pixels = vec![0xff101010u32 as i32; w * h];
        let (left, top, size) = (40usize, 40usize, 160usize);
        for y in 0..size {
            for x in 0..size {
                let light = ((x / 20) + (y / 20)) % 2 == 0;
                pixels[(top + y) * w + left + x] =
                    if light { 0xffd8d8d8u32 as i32 } else { 0xff343434u32 as i32 };
            }
        }
        let found = locate_board_rust(&pixels, w, h).expect("synthetic board should be found");
        assert!((found.0 as i32 - left as i32).abs() <= 8, "left={}", found.0);
        assert!((found.1 as i32 - top as i32).abs() <= 8, "top={}", found.1);
        assert!((found.2 as i32 - size as i32).abs() <= 12, "size={}", found.2);
    }


    #[test]
    fn rust_legal_move_generation_matches_initial_perft_one() {
        let board = b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        assert_eq!(legal_moves(board, true, 15, -1).len(), 20);
        assert_eq!(legal_moves(board, false, 15, -1).len(), 20);
    }


    fn perft_rust(board:&[u8;64],white:bool,castle:i32,ep:i32,depth:u8)->usize {
        if depth==0{return 1;}
        legal_moves(board,white,castle,ep).into_iter().map(|(from,to,promo)| {
            let (next,next_white,next_castle,next_ep,_,_)=
                apply_position_move(board,white,castle,ep,0,1,from,to,promo).unwrap();
            perft_rust(&next,next_white,next_castle,next_ep,depth-1)
        }).sum()
    }

    fn synthetic_checkerboard(modal:bool)->(Vec<i32>,usize,usize,usize,usize,usize) {
        let (w,h,left,top,size)=(240usize,240usize,40usize,40usize,160usize);
        let mut pixels=vec![0xff101010u32 as i32;w*h];
        for y in 0..size {for x in 0..size {
            let r=y/20;let c=x/20;
            let color=if (r+c)%2==0 {0xffd8d8d8u32 as i32}else{0xff343434u32 as i32};
            pixels[(top+y)*w+left+x]=color;
        }}
        if modal {
            // A uniform center card covers the central 4x4 board squares.
            for y in 2*20..6*20 {for x in 2*20..6*20 {
                pixels[(top+y)*w+left+x]=0xff777777u32 as i32;
            }}
        }
        (pixels,w,h,left,top,size)
    }

    #[test]
    fn live_transition_rejects_phantom_piece_material_gain() {
        let current = b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        let mut observed = *current; observed[20] = b'B';
        assert!(!super::live_transition_has_no_material_gain(current, &observed));
    }

    #[test]
    fn live_transition_allows_move_and_capture_material_changes() {
        let current = b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        let mut moved = *current; moved[12] = b'.'; moved[28] = b'P';
        assert!(super::live_transition_has_no_material_gain(current, &moved));
        let mut captured = moved; captured[52] = b'.';
        assert!(super::live_transition_has_no_material_gain(&moved, &captured));
    }

    #[test]
    fn rust_apply_move_updates_ep_turn_and_clocks() {
        let start=b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        let mut board=[b'.';64];board.copy_from_slice(start);
        let (after,white,castle,ep,half,full)=apply_position_move(&board,true,15,-1,0,1,12,28,0).unwrap();
        assert_eq!(after[12],b'.');assert_eq!(after[28],b'P');
        assert!(!white);assert_eq!(castle,15);assert_eq!(ep,20);assert_eq!(half,0);assert_eq!(full,1);
        let (after2,white2,_,ep2,half2,full2)=apply_position_move(&after,false,castle,ep,half,full,52,36,0).unwrap();
        assert_eq!(after2[52],b'.');assert_eq!(after2[36],b'p');
        assert!(white2);assert_eq!(ep2,44);assert_eq!(half2,0);assert_eq!(full2,2);
    }

    #[test]
    fn rust_legal_move_perft_two_is_400() {
        let start=b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        let mut board=[b'.';64];board.copy_from_slice(start);
        assert_eq!(perft_rust(&board,true,15,-1,2),400);
    }

    #[test]
    fn rust_initial_perft_three_matches_reference() {
        let start=b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        let mut board=[b'.';64];board.copy_from_slice(start);
        assert_eq!(perft_rust(&board,true,15,-1,3),8902);
    }

    #[test]
    fn rust_castling_perft_matches_kiwipete_reference() {
        // Canonical Kiwipete: 48 legal moves and 2,039 nodes at depth two.
        let position=crate::live::position::Position::parse(
            "r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1"
        ).unwrap();
        assert_eq!(position.legal_uci().len(),48);
        assert!(position.legal_uci().iter().any(|m|m=="e1c1"));
        assert!(position.legal_uci().iter().any(|m|m=="e1g1"));
        assert_eq!(perft_rust(&position.board,position.white_to_move,position.castling,position.ep_square,2),2039);
    }

    #[test]
    fn rust_en_passant_and_promotion_moves_are_generated_legally() {
        let ep=crate::live::position::Position::parse(
            "rnbqkbnr/1pp1pppp/p7/3pP3/8/8/PPPP1PPP/RNBQKBNR w KQkq d6 0 3"
        ).unwrap();
        assert!(ep.legal_uci().iter().any(|m|m=="e5d6"));
        let promotion=crate::live::position::Position::parse(
            "4k3/P7/8/8/8/8/8/4K3 w - - 0 1"
        ).unwrap();
        for suffix in ["q","r","b","n"] {
            assert!(promotion.legal_uci().iter().any(|m|m==&format!("a7a8{}",suffix)));
        }
    }

    #[test]
    fn rust_cached_region_validation_accepts_real_checkerboard() {
        let (pixels,w,h,left,top,size)=synthetic_checkerboard(false);
        assert!(verify_cached_region_rust(&pixels,w,h,left,top,size));
        assert!(!center_modal_occluded_rust(&pixels,w,h,left,top,size));
    }

    #[test]
    fn rust_modal_detection_rejects_uniform_center_overlay() {
        let (pixels,w,h,left,top,size)=synthetic_checkerboard(true);
        assert!(center_modal_occluded_rust(&pixels,w,h,left,top,size));
    }


    #[test]
    fn rust_exact_search_reconstructs_one_ply_move() {
        let start=b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        let after=apply_position_move(start,true,15,-1,0,1,12,28,0).unwrap().0;
        let paths=find_exact_paths(start,true,15,-1,&after,4);
        assert_eq!(paths.len(),1);
        assert_eq!(paths[0],vec![(12,28,0)]);
    }


    #[test]
    fn rust_two_army_classifier_separates_light_and_dark_pieces() {
        let mut labs=vec![0.0f32;192];
        let mut occupied=Vec::new();
        for i in 0usize..6 {
            occupied.push(i as i32);
            labs[i*3]=if i<3{45.0}else{210.0};
            labs[i*3+1]=128.0;labs[i*3+2]=128.0;
        }
        let result=classify_two_army_colors(&labs,&occupied,f32::NAN,f32::NAN);
        for i in 0..3{assert_eq!(result[i*2],-1.0);}
        for i in 3..6{assert_eq!(result[i*2],1.0);}
    }

    #[test]
    fn rust_color_feature_extraction_returns_finite_64_square_features() {
        let pixels=vec![0xff808080u32 as i32;VISION_CANONICAL_PIXELS];
        let signatures=vec![0.0f32;64*VISION_SIG_STRIDE];
        let result=vision_extract_color_features(&pixels,&signatures,&[]);
        let result=result.expect("valid canonical frame");
        assert!(result.iter().all(|v|v.is_finite()));
        assert_eq!(result.len(),256);
    }


    #[test]
    fn rust_square_signature_has_expected_shape_and_finite_channels() {
        let gray=vec![0.5f32;44*44];
        let sig=compute_square_signature_rust(&gray,44).unwrap();
        assert_eq!(sig.len(),2592);
        assert!(sig.iter().all(|v|v.is_finite()&&*v>=0.0&&*v<=1.0));
    }

    #[test]
    fn rust_extract_all_signatures_returns_64_signatures() {
        let pixels=vec![0xff808080u32 as i32;384*384];
        let result=extract_all_signatures_rust(&pixels,&[]).unwrap();
        assert_eq!(result.len(),64*2592);
        assert!(result.iter().all(|v|v.is_finite()));
    }


    #[test]
    fn rust_prototype_matcher_selects_exact_template() {
        let mut sig=vec![0.0f32;64*2592];
        let mut codes=vec![0i32;13];let mut counts=vec![0i32;13];
        let mut protos=vec![0.0f32;13*8*2592];
        // '.' at class 0, white pawn at class 1, black pawn at class 7.
        codes[0]=b'.' as i32;codes[1]=b'P' as i32;codes[7]=b'p' as i32;
        counts[0]=1;counts[1]=1;counts[7]=1;
        let proto_a=1*8*2592;
        let proto_b=7*8*2592;
        for i in 0..2592 {
            protos[proto_a+i]=if i<1296{0.15}else{0.8};
            protos[proto_b+i]=if i<1296{0.85}else{0.2};
            sig[i]=protos[proto_a+i];
        }
        let result=classify_piece_signatures_rust(&sig,&codes,&counts,&protos,&[],0,0,0,false,true).unwrap();
        assert_eq!(result[1],b'P' as u8 as f32);
        assert_eq!(result.len(),1+64+64+64*13+1);
    }


    #[test]
    fn rust_prototype_matcher_keeps_distance_matrix_separate_from_confidence() {
        let mut sig=vec![0.0f32;64*2592];
        let mut codes=vec![0i32;13];let mut counts=vec![0i32;13];
        let mut protos=vec![0.0f32;13*8*2592];
        codes[0]=b'.' as i32;codes[1]=b'P' as i32;codes[7]=b'p' as i32;
        counts[0]=1;counts[1]=1;counts[7]=1;
        for i in 0..2592 {
            protos[8*2592+i]=if i<1296{0.15}else{0.8};
            protos[7*8*2592+i]=if i<1296{0.85}else{0.2};
            sig[i]=protos[8*2592+i];
        }
        let result=classify_piece_signatures_rust(&sig,&codes,&counts,&protos,&[],0,0,0,false,true).unwrap();
        let confidence=result[1+64];
        let piece_distance=result[1+64+64+1];
        let enemy_distance=result[1+64+64+7];
        assert!(confidence.is_finite()&&confidence>=0.0&&confidence<=1.0);
        assert!(piece_distance.abs()<1e-7);
        assert!(enemy_distance>piece_distance);
    }


    #[test]
    fn rust_uncalibrated_classifier_keeps_empty_square_confidence() {
        let sig=vec![0.0f32;64*2592];
        let mut codes=vec![0i32;13];let mut counts=vec![0i32;13];
        let protos=vec![0.0f32;13*8*2592];
        codes[1]=b'P' as i32;codes[7]=b'p' as i32;
        counts[1]=1;counts[7]=1;
        let result=classify_piece_signatures_rust(&sig,&codes,&counts,&protos,&[],0,0,0,false,false).unwrap();
        for vis in 0..64 {
            assert_eq!(result[1+vis],b'.' as u8 as f32);
            assert!((result[1+64+vis]-0.8).abs()<1e-6);
        }
    }


    #[test]
    fn native_engine_recovery_backoff_is_bounded_and_session_state_is_independent() {
        let mut first = NativeEngineRecoveryState::default();
        let mut second = NativeEngineRecoveryState::default();
        assert_eq!(record_native_engine_failure(&mut first, 10_000), (1, 11_000));
        assert_eq!(record_native_engine_failure(&mut first, 20_000), (2, 22_000));
        assert_eq!(record_native_engine_failure(&mut first, 30_000), (3, 34_000));
        assert_eq!(record_native_engine_failure(&mut first, 40_000), (4, 48_000));
        assert_eq!(record_native_engine_failure(&mut first, 50_000), (5, 66_000));
        assert_eq!(record_native_engine_failure(&mut first, 70_000), (6, 100_000));
        assert_eq!(record_native_engine_failure(&mut first, 110_000), (6, 140_000));
        assert_eq!(record_native_engine_failure(&mut second, 5_000), (1, 6_000));
        assert_eq!(second.failure_count, 1);
        assert_eq!(first.failure_count, 6);
    }

    #[test]
    fn engine_recovery_state_is_session_scoped_and_reports_retry_deadline() {
        let mut first = NativeEngineRecoveryState::default();
        let mut second = NativeEngineRecoveryState::default();
        assert_eq!(first.failure_count, 0);
        assert_eq!(first.retry_at_ms, 0);
        assert_eq!(record_native_engine_failure(&mut first, 5_000), (1, 6_000));
        assert_eq!((first.failure_count, first.retry_at_ms), (1, 6_000));
        assert_eq!((second.failure_count, second.retry_at_ms), (0, 0));
        assert!(6_000 >= first.retry_at_ms);
        assert!(5_999 < first.retry_at_ms);
    }

    #[test]
    fn maximum_keeps_878_mb_while_ultra_can_use_1024_mb_hash() {
        assert_eq!(cap_native_engine_hash_mb("maximum", -1, 32), 878);
        assert_eq!(cap_native_engine_hash_mb("maximum", 512, 256), 878);
        assert_eq!(cap_native_engine_hash_mb("ultra", -1, 32), 1_024);
        assert_eq!(cap_native_engine_hash_mb("ultra", 512, 256), 1_024);
        assert_eq!(cap_native_engine_hash_mb("balanced", -1, 1_024), 1_024);
    }

    #[test]
    fn native_engine_resource_profile_respects_device_pressure() {
        let normal = compute_native_engine_resource_profile(4_096, 3_000, 8, false, false, 0);
        assert_eq!(normal.0, 8);
        assert!(normal.1 <= 512 && normal.1 >= 32);
        let low = compute_native_engine_resource_profile(4_096, 900, 8, true, false, 0);
        assert!(low.0 <= 4 && low.1 <= 256);
        let saver = compute_native_engine_resource_profile(8_192, 6_000, 8, false, true, 0);
        assert!(saver.0 <= 4 && saver.1 <= 512);
        let severe = compute_native_engine_resource_profile(8_192, 6_000, 8, false, false, 3);
        assert!(severe.0 <= 3 && severe.1 <= 512);
        let critical = compute_native_engine_resource_profile(8_192, 6_000, 8, false, false, 4);
        assert_eq!(critical.0, 1);
        assert!(critical.1 <= 384);
        let ultra_ceiling = compute_native_engine_resource_profile(8_192, 7_000, 16, false, false, 0);
        assert_eq!(ultra_ceiling.0, 8);
        assert_eq!(ultra_ceiling.1, 1_024);
        let available_memory_pressure = compute_native_engine_resource_profile(8_192, 700, 16, false, false, 0);
        assert!(available_memory_pressure.1 < 1_024);
    }

}


// Batched overlay geometry: Rust converts square indices into normalized coordinates
// once per analysis snapshot. Android Canvas remains responsible for presentation.
fn overlay_square_center(square: usize, black_orientation: bool) -> (f32, f32) {
    let file = square % 8;
    let rank = square / 8;
    let (col, row) = if black_orientation { (7 - file, rank) } else { (file, 7 - rank) };
    ((col as f32 + 0.5) / 8.0, (row as f32 + 0.5) / 8.0)
}

fn overlay_arrow_coordinates(moves: &[i32], black_orientation: bool) -> Option<Vec<f32>> {
    if moves.len() % 2 != 0 || moves.len() > 96 { return None; }
    let mut output = Vec::with_capacity((moves.len() / 2) * 4);
    for pair in moves.chunks_exact(2) {
        if !(0..64).contains(&pair[0]) || !(0..64).contains(&pair[1]) || pair[0] == pair[1] {
            return None;
        }
        let (fx, fy) = overlay_square_center(pair[0] as usize, black_orientation);
        let (tx, ty) = overlay_square_center(pair[1] as usize, black_orientation);
        output.extend_from_slice(&[fx, fy, tx, ty]);
    }
    Some(output)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeOverlayArrowCoordinates(
    env: JNIEnv<'_>, _class: JClass, moves: JIntArray, black_orientation: jboolean,
) -> jfloatArray {
    let len = env.get_array_length(&moves).unwrap_or(-1);
    if len < 0 || len > 96 || len % 2 != 0 { return std::ptr::null_mut(); }
    let mut values = vec![0i32; len as usize];
    if env.get_int_array_region(&moves, 0, &mut values).is_err() { return std::ptr::null_mut(); }
    let Some(coords) = overlay_arrow_coordinates(&values, black_orientation == JNI_TRUE) else {
        return std::ptr::null_mut();
    };
    let output = match env.new_float_array(coords.len() as i32) {
        Ok(array) => array, Err(_) => return std::ptr::null_mut(),
    };
    if env.set_float_array_region(&output, 0, &coords).is_err() { return std::ptr::null_mut(); }
    output.into_raw()
}

#[cfg(test)]
mod overlay_geometry_tests {
    use super::*;

    #[test]
    fn overlay_arrow_geometry_is_batched_and_orientation_aware() {
        let white = overlay_arrow_coordinates(&[0, 63, 8, 16], false).unwrap();
        assert_eq!(white.len(), 8);
        assert!((white[0] - 0.0625).abs() < 1e-6);
        assert!((white[1] - 0.9375).abs() < 1e-6);
        assert!((white[2] - 0.9375).abs() < 1e-6);
        assert!((white[3] - 0.0625).abs() < 1e-6);
        let black = overlay_arrow_coordinates(&[0, 63], true).unwrap();
        assert!((black[0] - 0.9375).abs() < 1e-6);
        assert!((black[1] - 0.0625).abs() < 1e-6);
        assert!(overlay_arrow_coordinates(&[0], false).is_none());
        assert!(overlay_arrow_coordinates(&[0, 64], false).is_none());
        assert!(overlay_arrow_coordinates(&[4, 4], false).is_none());
    }
}

fn overlay_mask_square_center(square: usize, board_size: usize, black_orientation: bool) -> (f32, f32) {
    let file = square % 8;
    let rank = square / 8;
    let (col, row) = if black_orientation { (7 - file, rank) } else { (file, 7 - rank) };
    let cell = board_size as f32 / 8.0;
    ((col as f32 + 0.5) * cell, (row as f32 + 0.5) * cell)
}
fn overlay_mask_circle(mask: &mut [u8], size: usize, cx: f32, cy: f32, radius: f32) {
    let r2 = radius * radius;
    let min_x = 0.max((cx - radius).floor() as i32) as usize;
    let max_x = (size as i32 - 1).min((cx + radius).ceil() as i32) as usize;
    let min_y = 0.max((cy - radius).floor() as i32) as usize;
    let max_y = (size as i32 - 1).min((cy + radius).ceil() as i32) as usize;
    if min_x >= size || min_y >= size { return; }
    for y in min_y..=max_y {
        let dy = y as f32 + 0.5 - cy;
        for x in min_x..=max_x {
            let dx = x as f32 + 0.5 - cx;
            if dx * dx + dy * dy <= r2 { mask[y * size + x] = 1; }
        }
    }
}
fn overlay_mask_triangle(mask: &mut [u8], size: usize, ax: f32, ay: f32, bx: f32, by: f32, cx: f32, cy: f32) {
    let min_x = 0.max(ax.min(bx).min(cx).floor() as i32 - 1) as usize;
    let max_x = (size as i32 - 1).min(ax.max(bx).max(cx).ceil() as i32 + 1) as usize;
    let min_y = 0.max(ay.min(by).min(cy).floor() as i32 - 1) as usize;
    let max_y = (size as i32 - 1).min(ay.max(by).max(cy).ceil() as i32 + 1) as usize;
    if min_x >= size || min_y >= size { return; }
    let edge = |x1: f32, y1: f32, x2: f32, y2: f32, px: f32, py: f32| (px-x1)*(y2-y1)-(py-y1)*(x2-x1);
    for y in min_y..=max_y {
        for x in min_x..=max_x {
            let px = x as f32 + 0.5;
            let py = y as f32 + 0.5;
            let e1 = edge(ax,ay,bx,by,px,py);
            let e2 = edge(bx,by,cx,cy,px,py);
            let e3 = edge(cx,cy,ax,ay,px,py);
            if !((e1 < 0.0 || e2 < 0.0 || e3 < 0.0) && (e1 > 0.0 || e2 > 0.0 || e3 > 0.0)) {
                mask[y * size + x] = 1;
            }
        }
    }
}
fn overlay_mask_quad(
    mask: &mut [u8], size: usize, x1: f32, y1: f32, x2: f32, y2: f32, half_width: f32
) {
    let dx = x2 - x1;
    let dy = y2 - y1;
    let len = (dx * dx + dy * dy).sqrt();
    if len < 1.0 || !half_width.is_finite() || half_width <= 0.0 { return; }
    let nx = -dy / len * half_width;
    let ny = dx / len * half_width;
    let ax = x1 + nx;
    let ay = y1 + ny;
    let bx = x2 + nx;
    let by = y2 + ny;
    let cx = x2 - nx;
    let cy = y2 - ny;
    let ex = x1 - nx;
    let ey = y1 - ny;
    overlay_mask_triangle(mask, size, ax, ay, bx, by, cx, cy);
    overlay_mask_triangle(mask, size, ax, ay, cx, cy, ex, ey);
}
fn overlay_mask_square_border(mask: &mut [u8], size: usize, visual: usize, cell: f32) {
    let col = visual % 8;
    let row = visual / 8;
    let x0 = ((col as f32 * cell).round() as usize).min(size - 1);
    let x1 = (((col + 1) as f32 * cell).round() as usize).clamp(x0 + 1, size);
    let y0 = ((row as f32 * cell).round() as usize).min(size - 1);
    let y1 = (((row + 1) as f32 * cell).round() as usize).clamp(y0 + 1, size);
    let border = 2usize.max((cell * 0.04).round() as usize + 2);
    for y in y0..y1 {
        for x in x0..x1 {
            if x-x0 < border || x1-1-x < border || y-y0 < border || y1-1-y < border {
                mask[y * size + x] = 1;
            }
        }
    }
}
fn overlay_mask_rectangle(
    mask: &mut [u8], board_size: usize,
    left: f32, top: f32, right: f32, bottom: f32
) {
    if board_size == 0 || mask.len() != board_size * board_size ||
        ![left, top, right, bottom].iter().all(|value| value.is_finite()) {
        return;
    }
    let max = board_size.saturating_sub(1) as f32;
    let x0 = (left.floor() - 2.0).clamp(0.0, max) as usize;
    let y0 = (top.floor() - 2.0).clamp(0.0, max) as usize;
    let x1 = (right.ceil() + 2.0).clamp(0.0, max) as usize;
    let y1 = (bottom.ceil() + 2.0).clamp(0.0, max) as usize;
    for y in y0..=y1 {
        for x in x0..=x1 {
            mask[y * board_size + x] = 1;
        }
    }
}

fn build_overlay_arrow_mask_rust(
    board_size: usize, from: &[i32], to: &[i32], categories: &[i32], promotions: &[u8], black: bool
) -> Option<Vec<u8>> {
    let count = from.len();
    if !(64..=768).contains(&board_size) || board_size % 8 != 0 || count == 0 || count > 24 ||
        to.len()!=count || categories.len()!=count || promotions.len()!=count ||
        from.iter().any(|v| !(0..64).contains(v)) || to.iter().any(|v| !(0..64).contains(v)) ||
        (0..count).any(|i| from[i]==to[i] || !(0..=3).contains(&categories[i])) { return None; }
    let mut mask=vec![0u8;board_size*board_size];
    let cell=board_size as f32/8.0;
    for i in 0..count {
        let f=from[i] as usize;
        let t=to[i] as usize;
        let category=categories[i];
        let promotion=promotions[i]==1;
        let quality_label=promotions[i]==2;
        let (x1,y1)=overlay_mask_square_center(f,board_size,black);
        let (x2,y2)=overlay_mask_square_center(t,board_size,black);
        if quality_label {
            // The persistent feedback is a small symbol badge only, never a move arrow.
            // Account for the entry animation's maximum 1.22x badge scale,
            // while keeping the recognition mask tightly around the board symbol.
            let badge_width=cell*0.58;
            let badge_height=cell*0.46;
            let badge_center_x=x2+cell*0.25;
            let badge_center_y=y2-cell*0.25;
            let left=(badge_center_x-badge_width*0.5).clamp(0.0,(board_size as f32-badge_width).max(0.0));
            let top=(badge_center_y-badge_height*0.5).clamp(0.0,(board_size as f32-badge_height).max(0.0));
            overlay_mask_rectangle(
                &mut mask,board_size,left-2.0,top-2.0,
                left+badge_width+2.0,top+badge_height+2.0
            );
            continue;
        }
        let fv=if black {(f/8)*8+7-f%8}else{(7-f/8)*8+f%8};
        let tv=if black {(t/8)*8+7-t%8}else{(7-t/8)*8+t%8};
        let dup=if promotion {(0..i).filter(|&j|from[j]==from[i]&&to[j]==to[i]).count()}else{0};
        if category==3 {
            overlay_mask_square_border(&mut mask,board_size,fv,cell);
            overlay_mask_square_border(&mut mask,board_size,tv,cell);
        }
        let dx=x2-x1;
        let dy=y2-y1;
        let len=(dx*dx+dy*dy).sqrt();
        if len<1.0 {continue;}
        let shift=if dup>0 {(if dup%2==1{1.0}else{-1.0})*(((dup+1)/2) as f32)*cell*0.055}else{0.0};
        let direct_ux=dx/len;
        let direct_uy=dy/len;
        let sx1=x1-direct_uy*shift;
        let sy1=y1+direct_ux*shift;
        let sx2=x2-direct_uy*shift;
        let sy2=y2+direct_ux*shift;
        let file_delta=(t%8).abs_diff(f%8);
        let rank_delta=(t/8).abs_diff(f/8);
        let knight_move=(file_delta==1&&rank_delta==2)||(file_delta==2&&rank_delta==1);
        let elbow_x=if file_delta==2{sx2}else{sx1};
        let elbow_y=if file_delta==2{sy1}else{sy2};
        let final_dx=if knight_move{sx2-elbow_x}else{dx};
        let final_dy=if knight_move{sy2-elbow_y}else{dy};
        let final_len=(final_dx*final_dx+final_dy*final_dy).sqrt();
        if final_len<1.0{continue;}
        let ux=final_dx/final_len;
        let uy=final_dy/final_len;
        let width=match category {0=>0.19,1=>0.19,2=>0.17,_=>0.18};
        let back=cell*(0.13+0.04*(dup.min(2) as f32));
        let tipx=sx2-ux*back;
        let tipy=sy2-uy*back;
        let endx=tipx-ux*cell*0.23;
        let endy=tipy-uy*cell*0.23;
        let shaft=1.75f32.max(cell*width*0.5)+2.0;
        if knight_move {
            overlay_mask_quad(&mut mask,board_size,sx1,sy1,elbow_x,elbow_y,shaft);
            overlay_mask_quad(&mut mask,board_size,elbow_x,elbow_y,endx,endy,shaft);
            let corner=shaft.ceil() as isize;
            let cx=elbow_x.round() as isize;
            let cy=elbow_y.round() as isize;
            for yy in (cy-corner)..=(cy+corner) {
                for xx in (cx-corner)..=(cx+corner) {
                    if xx>=0&&yy>=0&&(xx as usize)<board_size&&(yy as usize)<board_size {
                        mask[yy as usize*board_size+xx as usize]=1;
                    }
                }
            }
        } else {
            overlay_mask_quad(&mut mask,board_size,sx1,sy1,endx,endy,shaft);
        }
        let nx=-uy*(cell*0.25+2.0);
        let ny=ux*(cell*0.25+2.0);
        overlay_mask_triangle(&mut mask,board_size,tipx,tipy,endx+nx,endy+ny,endx-nx,endy-ny);
        if promotion {
            let badge_shift=if dup>0 {(if dup%2==1{-1.0}else{1.0})*cell*0.045}else{0.0};
            let radius=if dup>0{cell*0.16}else{cell*0.195};
            overlay_mask_circle(&mut mask,board_size,x2+cell*0.21+badge_shift,y2-cell*0.21,radius+2.5);
        }
    }
    Some(mask)
}
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeBuildOverlayArrowMask(
    env: JNIEnv<'_>, _class: JClass, board_size: jint,
    from_squares: JIntArray, to_squares: JIntArray, categories: JIntArray,
    promotions: JBooleanArray, black_orientation: jboolean,
) -> jbooleanArray {
    let n=env.get_array_length(&from_squares).unwrap_or(-1);
    if n<=0||n>24||env.get_array_length(&to_squares).unwrap_or(-1)!=n||
        env.get_array_length(&categories).unwrap_or(-1)!=n||env.get_array_length(&promotions).unwrap_or(-1)!=n {
        return std::ptr::null_mut();
    }
    let mut from=vec![0i32;n as usize];
    let mut to=vec![0i32;n as usize];
    let mut cats=vec![0i32;n as usize];
    let mut promo=vec![0u8;n as usize];
    if env.get_int_array_region(&from_squares,0,&mut from).is_err()||
        env.get_int_array_region(&to_squares,0,&mut to).is_err()||
        env.get_int_array_region(&categories,0,&mut cats).is_err()||
        env.get_boolean_array_region(&promotions,0,&mut promo).is_err() { return std::ptr::null_mut(); }
    let Some(mask)=build_overlay_arrow_mask_rust(board_size.max(0) as usize,&from,&to,&cats,&promo,black_orientation==JNI_TRUE) else {
        return std::ptr::null_mut();
    };
    let values:Vec<jboolean>=mask.into_iter().map(|v|if v!=0{JNI_TRUE}else{JNI_FALSE}).collect();
    let output=match env.new_boolean_array(values.len() as i32){Ok(a)=>a,Err(_)=>return std::ptr::null_mut()};
    if env.set_boolean_array_region(&output,0,&values).is_err(){return std::ptr::null_mut();}
    output.into_raw()
}
#[cfg(test)]
mod overlay_mask_tests {
    use super::*;
    #[test]
    fn arrow_shaft_mask_has_square_caps_and_covers_wide_edges() {
        let mut mask = vec![0u8; 256 * 256];
        overlay_mask_quad(&mut mask, 256, 64.0, 128.0, 192.0, 128.0, 12.0);
        assert_eq!(mask[128 * 256 + 190], 1);
        assert_eq!(mask[116 * 256 + 190], 1);
        assert_eq!(mask[128 * 256 + 197], 0);
    }
    #[test]
    fn knight_arrow_mask_covers_both_legs_and_the_elbow() {
        let mask=build_overlay_arrow_mask_rust(384,&[27],&[42],&[1],&[0],false).unwrap();
        let cell=48usize;
        let elbow_x=3*cell+cell/2;
        let elbow_y=2*cell+cell/2;
        assert_eq!(mask[elbow_y*384+elbow_x],1);
        assert_eq!(mask[(elbow_y+48)*384+elbow_x],1);
        assert_eq!(mask[elbow_y*384+(elbow_x-18)],1);
        assert!(mask.iter().filter(|&&v|v!=0).count()>0);
        let ordinary=build_overlay_arrow_mask_rust(384,&[12],&[28],&[1],&[0],false).unwrap();
        assert!(ordinary.iter().filter(|&&v|v!=0).count()>0);
        let feedback=build_overlay_arrow_mask_rust(384,&[27],&[42],&[0],&[0],false).unwrap();
        assert_eq!(feedback[elbow_y*384+elbow_x],1);
        assert_eq!(feedback[(elbow_y+48)*384+elbow_x],1);
        assert_eq!(feedback[elbow_y*384+(elbow_x-18)],1);
    }
    #[test]
    fn premove_mask_preserves_piece_interior_but_excludes_outline() {
        let mask=build_overlay_arrow_mask_rust(384,&[12],&[28],&[3],&[0],false).unwrap();
        let cell=48usize;
        let e2=6*8+4;
        let x0=(e2%8)*cell;
        let y0=(e2/8)*cell;
        assert_eq!(mask[(y0+2)*384+x0+2],1);
        assert_eq!(mask[(y0+12)*384+x0+12],0);
        assert!(mask.iter().filter(|&&v|v!=0).count()<384*384/5);
    }
    #[test]
    fn move_quality_symbol_mask_covers_badge_without_masking_an_arrow() {
        let mask=build_overlay_arrow_mask_rust(384,&[27],&[42],&[0],&[2],false).unwrap();
        let cell=48.0f32;
        let (cx,cy)=overlay_mask_square_center(42,384,false);
        let badge_center_x=cx+cell*0.25;
        let badge_center_y=cy-cell*0.25;
        let badge_center=(badge_center_y as usize)*384+badge_center_x as usize;
        assert_eq!(mask[badge_center],1);
        let (from_x,from_y)=overlay_mask_square_center(27,384,false);
        let shaft_mid_x=((from_x+cx)*0.5) as usize;
        let shaft_mid_y=((from_y+cy)*0.5) as usize;
        assert_eq!(mask[shaft_mid_y*384+shaft_mid_x],0);
        assert!(mask.iter().filter(|&&v|v!=0).count()<384*384/4);
    }

    #[test]
    fn overlay_mask_covers_arrow_without_obsolete_quality_marker() {
        let mask=build_overlay_arrow_mask_rust(384,&[21],&[36],&[1],&[0],false).unwrap();
        assert!(mask.iter().any(|&v|v!=0));
        assert!(mask.iter().filter(|&&v|v!=0).count()<384*384/4);
        let (cx,cy)=overlay_mask_square_center(36,384,false);
        let old_marker_x=(cx+48.0*0.21) as usize;
        let old_marker_y=(cy-48.0*0.21) as usize;
        // The circular category badge was removed, so its former footprint is not
        // masked unless it overlaps the actual arrow stroke/head.
        assert_eq!(mask[old_marker_y*384+old_marker_x],0);
    }
    #[test]
    fn overlay_mask_rejects_malformed_move_arrays() {
        assert!(build_overlay_arrow_mask_rust(384,&[1],&[1],&[0],&[0],false).is_none());
        assert!(build_overlay_arrow_mask_rust(384,&[1],&[64],&[0],&[0],false).is_none());
        assert!(build_overlay_arrow_mask_rust(384,&[1],&[2],&[9],&[0],false).is_none());
    }
}


// One-shot Rust vision decision: rank occupancy scores, identify occupied squares,
// classify the two piece armies, and map visual squares into chess bitboards.
// This replaces multiple Kotlin loops, boxed sorting, intermediate IntArray/Map
// objects, and an extra JNI call per live frame.
fn compute_vision_bitboards_rust(
    occ_scores: &[f32],
    fill_labs: &[f32],
    calibrated_white_l: f32,
    calibrated_black_l: f32,
    black_orientation: bool,
) -> (u64, u64) {
    if occ_scores.len() != 64 || fill_labs.len() != 192 ||
        occ_scores.iter().any(|v| !v.is_finite()) ||
        fill_labs.iter().any(|v| !v.is_finite()) {
        return (0, 0);
    }
    let mut order: Vec<usize> = (0..64).collect();
    // Stable descending sort preserves the original visual-index tie ordering.
    order.sort_by(|a, b| occ_scores[*b].total_cmp(&occ_scores[*a]));
    let mut best_k = 0usize;
    let mut best_ratio = 0.0f32;
    for k in 2..=32 {
        let occ_min = occ_scores[order[k - 1]];
        let emp_max = occ_scores[order[k]];
        if occ_min < 0.10 || emp_max > occ_min * 0.56 { continue; }
        let ratio = (occ_min + 0.01) / (emp_max + 0.01);
        if ratio > best_ratio {
            best_ratio = ratio;
            best_k = k;
        }
    }
    if best_k < 2 || best_ratio < 1.85 { return (0, 0); }
    let occupied: Vec<i32> = order[..best_k].iter().map(|&i| i as i32).collect();
    let army = classify_two_army_colors(fill_labs, &occupied, calibrated_white_l, calibrated_black_l);
    let mut white_bb = 0u64;
    let mut black_bb = 0u64;
    let mut classified = 0usize;
    for visual in occupied {
        let label = army[visual as usize * 2];
        if label == 0.0 { continue; }
        classified += 1;
        let visual = visual as usize;
        let row = visual / 8;
        let col = visual % 8;
        let square = if black_orientation {
            row * 8 + (7 - col)
        } else {
            (7 - row) * 8 + col
        };
        if label > 0.0 { white_bb |= 1u64 << square; }
        else { black_bb |= 1u64 << square; }
    }
    if classified != best_k { return (0, 0); }
    (white_bb, black_bb)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeComputeVisionBitboards(
    env: JNIEnv<'_>, _class: JClass,
    occupancy_scores: JFloatArray, fill_labs: JFloatArray,
    calibrated_white_l: jfloat, calibrated_black_l: jfloat,
    black_orientation: jboolean,
) -> jlongArray {
    if env.get_array_length(&occupancy_scores).unwrap_or(-1) != 64 ||
        env.get_array_length(&fill_labs).unwrap_or(-1) != 192 {
        return std::ptr::null_mut();
    }
    let mut occupancy = vec![0.0f32; 64];
    let mut labs = vec![0.0f32; 192];
    if env.get_float_array_region(&occupancy_scores, 0, &mut occupancy).is_err() ||
        env.get_float_array_region(&fill_labs, 0, &mut labs).is_err() {
        return std::ptr::null_mut();
    }
    let (white, black) = compute_vision_bitboards_rust(
        &occupancy, &labs, calibrated_white_l, calibrated_black_l,
        black_orientation == JNI_TRUE,
    );
    let values = [white as jlong, black as jlong];
    let output = match env.new_long_array(2) {
        Ok(array) => array, Err(_) => return std::ptr::null_mut(),
    };
    if env.set_long_array_region(&output, 0, &values).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[cfg(test)]
mod vision_bitboard_tests {
    use super::*;

    fn fixture() -> (Vec<f32>, Vec<f32>) {
        let mut occupancy = vec![0.02f32; 64];
        let mut labs = vec![0.0f32; 192];
        for i in 0..32 {
            occupancy[i] = 0.92;
            labs[i * 3] = if i < 16 { 220.0 } else { 42.0 };
            labs[i * 3 + 1] = 128.0;
            labs[i * 3 + 2] = 128.0;
        }
        (occupancy, labs)
    }

    #[test]
    fn rust_bitboard_computation_matches_visual_orientation_mapping() {
        let (occupancy, labs) = fixture();
        let (white, black) = compute_vision_bitboards_rust(
            &occupancy, &labs, f32::NAN, f32::NAN, false
        );
        assert_eq!(white.count_ones(), 16);
        assert_eq!(black.count_ones(), 16);
        // visual 0 -> a8 in White orientation; visual 16 -> a6.
        assert_ne!(white & (1u64 << 56), 0);
        assert_ne!(black & (1u64 << 40), 0);

        let (black_bottom_white, black_bottom_black) = compute_vision_bitboards_rust(
            &occupancy, &labs, f32::NAN, f32::NAN, true
        );
        assert_eq!(black_bottom_white.count_ones(), 16);
        assert_eq!(black_bottom_black.count_ones(), 16);
        // Black-at-bottom rotates the visual board: visual row 0 maps to rank 1,
        // and visual column 0 maps to file h (visual 16 therefore maps to h3).
        assert_ne!(black_bottom_white & (1u64 << 7), 0);
        assert_ne!(black_bottom_black & (1u64 << 23), 0);
    }

    #[test]
    fn rust_bitboard_computation_rejects_non_finite_and_unseparated_frames() {
        let (mut occupancy, labs) = fixture();
        occupancy[0] = f32::NAN;
        assert_eq!(compute_vision_bitboards_rust(&occupancy, &labs, f32::NAN, f32::NAN, false), (0, 0));
        let flat = vec![0.4f32; 64];
        assert_eq!(compute_vision_bitboards_rust(&flat, &labs, f32::NAN, f32::NAN, false), (0, 0));
    }
}


fn highlight_is_premove_or_check_tint(
    idx: usize,
    colors: &[[f32; 3]; 64],
    deltas: &[[f32; 3]; 64],
    border_unmasked: &[bool; 64],
) -> bool {
    if !border_unmasked[idx] { return false; }
    let [b,g,r] = colors[idx];
    let [db,dg,dr] = deltas[idx];
    let red_shift = dr - db.max(dg);
    let red_abs = r - b.max(g);
    if red_shift >= 28.0 && red_abs >= 34.0 { return true; }
    if r-g >= 24.0 && b-g >= 20.0 && ((dr-dg)+(db-dg)) >= 20.0 { return true; }
    (db-dg) >= 26.0 && (b-g) >= 22.0 && dg <= -24.0 && dr <= -24.0
}

fn highlight_pair_compatible(
    a: usize,
    b: usize,
    min_cos: f32,
    min_mag_ratio: f32,
    colors: &[[f32; 3]; 64],
    deltas: &[[f32; 3]; 64],
    distances: &[f32; 64],
    medians: &[[f32; 3]; 2],
    bg_sep: f32,
) -> bool {
    let dist_a = distances[a];
    let dist_b = distances[b];
    if dist_a < 16.0 || dist_b < 16.0 { return false; }
    let mag_ratio = dist_a.min(dist_b) / dist_a.max(dist_b).max(1e-6);
    let cosine = (deltas[a][0]*deltas[b][0] + deltas[a][1]*deltas[b][1] +
        deltas[a][2]*deltas[b][2]) / (dist_a*dist_b + 1e-8);
    if cosine >= min_cos && mag_ratio >= min_mag_ratio { return true; }

    let yg_a = deltas[a][0] < -18.0 && (deltas[a][1]-deltas[a][0]) > 18.0;
    let yg_b = deltas[b][0] < -18.0 && (deltas[b][1]-deltas[b][0]) > 18.0;
    if yg_a && yg_b && mag_ratio >= 0.34 { return true; }

    let parity_a = ((a/8)+(a%8)) & 1;
    let parity_b = ((b/8)+(b%8)) & 1;
    if parity_a != parity_b && mag_ratio >= 0.32 {
        let alpha = 0.42;
        let keep = 1.0-alpha;
        let imp_a = [
            (colors[a][0]-keep*medians[parity_a][0])/alpha,
            (colors[a][1]-keep*medians[parity_a][1])/alpha,
            (colors[a][2]-keep*medians[parity_a][2])/alpha,
        ];
        let imp_b = [
            (colors[b][0]-keep*medians[parity_b][0])/alpha,
            (colors[b][1]-keep*medians[parity_b][1])/alpha,
            (colors[b][2]-keep*medians[parity_b][2])/alpha,
        ];
        let db=imp_a[0]-imp_b[0];
        let dg=imp_a[1]-imp_b[1];
        let dr=imp_a[2]-imp_b[2];
        let implied_diff=(db*db+dg*dg+dr*dr).sqrt();
        let max_diff=25.0f32.max(bg_sep*0.35);
        if implied_diff <= max_diff { return true; }
    }
    false
}

// Return visual-square indices (pair_from, pair_to, single). -1 means absent.
// None means the native call could not process the input, allowing Kotlin fallback.
fn detect_highlighted_visual_pair_rust(canonical: &[i32], mask: &[u8]) -> Option<(i32,i32,i32)> {
    if canonical.len()!=VISION_CANONICAL_PIXELS ||
        (!mask.is_empty() && mask.len()!=VISION_CANONICAL_PIXELS) { return None; }

    let mut colors=[[0.0f32;3];64];
    let mut border_unmasked=[false;64];
    let(mut buf_b,mut buf_g,mut buf_r)=(vec![0.0f32;320],vec![0.0f32;320],vec![0.0f32;320]);
    for idx in 0..64 {
        let mut bg=[0.0f32;3];
        let count=vision_sample_background(canonical,mask,idx,&mut bg,&mut buf_b,&mut buf_g,&mut buf_r);
        colors[idx]=bg;
        border_unmasked[idx]=count>=6;
    }

    let mut deltas=[[0.0f32;3];64];
    let mut distances=[0.0f32;64];
    let mut medians=[[0.0f32;3];2];
    for parity in 0..2 {
        let mut bs=Vec::with_capacity(32);
        let mut gs=Vec::with_capacity(32);
        let mut rs=Vec::with_capacity(32);
        for idx in 0..64 {
            if ((idx/8+idx%8)&1)==parity && border_unmasked[idx] {
                bs.push(colors[idx][0]);
                gs.push(colors[idx][1]);
                rs.push(colors[idx][2]);
            }
        }
        if bs.is_empty() { return Some((-1,-1,-1)); }
        medians[parity]=[
            median_values(&mut bs),
            median_values(&mut gs),
            median_values(&mut rs),
        ];
        for idx in 0..64 {
            if ((idx/8+idx%8)&1)!=parity { continue; }
            if !border_unmasked[idx] {
                deltas[idx]=[0.0;3];
                distances[idx]=0.0;
            } else {
                let db=colors[idx][0]-medians[parity][0];
                let dg=colors[idx][1]-medians[parity][1];
                let dr=colors[idx][2]-medians[parity][2];
                deltas[idx]=[db,dg,dr];
                distances[idx]=(db*db+dg*dg+dr*dr).sqrt();
            }
        }
    }
    let db=medians[0][0]-medians[1][0];
    let dg=medians[0][1]-medians[1][1];
    let dr=medians[0][2]-medians[1][2];
    let bg_sep=(db*db+dg*dg+dr*dr).sqrt();

    let mut ranked:Vec<usize>=(0..64).collect();
    ranked.sort_by(|a,b| distances[*b].total_cmp(&distances[*a]));
    let first=ranked[0];
    let second=ranked[1];
    let third=ranked[2];
    let fourth=ranked[3];

    let has_premove_tint=ranked.iter().take(4)
        .any(|&idx| distances[idx]>=18.0 &&
            highlight_is_premove_or_check_tint(idx,&colors,&deltas,&border_unmasked));
    if has_premove_tint {
        let clean:Vec<usize>=ranked.iter().take(10).copied()
            .filter(|&idx| !highlight_is_premove_or_check_tint(idx,&colors,&deltas,&border_unmasked))
            .collect();
        if clean.is_empty() { return Some((-1,-1,-1)); }
        if clean.len()>=2 {
            let a=clean[0];let b=clean[1];let third_clean=if clean.len()>=3{clean[2]}else{b};
            if distances[b]>=18.0 {
                if distances[b]>=25.0 && distances[b]>=1.0f32.max(distances[third_clean])*2.2 {
                    return Some((a as i32,b as i32,-1));
                }
                if distances[b]>=1.0f32.max(distances[third_clean])*1.45 &&
                    highlight_pair_compatible(a,b,0.84,0.52,&colors,&deltas,&distances,&medians,bg_sep) {
                    return Some((a as i32,b as i32,-1));
                }
            }
        }
        let top=clean[0];
        let next=if clean.len()>=2{distances[clean[1]]}else{0.0};
        if distances[top]>=28.0 && next<16.0 && distances[top]>=1.0f32.max(next)*2.5 {
            return Some((-1,-1,top as i32));
        }
        return Some((-1,-1,-1));
    }

    if distances[second]>=25.0 && distances[second]>=1.0f32.max(distances[third])*2.5 {
        return Some((first as i32,second as i32,-1));
    }
    if distances[second]>=18.0 && distances[second]>=1.0f32.max(distances[third])*1.48 &&
        highlight_pair_compatible(first,second,0.85,0.55,&colors,&deltas,&distances,&medians,bg_sep) {
        let third_paired=distances[third]>14.0 &&
            (highlight_pair_compatible(first,third,0.84,0.52,&colors,&deltas,&distances,&medians,bg_sep) ||
             highlight_pair_compatible(second,third,0.84,0.52,&colors,&deltas,&distances,&medians,bg_sep));
        if distances[second]>=1.0f32.max(distances[third])*1.85 || !third_paired {
            return Some((first as i32,second as i32,-1));
        }
    }
    if distances[third]>=18.0 && distances[third]>=1.0f32.max(distances[fourth])*1.45 {
        let pairs=[(first,second,third),(first,third,second),(second,third,first)];
        let mut matching=Vec::with_capacity(2);
        for (a,b,other) in pairs {
            let cos_a=(deltas[a][0]*deltas[other][0]+deltas[a][1]*deltas[other][1]+deltas[a][2]*deltas[other][2])/
                (distances[a]*distances[other]+1e-8);
            let cos_b=(deltas[b][0]*deltas[other][0]+deltas[b][1]*deltas[other][1]+deltas[b][2]*deltas[other][2])/
                (distances[b]*distances[other]+1e-8);
            let incompatible=cos_a.max(cos_b)<0.65 &&
                !highlight_pair_compatible(a,other,0.84,0.52,&colors,&deltas,&distances,&medians,bg_sep) &&
                !highlight_pair_compatible(b,other,0.84,0.52,&colors,&deltas,&distances,&medians,bg_sep);
            if highlight_pair_compatible(a,b,0.84,0.52,&colors,&deltas,&distances,&medians,bg_sep) && incompatible {
                matching.push((a,b));
            }
        }
        if matching.len()==1 { return Some((matching[0].0 as i32,matching[0].1 as i32,-1)); }
    }
    if distances[first]>=28.0 && distances[second]<16.0 &&
        distances[first]>=1.0f32.max(distances[second])*2.5 {
        return Some((-1,-1,first as i32));
    }
    Some((-1,-1,-1))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeDetectHighlightedMovePair(
    env: JNIEnv<'_>, _class: JClass, canonical: JIntArray, arrow_mask: JBooleanArray,
) -> jintArray {
    if env.get_array_length(&canonical).unwrap_or(-1) as usize != VISION_CANONICAL_PIXELS {
        return std::ptr::null_mut();
    }
    let mask_len=env.get_array_length(&arrow_mask).unwrap_or(-1);
    if mask_len!=0 && mask_len as usize != VISION_CANONICAL_PIXELS { return std::ptr::null_mut(); }
    let mut pixels=vec![0i32;VISION_CANONICAL_PIXELS];
    let mut mask=vec![0u8;mask_len.max(0) as usize];
    if env.get_int_array_region(&canonical,0,&mut pixels).is_err() ||
        (!mask.is_empty() && env.get_boolean_array_region(&arrow_mask,0,&mut mask).is_err()) {
        return std::ptr::null_mut();
    }
    let Some((a,b,single))=detect_highlighted_visual_pair_rust(&pixels,&mask) else {
        return std::ptr::null_mut();
    };
    let values=[a,b,single];
    let out=match env.new_int_array(3){Ok(v)=>v,Err(_)=>return std::ptr::null_mut()};
    if env.set_int_array_region(&out,0,&values).is_err(){return std::ptr::null_mut();}
    out.into_raw()
}

#[cfg(test)]
mod highlighted_square_tests {
    use super::*;
    #[test]
    fn flat_uniform_frame_has_no_highlight_pair() {
        let pixels=vec![0xff808080u32 as i32;VISION_CANONICAL_PIXELS];
        assert_eq!(detect_highlighted_visual_pair_rust(&pixels,&[]),Some((-1,-1,-1)));
    }
    #[test]
    fn highlight_detector_rejects_wrong_input_shapes() {
        assert_eq!(detect_highlighted_visual_pair_rust(&[],&[]),None);
        let pixels=vec![0xff808080u32 as i32;VISION_CANONICAL_PIXELS];
        assert_eq!(detect_highlighted_visual_pair_rust(&pixels,&[0u8;64]),None);
    }
}

#[cfg(test)]
mod highlighted_rendering_regression_tests {
    use super::*;

    fn checkerboard(highlighted: &[usize]) -> Vec<i32> {
        let mut pixels = vec![0i32; VISION_CANONICAL_PIXELS];
        for y in 0..VISION_BOARD_SIZE {
            for x in 0..VISION_BOARD_SIZE {
                let visual = (y / VISION_STEP) * 8 + (x / VISION_STEP);
                let color = if highlighted.contains(&visual) {
                    0xfff7ec74u32
                } else if ((y / VISION_STEP + x / VISION_STEP) & 1) == 0 {
                    0xfff0d9b5u32
                } else {
                    0xffb58863u32
                };
                pixels[y * VISION_BOARD_SIZE + x] = color as i32;
            }
        }
        pixels
    }

    #[test]
    fn synthetic_highlight_pair_is_recognized_in_visual_square_coordinates() {
        let pixels = checkerboard(&[9, 11]);
        assert_eq!(detect_highlighted_visual_pair_rust(&pixels, &[]), Some((9, 11, -1)));
    }

    #[test]
    fn synthetic_single_square_highlight_is_preserved() {
        let pixels = checkerboard(&[9]);
        assert_eq!(detect_highlighted_visual_pair_rust(&pixels, &[]), Some((-1, -1, 9)));
    }
}


// Complete the 64x13 prototype-distance matrix only when structural board repair is
// required. The classifier may intentionally skip the opposite army's classes on a
// confidently colored square; repair needs those alternatives, but should not calculate
// them in Kotlin's per-square loops.
fn complete_piece_class_distances_rust(
    signatures: &[f32],
    class_codes: &[i32],
    counts: &[i32],
    prototypes: &[f32],
    initial_costs: &[f32],
    black_orientation: bool,
) -> Option<Vec<f32>> {
    const SIG_LEN: usize = 2592;
    const MAX_PER: usize = 8;
    if signatures.len() != 64 * SIG_LEN ||
        class_codes.len() != 13 || counts.len() != 13 ||
        prototypes.len() != 13 * MAX_PER * SIG_LEN ||
        initial_costs.len() != 64 * 13 ||
        counts.iter().any(|count| *count < 0 || *count as usize > MAX_PER) {
        return None;
    }
    let mut output = initial_costs.to_vec();
    for square in 0..64 {
        let visual_index = if black_orientation {
            (square / 8) * 8 + (7 - square % 8)
        } else {
            (7 - square / 8) * 8 + square % 8
        };
        let signature = &signatures[visual_index * SIG_LEN..(visual_index + 1) * SIG_LEN];
        for (target_index, piece) in RECOGNITION_CLASSES.iter().copied().enumerate().skip(1) {
            let cost_index = square * 13 + target_index;
            if output[cost_index].is_finite() && output[cost_index] < f32::MAX / 2.0 {
                continue;
            }
            let class_slot = match class_codes.iter().position(|code| *code == piece as i32) {
                Some(slot) if counts[slot] > 0 => slot,
                _ => continue,
            };
            let mut best = f32::MAX;
            let base = class_slot * MAX_PER * SIG_LEN;
            for prototype_index in 0..counts[class_slot] as usize {
                let start = base + prototype_index * SIG_LEN;
                let prototype = &prototypes[start..start + SIG_LEN];
                let distance = shift_search_mse_rust(signature, prototype);
                if distance < best { best = distance; }
                if best <= 0.008 { break; }
            }
            output[cost_index] = best;
        }
    }
    Some(output)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeCompletePieceClassDistances(
    env: JNIEnv<'_>, _class: JClass,
    signatures: JFloatArray, class_codes: JIntArray, counts: JIntArray,
    prototypes: JFloatArray, initial_costs: JFloatArray, black_orientation: jboolean,
) -> jfloatArray {
    if env.get_array_length(&signatures).unwrap_or(-1) != 64 * 2592 ||
        env.get_array_length(&class_codes).unwrap_or(-1) != 13 ||
        env.get_array_length(&counts).unwrap_or(-1) != 13 ||
        env.get_array_length(&prototypes).unwrap_or(-1) != 13 * 8 * 2592 ||
        env.get_array_length(&initial_costs).unwrap_or(-1) != 64 * 13 {
        return std::ptr::null_mut();
    }
    let mut sig = vec![0.0f32; 64 * 2592];
    let mut codes = vec![0i32; 13];
    let mut proto_counts = vec![0i32; 13];
    let mut proto_data = vec![0.0f32; 13 * 8 * 2592];
    let mut initial = vec![f32::MAX; 64 * 13];
    if env.get_float_array_region(&signatures, 0, &mut sig).is_err() ||
        env.get_int_array_region(&class_codes, 0, &mut codes).is_err() ||
        env.get_int_array_region(&counts, 0, &mut proto_counts).is_err() ||
        env.get_float_array_region(&prototypes, 0, &mut proto_data).is_err() ||
        env.get_float_array_region(&initial_costs, 0, &mut initial).is_err() {
        return std::ptr::null_mut();
    }
    let Some(result) = complete_piece_class_distances_rust(
        &sig, &codes, &proto_counts, &proto_data, &initial, black_orientation == JNI_TRUE
    ) else { return std::ptr::null_mut(); };
    let output = match env.new_float_array(result.len() as i32) {
        Ok(array) => array, Err(_) => return std::ptr::null_mut(),
    };
    if env.set_float_array_region(&output, 0, &result).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[cfg(test)]
mod complete_piece_cost_tests {
    use super::*;

    #[test]
    fn preserves_existing_costs_and_fills_missing_classes_in_rust() {
        let signatures = vec![0.0f32; 64 * 2592];
        let mut codes = vec![0i32; 13];
        let mut counts = vec![0i32; 13];
        let prototypes = vec![0.0f32; 13 * 8 * 2592];
        for (index, piece) in RECOGNITION_CLASSES.iter().enumerate() {
            codes[index] = *piece as i32;
            if index > 0 {
                counts[index] = 1;
            }
        }
        let mut initial = vec![f32::MAX; 64 * 13];
        initial[0 * 13 + 1] = 0.123;
        let result = complete_piece_class_distances_rust(
            &signatures, &codes, &counts, &prototypes, &initial, false
        ).unwrap();
        assert_eq!(result[1], 0.123, "existing classifier costs must be retained");
        assert_eq!(result[2], 0.0, "missing class distances must be computed");
        assert_eq!(result.len(), 64 * 13);
    }

    #[test]
    fn missing_class_cost_uses_the_correct_visual_signature_for_each_orientation() {
        let mut signatures = vec![0.0f32; 64 * 2592];
        let mut codes = vec![0i32; 13];
        let mut counts = vec![0i32; 13];
        let mut prototypes = vec![0.0f32; 13 * 8 * 2592];
        for (index, piece) in RECOGNITION_CLASSES.iter().enumerate() {
            codes[index] = *piece as i32;
        }
        counts[1] = 1;
        let pbase = 1 * 8 * 2592;
        prototypes[pbase..pbase + 2592].fill(0.25);
        // Chess square a2 (index 8) is visual index 48 in White orientation,
        // and visual index 15 in Black orientation.
        signatures[48 * 2592..49 * 2592].fill(0.25);
        let initial = vec![f32::MAX; 64 * 13];
        let white = complete_piece_class_distances_rust(
            &signatures, &codes, &counts, &prototypes, &initial, false
        ).unwrap();
        let black = complete_piece_class_distances_rust(
            &signatures, &codes, &counts, &prototypes, &initial, true
        ).unwrap();
        assert_eq!(white[8 * 13 + 1], 0.0);
        assert!(black[8 * 13 + 1] > 0.0);
    }

    #[test]
    fn rejects_malformed_repair_distance_inputs() {
        assert!(complete_piece_class_distances_rust(&[], &[0;13], &[0;13], &[], &[], false).is_none());
    }
}

fn vision_king_distance(a: usize, b: usize) -> usize {
    let rank_a = a / 8;
    let file_a = a % 8;
    let rank_b = b / 8;
    let file_b = b % 8;
    rank_a.abs_diff(rank_b).max(file_a.abs_diff(file_b))
}

fn vision_class_cost(costs: &[f32], square: usize, piece: u8) -> f32 {
    match class_index(piece) {
        Some(index) if costs.len() == 64 * 13 => costs[square * 13 + index],
        _ => f32::MAX,
    }
}

fn vision_best_replacement(costs: &[f32], square: usize, candidates: &[u8]) -> u8 {
    let mut best_piece = *candidates.first().unwrap_or(&b'.');
    let mut best_cost = f32::MAX;
    for piece in candidates.iter().copied() {
        let cost = vision_class_cost(costs, square, piece);
        if cost < best_cost {
            best_cost = cost;
            best_piece = piece;
        }
    }
    best_piece
}

fn vision_alt_pieces(square: usize, white: bool) -> &'static [u8] {
    let back_rank = square / 8 == 0 || square / 8 == 7;
    match (white, back_rank) {
        (true, true) => b"QRBN",
        (false, true) => b"qrbn",
        (true, false) => b"QRBNP",
        (false, false) => b"qrbnp",
    }
}

fn vision_square_lightness(fill_labs: &[f32], square: usize, black_orientation: bool) -> f32 {
    if fill_labs.len() != 192 { return 128.0; }
    let rank = square / 8;
    let file = square % 8;
    let visual = if black_orientation {
        rank * 8 + (7 - file)
    } else {
        (7 - rank) * 8 + file
    };
    fill_labs[visual * 3]
}

fn vision_find_king_candidate(
    repaired: &[u8; 64],
    costs: &[f32],
    occupied_bb: u64,
    army_bb: u64,
    other_king_square: Option<usize>,
    king_piece: u8,
    white: bool,
    require_same_army: bool,
    require_non_adjacent: bool,
) -> Option<usize> {
    let mut best_square = None;
    let mut best_score = f32::MAX;
    for square in 0..64 {
        let current = repaired[square];
        if current == b'K' || current == b'k' { continue; }
        if require_non_adjacent {
            if let Some(other) = other_king_square {
                if vision_king_distance(square, other) < 2 { continue; }
            }
        }
        let bit = 1u64 << square;
        let occupied = if occupied_bb != 0 { occupied_bb & bit != 0 } else { current != b'.' };
        if !occupied { continue; }
        if require_same_army {
            let belongs = if army_bb != 0 {
                army_bb & bit != 0
            } else {
                current != b'.' && current.is_ascii_uppercase() == white
            };
            if !belongs { continue; }
        }
        let alternatives = vision_alt_pieces(square, white);
        let alt_best = alternatives.iter().map(|piece| vision_class_cost(costs, square, *piece))
            .fold(f32::MAX, f32::min);
        let score = vision_class_cost(costs, square, king_piece) - 0.55 * alt_best;
        if score < best_score {
            best_score = score;
            best_square = Some(square);
        }
    }
    best_square
}

fn vision_best_relocate_king(
    repaired: &[u8; 64],
    costs: &[f32],
    occupied_bb: u64,
    army_bb: u64,
    king_piece: u8,
    white: bool,
    fixed_other_king: usize,
    exclude_square: usize,
) -> (Option<usize>, f32) {
    for pass in 0..2 {
        let mut best_square = None;
        let mut best_cost = f32::MAX;
        for square in 0..64 {
            if square == fixed_other_king || square == exclude_square ||
                vision_king_distance(square, fixed_other_king) < 2 {
                continue;
            }
            let current = repaired[square];
            let bit = 1u64 << square;
            let occupied = if occupied_bb != 0 { occupied_bb & bit != 0 } else { current != b'.' };
            if !occupied { continue; }
            let same_army = if army_bb != 0 {
                army_bb & bit != 0
            } else {
                current != b'.' && current.is_ascii_uppercase() == white
            };
            if pass == 0 && !same_army { continue; }
            let alternatives = vision_alt_pieces(square, white);
            let alt_best = alternatives.iter().map(|piece| vision_class_cost(costs, square, *piece))
                .fold(f32::MAX, f32::min);
            let cross_penalty = if same_army { 0.0 } else { 0.04 };
            let score = vision_class_cost(costs, square, king_piece) - 0.55 * alt_best + cross_penalty;
            if score < best_cost {
                best_cost = score;
                best_square = Some(square);
            }
        }
        if best_square.is_some() { return (best_square, best_cost); }
    }
    (None, f32::MAX)
}

// Rust-first structural repair port. The Kotlin caller keeps its existing implementation
// as a compatibility fallback if native data is unavailable or the JNI result is invalid.
fn repair_legal_visual_board_rust(
    board: &[u8],
    costs: &[f32],
    fill_labs: &[f32],
    occupied_bb: u64,
    white_bb: u64,
    black_bb: u64,
    black_orientation: bool,
) -> Option<([u8; 64], u64, u64)> {
    if board.len() != 64 || costs.len() != 64 * 13 || fill_labs.len() != 192 ||
        !board.iter().all(|piece| RECOGNITION_CLASSES.contains(piece)) {
        return None;
    }
    let mut repaired = [b'.'; 64];
    repaired.copy_from_slice(board);
    let mut adjusted_white = white_bb;
    let mut adjusted_black = black_bb;

    // Fast exit for already plausible board material and non-adjacent kings.
    if plausible_position(&repaired) {
        return Some((repaired, adjusted_white, adjusted_black));
    }

    // 1. Pawns cannot remain on the first or eighth rank.
    for square in 0..64 {
        if square / 8 != 0 && square / 8 != 7 { continue; }
        if repaired[square] == b'P' {
            repaired[square] = vision_best_replacement(costs, square, b"NBRQ");
        } else if repaired[square] == b'p' {
            repaired[square] = vision_best_replacement(costs, square, b"nbrq");
        }
    }

    // 2a. If the classifier produced two same-color kings and no opposite king,
    // flip the less plausible king according to lightness, then prototype-cost margin.
    let raw_white_kings: Vec<usize> = (0..64).filter(|&sq| repaired[sq] == b'K').collect();
    let raw_black_kings: Vec<usize> = (0..64).filter(|&sq| repaired[sq] == b'k').collect();
    if raw_white_kings.len() == 2 && raw_black_kings.is_empty() &&
        vision_king_distance(raw_white_kings[0], raw_white_kings[1]) >= 2 {
        let s0 = raw_white_kings[0];
        let s1 = raw_white_kings[1];
        let l0 = vision_square_lightness(fill_labs, s0, black_orientation);
        let l1 = vision_square_lightness(fill_labs, s1, black_orientation);
        let flip = if (l0 - l1).abs() >= 2.0 {
            if l0 <= l1 { s0 } else { s1 }
        } else {
            let m0 = vision_class_cost(costs, s0, b'k') - vision_class_cost(costs, s0, b'K');
            let m1 = vision_class_cost(costs, s1, b'k') - vision_class_cost(costs, s1, b'K');
            if m0 <= m1 { s0 } else { s1 }
        };
        repaired[flip] = b'k';
        let bit = 1u64 << flip;
        adjusted_white &= !bit;
        adjusted_black |= bit;
    } else if raw_black_kings.len() == 2 && raw_white_kings.is_empty() &&
        vision_king_distance(raw_black_kings[0], raw_black_kings[1]) >= 2 {
        let s0 = raw_black_kings[0];
        let s1 = raw_black_kings[1];
        let l0 = vision_square_lightness(fill_labs, s0, black_orientation);
        let l1 = vision_square_lightness(fill_labs, s1, black_orientation);
        let flip = if (l0 - l1).abs() >= 2.0 {
            if l0 >= l1 { s0 } else { s1 }
        } else {
            let m0 = vision_class_cost(costs, s0, b'K') - vision_class_cost(costs, s0, b'k');
            let m1 = vision_class_cost(costs, s1, b'K') - vision_class_cost(costs, s1, b'k');
            if m0 <= m1 { s0 } else { s1 }
        };
        repaired[flip] = b'K';
        let bit = 1u64 << flip;
        adjusted_black &= !bit;
        adjusted_white |= bit;
    }

    // 2b. Enforce exactly one king per army, never choosing a keeper that is adjacent
    // to the opposite king when a non-adjacent alternative exists.
    for (king_piece, white) in [(b'K', true), (b'k', false)] {
        let other_piece = if white { b'k' } else { b'K' };
        let army_bb = if white { adjusted_white } else { adjusted_black };
        let king_squares: Vec<usize> = (0..64).filter(|&sq| repaired[sq] == king_piece).collect();
        let other_king = (0..64).find(|&sq| repaired[sq] == other_piece);
        if king_squares.len() > 1 {
            let mut valid_pool: Vec<usize> = if let Some(other) = other_king {
                king_squares.iter().copied().filter(|&sq| vision_king_distance(sq, other) >= 2).collect()
            } else { king_squares.clone() };
            if valid_pool.is_empty() { valid_pool = king_squares.clone(); }
            let keeper = valid_pool.into_iter().min_by(|a,b| {
                let alt_a = vision_alt_pieces(*a, white).iter().map(|p| vision_class_cost(costs,*a,*p)).fold(f32::MAX,f32::min);
                let alt_b = vision_alt_pieces(*b, white).iter().map(|p| vision_class_cost(costs,*b,*p)).fold(f32::MAX,f32::min);
                (vision_class_cost(costs,*a,king_piece)-alt_a).total_cmp(
                    &(vision_class_cost(costs,*b,king_piece)-alt_b)
                )
            });
            for square in king_squares {
                if Some(square) != keeper {
                    repaired[square] = vision_best_replacement(costs, square, vision_alt_pieces(square, white));
                }
            }
        } else if king_squares.is_empty() {
            let mut best = vision_find_king_candidate(
                &repaired, costs, occupied_bb, army_bb, other_king,
                king_piece, white, true, true
            );
            if best.is_none() {
                best = vision_find_king_candidate(
                    &repaired, costs, occupied_bb, army_bb, other_king,
                    king_piece, white, false, true
                );
            }
            if best.is_none() {
                best = vision_find_king_candidate(
                    &repaired, costs, occupied_bb, army_bb, other_king,
                    king_piece, white, true, false
                );
            }
            if let Some(square) = best {
                repaired[square] = king_piece;
                let bit = 1u64 << square;
                if white {
                    adjusted_white |= bit;
                    adjusted_black &= !bit;
                } else {
                    adjusted_black |= bit;
                    adjusted_white &= !bit;
                }
            }
        }
    }

    // 2c. If the surviving kings are adjacent, compare demoting/moving Black vs White.
    let current_white_king = (0..64).find(|&sq| repaired[sq] == b'K');
    let current_black_king = (0..64).find(|&sq| repaired[sq] == b'k');
    if let (Some(white_king), Some(black_king)) = (current_white_king, current_black_king) {
        if vision_king_distance(white_king, black_king) < 2 {
            let white_alts = vision_alt_pieces(white_king, true);
            let black_alts = vision_alt_pieces(black_king, false);
            let white_demote = white_alts.iter().map(|p| vision_class_cost(costs,white_king,*p))
                .fold(f32::MAX,f32::min) - vision_class_cost(costs,white_king,b'K');
            let black_demote = black_alts.iter().map(|p| vision_class_cost(costs,black_king,*p))
                .fold(f32::MAX,f32::min) - vision_class_cost(costs,black_king,b'k');
            let (new_black, new_black_cost) = vision_best_relocate_king(
                &repaired,costs,occupied_bb,adjusted_black,b'k',false,white_king,black_king
            );
            let (new_white, new_white_cost) = vision_best_relocate_king(
                &repaired,costs,occupied_bb,adjusted_white,b'K',true,black_king,white_king
            );
            let move_black_total = if new_black.is_some() { black_demote + new_black_cost } else { f32::MAX };
            let move_white_total = if new_white.is_some() { white_demote + new_white_cost } else { f32::MAX };
            if let Some(square) = new_black.filter(|_| move_black_total <= move_white_total) {
                repaired[black_king] = vision_best_replacement(costs, black_king, black_alts);
                repaired[square] = b'k';
                let bit = 1u64 << square;
                adjusted_black |= bit;
                adjusted_white &= !bit;
            } else if let Some(square) = new_white {
                repaired[white_king] = vision_best_replacement(costs, white_king, white_alts);
                repaired[square] = b'K';
                let bit = 1u64 << square;
                adjusted_white |= bit;
                adjusted_black &= !bit;
            }
        }
    }

    // 3. Cap pawns at eight per army; relabel the least plausible excess pawns first.
    for (pawn, officers) in [(b'P', &b"NBRQ"[..]), (b'p', &b"nbrq"[..])] {
        let pawn_squares: Vec<usize> = (0..64).filter(|&sq| repaired[sq] == pawn).collect();
        if pawn_squares.len() > 8 {
            let mut ranked = pawn_squares.clone();
            ranked.sort_by(|a,b| {
                let best_alt_a = officers.iter().map(|p| vision_class_cost(costs,*a,*p)).fold(f32::MAX,f32::min);
                let best_alt_b = officers.iter().map(|p| vision_class_cost(costs,*b,*p)).fold(f32::MAX,f32::min);
                let score_a = vision_class_cost(costs,*a,pawn)-best_alt_a;
                let score_b = vision_class_cost(costs,*b,pawn)-best_alt_b;
                score_b.total_cmp(&score_a)
            });
            for square in ranked.into_iter().take(pawn_squares.len()-8) {
                repaired[square] = vision_best_replacement(costs,square,officers);
            }
        }
    }

    // 4. Reuse the existing Rust material-conservation repair and update army masks
    // for any cross-army or same-army relabels it makes.
    if let Some(material_repaired) = repair_material_overflow(&repaired, costs) {
        for square in 0..64 {
            if material_repaired[square] == repaired[square] { continue; }
            repaired[square] = material_repaired[square];
            let bit = 1u64 << square;
            if repaired[square].is_ascii_uppercase() {
                adjusted_white |= bit;
                adjusted_black &= !bit;
            } else {
                adjusted_black |= bit;
                adjusted_white &= !bit;
            }
        }
    }
    Some((repaired, adjusted_white, adjusted_black))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeRepairLegalVisualBoard(
    mut env: JNIEnv<'_>, _class: JClass,
    board: JString, costs: JFloatArray, fill_labs: JFloatArray,
    occupied_bb: jlong, white_bb: jlong, black_bb: jlong, black_orientation: jboolean,
) -> jlongArray {
    let board_string: String = match env.get_string(&board) {
        Ok(value) => value.into(), Err(_) => return std::ptr::null_mut(),
    };
    if board_string.as_bytes().len()!=64 ||
        env.get_array_length(&costs).unwrap_or(-1)!=64*13 ||
        env.get_array_length(&fill_labs).unwrap_or(-1)!=192 {
        return std::ptr::null_mut();
    }
    let mut raw_costs=vec![f32::MAX;64*13];
    let mut labs=vec![0.0f32;192];
    if env.get_float_array_region(&costs,0,&mut raw_costs).is_err() ||
        env.get_float_array_region(&fill_labs,0,&mut labs).is_err() {
        return std::ptr::null_mut();
    }
    let Some((repaired,white,black))=repair_legal_visual_board_rust(
        board_string.as_bytes(),&raw_costs,&labs,occupied_bb as u64,white_bb as u64,black_bb as u64,
        black_orientation==JNI_TRUE
    ) else { return std::ptr::null_mut(); };
    let mut values=vec![0i64;66];
    for i in 0..64 { values[i]=repaired[i] as i64; }
    values[64]=white as i64;
    values[65]=black as i64;
    let output=match env.new_long_array(66){Ok(array)=>array,Err(_)=>return std::ptr::null_mut()};
    if env.set_long_array_region(&output,0,&values).is_err(){return std::ptr::null_mut();}
    output.into_raw()
}

#[cfg(test)]
mod legal_visual_repair_tests {
    use super::*;

    fn costs_with_preferences(preferences: &[(usize,u8,f32)]) -> Vec<f32> {
        let mut costs=vec![10.0f32;64*13];
        for (square,piece,cost) in preferences {
            let index=class_index(*piece).unwrap();
            costs[*square*13+index]=*cost;
        }
        costs
    }

    #[test]
    fn rust_repair_corrects_back_rank_pawn_and_preserves_masks() {
        let mut board=[b'.';64];
        board[4]=b'K'; board[60]=b'k'; board[0]=b'P';
        let costs=costs_with_preferences(&[(0,b'R',0.01),(0,b'P',0.5)]);
        let (fixed,white,black)=repair_legal_visual_board_rust(
            &board,&costs,&[128.0;192],(1u64<<4)|(1u64<<60)|(1u64<<0),
            (1u64<<4)|(1u64<<0),1u64<<60,false
        ).unwrap();
        assert_eq!(fixed[0],b'R');
        assert_ne!(white&(1u64<<0),0);
        assert_eq!(black&(1u64<<0),0);
    }

    #[test]
    fn rust_repair_adds_a_missing_king_on_an_occupied_square() {
        let mut board=[b'.';64];
        board[4]=b'K'; board[12]=b'P'; board[60]=b'Q';
        let mut costs=costs_with_preferences(&[(60,b'k',0.001),(60,b'q',0.2)]);
        let occupied=(1u64<<4)|(1u64<<12)|(1u64<<60);
        let (fixed,white,black)=repair_legal_visual_board_rust(
            &board,&costs,&[128.0;192],occupied,(1u64<<4)|(1u64<<12)|(1u64<<60),0,false
        ).unwrap();
        assert_eq!(fixed[60],b'k');
        assert_ne!(black&(1u64<<60),0);
        assert_eq!(white&(1u64<<60),0);
        costs.fill(10.0);
    }

    #[test]
    fn plausible_board_is_returned_unchanged() {
        let start=b"RNBQKBNRPPPPPPPP................................pppppppprnbqkbnr";
        assert_eq!(start.len(),64);
        let costs=vec![1.0f32;64*13];
        let result=repair_legal_visual_board_rust(
            start,&costs,&[128.0;192],u64::MAX,0,0,false
        ).unwrap();
        assert_eq!(&result.0,start);
    }
}


// Mean best zero-shift prototype distance for one theme profile. This is used only
// during initial theme resolution (and its short retry window), not every frame.
fn score_theme_profile_rust(signatures: &[f32], prototypes: &[f32]) -> Option<f32> {
    const SIG_LEN: usize = 2592;
    if signatures.len() != 64 * SIG_LEN || prototypes.is_empty() ||
        prototypes.len() > 13 * 8 * SIG_LEN || prototypes.len() % SIG_LEN != 0 {
        return None;
    }
    let prototype_count = prototypes.len() / SIG_LEN;
    let mut total = 0.0f32;
    for visual in 0..64 {
        let signature = &signatures[visual * SIG_LEN..(visual + 1) * SIG_LEN];
        let mut best = f32::MAX;
        for index in 0..prototype_count {
            let start = index * SIG_LEN;
            let candidate = shift_mse_rust(signature, &prototypes[start..start + SIG_LEN], 0, 0);
            if candidate < best { best = candidate; }
        }
        if !best.is_finite() { return None; }
        total += best;
    }
    Some(total / 64.0)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeScoreThemeProfile(
    env: JNIEnv<'_>, _class: JClass,
    signatures: JFloatArray, prototypes: JFloatArray,
) -> jfloatArray {
    if env.get_array_length(&signatures).unwrap_or(-1) != 64 * 2592 {
        return std::ptr::null_mut();
    }
    let prototype_len = env.get_array_length(&prototypes).unwrap_or(-1);
    if prototype_len <= 0 || prototype_len as usize % 2592 != 0 {
        return std::ptr::null_mut();
    }
    let mut sig = vec![0.0f32; 64 * 2592];
    let mut proto = vec![0.0f32; prototype_len as usize];
    if env.get_float_array_region(&signatures, 0, &mut sig).is_err() ||
        env.get_float_array_region(&prototypes, 0, &mut proto).is_err() {
        return std::ptr::null_mut();
    }
    let Some(score) = score_theme_profile_rust(&sig, &proto) else {
        return std::ptr::null_mut();
    };
    let output = match env.new_float_array(1) {
        Ok(array) => array, Err(_) => return std::ptr::null_mut(),
    };
    if env.set_float_array_region(&output, 0, &[score]).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[cfg(test)]
mod theme_profile_scoring_tests {
    use super::*;

    #[test]
    fn exact_theme_prototypes_score_zero() {
        let signatures = vec![0.25f32; 64 * 2592];
        let prototypes = vec![0.25f32; 4 * 2592];
        assert_eq!(score_theme_profile_rust(&signatures, &prototypes), Some(0.0));
    }

    #[test]
    fn theme_profile_scoring_rejects_bad_shapes() {
        assert_eq!(score_theme_profile_rust(&[], &[0.0;2592]), None);
        assert_eq!(score_theme_profile_rust(&[0.0;64*2592], &[0.0;2591]), None);
    }
}


// Orientation fallback scoring used by DuckVisionEngine. Preserve the Kotlin thresholds
// and score weights: occupancy cutoffs, LAB army row balance, pawn distribution,
// and back-rank King/Rook/Queen/Bishop/Knight asymmetry.
fn evaluate_orientation_evidence_rust(
    signatures: &[f32],
    occupancy_scores: &[f32],
    fill_labs: &[f32],
    class_codes: &[i32],
    counts: &[i32],
    prototypes: &[f32],
    calibrated_white_l: f32,
    calibrated_black_l: f32,
) -> Option<f32> {
    const SIG_LEN: usize = 2592;
    const CLASS_COUNT: usize = 13;
    const MAX_PER_CLASS: usize = 8;
    if signatures.len() != 64 * SIG_LEN ||
        occupancy_scores.len() != 64 || fill_labs.len() != 192 ||
        class_codes.len() != CLASS_COUNT || counts.len() != CLASS_COUNT ||
        prototypes.len() != CLASS_COUNT * MAX_PER_CLASS * SIG_LEN ||
        counts.iter().any(|count| *count < 0 || *count as usize > MAX_PER_CLASS) ||
        occupancy_scores.iter().any(|value| !value.is_finite()) ||
        fill_labs.iter().any(|value| !value.is_finite()) {
        return None;
    }

    let mut order: Vec<usize> = (0..64).collect();
    order.sort_by(|a, b| occupancy_scores[*b].total_cmp(&occupancy_scores[*a]));
    let mut best_k = 0usize;
    let mut best_ratio = 0.0f32;
    for k in 2..=32 {
        let occupied_min = occupancy_scores[order[k - 1]];
        let empty_max = occupancy_scores[order[k]];
        if occupied_min < 0.10 || empty_max > occupied_min * 0.56 { continue; }
        let ratio = (occupied_min + 0.01) / (empty_max + 0.01);
        if ratio > best_ratio {
            best_ratio = ratio;
            best_k = k;
        }
    }
    if best_k < 2 || best_ratio < 1.85 {
        best_k = 0;
        best_ratio = 0.0;
        for k in 2..=32 {
            let occupied_min = occupancy_scores[order[k - 1]];
            let empty_max = occupancy_scores[order[k]];
            if occupied_min < 0.08 || empty_max > occupied_min * 0.72 { continue; }
            let ratio = (occupied_min + 0.01) / (empty_max + 0.01);
            if ratio > best_ratio {
                best_ratio = ratio;
                best_k = k;
            }
        }
    }

    let occupied_visual: Vec<usize> = if best_k >= 2 && best_ratio >= 1.38 {
        order[..best_k].to_vec()
    } else {
        let active: Vec<usize> = order.iter().take(32)
            .copied().filter(|&visual| occupancy_scores[visual] >= 0.11).collect();
        if active.len() < 2 { return Some(0.0); }
        active
    };
    let occupied_i32: Vec<i32> = occupied_visual.iter().map(|&visual| visual as i32).collect();
    let army = classify_two_army_colors(
        fill_labs, &occupied_i32, calibrated_white_l, calibrated_black_l
    );
    let has_army = occupied_visual.iter().all(|&visual| army[visual * 2] != 0.0);

    let mut lab_row_score = 0.0f32;
    if has_army {
        for &visual in &occupied_visual {
            let row = visual / 8;
            let is_white = army[visual * 2] > 0.0;
            if row <= 1 {
                lab_row_score += if is_white { -2.0 } else { 2.0 };
            } else if row == 2 {
                lab_row_score += if is_white { -1.0 } else { 1.0 };
            } else if row == 5 {
                lab_row_score += if is_white { 1.0 } else { -1.0 };
            } else if row >= 6 {
                lab_row_score += if is_white { 2.0 } else { -2.0 };
            }
        }
    }

    // class_codes are packed in Kotlin Char.sorted() order so strict '<' preserves
    // the same first-class tie break as the prior Kotlin loop.
    let all_classes: Vec<usize> = (0..CLASS_COUNT)
        .filter(|&index| class_codes[index] != 0 && counts[index] > 0).collect();
    let white_classes: Vec<usize> = all_classes.iter().copied()
        .filter(|&index| {
            let code = class_codes[index] as u8;
            code != b'.' && code.is_ascii_uppercase()
        }).collect();
    let black_classes: Vec<usize> = all_classes.iter().copied()
        .filter(|&index| (class_codes[index] as u8).is_ascii_lowercase()).collect();

    let mut detected = [b'.'; 64];
    let mut total_pawns = 0usize;
    for &visual in &occupied_visual {
        let pool = if has_army {
            if army[visual * 2] > 0.0 { &white_classes } else { &black_classes }
        } else {
            &all_classes
        };
        let signature = &signatures[visual * SIG_LEN..(visual + 1) * SIG_LEN];
        let mut best_piece = b'.';
        let mut best_distance = f32::MAX;
        for &class_index in pool {
            let mut class_min = f32::MAX;
            let base = class_index * MAX_PER_CLASS * SIG_LEN;
            for prototype_index in 0..counts[class_index] as usize {
                let start = base + prototype_index * SIG_LEN;
                let distance = shift_search_mse_rust(
                    signature, &prototypes[start..start + SIG_LEN]
                );
                if distance < class_min { class_min = distance; }
                if class_min <= 0.008 { break; }
            }
            if class_min < best_distance {
                best_distance = class_min;
                best_piece = class_codes[class_index] as u8;
            }
        }
        detected[visual] = best_piece;
        if best_piece == b'P' || best_piece == b'p' { total_pawns += 1; }
    }

    let pawn_weight = if total_pawns <= 1 { 0.35f32 } else { 1.0 };
    let mut pawn_score = 0.0f32;
    let mut back_rank_score = 0.0f32;
    for &visual in &occupied_visual {
        let piece = detected[visual];
        if piece == b'.' { continue; }
        let row = visual / 8;
        match piece {
            b'P' => match row {
                6 => pawn_score += 2.2 * pawn_weight,
                4 | 5 => pawn_score += 1.15 * pawn_weight,
                1 => pawn_score -= 2.2 * pawn_weight,
                2 | 3 => pawn_score -= 1.15 * pawn_weight,
                _ => {}
            },
            b'p' => match row {
                1 => pawn_score += 2.2 * pawn_weight,
                2 | 3 => pawn_score += 1.15 * pawn_weight,
                6 => pawn_score -= 2.2 * pawn_weight,
                4 | 5 => pawn_score -= 1.15 * pawn_weight,
                _ => {}
            },
            b'K' | b'R' => {
                if row == 7 { back_rank_score += 2.0; }
                else if row == 0 { back_rank_score -= 2.0; }
            }
            b'k' | b'r' => {
                if row == 0 { back_rank_score += 2.0; }
                else if row == 7 { back_rank_score -= 2.0; }
            }
            b'Q' | b'B' | b'N' => {
                if row == 7 { back_rank_score += 0.9; }
                else if row == 0 { back_rank_score -= 0.9; }
            }
            b'q' | b'b' | b'n' => {
                if row == 0 { back_rank_score += 0.9; }
                else if row == 7 { back_rank_score -= 0.9; }
            }
            _ => {}
        }
    }
    Some(lab_row_score * 0.65 + pawn_score + back_rank_score)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeEvaluateOrientationEvidence(
    env: JNIEnv<'_>, _class: JClass,
    signatures: JFloatArray, occupancy_scores: JFloatArray, fill_labs: JFloatArray,
    class_codes: JIntArray, counts: JIntArray, prototypes: JFloatArray,
    calibrated_white_l: jfloat, calibrated_black_l: jfloat,
) -> jfloatArray {
    if env.get_array_length(&signatures).unwrap_or(-1) != 64 * 2592 ||
        env.get_array_length(&occupancy_scores).unwrap_or(-1) != 64 ||
        env.get_array_length(&fill_labs).unwrap_or(-1) != 192 ||
        env.get_array_length(&class_codes).unwrap_or(-1) != 13 ||
        env.get_array_length(&counts).unwrap_or(-1) != 13 ||
        env.get_array_length(&prototypes).unwrap_or(-1) != 13 * 8 * 2592 {
        return std::ptr::null_mut();
    }
    let mut sig = vec![0.0f32; 64 * 2592];
    let mut occupancy = vec![0.0f32; 64];
    let mut labs = vec![0.0f32; 192];
    let mut codes = vec![0i32; 13];
    let mut proto_counts = vec![0i32; 13];
    let mut proto_data = vec![0.0f32; 13 * 8 * 2592];
    if env.get_float_array_region(&signatures, 0, &mut sig).is_err() ||
        env.get_float_array_region(&occupancy_scores, 0, &mut occupancy).is_err() ||
        env.get_float_array_region(&fill_labs, 0, &mut labs).is_err() ||
        env.get_int_array_region(&class_codes, 0, &mut codes).is_err() ||
        env.get_int_array_region(&counts, 0, &mut proto_counts).is_err() ||
        env.get_float_array_region(&prototypes, 0, &mut proto_data).is_err() {
        return std::ptr::null_mut();
    }
    let Some(score) = evaluate_orientation_evidence_rust(
        &sig, &occupancy, &labs, &codes, &proto_counts, &proto_data,
        calibrated_white_l, calibrated_black_l,
    ) else { return std::ptr::null_mut(); };
    let output = match env.new_float_array(1) {
        Ok(array) => array, Err(_) => return std::ptr::null_mut(),
    };
    if env.set_float_array_region(&output, 0, &[score]).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
}

#[cfg(test)]
mod orientation_evidence_tests {
    use super::*;

    fn sample_inputs(white_bottom: bool) -> (Vec<f32>, Vec<f32>, Vec<f32>, Vec<i32>, Vec<i32>, Vec<f32>) {
        let mut signatures = vec![0.2f32; 64 * 2592];
        let mut occupancy = vec![0.02f32; 64];
        let mut labs = vec![128.0f32; 192];
        for visual in 0..64 {
            let row = visual / 8;
            let occupied = if white_bottom { row < 2 || row >= 6 } else { row < 2 || row >= 6 };
            if occupied { occupancy[visual] = 0.92; }
            let is_light_army = if white_bottom { row >= 6 } else { row < 2 };
            labs[visual * 3] = if is_light_army { 220.0 } else { 40.0 };
            labs[visual * 3 + 1] = 128.0;
            labs[visual * 3 + 2] = 128.0;
            if !occupied { signatures[visual * 2592..(visual + 1) * 2592].fill(0.8); }
        }
        let mut codes = vec![0i32; 13];
        let mut counts = vec![0i32; 13];
        let prototypes = vec![0.2f32; 13 * 8 * 2592];
        for (index, piece) in RECOGNITION_CLASSES.iter().enumerate() {
            codes[index] = *piece as i32;
            if *piece != b'.' { counts[index] = 1; }
        }
        (signatures, occupancy, labs, codes, counts, prototypes)
    }

    #[test]
    fn orientation_score_prefers_white_at_bottom_for_white_bottom_armies() {
        let (sig, occ, labs, codes, counts, protos) = sample_inputs(true);
        let score = evaluate_orientation_evidence_rust(
            &sig, &occ, &labs, &codes, &counts, &protos, f32::NAN, f32::NAN
        ).unwrap();
        assert!(score > 2.0, "expected positive White-at-bottom evidence, got {score}");
    }

    #[test]
    fn orientation_score_reverses_for_black_at_bottom_armies() {
        let (sig, occ, mut labs, codes, counts, protos) = sample_inputs(false);
        // Black pieces are bright on the bottom two rows, White bright on the top two.
        for visual in 0..64 {
            let row = visual / 8;
            labs[visual * 3] = if row < 2 { 220.0 } else { 40.0 };
        }
        let score = evaluate_orientation_evidence_rust(
            &sig, &occ, &labs, &codes, &counts, &protos, f32::NAN, f32::NAN
        ).unwrap();
        assert!(score < -2.0, "expected negative Black-at-bottom evidence, got {score}");
    }

    #[test]
    fn orientation_score_returns_zero_for_no_occupied_squares() {
        let sig = vec![0.2f32; 64 * 2592];
        let occ = vec![0.02f32; 64];
        let labs = vec![128.0f32; 192];
        let codes = vec![0i32; 13];
        let counts = vec![0i32; 13];
        let protos = vec![0.0f32; 13 * 8 * 2592];
        assert_eq!(evaluate_orientation_evidence_rust(
            &sig, &occ, &labs, &codes, &counts, &protos, f32::NAN, f32::NAN
        ), Some(0.0));
    }
}


/// Build a per-square recovery mask. A set bit means that square needs fresh,
/// localized recognition; high-confidence squares are deliberately left untouched.
fn square_recovery_mask_rust(confidences: &[f32], margins: &[f32], masked: &[u8]) -> Option<u64> {
    if confidences.len() != 64 || margins.len() != 64 || masked.len() != 64 {
        return None;
    }
    let mut mask = 0u64;
    for index in 0..64 {
        let confidence = confidences[index];
        let margin = margins[index];
        if !confidence.is_finite() || !margin.is_finite() || !(0.0..=1.0).contains(&confidence)
            || !(0.0..=1.0).contains(&margin) {
            return None;
        }
        // Overlay-obscured squares and ambiguous classifications are always candidates.
        if masked[index] != 0 || confidence < 0.72 || margin < 0.18 {
            mask |= 1u64 << index;
        }
    }
    Some(mask)
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeSquareRecoveryMask(
    env: JNIEnv<'_>, _class: JClass,
    confidences: JFloatArray, margins: JFloatArray, masked: JBooleanArray,
) -> jlong {
    if env.get_array_length(&confidences).unwrap_or(-1) != 64
        || env.get_array_length(&margins).unwrap_or(-1) != 64
        || env.get_array_length(&masked).unwrap_or(-1) != 64 {
        return 0;
    }
    let mut confidence_values = [0.0f32; 64];
    let mut margin_values = [0.0f32; 64];
    let mut masked_values = [0u8; 64];
    if env.get_float_array_region(&confidences, 0, &mut confidence_values).is_err()
        || env.get_float_array_region(&margins, 0, &mut margin_values).is_err()
        || env.get_boolean_array_region(&masked, 0, &mut masked_values).is_err() {
        return 0;
    }
    square_recovery_mask_rust(&confidence_values, &margin_values, &masked_values)
        .map(|value| value as jlong)
        .unwrap_or(0)
}

#[cfg(test)]
mod square_recovery_mask_tests {
    use super::*;

    #[test]
    fn only_ambiguous_or_masked_squares_are_selected() {
        let mut confidence = [0.95f32; 64];
        let margin = [0.40f32; 64];
        let mut masked = [0u8; 64];
        confidence[7] = 0.5;
        masked[19] = 1;
        assert_eq!(
            square_recovery_mask_rust(&confidence, &margin, &masked),
            Some((1u64 << 7) | (1u64 << 19))
        );
    }

    #[test]
    fn rejects_non_finite_confidence() {
        let confidence = [0.95f32; 64];
        let mut margin = [0.4f32; 64];
        margin[3] = f32::NAN;
        assert_eq!(square_recovery_mask_rust(&confidence, &margin, &[0u8; 64]), None);
    }
}


fn plausible_live_bootstrap_position(board:&[u8])->bool {
 if board.len()!=64{return false;} let(mut wk,mut bk,mut ws,mut bs)=(0usize,0usize,0usize,0usize);
 let(mut wp,mut bp,mut wt,mut bt)=(0usize,0usize,0usize,0usize);
 let(mut wn,mut wb,mut wr,mut wq,mut bn,mut bb,mut br,mut bq)=(0usize,0usize,0usize,0usize,0usize,0usize,0usize,0usize);
 for(s,p)in board.iter().copied().enumerate(){if p==b'.'{continue;}if !b"PNBRQKpnbrqk".contains(&p){return false;}
 if p.is_ascii_uppercase(){wt+=1}else{bt+=1}match p{b'K'=>{wk+=1;ws=s},b'k'=>{bk+=1;bs=s},
 b'P'=>{if s/8==0||s/8==7{return false;}wp+=1},b'p'=>{if s/8==0||s/8==7{return false;}bp+=1},
 b'N'=>wn+=1,b'B'=>wb+=1,b'R'=>wr+=1,b'Q'=>wq+=1,b'n'=>bn+=1,b'b'=>bb+=1,b'r'=>br+=1,b'q'=>bq+=1,_=>{}}}
 if wk!=1||bk!=1||wp>9||bp>9||wt>18||bt>18{return false;}
 let we=wn.saturating_sub(2)+wb.saturating_sub(2)+wr.saturating_sub(2)+wq.saturating_sub(1);
 let be=bn.saturating_sub(2)+bb.saturating_sub(2)+br.saturating_sub(2)+bq.saturating_sub(1);
 wp+we<=9&&bp+be<=9&&(ws/8).abs_diff(bs/8).max((ws%8).abs_diff(bs%8))>=2
}
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeIsPlausibleBootstrapPosition(mut env:JNIEnv<'_>,_class:JClass,board:JString)->jboolean{
 let board:String=match env.get_string(&board){Ok(v)=>v.into(),Err(_)=>return JNI_FALSE};
 if plausible_live_bootstrap_position(board.as_bytes()){JNI_TRUE}else{JNI_FALSE}
}
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeInferHomeCastlingMask(mut env:JNIEnv<'_>,_class:JClass,board:JString)->jint{
 let board:String=match env.get_string(&board){Ok(v)=>v.into(),Err(_)=>return -1};let b=board.as_bytes();if b.len()!=64{return -1;}
 let mut m=0;if b[4]==b'K'{if b[7]==b'R'{m|=1;}if b[0]==b'R'{m|=2;}}
 if b[60]==b'k'{if b[63]==b'r'{m|=4;}if b[56]==b'r'{m|=8;}}m
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativePositionStatus(
    mut env: JNIEnv<'_>, _class: JClass, board: JString, white: jboolean,
    castling: jint, ep_square: jint, from: jint, to: jint, promotion: jchar
) -> jni::sys::jintArray {
    let board: String = match env.get_string(&board) { Ok(v) => v.into(), Err(_) => return std::ptr::null_mut() };
    let bytes = board.as_bytes();
    if bytes.len() != 64 || !bytes.iter().all(|p| b".PNBRQKpnbrqk".contains(p)) { return std::ptr::null_mut(); }
    let side = white == JNI_TRUE;
    let mut raw = [b'.'; 64];
    raw.copy_from_slice(bytes);
    let checked = in_check_board(&raw, side);
    let moves = legal_moves(&raw, side, castling, ep_square);
    let ended = moves.is_empty();
    let mut capture = false;
    let mut gives_check = false;
    if from >= 0 && from < 64 && to >= 0 && to < 64 && from != to {
        let source = bytes[from as usize];
        capture = bytes[to as usize] != b'.' || (source.to_ascii_lowercase() == b'p' && to == ep_square);
        if let Some((next, next_white, _, _, _, _)) = apply_position_move(
            &raw, side, castling, ep_square, 0, 1, from as usize, to as usize, promotion as u8
        ) { gives_check = in_check_board(&next, next_white); }
    }
    let values: [jint; 6] = [
        if checked {1} else {0}, if checked && ended {1} else {0},
        if !checked && ended {1} else {0}, if ended {1} else {0},
        if capture {1} else {0}, if gives_check {1} else {0},
    ];
    let output = match env.new_int_array(values.len() as i32) { Ok(a) => a, Err(_) => return std::ptr::null_mut() };
    if env.set_int_array_region(&output, 0, &values).is_err() { return std::ptr::null_mut(); }
    output.into_raw()
}


const TRACKING_LOG_MAX_BYTES: u64 = 1_048_576;

/// Keep only the newest session file for each event type. This function is called only
/// from the app-startup JNI entry point; normal tracking writes never prune older files.
fn prune_tracking_category(directory: &std::path::Path) -> std::io::Result<usize> {
    use std::io::{Read, Seek, SeekFrom, Write};

    if !directory.exists() {
        return Ok(0);
    }
    let metadata = std::fs::symlink_metadata(directory)?;
    if !metadata.file_type().is_dir() {
        return Ok(0);
    }

    let mut entries: Vec<(String, std::time::SystemTime, String, std::path::PathBuf, u64)> = Vec::new();
    let mut removed = 0usize;

    for entry in std::fs::read_dir(directory)? {
        let entry = entry?;
        let file_type = entry.file_type()?;
        if !file_type.is_file() {
            continue;
        }
        let path = entry.path();
        let name = entry.file_name().to_string_lossy().into_owned();

        if name.starts_with("session-") && name.ends_with(".tmp") {
            std::fs::remove_file(&path)?;
            removed += 1;
            continue;
        }

        if !name.starts_with("session-") || !name.ends_with(".jsonl") {
            continue;
        }

        let stem = name.trim_start_matches("session-").trim_end_matches(".jsonl");
        let Some((_, event_type)) = stem.rsplit_once('-') else { continue; };
        if event_type.is_empty() {
            continue;
        }
        let metadata = entry.metadata()?;
        let modified = metadata.modified().unwrap_or(std::time::UNIX_EPOCH);
        entries.push((event_type.to_owned(), modified, name, path, metadata.len()));
    }

    // Sort each event stream newest-first. Name provides deterministic ordering when
    // filesystem modification times have only coarse resolution.
    entries.sort_by(|a, b| {
        a.0.cmp(&b.0)
            .then_with(|| b.1.cmp(&a.1))
            .then_with(|| b.2.cmp(&a.2))
    });

    let mut latest_event_type: Option<String> = None;
    for (event_type, _modified, _name, path, file_len) in entries {
        if latest_event_type.as_deref() == Some(event_type.as_str()) {
            std::fs::remove_file(&path)?;
            removed += 1;
            continue;
        }
        latest_event_type = Some(event_type);

        // Enforce the hard 1 MiB ceiling even for a file written by an older build.
        // Keep complete trailing JSONL records when trimming an oversized latest file.
        if file_len > TRACKING_LOG_MAX_BYTES {
            let mut input = std::fs::File::open(&path)?;
            input.seek(SeekFrom::Start(file_len - TRACKING_LOG_MAX_BYTES))?;
            let mut tail = Vec::with_capacity(TRACKING_LOG_MAX_BYTES as usize);
            input.read_to_end(&mut tail)?;
            let keep_from = tail.iter().position(|byte| *byte == b'\n')
                .map(|index| index + 1)
                .unwrap_or(tail.len());
            let mut output = std::fs::OpenOptions::new().write(true).truncate(true).open(&path)?;
            output.write_all(&tail[keep_from..])?;
            output.flush()?;
        }
    }

    Ok(removed)
}

fn cleanup_tracking_at_startup(root: &std::path::Path) -> std::io::Result<usize> {
    let tracking = root.join("Tracking");
    if !tracking.exists() {
        return Ok(0);
    }
    let metadata = std::fs::symlink_metadata(&tracking)?;
    if !metadata.file_type().is_dir() {
        return Ok(0);
    }

    let mut removed = 0usize;
    for category in ["search_sessions", "position_history", "resource_history"] {
        removed += prune_tracking_category(&tracking.join(category))?;
    }
    Ok(removed)
}

/// Rust-owned startup-only cleanup. Never called from a live event write or rotation path.
/// Returns the number of old/temporary tracking files removed, or -1 on failure.
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeCleanupTrackingAtStartup(
    mut env: JNIEnv<'_>,
    _class: JClass,
    root_path: JString,
) -> jni::sys::jint {
    let root: String = match env.get_string(&root_path) {
        Ok(value) => value.into(),
        Err(_) => return -1,
    };
    if root.is_empty() || root.len() > 4096 {
        return -1;
    }
    match cleanup_tracking_at_startup(std::path::Path::new(&root)) {
        Ok(removed) => {
            core_log(&format!("tracking.startup_cleanup removed={}", removed));
            removed.min(i32::MAX as usize) as jni::sys::jint
        }
        Err(error) => {
            core_log(&format!("tracking.startup_cleanup_failed kind={}", error.kind()));
            -1
        }
    }
}

/// Idempotently create the shared Chess+ storage tree using Rust filesystem APIs.
/// Existing directories and files are preserved; create_dir_all never replaces content.
#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeEnsureStorageDirectories(
    mut env: JNIEnv<'_>,
    _class: JClass,
    root_path: JString,
) -> jboolean {
    let root: String = match env.get_string(&root_path) {
        Ok(value) => value.into(),
        Err(_) => return JNI_FALSE,
    };
    if root.is_empty() || root.len() > 4096 {
        return JNI_FALSE;
    }
    let root = std::path::PathBuf::from(root);
    let directories = [
        root.clone(),
        root.join("Config"),
        root.join("Tracking"),
        root.join("Tracking").join("search_sessions"),
        root.join("Tracking").join("position_history"),
        root.join("Tracking").join("resource_history"),
        root.join("Games"),
        root.join("Diagnostics"),
        root.join("Crash"),
    ];
    for directory in directories {
        if let Err(error) = std::fs::create_dir_all(&directory) {
            core_log(&format!("storage_directory_create_failed: {}", error.kind()));
            return JNI_FALSE;
        }
        if !directory.is_dir() {
            core_log("storage_path_exists_but_is_not_directory");
            return JNI_FALSE;
        }
    }
    configure_rust_crash_directory(&root.join("Crash"));
    JNI_TRUE
}


// DUCKCHESS_RUST_CRASH_REPORTING_V1
//
// Rust panic reporting is deliberately installed from JNI_OnLoad so that no
// Kotlin source or live-recognition call path is needed. Reports use the same
// "crash-*.txt" naming/size contract consumed by ChessPlusStorage's existing
// pending-report UI. Android's own fatal-signal handler is left untouched:
// replacing it would risk losing debuggerd tombstones and ApplicationExitInfo.
const RUST_CRASH_REPORT_MAX_BYTES: usize = 96 * 1024;
const RUST_CRASH_REPORT_MAX_FILES: usize = 50;
static RUST_CRASH_DIRECTORY: OnceLock<Mutex<std::path::PathBuf>> = OnceLock::new();
static RUST_CRASH_PRIVATE_DIRECTORY: OnceLock<std::path::PathBuf> = OnceLock::new();
static RUST_CRASH_REPORT_SEQUENCE: AtomicU64 = AtomicU64::new(0);
static LAST_SLOW_VISION_LOG_UNIX_MS: AtomicU64 = AtomicU64::new(0);
static RUST_CRASH_REPORTING_INSTALL: std::sync::Once = std::sync::Once::new();

fn rust_crash_package_name() -> Option<String> {
    let command_line = std::fs::read("/proc/self/cmdline").ok()?;
    let end = command_line.iter().position(|byte| *byte == 0).unwrap_or(command_line.len());
    let process = std::str::from_utf8(&command_line[..end]).ok()?;
    let package = process.split(':').next()?;
    if package.is_empty() || package.len() > 255 {
        return None;
    }
    let valid = package.split('.').all(|part| {
        !part.is_empty() && part.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'_')
    });
    valid.then(|| package.to_owned())
}

fn rust_android_user_id() -> Option<u32> {
    let status = std::fs::read_to_string("/proc/self/status").ok()?;
    let uid = status.lines().find_map(|line| {
        let value = line.strip_prefix("Uid:")?.split_whitespace().next()?;
        value.parse::<u32>().ok()
    })?;
    Some(uid / 100_000)
}

fn resolve_rust_private_crash_directory() -> Option<std::path::PathBuf> {
    let package = rust_crash_package_name()?;
    let user_id = rust_android_user_id()?;
    let mut candidates = vec![
        std::path::PathBuf::from(format!(
            "/data/user/{}/{}/files/Crash", user_id, package
        )),
        std::path::PathBuf::from(format!(
            "/data/user_de/{}/{}/files/Crash", user_id, package
        )),
    ];
    if user_id == 0 {
        candidates.push(std::path::PathBuf::from(format!(
            "/data/data/{}/files/Crash", package
        )));
    }

    for directory in candidates {
        if std::fs::create_dir_all(&directory).is_ok() && directory.is_dir() {
            return Some(directory);
        }
    }
    None
}

fn configure_rust_crash_directory(directory: &std::path::Path) {
    if !directory.is_dir() {
        return;
    }
    if let Some(current) = RUST_CRASH_DIRECTORY.get() {
        match current.try_lock() {
            Ok(mut configured) => *configured = directory.to_path_buf(),
            Err(std::sync::TryLockError::Poisoned(poisoned)) => {
                *poisoned.into_inner() = directory.to_path_buf();
            }
            Err(std::sync::TryLockError::WouldBlock) => {
                core_log("crash.directory_update_deferred_lock_busy");
            }
        }
    } else {
        let _ = RUST_CRASH_DIRECTORY.set(Mutex::new(directory.to_path_buf()));
    }
}

fn current_rust_crash_directory() -> Option<std::path::PathBuf> {
    if let Some(current) = RUST_CRASH_DIRECTORY.get() {
        match current.try_lock() {
            Ok(configured) => return Some(configured.clone()),
            Err(std::sync::TryLockError::Poisoned(poisoned)) => {
                return Some(poisoned.into_inner().clone());
            }
            Err(std::sync::TryLockError::WouldBlock) => {}
        }
    }
    RUST_CRASH_PRIVATE_DIRECTORY.get().cloned()
}

fn trim_rust_crash_reports(directory: &std::path::Path) {
    let Ok(entries) = std::fs::read_dir(directory) else {
        return;
    };
    let mut reports: Vec<(std::time::SystemTime, std::path::PathBuf)> = entries
        .filter_map(Result::ok)
        .filter_map(|entry| {
            let name = entry.file_name();
            let name = name.to_str()?;
            if !name.starts_with("crash-rust-") || !name.ends_with(".txt") {
                return None;
            }
            let metadata = entry.metadata().ok()?;
            if !metadata.is_file() || metadata.len() == 0 {
                return None;
            }
            Some((
                metadata.modified().unwrap_or(std::time::UNIX_EPOCH),
                entry.path(),
            ))
        })
        .collect();

    reports.sort_by(|left, right| {
        right.0.cmp(&left.0).then_with(|| right.1.cmp(&left.1))
    });
    for (_, old_report) in reports.into_iter().skip(RUST_CRASH_REPORT_MAX_FILES) {
        let _ = std::fs::remove_file(old_report);
    }
}

fn write_rust_crash_report(
    directory: &std::path::Path,
    report: &[u8],
) -> std::io::Result<std::path::PathBuf> {
    use std::io::Write;

    std::fs::create_dir_all(directory)?;
    let sequence = RUST_CRASH_REPORT_SEQUENCE.fetch_add(1, Ordering::Relaxed);
    let timestamp_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis();
    let process_id = std::process::id();
    let file_name = format!(
        "crash-rust-{}-pid{}-{}.txt",
        timestamp_ms, process_id, sequence
    );
    let target = directory.join(file_name);
    let temporary = directory.join(format!(
        ".crash-rust-{}-pid{}-{}.tmp",
        timestamp_ms, process_id, sequence
    ));
    let bounded_report = &report[..report.len().min(RUST_CRASH_REPORT_MAX_BYTES)];

    let write_result = (|| {
        let mut file = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&temporary)?;
        file.write_all(bounded_report)?;
        file.flush()?;
        file.sync_all()?;
        drop(file);
        std::fs::rename(&temporary, &target)?;
        if let Ok(directory_file) = std::fs::File::open(directory) {
            let _ = directory_file.sync_all();
        }
        Ok::<(), std::io::Error>(())
    })();

    if let Err(error) = write_result {
        let _ = std::fs::remove_file(&temporary);
        return Err(error);
    }

    trim_rust_crash_reports(directory);
    Ok(target)
}

fn format_rust_panic_report(info: &std::panic::PanicHookInfo<'_>) -> String {
    use std::fmt::Write as FmtWrite;

    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis();
    let current_thread = std::thread::current();
    let thread_name = current_thread.name().unwrap_or("<unnamed>");
    let process_name = std::fs::read("/proc/self/cmdline")
        .ok()
        .and_then(|bytes| {
            let end = bytes.iter().position(|byte| *byte == 0).unwrap_or(bytes.len());
            String::from_utf8(bytes[..end].to_vec()).ok()
        })
        .unwrap_or_else(|| "<unknown>".to_owned());
    let payload = info.payload();
    let panic_message = payload
        .downcast_ref::<&str>()
        .map(|message| (*message).to_owned())
        .or_else(|| payload.downcast_ref::<String>().cloned())
        .unwrap_or_else(|| "<non-string Rust panic payload>".to_owned());

    let mut report = String::with_capacity(24 * 1024);
    let _ = writeln!(report, "DuckChess+ Rust crash report");
    let _ = writeln!(report, "timestamp_unix_ms={}", now_ms);
    let _ = writeln!(report, "crash_kind=rust_panic");
    let _ = writeln!(report, "process_id={}", std::process::id());
    let _ = writeln!(report, "process={}", process_name);
    let _ = writeln!(report, "thread={}", thread_name);
    let _ = writeln!(report, "thread_id={:?}", current_thread.id());
    let _ = writeln!(report, "panic_message={}", panic_message.chars().take(2000).collect::<String>());
    if let Some(location) = info.location() {
        let _ = writeln!(
            report,
            "source_location={}:{}:{}",
            location.file(),
            location.line(),
            location.column()
        );
    } else {
        let _ = writeln!(report, "source_location=<unavailable>");
    }

    let _ = writeln!(report, "\nrust_backtrace:");
    let backtrace = std::backtrace::Backtrace::force_capture();
    let _ = writeln!(report, "{}", backtrace);
    report
}

fn install_rust_crash_reporting() {
    RUST_CRASH_REPORTING_INSTALL.call_once(|| {
        if let Some(directory) = resolve_rust_private_crash_directory() {
            let _ = RUST_CRASH_PRIVATE_DIRECTORY.set(directory.clone());
            let _ = RUST_CRASH_DIRECTORY.set(Mutex::new(directory.clone()));
            core_log("crash.rust_reporter_initialized");
            trim_rust_crash_reports(&directory);
        } else {
            core_log("crash.rust_reporter_storage_unavailable");
        }

        let previous_hook = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            if let Some(directory) = current_rust_crash_directory() {
                let report = format_rust_panic_report(info);
                let _ = write_rust_crash_report(&directory, report.as_bytes());
            }
            previous_hook(info);
        }));
    });
}

/// Native library initialization installs the Rust panic reporter once per process.
/// This function intentionally does not replace Android's SIGSEGV/SIGABRT handlers:
/// Android retains responsibility for native tombstones and historical exit records.
#[allow(non_snake_case)]
#[no_mangle]
pub extern "system" fn JNI_OnLoad(
    _vm: *mut std::ffi::c_void,
    _reserved: *mut std::ffi::c_void,
) -> jni::sys::jint {
    install_rust_crash_reporting();
    jni::sys::JNI_VERSION_1_6
}

#[cfg(test)]
mod wasm_uci_accumulator_tests {
    use super::*;

    const START: &str = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    #[test]
    fn wasm_accumulator_aggregates_and_finishes_the_same_rust_snapshot_contract() {
        assert!(begin_wasm_uci_info_accumulator(901, 7, START, 2));
        assert!(record_wasm_uci_info_line(
            901, 7, "info depth 18 multipv 1 score cp 42 nodes 100 pv e2e4 e7e5", false
        ).is_none());
        assert!(record_wasm_uci_info_line(
            901, 7, "info depth 17 multipv 2 score cp 31 nodes 80 pv d2d4 d7d5", false
        ).is_none());
        let payload = finish_wasm_uci_info_accumulator(901, 7, "e2e4", false).unwrap();
        let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(value["fen"], START);
        assert_eq!(value["bestMove"], "e2e4");
        assert_eq!(value["bestSan"], "e4");
        assert_eq!(value["suggestions"].as_array().unwrap().len(), 2);
        assert_eq!(value["final"], true);
        assert!(finish_wasm_uci_info_accumulator(901, 7, "", true).is_none());
    }

    #[test]
    fn wasm_accumulator_is_generation_scoped_and_new_requests_replace_old_ones() {
        assert!(begin_wasm_uci_info_accumulator(902, 1, START, 1));
        assert!(begin_wasm_uci_info_accumulator(902, 2, START, 1));
        assert!(finish_wasm_uci_info_accumulator(902, 1, "", false).is_none());
        assert!(record_wasm_uci_info_line(
            902, 2, "info depth 1 score cp 12 pv e2e4", false
        ).is_none());
        let payload = finish_wasm_uci_info_accumulator(902, 2, "e2e4", false).unwrap();
        let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(value["bestMove"], "e2e4");
    }
}

#[cfg(test)]
mod rust_crash_reporting_tests {
    use super::*;

    fn temporary_crash_directory(test_name: &str) -> std::path::PathBuf {
        let timestamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!(
            "duckchess-plus-rust-crash-{}-{}-{}",
            test_name,
            std::process::id(),
            timestamp
        ));
        let _ = std::fs::remove_dir_all(&directory);
        std::fs::create_dir_all(&directory).expect("test crash directory should be creatable");
        directory
    }

    #[test]
    fn rust_crash_report_is_atomic_and_uses_existing_report_name_contract() {
        let directory = temporary_crash_directory("atomic");
        let report = b"DuckChess+ Rust crash report\ncrash_kind=rust_panic\n";
        let path = write_rust_crash_report(&directory, report)
            .expect("Rust crash report should be written");

        let name = path.file_name().and_then(|value| value.to_str()).unwrap_or("");
        assert!(name.starts_with("crash-rust-"));
        assert!(name.ends_with(".txt"));
        assert_eq!(std::fs::read(&path).expect("report should be readable"), report);
        assert!(!std::fs::read_dir(&directory).expect("report directory should be readable")
            .filter_map(Result::ok)
            .any(|entry| entry.file_name().to_string_lossy().ends_with(".tmp")));

        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn rust_crash_report_is_bounded_to_the_viewer_limit() {
        let directory = temporary_crash_directory("bounded");
        let report = vec![b'x'; RUST_CRASH_REPORT_MAX_BYTES + 4096];
        let path = write_rust_crash_report(&directory, &report)
            .expect("bounded Rust crash report should be written");

        assert_eq!(
            std::fs::metadata(&path).expect("report metadata should exist").len(),
            RUST_CRASH_REPORT_MAX_BYTES as u64
        );

        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn rust_crash_report_retention_keeps_at_most_fifty_reports() {
        let directory = temporary_crash_directory("retention");
        for index in 0..(RUST_CRASH_REPORT_MAX_FILES + 7) {
            let report = format!("DuckChess+ Rust crash report\nincident={}\n", index);
            write_rust_crash_report(&directory, report.as_bytes())
                .expect("retained Rust crash report should be written");
        }

        let count = std::fs::read_dir(&directory)
            .expect("report directory should be readable")
            .filter_map(Result::ok)
            .filter(|entry| {
                entry.file_name().to_str().is_some_and(|name| {
                    name.starts_with("crash-rust-") && name.ends_with(".txt")
                })
            })
            .count();
        assert!(count <= RUST_CRASH_REPORT_MAX_FILES);

        let _ = std::fs::remove_dir_all(directory);
    }
}
