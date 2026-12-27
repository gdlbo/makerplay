//! MakerPlay snapshot for the Rust loop: the session state a numbered
//! save slot or a named save file restores. Written under the host save
//! root, never into the game folder, so a shipped official save stays
//! untouched and remains the fallback when no snapshot exists.

use std::collections::HashMap;
use std::path::{Path, PathBuf};

use crate::interpreter::database::EntryState;
use crate::picture::PictureSpec;
use crate::picture_effect::PictureFilter;

const MAGIC: &[u8; 4] = b"MWS1";

#[derive(Debug, Clone, Default, PartialEq)]
pub struct Snapshot {
    pub map_name: String,
    pub hero_tile: (i32, i32),
    pub hero_pixel: (i32, i32),
    pub hero_facing_row: i32,
    pub random_state: i32,
    pub variables: HashMap<i32, i32>,
    pub strings: HashMap<i32, String>,
    pub banned_keys: Vec<i32>,
    pub movement_banned_keys: Vec<i32>,
    pub hero_graphic: Option<String>,
    pub party_hero_visible: bool,
    pub pictures: Vec<PictureSpec>,
    pub event_positions: HashMap<i32, (i32, i32)>,
    pub event_opacities: HashMap<i32, u8>,
    pub event_directions: HashMap<i32, i32>,
    pub chip_settings: HashMap<i32, i32>,
    pub chipset_override: Option<i32>,
    pub overwritten_cells: HashMap<(i32, i32, i32), i32>,
    pub database_rows: Vec<(usize, Vec<Vec<EntryState>>)>,
    pub xy_cells: Vec<(i32, i32, i32, i32)>,
    pub tone: (i32, i32, i32),
    pub event_self_numbers: Vec<((String, i32), HashMap<i32, i32>)>,
    pub event_self_strings: Vec<((String, i32), HashMap<i32, String>)>,
    /// Common-event self banks by common-event id.
    pub common_self: Vec<(i32, HashMap<i32, i32>, HashMap<i32, String>)>,
    /// Party graphics and following state; `None` in older snapshots,
    /// which keep whatever party the session already has.
    pub party: Option<PartyState>,
    /// Conversion filter stacks by picture slot. The official save
    /// format carries no filters, so they live only here; empty in
    /// older snapshots. Picture z-order rides on `PictureSpec`.
    pub picture_filters: Vec<(i32, Vec<PictureFilter>)>,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct PartyState {
    pub members: Vec<Option<String>>,
    pub transparent: bool,
    pub following: bool,
    pub synchro: bool,
    /// Members stashed by the save-members special; `None` = no stash.
    pub saved_members: Option<Vec<Option<String>>>,
    pub saved_transparent: bool,
    pub saved_following: bool,
}

pub fn slot_path(root: &Path, slot: i32) -> PathBuf {
    root.join(format!("slot-{slot}.mws"))
}

pub fn write_slot(root: &Path, slot: i32, snapshot: &Snapshot) -> Result<(), String> {
    write_atomic(&slot_path(root, slot), &encode(snapshot))
}

pub fn read_slot(root: &Path, slot: i32) -> Result<Option<Snapshot>, String> {
    read_path(&slot_path(root, slot))
}

/// Named save file (`Save/AUTO1.sav`): the snapshot lives under the save
/// root at the same relative path, so file-exists probes find it.
pub fn named_path(root: &Path, name: &str) -> Option<PathBuf> {
    let normalized = crate::named_numbers::normalize_name(name).ok()?;
    let rel = normalized.strip_prefix("Save/").unwrap_or(&normalized);
    Some(root.join(rel))
}

pub fn write_named(root: &Path, name: &str, snapshot: &Snapshot) -> Result<(), String> {
    let path = named_path(root, name).ok_or("invalid named save path")?;
    write_atomic(&path, &encode(snapshot))
}

pub fn read_named(root: &Path, name: &str) -> Result<Option<Snapshot>, String> {
    match named_path(root, name) {
        Some(path) => read_path(&path),
        None => Ok(None),
    }
}

fn read_path(path: &Path) -> Result<Option<Snapshot>, String> {
    match std::fs::read(path) {
        Ok(bytes) => Ok(Some(decode(&bytes)?)),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(format!("{}: {error}", path.display())),
    }
}

fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), String> {
    use std::io::Write;
    let parent = path.parent().ok_or("missing save parent")?;
    std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    let temporary = path.with_extension("pending");
    let mut file = std::fs::File::create(&temporary).map_err(|e| e.to_string())?;
    file.write_all(bytes)
        .and_then(|_| file.sync_all())
        .map_err(|e| e.to_string())?;
    drop(file);
    std::fs::rename(&temporary, path).map_err(|e| e.to_string())
}

