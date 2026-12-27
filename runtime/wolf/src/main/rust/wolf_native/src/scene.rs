//! Scene compositor: rasterizes a WOLF map into an RGBA frame.
//!
//! This is the Rust port of `WolfSceneLoader.composeFrame`. The sampling rules are
//! not re-derived here — they were established from `GamePro.exe`'s own decoder
//! (`sub_9D2440`) during earlier work and are pinned by tests, so this module
//! implements them rather than guessing:
//!
//! * **Autotile layout.** The four digits of `raw % 10000` are quadrant modes
//!   TL/TR/BL/BR. Each quadrant samples the corresponding quarter of the whole
//!   frame selected by its mode, i.e. row `mode * tileSize` — the engine's
//!   `case 3` produces `a4 % 2 + 2 * (a5 % 2)` as the quadrant index, and
//!   `case 4` reports `20 * frameCount` sheet cells.
//! * **Passability offset.** Entries are the base chips followed by one entry
//!   per autotile slot plus the reserved blank slot (v2: 15 files, v3: 31), so
//!   the base-chip table is `passability.len() - (auto_tile_files.len() + 1)`.
//! * **Overhead split.** Layer 1 chips marked `star`/`triangle` and every chip
//!   on layers >= 2 are drawn in the overhead pass, above entities. Maps may
//!   carry up to 8 layers; each cell is drawn exactly once.
//!
//! The compositor is deliberately pure: it takes already-decoded `Image`s and
//! produces an `Image`. No I/O, no GL, no globals. That is what makes the 305-map
//! and per-cell checks possible.

use crate::png::Image;
use crate::wolfformat::tileset::{TileSetData, Tileset};
use crate::wolfformat::map::MapFile;

/// Pixel columns in a base chip sheet.
const BASE_COLUMNS: u32 = 8;

/// Value at or above which a layer word is an autotile reference.
const AUTOTILE_THRESHOLD: i32 = 100_000;

/// A decoded tileset ready to draw.
pub struct SceneTileset<'a> {
    pub tileset: &'a Tileset,
    /// The base chip sheet, already decoded.
    pub base: Image,
    /// Decoded autotile sheets; ID 1 is blank, ID 2 uses sheet 0.
    pub autotiles: Vec<Option<Image>>,
}

impl<'a> SceneTileset<'a> {
    /// Passability entry for a raw layer word, base chip or autotile.
    /// Palette order is blank slot, autotile files, then base chips, and
    /// an autotile word encodes its slot as raw / 100000 - 1.
    pub fn passability(&self, raw: i32) -> Option<&crate::wolfformat::tileset::Passability> {
        if raw < 0 {
            return None;
        }
        if raw < AUTOTILE_THRESHOLD {
            let base = crate::wolfformat::tileset::autotile_cell_count(self.tileset);
            self.tileset.tile_passability.get(base + raw as usize)
        } else {
            let index = raw / AUTOTILE_THRESHOLD - 1;
            self.tileset.tile_passability.get(index as usize)
        }
    }

    /// True when a layer-1 chip belongs to the overhead pass.
    pub fn is_overhead_chip(&self, raw: i32) -> bool {
        self.passability(raw)
            .map(|p| p.star || p.triangle)
            .unwrap_or(false)
    }
}

/// Where the camera sits and how big the frame is.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Camera {
    pub x: i32,
    pub y: i32,
    pub width: i32,
    pub height: i32,
}

impl Camera {
    /// Camera that centres the viewport on a tile, clamped to the map.
    pub fn follow(
        map: &MapFile,
        tile_x: i32,
        tile_y: i32,
        tile_size: i32,
        width: i32,
        height: i32,
    ) -> Self {
        let map_w = map.width * tile_size;
        let map_h = map.height * tile_size;
        let hero_x = tile_x * tile_size + tile_size / 2;
        let hero_y = tile_y * tile_size + tile_size / 2;
        Self {
            x: clamp_axis(hero_x - width / 2, map_w, width),
            y: clamp_axis(hero_y - height / 2, map_h, height),
            width,
            height,
        }
    }

    /// Camera that centres the viewport on a pixel position, clamped to the map.
    pub fn follow_px(
        map: &MapFile,
        pixel_x: i32,
        pixel_y: i32,
        tile_size: i32,
        width: i32,
        height: i32,
    ) -> Self {
        let map_w = map.width * tile_size;
        let map_h = map.height * tile_size;
        Self {
            x: clamp_axis(pixel_x + tile_size / 2 - width / 2, map_w, width),
            y: clamp_axis(pixel_y + tile_size / 2 - height / 2, map_h, height),
            width,
            height,
        }
    }
}

/// Camera origin on one axis: clamped to the map, or centred on it
/// when the map is smaller than the viewport (a small room sits in the
/// middle of the screen with black around it, not in the corner).
pub fn clamp_axis(origin: i32, map_extent: i32, view_extent: i32) -> i32 {
    if map_extent <= view_extent {
        (map_extent - view_extent) / 2
    } else {
        origin.clamp(0, map_extent - view_extent)
    }
}

