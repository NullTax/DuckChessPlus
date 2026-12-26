p='rust/chess-core/src/lib.rs'; s=open(p).read()
def sub(old,new):
    global s
    assert s.count(old)==1,(old[:80],s.count(old)); s=s.replace(old,new)
# arrows: the overlay passes a 0..1 rect, so scale it to screen pixels
a=s.index('pub fn map_capture_rect_to_view('); b=s.index('pub fn build_capture_mask', a)
body=s[a:b]
i=body.index('if capture_width <= 0'); 
s=s[:a]+body[:i]+'''if capture_width <= 0 || capture_height <= 0 ||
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

        '''+s[b:]
# speed: only run the slow full-screen slicer when the fast locator fails
a=s.index('let mut sliced = slice_board(&Image::from_dynamic(&dynamic));')
b=s.index('if sliced.squares.len() != 64 {', a)
s=s[:a]+'''let located = crate::locate_board_rust(argb, width, height);
            let (mut squares, grid_score, left, top, right, bottom) = if let Some((x, y, side, score)) = located {
                let mut board_img = Image::new(side, side, 1);
                for yy in 0..side { for xx in 0..side {
                    let v = argb[(y + yy) * width + x + xx] as u32;
                    board_img.data[yy * side + xx] = ((((v >> 16) & 255) * 299 + ((v >> 8) & 255) * 587 + (v & 255) * 114 + 500) / 1000) as u8;
                }}
                let edge: Vec<usize> = (0..=8).map(|i| i * side / 8).collect();
                let squares: Vec<Image> = (0..64).map(|i| board_img.crop(edge[i % 8], edge[i / 8], edge[i % 8 + 1], edge[i / 8 + 1])).collect();
                (squares, score as f64, x as i32, y as i32, (x + side) as i32, (y + side) as i32)
            } else {
                let mut rgba = Vec::with_capacity(argb.len() * 4);
                for px in argb {
                    let v = *px as u32;
                    rgba.extend_from_slice(&[(v >> 16) as u8, (v >> 8) as u8, v as u8, (v >> 24) as u8]);
                }
                let image = ImageBuffer::<Rgba<u8>, Vec<u8>>::from_raw(width as u32, height as u32, rgba).ok_or("rgba_buffer_invalid")?;
                let sliced = slice_board(&Image::from_dynamic(&DynamicImage::ImageRgba8(image)));
                let top = *sliced.grid.0.first().ok_or("missing_horizontal_grid")? as i32;
                let bottom = *sliced.grid.0.last().ok_or("missing_horizontal_grid")? as i32;
                let left = *sliced.grid.1.first().ok_or("missing_vertical_grid")? as i32;
                let right = *sliced.grid.1.last().ok_or("missing_vertical_grid")? as i32;
                (sliced.squares, sliced.score as f64, left, top, right, bottom)
            };
            '''+s[b:]
# drop the old eager RGBA conversion
a=s.index('let rgba_capacity = argb.len().checked_mul(4)')
b=s.index('let located = crate::locate_board_rust', a)
s=s[:a]+s[b:]
sub('if sliced.squares.len() != 64 {','if squares.len() != 64 {')
sub('erase_overlay_mask_from_squares(&mut sliced.squares,','erase_overlay_mask_from_squares(&mut squares,')
sub('classify_board_with_confidence(&sliced.squares)','classify_board_with_confidence(&squares)')
a=s.index('let top = *sliced.grid.0.first().ok_or("missing_horizontal_grid")? as i32;\n            let bottom')
a2=s.index('let size = (right - left).min(bottom - top);', a)
s=s[:a]+s[a2:]
sub('grid_score: sliced.score,','grid_score: grid_score as _,')
open(p,'w').write(s)
