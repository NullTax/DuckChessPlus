use jni::objects::{JClass, JFloatArray, JIntArray, JObjectArray, JString};
use jni::sys::{jboolean, jint, jfloat, jfloatArray, jintArray, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde_json::json;

use super::{remove_session, session};
use super::arrows::{Arrow, arrow_coordinates};
use super::autoplay::{bot_target_allowed, tap_points};
use super::position::{Position, parse_square};

fn json_string(env: &mut JNIEnv<'_>, value: serde_json::Value) -> jstring {
    env.new_string(value.to_string()).map_or(std::ptr::null_mut(), |s| s.into_raw())
}

fn read_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<String> {
    env.get_string(value).ok().map(|s| s.into())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeResetSession(
    _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
) {
    if let Some(s) = session(session_id) {
        if let Ok(mut pipeline) = s.lock() { pipeline.reset(); }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeDestroySession(
    _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
) {
    remove_session(session_id);
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeForceSync(
    _env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong, _manual: jboolean
) {
    if let Some(s) = session(session_id) {
        if let Ok(mut pipeline) = s.lock() {
            pipeline.scheduler.request_force_sync();
            pipeline.state.snapshot.sync_pending = true;
            pipeline.engine.invalidate();
            pipeline.auto_play.cancel();
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeProcessFrame(
    mut env: JNIEnv<'_>, _class: JClass<'_>,
    session_id: jlong, pixels: JIntArray<'_>, width: jint, height: jint,
    frame_sequence: jlong, timestamp_ms: jlong, force_sync: jboolean,
    _preferred_orientation: JString<'_>
) -> jstring {
    if width < 160 || height < 160 || width > 4096 || height > 4096 ||
        frame_sequence <= 0 || timestamp_ms < 0 { return std::ptr::null_mut(); }
    let count = match (width as usize).checked_mul(height as usize) {
        Some(n) if n <= 16_000_000 => n, _ => return std::ptr::null_mut()
    };
    if env.get_array_length(&pixels).unwrap_or(-1) as usize != count { return std::ptr::null_mut(); }
    let mut argb = vec![0i32; count];
    if env.get_int_array_region(&pixels, 0, &mut argb).is_err() { return std::ptr::null_mut(); }

    let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
    let force = force_sync == JNI_TRUE;
    let ticket = {
        let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
        let forced = force || pipeline.scheduler.force_sync;
        let disputed = pipeline.state.snapshot.disputed_since_ms > 0;
        let ticket = pipeline.state.begin_frame(frame_sequence as u64, timestamp_ms as u64, forced);
        if let Some(ticket) = ticket {
            // Stable full-screen thumbnails are skipped natively. During dispute, retry
            // recognition periodically even on identical pixels, and never gate Force Sync.
            let retry_dispute = disputed && frame_sequence % 3 == 0;
            let analyze = pipeline.frame_gate.should_analyze(
                &argb, width as usize, height as usize, forced || retry_dispute
            );
            if !analyze {
                pipeline.scheduler.mark_processed(frame_sequence as u64, timestamp_ms as u64);
                return json_string(&mut env, json!({
                    "status":"UNCHANGED",
                    "generation":pipeline.state.snapshot.board_generation,
                    "frameSequence":frame_sequence,
                    "fen":pipeline.state.snapshot.position.as_ref().map(Position::fen).unwrap_or_default(),
                    "boardFen":pipeline.state.snapshot.position.as_ref().map(Position::placement).unwrap_or_default(),
                    "orientation":pipeline.state.snapshot.orientation,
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
        return json_string(&mut env, json!({
            "status":"STALE", "generation":0, "frameSequence":frame_sequence,
            "requestSync":false, "requestNudge":false, "diagnostics":"out-of-order capture dropped"
        }));
    };

    // Expensive image processing happens without the state/session lock. A later frame
    // can advance the capture generation while this inference runs; apply_observation
    // rejects this result on return if it is no longer the newest request.
    let (overlay_arrows, overlay_orientation_black) = {
        let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
        pipeline.arrows.current_arrow_context()
    };
    let observation = super::vision::scan_frame(
        &argb, width as usize, height as usize, &overlay_arrows, overlay_orientation_black
    );
    let decision = {
        let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
        pipeline.observe_verification(frame_sequence as u64, observation.as_ref());
        let decision = pipeline.state.apply_observation(ticket, observation);
        pipeline.scheduler.mark_processed(frame_sequence as u64, timestamp_ms as u64);
        if decision.status == "ACCEPTED_SYNC" || decision.status == "ACCEPTED_MOVE" {
            pipeline.invalidate_after_board_change();
            pipeline.watchdog.reset();
            pipeline.queue_verification(frame_sequence as u64);
        }
        if decision.request_sync {
            pipeline.scheduler.request_force_sync();
        }
        decision
    };

    json_string(&mut env, json!({
        "status":decision.status,
        "generation":decision.generation,
        "frameSequence":decision.frame_sequence,
        "fen":decision.fen,
        "boardFen":decision.board_fen,
        "orientation":decision.orientation,
        "left":decision.left,
        "top":decision.top,
        "size":decision.size,
        "confidence":decision.confidence,
        "changedSquares":decision.changed_squares,
        "moves":decision.moves,
        "requestSync":decision.request_sync,
        "requestNudge":decision.request_nudge,
        "diagnostics":decision.diagnostics
    }))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeBeginEngineSearch(
    mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
    board_generation: jlong, fen: JString<'_>
) -> jlong {
    if board_generation <= 0 { return 0; }
    let Some(fen) = read_string(&mut env, &fen) else { return 0; };
    let Some(s) = session(session_id) else { return 0; };
    let Ok(mut pipeline) = s.lock() else { return 0; };
    let current = &pipeline.state.snapshot;
    if current.board_generation != board_generation as u64 ||
        current.position.as_ref().map(Position::fen).as_deref() != Some(fen.as_str()) { return 0; }
    pipeline.engine.begin(board_generation as u64, &fen).request_generation as jlong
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
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeEngineProfile(
    mut env: JNIEnv<'_>, _class: JClass<'_>,
    session_id: jlong, board_generation: jlong, fen: JString<'_>,
    thinking_level: JString<'_>, player_side: JString<'_>, orientation: JString<'_>,
    configured_movetime_ms: jlong, configured_multipv: jint, elo: jint
) -> jintArray {
    if board_generation <= 0 || configured_movetime_ms < 0 { return std::ptr::null_mut(); }
    let (Some(fen), Some(level), Some(side), Some(orientation)) = (
        read_string(&mut env, &fen), read_string(&mut env, &thinking_level),
        read_string(&mut env, &player_side), read_string(&mut env, &orientation)
    ) else { return std::ptr::null_mut(); };
    let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
    let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
    let state = &pipeline.state.snapshot;
    let Some(position) = state.position.as_ref() else { return std::ptr::null_mut(); };
    if state.board_generation != board_generation as u64 || position.fen() != fen {
        return std::ptr::null_mut();
    }
    let player_white = match side.as_str() {
        "white" => true,
        "black" => false,
        _ => orientation != "black",
    };
    let is_player_turn = position.white_to_move == player_white;
    let target_elo = if elo < 0 { None } else { Some(elo.clamp(100, 3200) as u16) };
    let profile = super::engine::profile(
        &level,
        is_player_turn,
        configured_movetime_ms.clamp(0, 600_000) as u64,
        (configured_multipv.max(1) as usize).clamp(1, 6),
        target_elo,
    );
    let values = [
        if is_player_turn { 1 } else { 0 },
        profile.movetime_ms.min(i32::MAX as u64) as i32,
        profile.multipv.clamp(1, 6) as i32,
        profile.target_elo.map(|v| v as i32).unwrap_or(-1),
        if profile.continuous { 1 } else { 0 },
        profile.hash_mb.min(i32::MAX as usize) as i32,
    ];
    let output = match env.new_int_array(values.len() as i32) {
        Ok(array) => array, Err(_) => return std::ptr::null_mut(),
    };
    if env.set_int_array_region(&output, 0, &values).is_err() {
        return std::ptr::null_mut();
    }
    output.into_raw()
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
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeValidateAutoPlay(
    mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong,
    board_generation: jlong, fen: JString<'_>, move_uci: JString<'_>,
    package_name: JString<'_>, visible_text: JString<'_>
) -> jboolean {
    let (Some(fen), Some(move_uci), Some(package_name), Some(visible_text)) = (
        read_string(&mut env, &fen), read_string(&mut env, &move_uci),
        read_string(&mut env, &package_name), read_string(&mut env, &visible_text)
    ) else { return JNI_FALSE; };
    let Some(s) = session(session_id) else { return JNI_FALSE; };
    let Ok(mut pipeline) = s.lock() else { return JNI_FALSE; };
    let current = &pipeline.state.snapshot;
    if current.board_generation != board_generation as u64 ||
        current.position.as_ref().map(Position::fen).as_deref() != Some(fen.as_str()) ||
        !bot_target_allowed(&package_name, &visible_text) { return JNI_FALSE; }
    let Some(position) = current.position.as_ref() else { return JNI_FALSE; };
    if !position.legal_uci().iter().any(|m| m == &move_uci) { return JNI_FALSE; }
    if pipeline.auto_play.schedule(position, current.board_generation, &move_uci,
        &package_name, &visible_text, 0, 0) { JNI_TRUE } else { JNI_FALSE }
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
    mut env: JNIEnv<'_>, _class: JClass<'_>,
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
    board_generation: jlong, fen: JString<'_>, orientation_black: jboolean, moves: JObjectArray<'_>
) -> jfloatArray {
    let Some(fen) = read_string(&mut env, &fen) else { return std::ptr::null_mut(); };
    let length = env.get_array_length(&moves).unwrap_or(0).clamp(0, 24);
    let mut parsed = Vec::with_capacity(length as usize);
    for index in 0..length {
        let object = match env.get_object_array_element(&moves, index) { Ok(v) => v, Err(_) => continue };
        let item = JString::from(object);
        let Some(text) = read_string(&mut env, &item) else { continue; };
        if text.len() < 4 { continue; }
        let Some(from) = parse_square(&text[0..2]) else { continue; };
        let Some(to) = parse_square(&text[2..4]) else { continue; };
        parsed.push(Arrow {
            from: from as u8, to: to as u8,
            category: 1,
            promotion: if text.len() >= 5 { text.as_bytes()[4] } else { 0 }
        });
    }
    let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
    let Ok(mut pipeline) = s.lock() else { return std::ptr::null_mut(); };
    let current = &pipeline.state.snapshot;
    if current.board_generation != board_generation as u64 ||
        current.position.as_ref().map(Position::fen).as_deref() != Some(fen.as_str()) {
        return std::ptr::null_mut();
    }
    let snapshot = pipeline.arrows.publish(board_generation as u64, &fen,
        orientation_black == JNI_TRUE, &parsed);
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
    pipeline.scheduler.capture_interval_ms(
        pipeline.scheduler.force_sync || state.sync_pending,
        state.position.is_some(),
        state.disputed_since_ms > 0,
        modal_occluded == JNI_TRUE,
        scroll_relocating == JNI_TRUE,
    ).min(i32::MAX as u64) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_service_NativeLivePipeline_nativeDiagnostics(
    mut env: JNIEnv<'_>, _class: JClass<'_>, session_id: jlong
) -> jstring {
    let Some(s) = session(session_id) else { return std::ptr::null_mut(); };
    let Ok(pipeline) = s.lock() else { return std::ptr::null_mut(); };
    let state = &pipeline.state.snapshot;
    let text = format!(
        "captureGen={} boardGen={} latestFrame={} acceptedFrame={} scans={} rejected={} skipped={} verified={} verifierDisagreements={} disputedAgeMs={} syncPending={}",
        state.capture_generation, state.board_generation, state.latest_frame_sequence,
        state.last_accepted_frame_sequence, state.recognition_frames, state.rejected_frames,
        pipeline.frame_gate.skipped_frames, pipeline.verified_frames, pipeline.verification_disagreements,
        pipeline.watchdog.unresolved_age_ms(state.latest_timestamp_ms),
        state.sync_pending
    );
    env.new_string(text).map_or(std::ptr::null_mut(), |v| v.into_raw())
}
