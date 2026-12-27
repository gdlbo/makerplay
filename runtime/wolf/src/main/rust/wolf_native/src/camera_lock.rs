//! Opcode 281 scroll state: axis locks anchored at a camera origin,
//! plus MoveScreen offsets folded into that anchor.
#[derive(Default, Debug)]
pub struct CameraLock {
    mask: u8,
    last: Option<(i32, i32)>,
}

impl CameraLock {
    /// Ops 2-5 lock both/X/Y axes, anchored at `current` for each axis
    /// that was following; ops 1 and 3 release both axes.
    pub fn command(&mut self, op: i32, current: (i32, i32)) -> Result<(), String> {
        match op {
            1 | 3 => self.reset(),
            2 => self.lock(3, current),
            4 => self.lock(1, current),
            5 => self.lock(2, current),
            _ => return Err(format!("unsupported camera lock operation {op}")),
        }
        Ok(())
    }

    /// MoveScreen: locks both axes and shifts the anchor by `(dx, dy)`
    /// pixels, clamped to `[0, max]` per axis.
    pub fn move_screen(&mut self, dx: i32, dy: i32, current: (i32, i32), max: (i32, i32)) {
        self.lock(3, current);
        let (x, y) = self.last.unwrap_or(current);
        self.last = Some((
            (i64::from(x) + i64::from(dx)).clamp(0, i64::from(max.0.max(0))) as i32,
            (i64::from(y) + i64::from(dy)).clamp(0, i64::from(max.1.max(0))) as i32,
        ));
    }

    pub fn reset(&mut self) {
        self.mask = 0;
        self.last = None;
    }

    fn lock(&mut self, bits: u8, current: (i32, i32)) {
        let (mut x, mut y) = self.last.unwrap_or(current);
        if bits & 1 != 0 && self.mask & 1 == 0 {
            x = current.0;
        }
        if bits & 2 != 0 && self.mask & 2 == 0 {
            y = current.1;
        }
        self.last = Some((x, y));
        self.mask |= bits;
    }

    pub fn peek(&self, x: i32, y: i32) -> (i32, i32) {
        let (previous_x, previous_y) = self.last.unwrap_or((x, y));
        (
            if self.mask & 1 != 0 { previous_x } else { x },
            if self.mask & 2 != 0 { previous_y } else { y },
        )
    }

    pub fn apply(&mut self, x: i32, y: i32) -> (i32, i32) {
        let result = self.peek(x, y);
        self.last = Some(result);
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn axes_lock_independently_and_unlock_preserves_following() {
        let mut lock = CameraLock::default();
        assert_eq!(lock.apply(10, 20), (10, 20));
        lock.command(4, (10, 20)).unwrap();
        assert_eq!(lock.apply(30, 40), (10, 40));
        lock.command(5, (30, 40)).unwrap();
        assert_eq!(lock.apply(50, 60), (10, 40));
        lock.command(3, (50, 60)).unwrap();
        assert_eq!(lock.apply(50, 60), (50, 60));
        lock.command(2, (50, 60)).unwrap();
        assert_eq!(lock.apply(100, 200), (50, 60));
    }

    #[test]
    fn locking_anchors_at_the_current_camera() {
        let mut lock = CameraLock::default();
        lock.command(2, (50, 60)).unwrap();
        assert_eq!(lock.peek(70, 80), (50, 60));
        assert_eq!(lock.apply(70, 80), (50, 60));
        assert!(lock.command(0, (70, 80)).is_err());
        assert_eq!(lock.apply(70, 80), (50, 60));
    }

    #[test]
    fn axis_lock_keeps_the_other_anchor() {
        let mut lock = CameraLock::default();
        lock.command(4, (10, 20)).unwrap();
        assert_eq!(lock.apply(30, 40), (10, 40));
        // Locking Y now anchors it where the camera currently is.
        lock.command(5, (30, 40)).unwrap();
        assert_eq!(lock.apply(50, 60), (10, 40));
        // Re-locking an already locked axis does not move its anchor.
        lock.command(4, (50, 60)).unwrap();
        assert_eq!(lock.apply(70, 80), (10, 40));
    }

    #[test]
    fn move_screen_locks_shifts_and_clamps() {
        let mut lock = CameraLock::default();
        lock.move_screen(40, -80, (100, 100), (300, 200));
        assert_eq!(lock.apply(500, 500), (140, 20));
        lock.move_screen(1_000, 1_000, (500, 500), (300, 200));
        assert_eq!(lock.apply(0, 0), (300, 200));
        lock.move_screen(-1_000, -1_000, (0, 0), (300, 200));
        assert_eq!(lock.apply(90, 90), (0, 0));
        // BackToHero releases the moved anchor entirely.
        lock.command(1, (90, 90)).unwrap();
        assert_eq!(lock.apply(90, 90), (90, 90));
    }

    #[test]
    fn move_screen_from_axis_lock_keeps_locked_axis() {
        let mut lock = CameraLock::default();
        lock.command(4, (10, 20)).unwrap();
        assert_eq!(lock.apply(30, 40), (10, 40));
        lock.move_screen(5, 5, (30, 40), (300, 200));
        assert_eq!(lock.apply(90, 90), (15, 45));
    }
}