struct Writer {
    out: Vec<u8>,
}

impl Writer {
    fn i32(&mut self, value: i32) {
        self.out.extend_from_slice(&value.to_le_bytes());
    }
    fn count(&mut self, value: usize) {
        self.i32(value as i32);
    }
    fn text(&mut self, value: &str) {
        self.count(value.len());
        self.out.extend_from_slice(value.as_bytes());
    }
    fn flag(&mut self, value: bool) {
        self.out.push(u8::from(value));
    }
}

struct Reader<'a> {
    bytes: &'a [u8],
    offset: usize,
}

impl Reader<'_> {
    fn i32(&mut self) -> Result<i32, String> {
        let end = self.offset + 4;
        let slice = self
            .bytes
            .get(self.offset..end)
            .ok_or("snapshot ended early")?;
        self.offset = end;
        Ok(i32::from_le_bytes(slice.try_into().unwrap()))
    }
    fn count(&mut self) -> Result<usize, String> {
        let value = self.i32()?;
        if !(0..=10_000_000).contains(&value) {
            return Err(format!("snapshot count is {value}"));
        }
        Ok(value as usize)
    }
    fn text(&mut self) -> Result<String, String> {
        let length = self.count()?;
        let end = self.offset + length;
        let slice = self
            .bytes
            .get(self.offset..end)
            .ok_or("snapshot text overruns the file")?;
        self.offset = end;
        Ok(String::from_utf8_lossy(slice).into_owned())
    }
    fn flag(&mut self) -> Result<bool, String> {
        let value = *self.bytes.get(self.offset).ok_or("snapshot ended early")?;
        self.offset += 1;
        Ok(value != 0)
    }
}

