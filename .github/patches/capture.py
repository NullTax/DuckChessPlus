import re
def edit(p, fn):
    s=open(p).read(); s=fn(s); open(p,'w').write(s)
def sub(s,old,new):
    assert s.count(old)==1,(old[:70],s.count(old)); return s.replace(old,new)

def rust(s):
    a=s.index('fn pack_rgba_to_argb(')
    b=s.index('#[cfg(test)]\nmod rgba_capture_tests',a)
    core='''fn for_each_argb_row(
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

'''
    s=s[:a]+core+s[b:]
    s=sub(s,'mod rgba_capture_tests {\n    use super::pack_rgba_to_argb;\n','''mod rgba_capture_tests {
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
''')
    a=s.index('#[no_mangle]\npub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativePackArgbFromRgba(')
    b=s.index('fn duck_idler_transition(',a)
    jni='''#[no_mangle]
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


'''
    s=s[:a]+jni+s[b:]
    if not re.search(r'(?m)^use jni::.*JIntArray',s):
        s=s.replace("output: JIntArray<'_>,\n) -> jboolean","output: jni::objects::JIntArray<'_>,\n) -> jboolean")
    return s
edit('rust/chess-core/src/lib.rs',rust)
edit('rust/chess-core/src/lib.rs',lambda s: sub(s,'use jni::objects::{JBooleanArray, JByteArray, JClass, ','use jni::objects::{JBooleanArray, JClass, '))

def core(s):
    a=s.index('    fun packArgbFromRgba(')
    d=0;i=s.index('{',a)
    while True:
        d+={'{':1,'}':-1}.get(s[i],0)
        if d==0: break
        i+=1
    s=s[:a]+'''    /** Converts a direct RGBA capture buffer into [output] without per-frame allocations. */
    fun packArgbInto(
        buffer: java.nio.ByteBuffer, width: Int, height: Int,
        pixelStride: Int, rowStride: Int, output: IntArray
    ): Boolean {
        if (!available || !buffer.isDirect) return false
        return try {
            nativePackArgbInto(buffer, width, height, pixelStride, rowStride, output)
        } catch (_: UnsatisfiedLinkError) { false }
    }'''+s[i+1:]
    return sub(s,'    private external fun nativePackArgbFromRgba(bytes: ByteArray, width: Int, height: Int, pixelStride: Int, rowStride: Int): IntArray\n',
      '    private external fun nativePackArgbInto(buffer: java.nio.ByteBuffer, width: Int, height: Int, pixelStride: Int, rowStride: Int, output: IntArray): Boolean\n')
edit('app/src/main/java/com/duckchess/live/chess/RustChessCore.kt',core)

def svc(s):
    s=sub(s,'    private var pendingCapturePixels = IntArray(0)\n','    private var pendingCapturePixels = IntArray(0)\n    private var captureFillPixels = IntArray(0)\n')
    s=sub(s,'if (pendingCapturePixels.size != count) pendingCapturePixels = IntArray(count)\n','captureFillPixels = pendingCapturePixels\n')
    s=re.sub(r'\n[ \t]*System\.arraycopy\(pixels, 0, pendingCapturePixels, 0, count\)','\n                    pendingCapturePixels = pixels',s,count=1)
    s=re.sub(r'\n[ \t]*val count = image\.width \* image\.height(?=\n[ \t]*captureFillPixels = pendingCapturePixels)','',s,count=1)
    a=s.index('        val raw = ByteArray(byteCount)\n')
    b=s.index('return RustChessCore.packArgbFromRgba(raw, width, height, pixelStride, rowStride)',a)
    b=s.index('\n',b)+1
    s=s[:a]+'''        if (captureFillPixels.size != count.toInt()) captureFillPixels = IntArray(count.toInt())
        val output = captureFillPixels
        return output.takeIf {
            RustChessCore.packArgbInto(buffer, width, height, pixelStride, rowStride, it)
        }
'''+s[b:]
    s=sub(s,'            pendingCapturePixels.fill(0)\n','            pendingCapturePixels.fill(0)\n            captureFillPixels.fill(0)\n')
    return s
edit('app/src/main/java/com/duckchess/live/service/LiveCaptureService.kt',svc)
