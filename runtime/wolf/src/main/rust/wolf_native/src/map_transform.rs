//! Map zoom centre and percentage interpolation, sub_A04410 / sub_A04870.
#[derive(Debug, Clone)]
pub struct MapTransform { from: [i32; 3], target: [i32; 3], current: [i32; 3], remaining: i32, total: i32 }
impl Default for MapTransform {
    fn default() -> Self { Self { from: [0,0,100], target: [0,0,100], current: [0,0,100], remaining:0,total:0 } }
}
impl MapTransform {
    pub fn configure(&mut self, x:i32,y:i32,zoom:i32,frames:i32) {
        self.from = if self.current[2] == 100 { [x,y,100] } else { self.current };
        self.target=[x,y,zoom.max(1)]; self.total=frames; self.remaining=frames;
        if frames<=0 {self.current=self.target;}
    }
    pub fn tick(&mut self) {
        if self.remaining>0 {self.remaining-=1;}
        if self.remaining<=0 {self.current=self.target; return;}
        for i in 0..3 {self.current[i]=(i64::from(self.target[i])-i64::from(self.remaining)*(i64::from(self.target[i])-i64::from(self.from[i]))/i64::from(self.total.max(1))) as i32;}
    }
    pub fn values(&self)->[i32;3] {self.current}
}

/// Source rectangle a zoomed-out frame samples, as `(origin_x, origin_y,
/// width, height)` in unzoomed screen coordinates, intersected with the
/// map area `[map_left, map_right) x [map_top, map_bottom)`. Zooming out
/// reveals map past the plain viewport, so the scene renders into this
/// expanded rectangle first. `None` when the zoom does not expand the
/// viewport, nothing of the map is revealed, or the rectangle exceeds
/// the pixel ceiling (the caller then samples the plain frame).
pub fn expanded_source_rect(
    center: (i32, i32),
    zoom: i32,
    frame: (i32, i32),
    map: (i32, i32, i32, i32),
) -> Option<(i32, i32, i32, i32)> {
    const MAX_EXPANDED_PIXELS: i64 = 4608 * 4608;
    if zoom >= 100 || zoom <= 0 || frame.0 <= 0 || frame.1 <= 0 {
        return None;
    }
    let source = |center: i32, edge: i32| {
        i64::from(center) + (i64::from(edge) - i64::from(center)) * 100 / i64::from(zoom)
    };
    let left = source(center.0, 0).max(i64::from(map.0));
    let top = source(center.1, 0).max(i64::from(map.1));
    let right = (source(center.0, frame.0 - 1) + 1).min(i64::from(map.2));
    let bottom = (source(center.1, frame.1 - 1) + 1).min(i64::from(map.3));
    let width = right - left;
    let height = bottom - top;
    if width <= 0 || height <= 0 || width > MAX_EXPANDED_PIXELS
        || height > MAX_EXPANDED_PIXELS || width * height > MAX_EXPANDED_PIXELS {
        return None;
    }
    Some((left as i32, top as i32, width as i32, height as i32))
}

#[cfg(test)] mod tests {
 use super::*;
 #[test] fn zoom_interpolates_and_retarget_preserves_current_value() {
  let mut t=MapTransform::default(); t.configure(400,145,200,10);
  t.tick(); assert_eq!(t.values(),[400,145,110]);
  for _ in 0..9 {t.tick();} assert_eq!(t.values(),[400,145,200]);
  t.configure(200,100,100,10); t.tick(); assert_eq!(t.values(),[380,140,190]);
 }
 #[test] fn immediate_and_neutral_zoom() {
  let mut t=MapTransform::default(); t.configure(400,145,100,10);
  for _ in 0..10 {t.tick();assert_eq!(t.values()[2],100);}
  t.configure(0,0,0,0); assert_eq!(t.values(),[0,0,1]);
 }

 #[test] fn zoom_out_expands_the_source_rect_to_the_map() {
  // 800x600 at 50% around the centre samples -400..1199 x -300..899,
  // clipped to the map area the camera exposes.
  assert_eq!(
   expanded_source_rect((400, 300), 50, (800, 600), (-100, -50, 2000, 1500)),
   Some((-100, -50, 1299, 949)),
  );
  assert_eq!(
   expanded_source_rect((400, 300), 50, (800, 600), (-1000, -1000, 2000, 2000)),
   Some((-400, -300, 1599, 1199)),
  );
 }
 #[test] fn expanded_rect_rejects_identity_and_oversized() {
  assert_eq!(expanded_source_rect((400, 300), 100, (800, 600), (0, 0, 800, 600)), None);
  assert_eq!(expanded_source_rect((400, 300), 200, (800, 600), (0, 0, 800, 600)), None);
  assert_eq!(expanded_source_rect((400, 300), 0, (800, 600), (0, 0, 800, 600)), None);
  // 1% over a huge map would need a 40000x40000 render target.
  assert_eq!(
   expanded_source_rect((400, 300), 1, (800, 600), (-20000, -20000, 20000, 20000)),
   None,
  );
  // The map is entirely outside the revealed area.
  assert_eq!(expanded_source_rect((400, 300), 50, (800, 600), (5000, 0, 6000, 600)), None);
 }
}