fn encode(snapshot: &Snapshot) -> Vec<u8> {
    let mut w = Writer {
        out: MAGIC.to_vec(),
    };
    w.text(&snapshot.map_name);
    w.i32(snapshot.hero_tile.0);
    w.i32(snapshot.hero_tile.1);
    w.i32(snapshot.hero_pixel.0);
    w.i32(snapshot.hero_pixel.1);
    w.i32(snapshot.hero_facing_row);
    w.i32(snapshot.random_state);
    let mut variables: Vec<_> = snapshot.variables.iter().collect();
    variables.sort();
    w.count(variables.len());
    for (key, value) in variables {
        w.i32(*key);
        w.i32(*value);
    }
    let mut strings: Vec<_> = snapshot.strings.iter().collect();
    strings.sort();
    w.count(strings.len());
    for (key, value) in strings {
        w.i32(*key);
        w.text(value);
    }
    w.count(snapshot.banned_keys.len());
    for key in &snapshot.banned_keys {
        w.i32(*key);
    }
    w.count(snapshot.movement_banned_keys.len());
    for key in &snapshot.movement_banned_keys {
        w.i32(*key);
    }
    match &snapshot.hero_graphic {
        Some(graphic) => {
            w.flag(true);
            w.text(graphic);
        }
        None => w.flag(false),
    }
    w.flag(snapshot.party_hero_visible);
    w.count(snapshot.pictures.len());
    for picture in &snapshot.pictures {
        w.i32(picture.slot);
        w.text(&picture.name);
        w.i32(picture.x);
        w.i32(picture.y);
        w.i32(picture.option);
        w.i32(picture.opacity);
        w.i32(picture.zoom_x);
        w.i32(picture.zoom_y);
        w.i32(picture.angle_tenths);
        w.i32(picture.columns);
        w.i32(picture.rows);
        w.i32(picture.pattern);
        w.i32(picture.colour.0);
        w.i32(picture.colour.1);
        w.i32(picture.colour.2);
        w.i32(picture.display_type);
    }
    let mut positions: Vec<_> = snapshot.event_positions.iter().collect();
    positions.sort();
    w.count(positions.len());
    for (id, (x, y)) in positions {
        w.i32(*id);
        w.i32(*x);
        w.i32(*y);
    }
    let mut opacities: Vec<_> = snapshot.event_opacities.iter().collect();
    opacities.sort();
    w.count(opacities.len());
    for (id, value) in opacities {
        w.i32(*id);
        w.i32(i32::from(*value));
    }
    let mut directions: Vec<_> = snapshot.event_directions.iter().collect();
    directions.sort();
    w.count(directions.len());
    for (id, value) in directions {
        w.i32(*id);
        w.i32(*value);
    }
    let mut settings: Vec<_> = snapshot.chip_settings.iter().collect();
    settings.sort();
    w.count(settings.len());
    for (chip, value) in settings {
        w.i32(*chip);
        w.i32(*value);
    }
    w.i32(snapshot.chipset_override.unwrap_or(-1));
    let mut cells: Vec<_> = snapshot.overwritten_cells.iter().collect();
    cells.sort();
    w.count(cells.len());
    for ((layer, x, y), chip) in cells {
        w.i32(*layer);
        w.i32(*x);
        w.i32(*y);
        w.i32(*chip);
    }
    w.count(snapshot.database_rows.len());
    for (kind, types) in &snapshot.database_rows {
        w.count(*kind);
        w.count(types.len());
        for entries in types {
            w.count(entries.len());
            for entry in entries {
                w.count(entry.numbers.len());
                for number in &entry.numbers {
                    w.i32(*number);
                }
                w.count(entry.strings.len());
                for text in &entry.strings {
                    w.text(text);
                }
            }
        }
    }
    w.count(snapshot.xy_cells.len());
    for (array, x, y, value) in &snapshot.xy_cells {
        w.i32(*array);
        w.i32(*x);
        w.i32(*y);
        w.i32(*value);
    }
    w.i32(snapshot.tone.0);
    w.i32(snapshot.tone.1);
    w.i32(snapshot.tone.2);
    w.count(snapshot.event_self_numbers.len());
    for ((map, id), bank) in &snapshot.event_self_numbers {
        w.text(map);
        w.i32(*id);
        let mut entries: Vec<_> = bank.iter().collect();
        entries.sort();
        w.count(entries.len());
        for (key, value) in entries {
            w.i32(*key);
            w.i32(*value);
        }
    }
    w.count(snapshot.event_self_strings.len());
    for ((map, id), bank) in &snapshot.event_self_strings {
        w.text(map);
        w.i32(*id);
        let mut entries: Vec<_> = bank.iter().collect();
        entries.sort();
        w.count(entries.len());
        for (key, value) in entries {
            w.i32(*key);
            w.text(value);
        }
    }
    let windows: Vec<(usize, (i32, i32))> = snapshot
        .pictures
        .iter()
        .enumerate()
        .filter_map(|(index, picture)| picture.window_size.map(|size| (index, size)))
        .collect();
    w.count(windows.len());
    for (index, (width, height)) in windows {
        w.count(index);
        w.i32(width);
        w.i32(height);
    }
    // Trailing sections, absent in older snapshots: common-event self
    // banks, then the party state.
    let mut common_self: Vec<_> = snapshot.common_self.iter().collect();
    common_self.sort_by_key(|(id, _, _)| *id);
    w.count(common_self.len());
    for (id, numbers, strings) in common_self {
        w.i32(*id);
        let mut entries: Vec<_> = numbers.iter().collect();
        entries.sort();
        w.count(entries.len());
        for (key, value) in entries {
            w.i32(*key);
            w.i32(*value);
        }
        let mut entries: Vec<_> = strings.iter().collect();
        entries.sort();
        w.count(entries.len());
        for (key, value) in entries {
            w.i32(*key);
            w.text(value);
        }
    }
    match &snapshot.party {
        Some(party) => {
            w.flag(true);
            let members = |w: &mut Writer, members: &[Option<String>]| {
                w.count(members.len());
                for member in members {
                    match member {
                        Some(graphic) => {
                            w.flag(true);
                            w.text(graphic);
                        }
                        None => w.flag(false),
                    }
                }
            };
            members(&mut w, &party.members);
            w.flag(party.transparent);
            w.flag(party.following);
            w.flag(party.synchro);
            match &party.saved_members {
                Some(saved) => {
                    w.flag(true);
                    members(&mut w, saved);
                }
                None => w.flag(false),
            }
            w.flag(party.saved_transparent);
            w.flag(party.saved_following);
        }
        None => w.flag(false),
    }
    // Trailing section, absent in older snapshots: conversion filter
    // stacks by slot, then nonzero picture z-orders by slot. Each
    // filter is its effect type plus its parameters (21: three, 22/23:
    // one, 24: none, 26: four).
    let mut filter_stacks: Vec<_> = snapshot
        .picture_filters
        .iter()
        .filter(|(_, stack)| !stack.is_empty())
        .collect();
    filter_stacks.sort_by_key(|(slot, _)| *slot);
    w.count(filter_stacks.len());
    for (slot, stack) in filter_stacks {
        w.i32(*slot);
        w.count(stack.len());
        for filter in stack {
            match filter {
                PictureFilter::Hsv(hue, saturation, brightness) => {
                    w.i32(21);
                    w.i32(*hue);
                    w.i32(*saturation);
                    w.i32(*brightness);
                }
                PictureFilter::Monotone(hue) => {
                    w.i32(22);
                    w.i32(*hue);
                }
                PictureFilter::Blur(radius) => {
                    w.i32(23);
                    w.i32(*radius);
                }
                PictureFilter::Invert => w.i32(24),
                PictureFilter::Level(before_min, before_max, after_min, after_max) => {
                    w.i32(26);
                    w.i32(*before_min);
                    w.i32(*before_max);
                    w.i32(*after_min);
                    w.i32(*after_max);
                }
            }
        }
    }
    let mut z_orders: Vec<(i32, i32)> = snapshot
        .pictures
        .iter()
        .filter(|picture| picture.z_order != 0)
        .map(|picture| (picture.slot, picture.z_order))
        .collect();
    z_orders.sort();
    w.count(z_orders.len());
    for (slot, z_order) in z_orders {
        w.i32(slot);
        w.i32(z_order);
    }
    // Trailing section, absent in older snapshots: opcode-290
    // correction deltas by slot, only for pictures carrying any. The
    // picture records above hold the show/move base values.
    let mut corrections: Vec<_> = snapshot
        .pictures
        .iter()
        .filter(|picture| picture.has_corrections())
        .collect();
    corrections.sort_by_key(|picture| picture.slot);
    w.count(corrections.len());
    for picture in corrections {
        w.i32(picture.slot);
        w.i32(picture.correction_colour.0);
        w.i32(picture.correction_colour.1);
        w.i32(picture.correction_colour.2);
        w.i32(picture.correction_dx);
        w.i32(picture.correction_dy);
        w.i32(picture.correction_zoom_x);
        w.i32(picture.correction_zoom_y);
        w.i32(picture.correction_angle_tenths);
        w.i32(picture.correction_opacity);
    }
    w.out
}

