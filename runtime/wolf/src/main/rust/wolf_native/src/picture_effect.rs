//! Picture effect 5/6 colour pulse, sub_9A45F0, sub_997E20, sub_9988E0.
#[derive(Clone,Debug)]
pub struct ColourPulse { packed: [i32;3], duration:i32, phase:i64, saw:bool, once:bool, triangular:bool }
impl ColourPulse {
 pub fn new(raw:[i32;3],duration:i32,saw:bool)->Self {
  Self {packed:raw.map(|v|(v/2+100).clamp(0,200)),duration:duration.max(0),phase:0,saw,once:false,triangular:false}
 }
 /// One-shot flash: decays to neutral over `duration` and stays there.
 pub fn flash(raw:[i32;3],duration:i32)->Self {
  let mut pulse=Self::new(raw,duration.max(1),true);
  pulse.once=true;
  pulse
 }
 /// One-shot blink (effect type 17): rises to the colour and back
 /// to neutral over `duration`, once. Channels pack the same way
 /// as the repeating flicker.
 pub fn blink_once(raw:[i32;3],duration:i32)->Self {
  let mut pulse=Self::new(raw,duration.max(1),false);
  pulse.once=true;
  pulse.triangular=true;
  pulse
 }
 pub fn is_done(&self)->bool { self.once && self.phase>=i64::from(self.duration) }
 /// Same effect re-issued (menu scripts redraw and re-send the cursor
 /// flicker every frame): restarting would pin the phase at its peak
 /// and wash the cursor solid white instead of pulsing.
 pub fn same_as(&self, raw:[i32;3], duration:i32, saw:bool, once:bool)->bool {
  !self.is_done() && !self.triangular && self.once==once && self.saw==saw
   && self.duration==duration.max(if once {1} else {0})
   && self.packed==raw.map(|v|(v/2+100).clamp(0,200))
 }
 pub fn tick(&mut self) {
  if self.duration>0 && !self.is_done() {
   let period=i64::from(self.duration)*if self.saw {1}else{2};
   self.phase=(self.phase+1)%period;
   if self.once && self.phase==0 { self.phase=i64::from(self.duration); }
  }
 }
 pub fn offsets(&self)->[i32;3] {
  if self.duration<=0 || self.is_done() {return [0;3];}
  let strength=if self.triangular {
   // Peak at the midpoint, neutral at both ends.
   i64::from(self.duration)-(i64::from(self.duration)-2*self.phase).abs()
  } else if self.saw {i64::from(self.duration)-self.phase}else{(self.phase-i64::from(self.duration)).abs()};
  self.packed.map(|v| ((v-100) as f64*2.55*2.0*strength as f64/f64::from(self.duration)) as i32)
 }
}
#[cfg(test)] mod tests {
 use super::*;
 #[test] fn pulse_repeats_through_neutral_without_becoming_a_tween() {
  let mut pulse=ColourPulse::new([-50,-50,-50],60,false);
  assert_eq!(pulse.offsets(),[-127;3]);
  for _ in 0..60 {pulse.tick();} assert_eq!(pulse.offsets(),[0;3]);
  for _ in 0..60 {pulse.tick();} assert_eq!(pulse.offsets(),[-127;3]);
 }
 #[test] fn reissued_pulse_is_recognised_so_its_phase_survives() {
  let mut p=ColourPulse::new([100,100,100],20,false);
  assert!(p.same_as([100,100,100],20,false,false));
  assert!(!p.same_as([50,100,100],20,false,false));
  assert!(!p.same_as([100,100,100],10,false,false));
  p.tick();
  assert!(p.same_as([100,100,100],20,false,false));
  let flash=ColourPulse::flash([100,0,0],5);
  assert!(flash.same_as([100,0,0],5,true,true));
  assert!(!flash.same_as([100,0,0],5,false,false));
 }
 #[test] fn blink_once_rises_and_falls_back_to_neutral() {
  let mut p=ColourPulse::blink_once([100,0,-100],10);
  assert_eq!(p.offsets(),[0;3]);
  for _ in 0..5 {p.tick();}
  assert_eq!(p.offsets(),[254,0,-254]);
  for _ in 0..5 {p.tick();}
  assert!(p.is_done());
  assert_eq!(p.offsets(),[0;3]);
 }
 #[test] fn saw_restarts_and_zero_duration_is_neutral() {
  let mut p=ColourPulse::new([400,-400,1],2,true);
  assert_eq!(p.offsets(),[509,-509,0]);
  p.tick();assert_eq!(p.offsets(),[254,-254,0]);
  p.tick();assert_eq!(p.offsets(),[509,-509,0]);
  assert_eq!(ColourPulse::new([10;3],0,false).offsets(),[0;3]);
 }
}