/// Fills the frame with the composer's backdrop colour.
pub fn backdrop(width: u32, height: u32) -> Image {
    let mut image = Image::new(width, height);
    for chunk in image.rgba.chunks_exact_mut(4) {
        chunk[0] = 0;
        chunk[1] = 0;
        chunk[2] = 0;
        chunk[3] = 0xFF;
    }
    image
}

/// Draws one autotile cell: four quadrants, each sampling its own whole frame.
fn draw_autotile(
    dst: &mut Image,
    sheet: &Image,
    packed_modes: i32,
    dst_x: i32,
    dst_y: i32,
    tile_size: u32,
    frame_index: u32,
) {
    // Sheets hold one or more animation frames side by side; the caller's
    // tick counter is unbounded, so wrap per sheet. Without this every
    // single-frame autotile vanishes once the frame index advances.
    let frame_index = frame_index % (sheet.width / tile_size.max(1)).max(1);
    let modes = [
        packed_modes / 1_000,
        (packed_modes / 100) % 10,
        (packed_modes / 10) % 10,
        packed_modes % 10,
    ];
    let half = tile_size / 2;
    if half == 0 {
        return;
    }
    for (index, mode) in modes.iter().enumerate() {
        if *mode < 0 || *mode > 9 {
            continue;
        }
        let frame_row = (*mode as u32) * tile_size;
        if frame_row + tile_size > sheet.height {
            continue;
        }
        let is_right = index == 1 || index == 3;
        let is_bottom = index >= 2;
        let src_x = frame_index * tile_size + if is_right { half } else { 0 };
        let src_y = frame_row + if is_bottom { half } else { 0 };
        if src_x + half > sheet.width {
            continue;
        }
        let dx = dst_x + if is_right { half as i32 } else { 0 };
        let dy = dst_y + if is_bottom { half as i32 } else { 0 };
        sheet.blit(dst, src_x, src_y, half, half, dx, dy, true);
    }
}

/// Draws one layer cell, base chip or autotile.
fn draw_cell(
    dst: &mut Image,
    tiles: &SceneTileset,
    raw: i32,
    dst_x: i32,
    dst_y: i32,
    tile_size: u32,
    frame_index: u32,
) {
    if raw >= AUTOTILE_THRESHOLD {
        // Engine sub_9D34E0 skips reserved autotile ID 1. Image files
        // begin with ID 2; passability has its own reserved entry.
        let id = raw / AUTOTILE_THRESHOLD;
        if id == 1 {
            return;
        }
        let index = (id - 2) as usize;
        if let Some(Some(sheet)) = tiles.autotiles.get(index) {
            draw_autotile(dst, sheet, raw % 10_000, dst_x, dst_y, tile_size, frame_index);
        }
        return;
    }
    if raw < 0 {
        return;
    }
    // Chip 0 is a real ground tile (the sample game's grass), not empty;
    // emptiness on upper layers is the reserved autotile above.
    let chip = raw as u32;
    // Source chip size comes from the sheet (8 columns); it may differ from
    // the map tile size, in which case the chip is scaled nearest-neighbour.
    let src_tile = (tiles.base.width / BASE_COLUMNS).max(1);
    let src_x = (chip % BASE_COLUMNS) * src_tile;
    let src_y = (chip / BASE_COLUMNS) * src_tile;
    if src_x + src_tile > tiles.base.width || src_y + src_tile > tiles.base.height {
        return;
    }
    if src_tile == tile_size {
        tiles
            .base
            .blit(dst, src_x, src_y, tile_size, tile_size, dst_x, dst_y, true);
        return;
    }
    for row in 0..tile_size {
        let ty = dst_y + row as i32;
        if ty < 0 || ty >= dst.height as i32 {
            continue;
        }
        let sy = src_y + row * src_tile / tile_size;
        for col in 0..tile_size {
            let tx = dst_x + col as i32;
            if tx < 0 || tx >= dst.width as i32 {
                continue;
            }
            let sx = src_x + col * src_tile / tile_size;
            let src = tiles.base.pixel(sx, sy);
            if src[3] == 0 {
                continue;
            }
            let di = ((ty as usize) * (dst.width as usize) + (tx as usize)) * 4;
            if src[3] == 255 {
                dst.rgba[di..di + 4].copy_from_slice(&src);
            } else {
                let a = src[3] as u32;
                let ia = 255 - a;
                for c in 0..3 {
                    dst.rgba[di + c] =
                        ((src[c] as u32 * a + dst.rgba[di + c] as u32 * ia) / 255) as u8;
                }
                dst.rgba[di + 3] = 255;
            }
        }
    }
}