fn decode(bytes: &[u8]) -> Result<Snapshot, String> {
    if bytes.len() < 4 || &bytes[..4] != MAGIC {
        return Err("not a MakerPlay snapshot".into());
    }
    let mut r = Reader { bytes, offset: 4 };
    let mut snapshot = Snapshot {
        map_name: r.text()?,
        hero_tile: (r.i32()?, r.i32()?),
        hero_pixel: (r.i32()?, r.i32()?),
        hero_facing_row: r.i32()?,
        random_state: r.i32()?,
        ..Snapshot::default()
    };
    for _ in 0..r.count()? {
        let key = r.i32()?;
        let value = r.i32()?;
        snapshot.variables.insert(key, value);
    }
    for _ in 0..r.count()? {
        let key = r.i32()?;
        let value = r.text()?;
        snapshot.strings.insert(key, value);
    }
    for _ in 0..r.count()? {
        snapshot.banned_keys.push(r.i32()?);
    }
    for _ in 0..r.count()? {
        snapshot.movement_banned_keys.push(r.i32()?);
    }
    snapshot.hero_graphic = if r.flag()? { Some(r.text()?) } else { None };
    snapshot.party_hero_visible = r.flag()?;
    for _ in 0..r.count()? {
        snapshot.pictures.push(PictureSpec {
            slot: r.i32()?,
            name: r.text()?,
            x: r.i32()?,
            y: r.i32()?,
            option: r.i32()?,
            opacity: r.i32()?,
            zoom_x: r.i32()?,
            zoom_y: r.i32()?,
            angle_tenths: r.i32()?,
            columns: r.i32()?,
            rows: r.i32()?,
            pattern: r.i32()?,
            colour: (r.i32()?, r.i32()?, r.i32()?),
            display_type: r.i32()?,
            window_size: None,
            // Picture pixel shift is a per-frame effect scripts re-issue;
            // it is not part of the snapshot format.
            shift_x: 0,
            shift_y: 0,
            // Restored from the trailing section below when present.
            z_order: 0,
            duration: 0,
            delay: 0,
            keep_opacity: false,
            keep_zoom: false,
            keep_angle: false,
            // Restored from the trailing section below when present.
            correction_colour: (0, 0, 0),
            correction_dx: 0,
            correction_dy: 0,
            correction_zoom_x: 0,
            correction_zoom_y: 0,
            correction_angle_tenths: 0,
            correction_opacity: 0,
        });
    }
    for _ in 0..r.count()? {
        let id = r.i32()?;
        let position = (r.i32()?, r.i32()?);
        snapshot.event_positions.insert(id, position);
    }
    for _ in 0..r.count()? {
        let id = r.i32()?;
        let value = r.i32()?;
        snapshot
            .event_opacities
            .insert(id, value.clamp(0, 255) as u8);
    }
    for _ in 0..r.count()? {
        let id = r.i32()?;
        let value = r.i32()?;
        snapshot.event_directions.insert(id, value);
    }
    for _ in 0..r.count()? {
        let chip = r.i32()?;
        let value = r.i32()?;
        snapshot.chip_settings.insert(chip, value);
    }
    let chipset = r.i32()?;
    snapshot.chipset_override = (chipset >= 0).then_some(chipset);
    for _ in 0..r.count()? {
        let cell = (r.i32()?, r.i32()?, r.i32()?);
        let chip = r.i32()?;
        snapshot.overwritten_cells.insert(cell, chip);
    }
    for _ in 0..r.count()? {
        let kind = r.count()?;
        let mut types = Vec::new();
        for _ in 0..r.count()? {
            let mut entries = Vec::new();
            for _ in 0..r.count()? {
                let mut numbers = Vec::new();
                for _ in 0..r.count()? {
                    numbers.push(r.i32()?);
                }
                let mut strings = Vec::new();
                for _ in 0..r.count()? {
                    strings.push(r.text()?);
                }
                entries.push(EntryState { numbers, strings });
            }
            types.push(entries);
        }
        snapshot.database_rows.push((kind, types));
    }
    for _ in 0..r.count()? {
        snapshot
            .xy_cells
            .push((r.i32()?, r.i32()?, r.i32()?, r.i32()?));
    }
    snapshot.tone = (r.i32()?, r.i32()?, r.i32()?);
    for _ in 0..r.count()? {
        let key = (r.text()?, r.i32()?);
        let mut bank = HashMap::new();
        for _ in 0..r.count()? {
            let entry_key = r.i32()?;
            let value = r.i32()?;
            bank.insert(entry_key, value);
        }
        snapshot.event_self_numbers.push((key, bank));
    }
    for _ in 0..r.count()? {
        let key = (r.text()?, r.i32()?);
        let mut bank = HashMap::new();
        for _ in 0..r.count()? {
            let entry_key = r.i32()?;
            let value = r.text()?;
            bank.insert(entry_key, value);
        }
        snapshot.event_self_strings.push((key, bank));
    }
    // Trailing section (absent in older snapshots): easy-window boxes,
    // parallel to `pictures`. Without it a restored message frame
    // collapses to its tile's native size.
    if r.offset < r.bytes.len() {
        for _ in 0..r.count()? {
            let index = r.count()?;
            let (w, h) = (r.i32()?, r.i32()?);
            if w > 0 && h > 0 {
                if let Some(picture) = snapshot.pictures.get_mut(index) {
                    picture.window_size = Some((w, h));
                    picture.display_type = 4;
                }
            }
        }
    }
    if r.offset < r.bytes.len() {
        for _ in 0..r.count()? {
            let id = r.i32()?;
            let mut numbers = HashMap::new();
            for _ in 0..r.count()? {
                let key = r.i32()?;
                let value = r.i32()?;
                numbers.insert(key, value);
            }
            let mut strings = HashMap::new();
            for _ in 0..r.count()? {
                let key = r.i32()?;
                let value = r.text()?;
                strings.insert(key, value);
            }
            snapshot.common_self.push((id, numbers, strings));
        }
    }
    if r.offset < r.bytes.len() && r.flag()? {
        let members = |r: &mut Reader| -> Result<Vec<Option<String>>, String> {
            let mut members = Vec::new();
            for _ in 0..r.count()? {
                members.push(if r.flag()? { Some(r.text()?) } else { None });
            }
            Ok(members)
        };
        let mut party = PartyState {
            members: members(&mut r)?,
            transparent: r.flag()?,
            following: r.flag()?,
            synchro: r.flag()?,
            ..PartyState::default()
        };
        if r.flag()? {
            party.saved_members = Some(members(&mut r)?);
        }
        party.saved_transparent = r.flag()?;
        party.saved_following = r.flag()?;
        snapshot.party = Some(party);
    }
    // Trailing section (absent in older snapshots): conversion filter
    // stacks and nonzero z-orders, both by picture slot.
    if r.offset < r.bytes.len() {
        for _ in 0..r.count()? {
            let slot = r.i32()?;
            let mut stack = Vec::new();
            for _ in 0..r.count()? {
                stack.push(match r.i32()? {
                    21 => PictureFilter::Hsv(r.i32()?, r.i32()?, r.i32()?),
                    22 => PictureFilter::Monotone(r.i32()?),
                    23 => PictureFilter::Blur(r.i32()?),
                    24 => PictureFilter::Invert,
                    26 => PictureFilter::level(r.i32()?, r.i32()?, r.i32()?, r.i32()?),
                    kind => return Err(format!("snapshot picture filter type is {kind}")),
                });
            }
            if !stack.is_empty() {
                snapshot.picture_filters.push((slot, stack));
            }
        }
        for _ in 0..r.count()? {
            let (slot, z_order) = (r.i32()?, r.i32()?);
            if let Some(picture) = snapshot
                .pictures
                .iter_mut()
                .find(|picture| picture.slot == slot)
            {
                picture.z_order = z_order;
            }
        }
    }
    // Trailing section (absent in older snapshots): 290 correction
    // deltas by slot.
    if r.offset < r.bytes.len() {
        for _ in 0..r.count()? {
            let slot = r.i32()?;
            let correction = (
                (r.i32()?, r.i32()?, r.i32()?),
                r.i32()?,
                r.i32()?,
                r.i32()?,
                r.i32()?,
                r.i32()?,
                r.i32()?,
            );
            if let Some(picture) = snapshot
                .pictures
                .iter_mut()
                .find(|picture| picture.slot == slot)
            {
                picture.correction_colour = correction.0;
                picture.correction_dx = correction.1;
                picture.correction_dy = correction.2;
                picture.correction_zoom_x = correction.3;
                picture.correction_zoom_y = correction.4;
                picture.correction_angle_tenths = correction.5;
                picture.correction_opacity = correction.6;
            }
        }
    }
    Ok(snapshot)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_round_trips_through_a_slot_file() {
        let root = std::env::temp_dir().join(format!("wolf-snapshot-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let snapshot = Snapshot {
            map_name: "town".into(),
            hero_tile: (3, 4),
            hero_pixel: (48, 64),
            hero_facing_row: 3,
            random_state: 42,
            variables: HashMap::from([(4, 99), (-1, 7)]),
            strings: HashMap::from([(1, "主人公".into())]),
            banned_keys: vec![10],
            movement_banned_keys: vec![2, 8],
            hero_graphic: Some("Data/CharaChip/hero.png".into()),
            party_hero_visible: false,
            pictures: vec![{
                let mut frame = PictureSpec::new(
                    19500,
                    "Data/Picture/window.png".into(),
                    640,
                    600,
                    4096,
                );
                frame.display_type = 4;
                frame.window_size = Some((1010, 210));
                frame
            }, {
                let mut picture = PictureSpec::new(
                    90,
                    "Data/Picture/window.png".into(),
                    100,
                    50,
                    0,
                );
                picture.display_type = 4;
                picture.window_size = Some((640, 200));
                picture
            }, {
                let mut picture = PictureSpec::new(
                    10,
                    "Data/Picture/sample.png".into(),
                    32,
                    48,
                    0,
                );
                picture.z_order = -2;
                picture.correction_colour = (10, -20, 0);
                picture.correction_dx = 3;
                picture.correction_zoom_x = 50;
                picture.correction_angle_tenths = 450;
                picture.correction_opacity = -55;
                picture
            }],
            event_positions: HashMap::from([(5, (96, 128))]),
            event_opacities: HashMap::from([(5, 128)]),
            event_directions: HashMap::from([(5, 4)]),
            chip_settings: HashMap::from([(10, 1)]),
            chipset_override: Some(2),
            overwritten_cells: HashMap::from([((0, 1, 2), 33)]),
            database_rows: vec![(
                0,
                vec![vec![EntryState {
                    numbers: vec![99],
                    strings: vec!["cell".into()],
                }]],
            )],
            xy_cells: vec![(0, 1, 2, 7)],
            tone: (80, 90, 100),
            event_self_numbers: vec![(("town".into(), 5), HashMap::from([(1, 2)]))],
            event_self_strings: vec![(("town".into(), 5), HashMap::from([(1, "self".into())]))],
            common_self: vec![(
                7,
                HashMap::from([(-1_000_003, 9)]),
                HashMap::from([(-1_000_005, "name".into())]),
            )],
            party: Some(PartyState {
                members: vec![Some("leader.png".into()), None, Some("ally.png".into())],
                transparent: false,
                following: false,
                synchro: true,
                saved_members: Some(vec![Some("stashed.png".into())]),
                saved_transparent: true,
                saved_following: false,
            }),
            picture_filters: vec![(
                10,
                vec![
                    PictureFilter::Hsv(120, 0, 0),
                    PictureFilter::Monotone(65),
                    PictureFilter::Blur(2),
                    PictureFilter::Invert,
                    PictureFilter::Level(100, 155, 0, 255),
                ],
            )],
        };
        assert_eq!(read_slot(&root, 1).unwrap(), None);
        write_slot(&root, 1, &snapshot).unwrap();
        assert_eq!(read_slot(&root, 1).unwrap(), Some(snapshot.clone()));
        write_named(&root, "Save/AUTO1.sav", &snapshot).unwrap();
        assert_eq!(read_named(&root, "AUTO1.sav").unwrap(), Some(snapshot));
        std::fs::remove_dir_all(root).unwrap();
    }
}