/// Irreversible picture conversion (effect 290 types 21-24 and 26):
/// applied to the sheet itself, stacks, and lasts until the picture is
/// erased or the conversion reset (type 27) runs. Text, shape, window
/// and video pictures take none.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PictureFilter {
    /// Hue shift degrees, saturation delta -255.., brightness delta.
    Hsv(i32, i32, i32),
    /// Monotone at the given hue (about 65 reads as sepia).
    Monotone(i32),
    /// Box blur radius 1..=16.
    Blur(i32),
    Invert,
    /// Level correction (type 26): each channel maps linearly from
    /// `before_min..=before_max` to `after_min..=after_max`, all
    /// 0..=255. The command carries the fourth value in its duration
    /// slot, there being only three parameter slots.
    Level(i32, i32, i32, i32),
}

impl PictureFilter {
    /// Type 26 from its four parameters, each clamped to a channel level.
    pub fn level(before_min: i32, before_max: i32, after_min: i32, after_max: i32) -> Self {
        Self::Level(
            before_min.clamp(0, 255),
            before_max.clamp(0, 255),
            after_min.clamp(0, 255),
            after_max.clamp(0, 255),
        )
    }
}

fn rgb_to_hsv(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
    let max = r.max(g).max(b);
    let min = r.min(g).min(b);
    let d = max - min;
    let h = if d == 0.0 {
        0.0
    } else if max == r {
        60.0 * (((g - b) / d) % 6.0)
    } else if max == g {
        60.0 * ((b - r) / d + 2.0)
    } else {
        60.0 * ((r - g) / d + 4.0)
    };
    let s = if max == 0.0 { 0.0 } else { d / max };
    (h.rem_euclid(360.0), s, max)
}

fn hsv_to_rgb(h: f32, s: f32, v: f32) -> (f32, f32, f32) {
    let c = v * s;
    let x = c * (1.0 - ((h / 60.0) % 2.0 - 1.0).abs());
    let m = v - c;
    let (r, g, b) = match (h / 60.0) as i32 {
        0 => (c, x, 0.0),
        1 => (x, c, 0.0),
        2 => (0.0, c, x),
        3 => (0.0, x, c),
        4 => (x, 0.0, c),
        _ => (c, 0.0, x),
    };
    (r + m, g + m, b + m)
}

pub fn apply_picture_filter(image: &mut crate::png::Image, filter: PictureFilter) {
    match filter {
        PictureFilter::Invert => {
            for px in image.rgba.chunks_exact_mut(4) {
                px[0] = 255 - px[0];
                px[1] = 255 - px[1];
                px[2] = 255 - px[2];
            }
        }
        PictureFilter::Hsv(hue, sat, bright) => {
            for px in image.rgba.chunks_exact_mut(4) {
                if px[3] == 0 { continue; }
                let (h, s, v) = rgb_to_hsv(
                    px[0] as f32 / 255.0,
                    px[1] as f32 / 255.0,
                    px[2] as f32 / 255.0,
                );
                let h = (h + hue as f32).rem_euclid(360.0);
                let s = (s + sat as f32 / 255.0).clamp(0.0, 1.0);
                let v = (v + bright as f32 / 255.0).clamp(0.0, 1.0);
                let (r, g, b) = hsv_to_rgb(h, s, v);
                px[0] = (r * 255.0).round().clamp(0.0, 255.0) as u8;
                px[1] = (g * 255.0).round().clamp(0.0, 255.0) as u8;
                px[2] = (b * 255.0).round().clamp(0.0, 255.0) as u8;
            }
        }
        PictureFilter::Monotone(hue) => {
            for px in image.rgba.chunks_exact_mut(4) {
                if px[3] == 0 { continue; }
                let lum = (0.299 * px[0] as f32
                    + 0.587 * px[1] as f32
                    + 0.114 * px[2] as f32)
                    / 255.0;
                let (r, g, b) = hsv_to_rgb(
                    (hue as f32).rem_euclid(360.0),
                    0.65,
                    lum,
                );
                px[0] = (r * 255.0).round().clamp(0.0, 255.0) as u8;
                px[1] = (g * 255.0).round().clamp(0.0, 255.0) as u8;
                px[2] = (b * 255.0).round().clamp(0.0, 255.0) as u8;
            }
        }
        PictureFilter::Level(before_min, before_max, after_min, after_max) => {
            let (before_min, before_max, after_min, after_max) = (
                before_min.clamp(0, 255),
                before_max.clamp(0, 255),
                after_min.clamp(0, 255),
                after_max.clamp(0, 255),
            );
            // A degenerate input range is a step at before_min.
            let table: [u8; 256] = std::array::from_fn(|level| {
                let level = level as i32;
                let mapped = if before_max <= before_min {
                    if level < before_min { after_min } else { after_max }
                } else {
                    let t = ((level - before_min) as f32
                        / (before_max - before_min) as f32)
                        .clamp(0.0, 1.0);
                    (after_min as f32 + t * (after_max - after_min) as f32)
                        .round() as i32
                };
                mapped.clamp(0, 255) as u8
            });
            for px in image.rgba.chunks_exact_mut(4) {
                px[0] = table[px[0] as usize];
                px[1] = table[px[1] as usize];
                px[2] = table[px[2] as usize];
            }
        }
        PictureFilter::Blur(amount) => {
            let radius = amount.clamp(1, 16);
            let (w, h) = (image.width as i32, image.height as i32);
            if w == 0 || h == 0 { return; }
            let src = image.rgba.clone();
            // Premultiplied box blur so transparent edges do not bleed
            // black into the picture.
            for y in 0..h {
                for x in 0..w {
                    let mut sum = [0u64; 4];
                    let mut count = 0u64;
                    for dy in -radius..=radius {
                        for dx in -radius..=radius {
                            let sx = (x + dx).clamp(0, w - 1);
                            let sy = (y + dy).clamp(0, h - 1);
                            let i = ((sy * w + sx) * 4) as usize;
                            let a = src[i + 3] as u64;
                            sum[0] += src[i] as u64 * a;
                            sum[1] += src[i + 1] as u64 * a;
                            sum[2] += src[i + 2] as u64 * a;
                            sum[3] += a;
                            count += 1;
                        }
                    }
                    let di = ((y * w + x) * 4) as usize;
                    if sum[3] > 0 {
                        image.rgba[di] = (sum[0] / sum[3]) as u8;
                        image.rgba[di + 1] = (sum[1] / sum[3]) as u8;
                        image.rgba[di + 2] = (sum[2] / sum[3]) as u8;
                    }
                    image.rgba[di + 3] = (sum[3] / count) as u8;
                }
            }
        }
    }
}