/// Options for a composition.
pub struct ComposeOptions<'a> {
    pub map: &'a MapFile,
    pub tiles: &'a SceneTileset<'a>,
    pub tile_size: u32,
    pub camera: Camera,
    /// Animation frame selector; 0 freezes autotile animation.
    pub frame_index: u32,
}

/// Composes the tile layers into a frame.
///
/// Two passes: ground (layer 0 plus layer 1 without star/triangle chips)
/// first, then overhead (layer 1 star/triangle, layers >= 2 whole) so trees
/// and roofs draw above entities. Returns the pending overhead cells, which
/// the caller draws after entities. Every layer cell is drawn exactly once.
pub fn compose_ground(options: &ComposeOptions) -> (Image, Vec<OverheadCell>) {
    let width = options.camera.width.max(1) as u32;
    let height = options.camera.height.max(1) as u32;
    let mut frame = backdrop(width, height);
    let overhead = compose_ground_onto(options, &mut frame);
    (frame, overhead)
}

/// Ground pass onto an existing frame, so background pictures (negative
/// slots) can sit under the map chips and show through transparent
/// tile pixels.
pub fn compose_ground_onto(options: &ComposeOptions, frame: &mut Image) -> Vec<OverheadCell> {
    let width = options.camera.width.max(1) as u32;
    let height = options.camera.height.max(1) as u32;
    let mut overhead = Vec::new();

    let tile = options.tile_size.max(1);
    let map = options.map;
    let layers = map.layers.len();
    for layer_index in 0..layers {
        let layer = &map.layers[layer_index];
        for y in 0..map.height {
            for x in 0..map.width {
                let raw = layer[(y * map.width + x) as usize];
                if raw < 0 || (raw == 0 && layer_index > 0) {
                    continue;
                }
                let dst_x = x * tile as i32 - options.camera.x;
                let dst_y = y * tile as i32 - options.camera.y;
                if dst_x + tile as i32 <= 0
                    || dst_y + tile as i32 <= 0
                    || dst_x >= width as i32
                    || dst_y >= height as i32
                {
                    continue;
                }
                if layer_index >= 2 || (layer_index == 1 && options.tiles.is_overhead_chip(raw)) {
                    overhead.push(OverheadCell {
                        raw,
                        dst_x,
                        dst_y,
                    });
                    continue;
                }
                draw_cell(frame, options.tiles, raw, dst_x, dst_y, tile, options.frame_index);
            }
        }
    }
    overhead
}

/// Columns in a chara sheet for the project's layout settings: patterns
/// (3 or 5) times direction blocks (4 directions = 1, 8 directions = 2,
/// the diagonal block sits right of the cardinal one). The official
/// sample is 8-direction/3-pattern, so its sheets are 6 columns wide;
/// slicing them as 3 puts two characters in every cell.
pub fn chara_columns(directions: i32, patterns: i32) -> u32 {
    let patterns = if patterns == 5 { 5 } else { 3 };
    patterns * if directions == 8 { 2 } else { 1 }
}

/// Draws a chara chip anchored at its feet, scaled to one tile wide.
pub fn draw_chara_chip(
    frame: &mut Image,
    sheet: &Image,
    anchor_x: i32,
    anchor_y: i32,
    tile_size: u32,
    row: u32,
    col: u32,
) {
    draw_chara_chip_with(frame, sheet, anchor_x, anchor_y, tile_size, row, col, 255)
}

/// Same, with an explicit opacity (0..255), as page graphics carry one.
pub fn draw_chara_chip_with(
    frame: &mut Image,
    sheet: &Image,
    anchor_x: i32,
    anchor_y: i32,
    tile_size: u32,
    row: u32,
    col: u32,
    opacity: i32,
) {
    draw_chara_chip_cols(frame, sheet, anchor_x, anchor_y, tile_size, row, col, opacity, 3)
}

/// Same, with the sheet column count from the project layout settings
/// (see [`chara_columns`]).
#[allow(clippy::too_many_arguments)]
pub fn draw_chara_chip_cols(
    frame: &mut Image,
    sheet: &Image,
    anchor_x: i32,
    anchor_y: i32,
    tile_size: u32,
    row: u32,
    col: u32,
    opacity: i32,
    cols: u32,
) {
    draw_chara_chip_tinted(frame, sheet, anchor_x, anchor_y, tile_size, row, col, opacity, cols, [0; 3], 0)
}

