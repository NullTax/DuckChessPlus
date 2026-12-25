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
        let data = include_bytes!("../../../../app/src/main/resources/duckchess_builtin_themes.bin.gz");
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
        let mut decoder = GzDecoder::new(Cursor::new(compressed));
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