#[cfg(test)]
mod filter_tests {
    use super::*;

    fn image(pixels: &[[u8; 4]]) -> crate::png::Image {
        let mut img = crate::png::Image::new(pixels.len() as u32, 1);
        for (i, px) in pixels.iter().enumerate() {
            img.rgba[i * 4..i * 4 + 4].copy_from_slice(px);
        }
        img
    }

    #[test]
    fn invert_twice_restores_and_hue_rotates_red_to_green() {
        let mut img = image(&[[255, 0, 0, 255]]);
        apply_picture_filter(&mut img, PictureFilter::Invert);
        assert_eq!(&img.rgba[..4], &[0, 255, 255, 255]);
        apply_picture_filter(&mut img, PictureFilter::Invert);
        assert_eq!(&img.rgba[..4], &[255, 0, 0, 255]);
        apply_picture_filter(&mut img, PictureFilter::Hsv(120, 0, 0));
        assert_eq!(&img.rgba[..4], &[0, 255, 0, 255]);
        apply_picture_filter(&mut img, PictureFilter::Hsv(0, -255, 0));
        assert_eq!(img.rgba[0], img.rgba[1]);
        assert_eq!(img.rgba[1], img.rgba[2]);
    }

    #[test]
    fn level_maps_the_input_range_onto_the_output_range() {
        // 100..=155 in, 0..=255 out: the ends land on the output ends,
        // the middle stretches, alpha is kept.
        let mut img = image(&[
            [100, 155, 128, 255],
            [0, 255, 127, 128],
        ]);
        apply_picture_filter(&mut img, PictureFilter::level(100, 155, 0, 255));
        assert_eq!(&img.rgba[..4], &[0, 255, 130, 255]);
        assert_eq!(&img.rgba[4..8], &[0, 255, 125, 128]);
        // A degenerate input range steps at before_min, and parameters
        // clamp to channel levels.
        let mut img = image(&[[99, 100, 101, 255]]);
        apply_picture_filter(&mut img, PictureFilter::level(100, 100, -5, 300));
        assert_eq!(&img.rgba[..4], &[0, 255, 255, 255]);
        // Identity range leaves the picture alone.
        let mut img = image(&[[12, 34, 56, 200]]);
        apply_picture_filter(&mut img, PictureFilter::level(0, 255, 0, 255));
        assert_eq!(&img.rgba[..4], &[12, 34, 56, 200]);
    }

    #[test]
    fn monotone_and_blur_keep_alpha_shape() {
        let mut img = image(&[[255, 255, 255, 255], [0, 0, 0, 0]]);
        apply_picture_filter(&mut img, PictureFilter::Monotone(65));
        assert!(img.rgba[0] > img.rgba[2], "sepia hue is warm: {:?}", &img.rgba[..4]);
        let mut img = image(&[[255, 0, 0, 255], [0, 0, 255, 255]]);
        apply_picture_filter(&mut img, PictureFilter::Blur(1));
        assert!(img.rgba[0] > 0 && img.rgba[2] > 0);
        assert_eq!(img.rgba[3], 255);
    }
}