/// Same, with a per-channel colour offset added before blending
/// (effect 290 character flash/flicker) and the page graphic's blend
/// mode (0 normal, 1 add, 2 subtract, 3 multiply).
#[allow(clippy::too_many_arguments)]
pub fn draw_chara_chip_tinted(
    frame: &mut Image,
    sheet: &Image,
    anchor_x: i32,
    anchor_y: i32,
    tile_size: u32,
    row: u32,
    col: u32,
    opacity: i32,
    cols: u32,
    colour_offset: [i32; 3],
    blend_mode: i32,
) {
    let cols = cols.max(1);
    let rows = 4u32;
    let cell_w = (sheet.width / cols).max(1);
    let cell_h = (sheet.height / rows).max(1);
    let src_x = col.min(cols - 1) * cell_w;
    let src_y = row.min(rows - 1) * cell_h;
    // One tile wide, height scaled by the cell aspect ratio, feet on the
    // anchor. The cell must actually be scaled into that rect: blitting it
    // at native size (the old behaviour) made sprites oversized and sunk
    // below their tile whenever the sheet cell differed from the tile size.
    let dst_w = tile_size.max(1);
    let dst_h = ((cell_h * dst_w) / cell_w.max(1)).max(1);
    let dst_x = anchor_x;
    let dst_y = anchor_y - dst_h as i32;
    if opacity <= 0 {
        return;
    }
    let opacity = opacity.min(255) as u32;
    for row in 0..dst_h {
        let ty = dst_y + row as i32;
        if ty < 0 || ty >= frame.height as i32 {
            continue;
        }
        let sy = src_y + row * cell_h / dst_h;
        for col in 0..dst_w {
            let tx = dst_x + col as i32;
            if tx < 0 || tx >= frame.width as i32 {
                continue;
            }
            let sx = src_x + col * cell_w / dst_w;
            let raw = sheet.pixel(sx, sy);
            let src = [
                (raw[0] as i32 + colour_offset[0]).clamp(0, 255) as u8,
                (raw[1] as i32 + colour_offset[1]).clamp(0, 255) as u8,
                (raw[2] as i32 + colour_offset[2]).clamp(0, 255) as u8,
                raw[3],
            ];
            let a = src[3] as u32 * opacity / 255;
            if a == 0 {
                continue;
            }
            let di = ((ty as usize) * (frame.width as usize) + (tx as usize)) * 4;
            let dst = [
                frame.rgba[di],
                frame.rgba[di + 1],
                frame.rgba[di + 2],
                frame.rgba[di + 3],
            ];
            let blended = crate::picture::blend(
                dst,
                [src[0], src[1], src[2], a as u8],
                blend_mode,
            );
            frame.rgba[di..di + 4].copy_from_slice(&blended);
        }
    }
}

/// Draws a character shadow cell on the ground. The shadow sheet uses
/// the same row/column layout as the chara sheet but wider cells, so it
/// scales by the chara cell's tile factor and centres on the tile.
#[allow(clippy::too_many_arguments)]
pub fn draw_shadow_chip(
    frame: &mut Image,
    shadow: &Image,
    chara: &Image,
    anchor_x: i32,
    anchor_y: i32,
    tile_size: u32,
    row: u32,
    col: u32,
    opacity: i32,
    cols: u32,
) {
    if opacity <= 0 { return; }
    let cols = cols.max(1);
    let cell_w = (shadow.width / cols).max(1);
    let cell_h = (shadow.height / 4).max(1);
    let chara_cell_w = (chara.width / cols).max(1);
    let dst_w = ((cell_w * tile_size.max(1)) / chara_cell_w).max(1);
    let dst_h = ((cell_h * dst_w) / cell_w).max(1);
    let dst_x = anchor_x + (tile_size as i32 - dst_w as i32) / 2;
    let dst_y = anchor_y - dst_h as i32;
    let src_x = col.min(cols - 1) * cell_w;
    let src_y = row.min(3) * cell_h;
    let opacity = opacity.min(255) as u32;
    for r in 0..dst_h {
        let ty = dst_y + r as i32;
        if ty < 0 || ty >= frame.height as i32 { continue; }
        let sy = src_y + r * cell_h / dst_h;
        for c in 0..dst_w {
            let tx = dst_x + c as i32;
            if tx < 0 || tx >= frame.width as i32 { continue; }
            let sx = src_x + c * cell_w / dst_w;
            let src = shadow.pixel(sx, sy);
            let a = src[3] as u32 * opacity / 255;
            if a == 0 { continue; }
            let di = ((ty as usize) * (frame.width as usize) + (tx as usize)) * 4;
            let ia = 255 - a;
            for ch in 0..3 {
                frame.rgba[di + ch] =
                    ((src[ch] as u32 * a + frame.rgba[di + ch] as u32 * ia) / 255) as u8;
            }
        }
    }
}

/// A layer-1/2 chip deferred to the overhead pass.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct OverheadCell {
    pub raw: i32,
    pub dst_x: i32,
    pub dst_y: i32,
}

/// Draws the deferred overhead chips, after entities.
pub fn compose_overhead(frame: &mut Image, tiles: &SceneTileset, cells: &[OverheadCell], tile_size: u32, frame_index: u32) {
    for cell in cells {
        draw_cell(frame, tiles, cell.raw, cell.dst_x, cell.dst_y, tile_size, frame_index);
    }
}

/// Composes ground plus overhead, with no entities. Convenience for tests and for
/// whole-map dumps.
pub fn compose(options: &ComposeOptions) -> Image {
    let (mut frame, overhead) = compose_ground(options);
    compose_overhead(
        &mut frame,
        options.tiles,
        &overhead,
        options.tile_size.max(1),
        options.frame_index,
    );
    frame
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wolfformat::map::{MapEvent, MapFile};
    use crate::wolfformat::tileset::Passability;

    fn solid_image(w: u32, h: u32, rgba: [u8; 4]) -> Image {
        let mut image = Image::new(w, h);
        for chunk in image.rgba.chunks_exact_mut(4) {
            chunk.copy_from_slice(&rgba);
        }
        image
    }

    fn passability(star: bool) -> Passability {
        Passability {
            counter_enabled: false,
            square: false,
            quarter_tile: false,
            star,
            top_left_passable: false,
            top_right_passable: false,
            bottom_left_passable: false,
            bottom_right_passable: false,
            upwards_not_passable: false,
            rightwards_not_passable: false,
            leftwards_not_passable: false,
            downwards_not_passable: false,
            down_arrow: false,
            triangle: false,
            raw: 0,
        }
    }

    /// Tileset with 32 autotile entries (blank slot plus 31 files) then
    /// `base_chips` base entries, matching the palette order.
    fn tileset(base_chips: usize, star_for: Option<usize>) -> TileSetData {
        let mut passability_list = Vec::new();
        for i in 0..32 {
            passability_list.push(passability(star_for == Some(i)));
        }
        for _ in 0..base_chips {
            passability_list.push(passability(false));
        }
        TileSetData {
            v3: true,
            revision: 0xD3,
            tilesets: vec![Tileset {
                title: "test".into(),
                base_tileset_file: "base.png".into(),
                auto_tile_files: vec![String::new(); 31],
                tag_numbers: Vec::new(),
                tile_passability: passability_list,
            }],
        }
    }

    fn empty_map(width: i32, height: i32) -> MapFile {
        MapFile {
            v3: true,
            revision: 0x67,
            title: String::new(),
            tileset_id: 0,
            width,
            height,
            layers: vec![vec![0; (width * height) as usize]; 3],
            events: Vec::<MapEvent>::new(),
        }
    }

    fn scene<'a>(tileset: &'a TileSetData, base: Image, autos: Vec<Option<Image>>) -> SceneTileset<'a> {
        SceneTileset {
            tileset: &tileset.tilesets[0],
            base,
            autotiles: autos,
        }
    }

    #[test]
    fn the_frame_is_filled_with_the_backdrop() {
        let ts = tileset(8, None);
        let base = solid_image(320, 320, [0, 0, 0, 0]);
        let tiles = scene(&ts, base, Vec::new());
        let map = empty_map(2, 2);
        let frame = compose(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 40,
            camera: Camera { x: 0, y: 0, width: 80, height: 80 },
            frame_index: 0,
        });
        assert_eq!((frame.width, frame.height), (80, 80));
        assert_eq!(frame.pixel(0, 0), [0, 0, 0, 0xFF], "outside the map is black");
    }

    #[test]
    fn a_base_chip_is_sampled_at_eight_columns() {
        let ts = tileset(64, None);
        // 8 columns x 8 rows of 4px chips; chip 9 = col 1, row 1.
        let mut base = Image::new(32, 32);
        let (sx, sy) = (4u32, 4u32);
        for y in 0..4u32 {
            for x in 0..4u32 {
                let i = (((sy + y) * 32) + (sx + x)) as usize * 4;
                base.rgba[i] = 250;
                base.rgba[i + 3] = 255;
            }
        }
        let tiles = scene(&ts, base, Vec::new());
        let mut map = empty_map(1, 1);
        map.layers[0][0] = 9;
        let frame = compose(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 4,
            camera: Camera { x: 0, y: 0, width: 4, height: 4 },
            frame_index: 0,
        });
        assert_eq!(frame.pixel(0, 0), [250, 0, 0, 255], "chip 9 must come from col 1 row 1");
    }

    #[test]
    fn autotile_words_map_to_the_blank_first_palette() {
        let ts = tileset(296, Some(0));
        let tiles = scene(&ts, solid_image(8, 8, [0, 0, 0, 0]), Vec::new());
        // Blank autotile (raw 100000) maps to palette entry 0.
        assert!(tiles.passability(100_000).is_some());
        assert_eq!(tiles.passability(100_000).unwrap().star, true);
        // File 0 (raw 200000) maps to entry 1, not the next file's entry.
        assert_eq!(tiles.passability(200_000).unwrap().star, false);
        // A base chip maps past the 32 autotile entries.
        assert_eq!(tiles.passability(5).unwrap().star, false);
    }

    #[test]
    fn star_chips_are_deferred_to_the_overhead_pass() {
        // One base sheet where chip 1 (col 1, row 0) is red and chip 2 is green, so
        // the two passes are distinguishable by colour alone.
        let mut base = Image::new(320, 320);
        let paint = |base: &mut Image, chip: u32, rgba: [u8; 4]| {
            let (cx, cy) = ((chip % 8) * 40, (chip / 8) * 40);
            for y in cy..cy + 40 {
                for x in cx..cx + 40 {
                    let i = ((y * 320) + x) as usize * 4;
                    base.rgba[i..i + 4].copy_from_slice(&rgba);
                }
            }
        };
        paint(&mut base, 1, [255, 0, 0, 255]);
        paint(&mut base, 2, [0, 255, 0, 255]);

        // Layer 0 uses chip 1 (ground); layer 1 uses chip 2, marked star.
        let mut ts = tileset(8, None);
        ts.tilesets[0].tile_passability[32 + 2] = passability(true);
        let tiles = scene(&ts, base, Vec::new());

        let mut map = empty_map(1, 1);
        map.layers[0][0] = 1;
        map.layers[1][0] = 2;

        let (ground, overhead) = compose_ground(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 40,
            camera: Camera { x: 0, y: 0, width: 40, height: 40 },
            frame_index: 0,
        });
        assert_eq!(overhead.len(), 1, "the star chip must be deferred");
        assert_eq!(overhead[0].raw, 2);
        // Ground pass drew only layer 0.
        assert_eq!(ground.pixel(0, 0), [255, 0, 0, 255]);

        let mut frame = ground;
        compose_overhead(&mut frame, &tiles, &overhead, 40, 0);
        assert_eq!(frame.pixel(0, 0), [0, 255, 0, 255], "overhead draws on top");
    }

    #[test]
    fn autotile_quadrants_sample_distinct_regions() {
        // A 4x8 sheet: one frame column, two frame rows of 4px.
        // Frame 0 = pure red, frame 1 = pure blue. Modes "1000" means TL samples
        // frame 1 and the rest frame 0.
        let mut sheet = Image::new(4, 8);
        for y in 0..4u32 {
            for x in 0..4u32 {
                let i = ((y * 4) + x) as usize * 4;
                sheet.rgba[i] = 255;
                sheet.rgba[i + 3] = 255;
            }
        }
        for y in 4..8u32 {
            for x in 0..4u32 {
                let i = ((y * 4) + x) as usize * 4;
                sheet.rgba[i + 2] = 255;
                sheet.rgba[i + 3] = 255;
            }
        }
        let ts = tileset(8, None);
        let tiles = scene(&ts, solid_image(8, 8, [0, 0, 0, 0]), vec![Some(sheet)]);
        let mut map = empty_map(1, 1);
        // ID 1 is reserved blank even when the first image is opaque.
        let mut blank = Image::new(4, 4);
        draw_cell(&mut blank, &tiles, 100_000, 0, 0, 4, 0);
        assert!(blank.rgba.iter().all(|byte| *byte == 0));
        // ID 2 selects image 0, modes 0000 (all frame 0 = red).
        map.layers[0][0] = 200_000;
        let frame = compose(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 4,
            camera: Camera { x: 0, y: 0, width: 4, height: 4 },
            frame_index: 0,
        });
        assert_eq!(frame.pixel(0, 0), [255, 0, 0, 255]);
        assert_eq!(frame.pixel(3, 3), [255, 0, 0, 255]);

        // modes 1000 => TL samples frame 1 (blue), the rest frame 0 (red).
        map.layers[0][0] = 201_000;
        let frame = compose(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 4,
            camera: Camera { x: 0, y: 0, width: 4, height: 4 },
            frame_index: 0,
        });
        assert_eq!(frame.pixel(0, 0), [0, 0, 255, 255], "TL must come from frame 1");
        assert_eq!(frame.pixel(3, 0), [255, 0, 0, 255], "TR must come from frame 0");
    }

    #[test]
    fn a_chara_chip_writes_pixels() {
        // Direct check that the sprite blit is not a no-op: a 3x4 sheet with one
        // opaque cell must paint into the frame.
        let mut sheet = Image::new(192, 384);
        // Make row 0, col 1 opaque red (cell 64x96 at x=64).
        for y in 0..96u32 {
            for x in 64..128u32 {
                let i = ((y * 192) + x) as usize * 4;
                sheet.rgba[i] = 255;
                sheet.rgba[i + 3] = 255;
            }
        }
        let mut frame = Image::new(400, 400);
        draw_chara_chip(&mut frame, &sheet, 100, 200, 40, 0, 1);
        let painted = frame
            .rgba
            .chunks_exact(4)
            .filter(|p| p[0] > 0)
            .count();
        eprintln!("DBG chara painted={painted}");
        assert!(painted > 0, "the chara chip blit wrote nothing");
    }

    #[test]
    fn a_chara_chip_blends_with_the_page_render_mode() {
        let sheet = solid_image(192, 384, [100, 50, 0, 255]);
        let mut frame = solid_image(400, 400, [10, 20, 30, 255]);
        draw_chara_chip_tinted(&mut frame, &sheet, 100, 200, 40, 0, 1, 255, 3, [0; 3], 1);
        assert_eq!(frame.pixel(100, 199), [110, 70, 30, 255], "add blend");
        let mut frame = solid_image(400, 400, [10, 20, 30, 255]);
        draw_chara_chip_tinted(&mut frame, &sheet, 100, 200, 40, 0, 1, 255, 3, [0; 3], 3);
        assert_eq!(frame.pixel(100, 199), [3, 3, 0, 255], "multiply blend");
    }

    #[test]
    fn chip_zero_is_ground_on_layer_zero_and_empty_above() {
        let ts = tileset(64, None);
        // Chip 0 (sheet origin) opaque red; everything else transparent.
        let mut base = Image::new(32, 32);
        for y in 0..4u32 {
            for x in 0..4u32 {
                let i = ((y * 32) + x) as usize * 4;
                base.rgba[i] = 250;
                base.rgba[i + 3] = 255;
            }
        }
        let tiles = scene(&ts, base, Vec::new());
        let mut map = empty_map(1, 1);
        map.layers[0][0] = 0;
        map.layers[1][0] = 0;
        map.layers[2][0] = 0;
        let frame = compose(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 4,
            camera: Camera { x: 0, y: 0, width: 4, height: 4 },
            frame_index: 0,
        });
        assert_eq!(frame.pixel(0, 0), [250, 0, 0, 255], "layer-0 chip 0 must draw");
        assert!(tiles.passability(0).is_some(), "chip 0 has a passability entry");
    }

    #[test]
    fn autotile_animation_frame_wraps_per_sheet() {
        // Single-frame sheet (one tile wide): a large tick-derived frame
        // index must wrap instead of sampling past the sheet and vanishing.
        let sheet = solid_image(4, 20, [0, 200, 0, 255]);
        let ts = tileset(8, None);
        let tiles = scene(&ts, solid_image(8, 8, [0, 0, 0, 0]), vec![Some(sheet)]);
        let mut map = empty_map(1, 1);
        map.layers[0][0] = 204_444;
        for frame_index in [0, 1, 7, 10_000] {
            let frame = compose(&ComposeOptions {
                map: &map,
                tiles: &tiles,
                tile_size: 4,
                camera: Camera { x: 0, y: 0, width: 4, height: 4 },
                frame_index,
            });
            assert_eq!(frame.pixel(0, 0), [0, 200, 0, 255], "frame_index {frame_index}");
            assert_eq!(frame.pixel(3, 3), [0, 200, 0, 255], "frame_index {frame_index}");
        }
    }

    #[test]
    fn a_chara_chip_scales_into_one_tile_wide() {
        // 3x4 sheet, cell 64x96, tile 40: drawn 40 wide, 60 tall, feet on
        // the anchor — not blitted at native 64x96.
        let sheet = solid_image(192, 384, [255, 0, 0, 255]);
        let mut frame = Image::new(400, 400);
        draw_chara_chip(&mut frame, &sheet, 100, 200, 40, 0, 1);
        assert_eq!(frame.pixel(100, 140), [255, 0, 0, 255], "top of scaled sprite");
        assert_eq!(frame.pixel(139, 199), [255, 0, 0, 255], "bottom-right inside");
        assert_eq!(frame.pixel(140, 199), [0, 0, 0, 0], "not native width");
        assert_eq!(frame.pixel(100, 200), [0, 0, 0, 0], "feet sit on the anchor");
        assert_eq!(frame.pixel(100, 139), [0, 0, 0, 0], "not native height");
    }

    #[test]
    fn chara_columns_follow_direction_and_pattern_settings() {
        assert_eq!(chara_columns(4, 3), 3);
        assert_eq!(chara_columns(4, 5), 5);
        assert_eq!(chara_columns(8, 3), 6, "official sample layout");
        assert_eq!(chara_columns(8, 5), 10);
        // 6x4 sheet of 14x20 cells (84x80, the sample's civilian sheet):
        // column 1 is one character, not two sliced together.
        let mut sheet = Image::new(84, 80);
        for y in 0..20 { for x in 14..28 {
            let i = ((y * 84 + x) * 4) as usize;
            sheet.rgba[i..i + 4].copy_from_slice(&[0, 255, 0, 255]);
        }}
        let mut frame = Image::new(64, 64);
        draw_chara_chip_cols(&mut frame, &sheet, 0, 32, 16, 0, 1, 255, 6);
        assert_eq!(frame.pixel(8, 20), [0, 255, 0, 255], "single character cell");
    }

    #[test]
    fn the_camera_clamps_to_the_map() {
        let map = empty_map(10, 10);
        let cam = Camera::follow(&map, 0, 0, 40, 400, 400);
        assert_eq!((cam.x, cam.y), (0, 0));
        let cam = Camera::follow(&map, 9, 9, 40, 400, 400);
        assert_eq!((cam.x, cam.y), (0, 0), "a map exactly the viewport size cannot scroll");
        // A map smaller than the viewport centres instead of hugging
        // the top-left corner.
        let small = empty_map(5, 4);
        let cam = Camera::follow_px(&small, 0, 0, 40, 400, 400);
        assert_eq!((cam.x, cam.y), (-100, -120));
        let map2 = empty_map(40, 40);
        let cam = Camera::follow(&map2, 39, 39, 40, 400, 400);
        assert_eq!(cam.x, 40 * 40 - 400);
        assert_eq!(cam.y, 40 * 40 - 400);
    }

    #[test]
    fn cells_outside_the_camera_are_skipped_without_panicking() {
        let ts = tileset(64, None);
        let base = solid_image(320, 320, [255, 255, 255, 255]);
        let tiles = scene(&ts, base, Vec::new());
        let mut map = empty_map(4, 4);
        for cell in map.layers[0].iter_mut() {
            *cell = 1;
        }
        // Camera far to the right: most cells are off-screen.
        let frame = compose(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 40,
            camera: Camera { x: 60, y: 60, width: 40, height: 40 },
            frame_index: 0,
        });
        assert_eq!((frame.width, frame.height), (40, 40));
        assert_eq!(frame.pixel(0, 0), [255, 255, 255, 255]);
    }

    #[test]
    fn layers_above_two_draw_once_in_the_overhead_pass() {
        // 5 layers: ground chip on 0, plain chip on 1, chips on 2..4.
        // Layers >= 2 must all be deferred (not dropped, not double-drawn).
        let mut base = Image::new(320, 320);
        let paint = |base: &mut Image, chip: u32, rgba: [u8; 4]| {
            let (cx, cy) = ((chip % 8) * 40, (chip / 8) * 40);
            for y in cy..cy + 40 {
                for x in cx..cx + 40 {
                    let i = ((y * 320) + x) as usize * 4;
                    base.rgba[i..i + 4].copy_from_slice(&rgba);
                }
            }
        };
        paint(&mut base, 1, [255, 0, 0, 255]);
        paint(&mut base, 2, [0, 255, 0, 255]);
        paint(&mut base, 3, [0, 0, 255, 255]);
        let ts = tileset(8, None);
        let tiles = scene(&ts, base, Vec::new());
        let mut map = empty_map(1, 1);
        map.layers = vec![vec![1], vec![1], vec![2], vec![2], vec![3]];
        let (ground, overhead) = compose_ground(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 40,
            camera: Camera { x: 0, y: 0, width: 40, height: 40 },
            frame_index: 0,
        });
        assert_eq!(overhead.len(), 3, "layers 2, 3 and 4 defer exactly once each");
        assert_eq!(ground.pixel(0, 0), [255, 0, 0, 255]);
        let mut frame = ground;
        compose_overhead(&mut frame, &tiles, &overhead, 40, 0);
        assert_eq!(frame.pixel(0, 0), [0, 0, 255, 255], "top layer wins");
    }

    #[test]
    fn triangle_chips_are_deferred_like_star() {
        let mut ts = tileset(8, None);
        let mut tri = passability(false);
        tri.triangle = true;
        ts.tilesets[0].tile_passability[32 + 2] = tri;
        let tiles = scene(&ts, solid_image(320, 320, [9, 9, 9, 255]), Vec::new());
        let mut map = empty_map(1, 1);
        map.layers[1][0] = 2;
        let (_, overhead) = compose_ground(&ComposeOptions {
            map: &map,
            tiles: &tiles,
            tile_size: 40,
            camera: Camera { x: 0, y: 0, width: 40, height: 40 },
            frame_index: 0,
        });
        assert_eq!(overhead.len(), 1);
    }

    #[test]
    fn v2_tileset_autotile_palette_uses_fifteen_files_plus_blank() {
        // v2: 15 autotile files, 16 palette entries before the base chips.
        let mut passability_list: Vec<Passability> = Vec::new();
        for i in 0..16 {
            passability_list.push(passability(i == 0));
        }
        passability_list.extend((0..8).map(|_| passability(false)));
        let ts = TileSetData {
            v3: false,
            revision: 209,
            tilesets: vec![Tileset {
                title: "v2".into(),
                base_tileset_file: "base.png".into(),
                auto_tile_files: vec![String::new(); 15],
                tag_numbers: Vec::new(),
                tile_passability: passability_list,
            }],
        };
        let tiles = scene(&ts, solid_image(8, 8, [0, 0, 0, 0]), Vec::new());
        assert_eq!(tiles.passability(100_000).unwrap().star, true);
        assert_eq!(tiles.passability(200_000).unwrap().star, false);
    }
}
