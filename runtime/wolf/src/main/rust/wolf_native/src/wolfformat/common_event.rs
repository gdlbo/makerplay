//! `CommonEvent.dat`.
//!
//! Port of `core/wolfformat/CommonEventDat.kt`.
//!
//! Two framings exist. v3.5 files mark themselves with revision `0xCC` or `0x93`
//! at offset 10 and then LZ4-pack everything after the 11-byte header; older
//! files store the events inline. Every record starts with an `0x8E` header
//! byte; the revisions differ after the command list (v3.5 stores editor
//! name/memo strings, older files a five-byte block and a memo) and in the
//! metadata tail (older files close with a five-byte skip and a mandatory
//! return-value block). Both revisions retain a one-byte condition word, two
//! i32 operands and two argument-count bytes. Both are handled below.
//!
//! Note the tag is `'F' 'C' 0x00`, not the `'F' 'M'` used by the database
//! family, so this file cannot use `WolfContainer::read_standard_dat_header`.

use super::bounded::{BoundedReader, FormatError, Result};
use super::container::WolfContainer;
use super::event_command::EventCommand;
use super::lz4;

const EVENT_HEADER: u8 = 0x8E;
const SEPARATOR_ARGS: u8 = 0x8F;
const SEPARATOR_COLOR: u8 = 0x90;
const SEPARATOR_CSELF: u8 = 0x91;
const SEPARATOR_RETURN: u8 = 0x92;
/// Revision bytes that mark a v3.5 (LZ4-packed) file.
const REVISION_V35_A: u8 = 0xCC;
const REVISION_V35_B: u8 = 0x93;
/// cself variable name slots stored per event.
const CSELF_SLOTS: usize = 100;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CommonEvent {
    pub id: i32,
    /// 0 call-only, 1 auto start, 2 parallel, 3 parallel always.
    pub run_condition: i32,
    /// Packed one-byte run mode/operator.
    pub condition_raw: i32,
    pub condition_variable: Option<i32>,
    pub condition_value: Option<i32>,
    /// Reserved for unsupported condition encodings; empty for decoded revisions.
    pub condition_block: Vec<u8>,
    pub title: String,
    pub commands: Vec<EventCommand>,
    pub number_arg_count: i32,
    pub string_arg_count: i32,
    pub numeric_arg_defaults: Vec<i32>,
    /// CSelf slot returned to the caller, or -1 when the event returns nothing.
    pub return_self_index: i32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CommonEventDat {
    pub v3: bool,
    pub events: Vec<CommonEvent>,
}

impl CommonEvent {
    /// Mode 0 is call-only; mode 3 is always parallel. Modes 1/2 require
    /// the comparison stored in the definition, not a generic >= shortcut.
    pub fn automatically_active(&self, read: &mut impl FnMut(i32) -> i32) -> std::result::Result<bool, String> {
        match self.run_condition {
            0 => Ok(false),
            1 | 2 => self.condition_met(read),
            3 => Ok(true),
            mode => Err(format!("common event {}: unsupported run mode {mode}", self.id)),
        }
    }

    /// GamePro.exe sub_A09CE0: common-event CSelf condition references use
    /// the owning common event's 100-slot bank before variable resolution.
    pub fn condition_met(&self, read: &mut impl FnMut(i32) -> i32) -> std::result::Result<bool, String> {
        let raw = self.condition_variable.ok_or_else(|| format!("common event {}: undecoded condition block", self.id))?;
        let expected = self.condition_value.ok_or_else(|| format!("common event {}: missing condition value", self.id))?;
        let reference = if (1_600_000..=1_699_999).contains(&raw) {
            15_000_000i32.wrapping_add(self.id.wrapping_mul(100)).wrapping_add(raw % 100)
        } else { raw };
        let actual = read(reference);
        match (self.condition_raw >> 4) & 0xF {
            0 => Ok(actual > expected),
            1 => Ok(actual >= expected),
            2 => Ok(actual == expected),
            3 => Ok(actual <= expected),
            4 => Ok(actual < expected),
            5 => Ok(actual != expected),
            6 => Ok(actual & expected == expected),
            operator => Err(format!("common event {}: unsupported condition operator {operator}", self.id)),
        }
    }
}

impl CommonEventDat {
    pub fn parse(data: &[u8]) -> Result<Self> {
        let candidates = super::pro_protection::unprotect_candidates(
            data,
            super::pro_protection::ProFileKind::CommonEvent,
        )?;
        let mut last_error = None;
        for candidate in &candidates {
            match Self::parse_plain(&candidate.data) {
                Ok(parsed) => return Ok(parsed),
                Err(error) => last_error = Some(error),
            }
        }
        Err(last_error.unwrap_or_else(|| {
            super::bounded::FormatError("no unprotected candidate".into())
        }))
    }

    fn parse_plain(data: &[u8]) -> Result<Self> {
        let data = WolfContainer::strip_notice_prefix(data);
        let mut header = BoundedReader::new(data);
        let v3 = WolfContainer::read_core(&mut header)?;
        let tag = header.bytes(3, "common event tag")?;
        if tag != [b'F', b'C', 0x00] {
            return Err(FormatError("not a CommonEvent.dat file".into()));
        }
        let revision = header.u8()?;
        let v35 = revision == REVISION_V35_A || revision == REVISION_V35_B;

        if v35 {
            let decompressed_size = header.u32()? as usize;
            let compressed_size = header.u32()? as usize;
            if compressed_size > header.remaining() {
                return Err(FormatError(
                    "invalid v3.5 common event compression header".into(),
                ));
            }
            let compressed = header.bytes(compressed_size, "v3.5 common event payload")?;
            let body = lz4::decompress(compressed, decompressed_size)?;
            let mut payload = BoundedReader::new(&body);
            let count = payload.count("common event")?;
            let mut events = Vec::with_capacity(count);
            for _ in 0..count {
                events.push(read_event_v35(&mut payload, v3)?);
            }
            let footer = payload.u8()?;
            if footer < 0x89 {
                return Err(FormatError(format!(
                    "invalid v3.5 common event footer 0x{footer:02x}"
                )));
            }
            Ok(Self { v3, events })
        } else {
            let count = header.count("common event")?;
            let mut events = Vec::with_capacity(count);
            for _ in 0..count {
                events.push(read_event(&mut header, v3)?);
            }
            WolfContainer::read_footer(&mut header, &[0x8F, 0x90, 0x91, 0x92])?;
            Ok(Self { v3, events })
        }
    }
}

/// v3.5 record: header byte, id, packed condition, then commands and metadata.
fn read_event_v35(r: &mut BoundedReader<'_>, v3: bool) -> Result<CommonEvent> {
    if r.u8()? != EVENT_HEADER {
        return Err(FormatError("common event missing header byte".into()));
    }
    let id = r.i32()?;
    let condition_raw = r.u8()? as i32;
    if !(0..=3).contains(&(condition_raw & 0xF)) {
        return Err(FormatError(format!("common event {id} has invalid run condition {}", condition_raw & 0xF)));
    }
    let condition_variable = r.i32()?;
    let condition_value = r.i32()?;
    let number_args = r.u8()?;
    let string_args = r.u8()?;
    if number_args > 64 || string_args > 64 {
        return Err(FormatError(format!("common event {id} has too many arguments")));
    }
    let title = r.string(v3)?;
    let commands = EventCommand::parse_list(r, v3, true)?;
    r.string(v3)?; // editor name
    r.string(v3)?; // memo
    require_separator(r, SEPARATOR_ARGS, "arguments", id)?;
    let metadata = read_event_metadata(r, v3, id, false)?;
    Ok(CommonEvent {
        id,
        run_condition: condition_raw & 0xF,
        condition_raw,
        condition_variable: Some(condition_variable),
        condition_value: Some(condition_value),
        condition_block: Vec::new(),
        title,
        commands,
        number_arg_count: i32::from(number_args),
        string_arg_count: i32::from(string_args),
        numeric_arg_defaults: metadata.numeric_arg_defaults,
        return_self_index: metadata.return_self_index,
    })
}

/// Pre-3.5 record: header byte, one byte of 4-bit fields, condition values,
/// then the script. Mirrors the legacy branch of `CommonEventDat.kt`.
fn read_event(r: &mut BoundedReader<'_>, v3: bool) -> Result<CommonEvent> {
    if r.u8()? != EVENT_HEADER {
        return Err(FormatError("common event missing header byte".into()));
    }
    let id = r.i32()?;
    // Operator in the high nibble, run condition in the low nibble.
    let condition_raw = r.u8()? as i32;
    let run_condition = condition_raw & 0xF;
    if !(0..=3).contains(&run_condition) {
        return Err(FormatError(format!(
            "common event {id} has invalid run condition {run_condition}"
        )));
    }
    let condition_variable = r.i32()?;
    let condition_value = r.i32()?;
    let number_args = r.u8()?;
    let string_args = r.u8()?;
    if number_args > 64 || string_args > 64 {
        return Err(FormatError(format!(
            "common event {id} has too many arguments"
        )));
    }
    let title = r.string(v3)?;
    let commands = EventCommand::parse_list(r, v3, false)?;

    r.skip(5, "common event unknown block")?;
    r.string(v3)?; // memo
    // The oldest alpha records end at the memo with a 0x8E terminator
    // and carry no argument metadata at all.
    let separator = r.u8()?;
    let metadata = if separator == EVENT_HEADER {
        EventMetadata {
            numeric_arg_defaults: Vec::new(),
            return_self_index: -1,
        }
    } else if separator == SEPARATOR_ARGS {
        read_event_metadata(r, v3, id, true)?
    } else {
        return Err(FormatError(format!(
            "common event {id} missing 'arguments' separator \
             (expected 0x{SEPARATOR_ARGS:02x}, got 0x{separator:02x})"
        )));
    };

    Ok(CommonEvent {
        id,
        run_condition,
        condition_raw,
        condition_variable: Some(condition_variable),
        condition_value: Some(condition_value),
        condition_block: Vec::new(),
        title,
        commands,
        number_arg_count: i32::from(number_args),
        string_arg_count: i32::from(string_args),
        numeric_arg_defaults: metadata.numeric_arg_defaults,
        return_self_index: metadata.return_self_index,
    })
}

/// The editor-only metadata tail. Shared up to the cself separator; the
/// closing block differs: pre-3.5 files store a five-byte skip and then a
/// mandatory return-value block, v3.5 a cself name string and an optional
/// return-value block.
struct EventMetadata {
    numeric_arg_defaults: Vec<i32>,
    return_self_index: i32,
}

fn read_event_metadata(r: &mut BoundedReader<'_>, v3: bool, id: i32, legacy: bool) -> Result<EventMetadata> {
    read_string_array(r, v3)?; // argument names
    let mode_pages = r.count("special specification mode page")?;
    r.skip(mode_pages, "special specification mode")?;
    let option_string_pages = r.count("option string page")?;
    for _ in 0..option_string_pages {
        read_string_array(r, v3)?;
    }
    let option_value_pages = r.count("option value page")?;
    for _ in 0..option_value_pages {
        read_i32_array(r)?;
    }
    let numeric_arg_defaults = read_i32_array(r)?;

    // Alpha-era records end here: a 0x8F terminator instead of the
    // colour / cself-name / return blocks later editors append.
    if legacy {
        let separator = r.u8()?;
        if separator == SEPARATOR_ARGS {
            return Ok(EventMetadata {
                numeric_arg_defaults,
                return_self_index: -1,
            });
        }
        if separator != SEPARATOR_COLOR {
            return Err(FormatError(format!(
                "common event {id} missing 'color' separator \
                 (expected 0x{SEPARATOR_COLOR:02x}, got 0x{separator:02x})"
            )));
        }
    } else {
        require_separator(r, SEPARATOR_COLOR, "color", id)?;
    }
    r.u32()?; // colour
    for _ in 0..CSELF_SLOTS {
        r.string(v3)?;
    }
    require_separator(r, SEPARATOR_CSELF, "cself", id)?;
    if legacy {
        r.skip(5, "common event unknown tail")?;
        require_separator(r, SEPARATOR_RETURN, "return", id)?;
        r.string(v3)?; // return name
        let return_self_index = r.i32()?;
        require_separator(r, SEPARATOR_RETURN, "return end", id)?;
        return Ok(EventMetadata { numeric_arg_defaults, return_self_index });
    }
    r.string(v3)?; // cself name
    let return_separator = r.u8()?;
    let return_self_index = if return_separator == SEPARATOR_RETURN {
        r.string(v3)?; // return name
        let value = r.i32()?;
        require_separator(r, SEPARATOR_RETURN, "return end", id)?;
        value
    } else if return_separator == SEPARATOR_CSELF {
        -1
    } else {
        return Err(FormatError(format!(
            "common event {id} has invalid return separator 0x{return_separator:02x}"
        )));
    };
    Ok(EventMetadata { numeric_arg_defaults, return_self_index })
}

fn require_separator(
    r: &mut BoundedReader<'_>,
    expected: u8,
    what: &str,
    id: i32,
) -> Result<()> {
    let actual = r.u8()?;
    if actual != expected {
        return Err(FormatError(format!(
            "common event {id} missing '{what}' separator \
             (expected 0x{expected:02x}, got 0x{actual:02x})"
        )));
    }
    Ok(())
}

fn read_string_array(r: &mut BoundedReader<'_>, v3: bool) -> Result<Vec<String>> {
    let count = r.count("string array")?;
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        out.push(r.string(v3)?);
    }
    Ok(out)
}

fn read_i32_array(r: &mut BoundedReader<'_>) -> Result<Vec<i32>> {
    let count = r.count("i32 array")?;
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        out.push(r.i32()?);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn common_activation_distinguishes_call_only_conditional_and_always_modes() {
        let mut event = CommonEventDat::parse(&build_legacy(&[(1, "condition")])).unwrap().events.remove(0);
        event.run_condition = 0;
        assert!(!event.automatically_active(&mut |_| panic!("call-only must not poll")).unwrap());
        event.run_condition = 3;
        event.condition_variable = None;
        assert!(event.automatically_active(&mut |_| panic!("always mode must not poll")).unwrap());
        event.run_condition = 2;
        assert!(event.automatically_active(&mut |_| 0).is_err());
        event.condition_variable = Some(2_000_010);
        event.condition_raw = 0x22;
        event.condition_value = Some(7);
        assert!(event.automatically_active(&mut |_| 7).unwrap());
        assert!(!event.automatically_active(&mut |_| 8).unwrap());
    }

    #[test]
    fn authoritative_common_predicate_requires_all_mask_bits_and_remaps_cself() {
        let parsed = CommonEventDat::parse(&build_legacy(&[(7, "condition")])).unwrap();
        let mut event = parsed.events[0].clone();
        event.condition_raw = 0x62;
        event.condition_variable = Some(1_600_023);
        event.condition_value = Some(0b11);
        let mut references = vec![];
        assert!(!event.condition_met(&mut |raw| { references.push(raw); 0b01 }).unwrap());
        assert_eq!(references, vec![15_000_723]);
        assert!(event.condition_met(&mut |_| 0b111).unwrap());
        event.condition_value = Some(0);
        assert!(event.condition_met(&mut |_| 0).unwrap());
        event.condition_variable = None;
        assert!(event.condition_met(&mut |_| panic!("undecoded condition must not read variables")).is_err());
    }

    #[test]
    fn authoritative_common_comparisons_cover_equality_boundaries() {
        let parsed = CommonEventDat::parse(&build_legacy(&[(1, "condition")])).unwrap();
        let mut event = parsed.events[0].clone();
        event.condition_value = Some(-3);
        for (operator, below, equal, above) in [
            (0, false, false, true), (1, false, true, true),
            (2, false, true, false), (3, true, true, false),
            (4, true, false, false), (5, true, false, true),
        ] {
            event.condition_raw = (operator << 4) | 2;
            for (actual, expected) in [(-4, below), (-3, equal), (-2, above)] {
                assert_eq!(event.condition_met(&mut |_| actual).unwrap(), expected);
            }
        }
    }

    #[test]
    fn decodes_v35_condition_operands_and_argument_counts() {
        let mut bytes = vec![EVENT_HEADER];
        bytes.extend_from_slice(&7i32.to_le_bytes());
        bytes.push(0x12);
        bytes.extend_from_slice(&1_600_000i32.to_le_bytes());
        bytes.extend_from_slice(&1i32.to_le_bytes());
        bytes.extend_from_slice(&[2, 1]);
        bytes.extend_from_slice(&1u32.to_le_bytes());
        bytes.push(0); // title
        bytes.extend_from_slice(&0u32.to_le_bytes()); // commands
        for _ in 0..2 { bytes.extend_from_slice(&1u32.to_le_bytes()); bytes.push(0); }
        bytes.push(SEPARATOR_ARGS);
        metadata(&mut bytes, false, &[10, 20], Some(5));
        let event = read_event_v35(&mut BoundedReader::new(&bytes), true).unwrap();
        assert_eq!(event.run_condition, 2);
        assert_eq!(event.condition_raw, 0x12);
        assert!(event.condition_block.is_empty());
        assert_eq!(event.condition_variable, Some(1_600_000));
        assert_eq!(event.condition_value, Some(1));
        assert_eq!(event.number_arg_count, 2);
        assert_eq!(event.string_arg_count, 1);
        assert_eq!(event.numeric_arg_defaults, vec![10, 20]);
        assert_eq!(event.return_self_index, 5);
    }

    #[test]
    fn retains_legacy_common_condition_operator_variable_and_signed_value() {
        let mut bytes = build_legacy(&[(7, "conditional")]);
        // 11-byte header + count + 0x8E record header + 4-byte id.
        bytes[20] = 0x52; // not-equal operator, conditional parallel mode
        bytes[21..25].copy_from_slice(&2_000_010i32.to_le_bytes());
        bytes[25..29].copy_from_slice(&(-3i32).to_le_bytes());
        bytes[29] = 2;
        bytes[30] = 1;
        let parsed = CommonEventDat::parse(&bytes).unwrap();
        let event = &parsed.events[0];
        assert_eq!(event.run_condition, 2);
        assert_eq!(event.condition_raw, 0x52);
        assert_eq!(event.condition_variable, Some(2_000_010));
        assert_eq!(event.condition_value, Some(-3));
        assert_eq!(event.number_arg_count, 2);
        assert_eq!(event.string_arg_count, 1);
        assert_eq!(event.numeric_arg_defaults, vec![10, 20]);
        assert_eq!(event.return_self_index, 10);
        assert!(event.condition_block.is_empty());
    }

    /// Builds a pre-3.5 file with the given events.
    fn build_legacy(events: &[(i32, &str)]) -> Vec<u8> {
        let mut v = Vec::new();
        v.extend_from_slice(&WolfContainer::CORE_MAGIC);
        v.push(WolfContainer::VERSION_V3);
        v.extend_from_slice(&[b'F', b'C', 0x00]);
        v.push(0xCE); // a revision that is not v3.5
        v.extend_from_slice(&(events.len() as u32).to_le_bytes());
        for (id, title) in events {
            v.push(EVENT_HEADER);
            v.extend_from_slice(&id.to_le_bytes());
            v.push(1); // run condition 1, operator 0
            v.extend_from_slice(&0u32.to_le_bytes());
            v.extend_from_slice(&0u32.to_le_bytes());
            v.push(0); // no number args
            v.push(0); // no string args
            let mut b = title.as_bytes().to_vec();
            b.push(0);
            v.extend_from_slice(&(b.len() as u32).to_le_bytes());
            v.extend_from_slice(&b);
            v.extend_from_slice(&0u32.to_le_bytes()); // no commands
            v.extend_from_slice(&[1, 0, 0, 0, 0]); // unknown block
            v.extend_from_slice(&1u32.to_le_bytes()); // memo
            v.push(0);
            v.push(SEPARATOR_ARGS);
            metadata(&mut v, true, &[10, 20], Some(10));
        }
        v.push(0x8F);
        v
    }

    fn metadata(v: &mut Vec<u8>, legacy: bool, defaults: &[i32], return_index: Option<i32>) {
        v.extend_from_slice(&0u32.to_le_bytes()); // string array
        v.extend_from_slice(&0u32.to_le_bytes()); // mode pages
        v.extend_from_slice(&0u32.to_le_bytes()); // option strings
        v.extend_from_slice(&0u32.to_le_bytes()); // option values
        v.extend_from_slice(&(defaults.len() as u32).to_le_bytes());
        for value in defaults {
            v.extend_from_slice(&value.to_le_bytes());
        }
        v.push(SEPARATOR_COLOR);
        v.extend_from_slice(&0u32.to_le_bytes()); // colour
        for _ in 0..CSELF_SLOTS {
            v.extend_from_slice(&1u32.to_le_bytes());
            v.push(0);
        }
        v.push(SEPARATOR_CSELF);
        if legacy {
            v.extend_from_slice(&[0; 5]); // unknown tail
            v.push(SEPARATOR_RETURN);
            v.extend_from_slice(&1u32.to_le_bytes()); // return name
            v.push(0);
            v.extend_from_slice(&return_index.unwrap_or(-1).to_le_bytes());
            v.push(SEPARATOR_RETURN);
        } else {
            v.extend_from_slice(&1u32.to_le_bytes()); // cself name
            v.push(0);
            if let Some(index) = return_index {
                v.push(SEPARATOR_RETURN);
                v.extend_from_slice(&1u32.to_le_bytes());
                v.push(0);
                v.extend_from_slice(&index.to_le_bytes());
                v.push(SEPARATOR_RETURN);
            } else {
                v.push(0x91);
            }
        }
    }

    #[test]
    fn parses_alpha_events_without_the_colour_tail() {
        // Alpha records end after the numeric defaults with 0x8F: no
        // colour, cself names or return block.
        let mut v = Vec::new();
        v.extend_from_slice(&WolfContainer::CORE_MAGIC);
        v.push(WolfContainer::VERSION_V2);
        v.extend_from_slice(&[b'F', b'C', 0x00]);
        v.push(0x8F);
        v.extend_from_slice(&2u32.to_le_bytes());
        for (id, title) in [(0i32, "first"), (1, "second")] {
            v.push(EVENT_HEADER);
            v.extend_from_slice(&id.to_le_bytes());
            v.push(0x20);
            v.extend_from_slice(&9_000_007i32.to_le_bytes());
            v.extend_from_slice(&0i32.to_le_bytes());
            v.extend_from_slice(&[1, 0]);
            let mut b = title.as_bytes().to_vec();
            b.push(0);
            v.extend_from_slice(&(b.len() as u32).to_le_bytes());
            v.extend_from_slice(&b);
            v.extend_from_slice(&0u32.to_le_bytes()); // no commands
            v.extend_from_slice(&[1, 0, 0, 0, 0]);
            v.extend_from_slice(&1u32.to_le_bytes()); // memo
            v.push(0);
            v.push(SEPARATOR_ARGS);
            for _ in 0..4 {
                v.extend_from_slice(&0u32.to_le_bytes());
            }
            v.extend_from_slice(&5u32.to_le_bytes());
            for value in [0i32, 0, 0, 0, 0] {
                v.extend_from_slice(&value.to_le_bytes());
            }
            v.push(SEPARATOR_ARGS);
        }
        v.push(0x8F);
        let parsed = CommonEventDat::parse(&v).unwrap();
        assert_eq!(parsed.events.len(), 2);
        assert_eq!(parsed.events[1].title, "second");
        assert_eq!(parsed.events[0].return_self_index, -1);
        assert_eq!(parsed.events[0].numeric_arg_defaults, vec![0, 0, 0, 0, 0]);
    }

    #[test]
    fn parses_oldest_alpha_events_ending_at_the_memo() {
        // The oldest alpha records end at the memo with a 0x8E
        // terminator and carry no argument metadata.
        let mut v = Vec::new();
        v.extend_from_slice(&WolfContainer::CORE_MAGIC);
        v.push(WolfContainer::VERSION_V2);
        v.extend_from_slice(&[b'F', b'C', 0x00]);
        v.push(0x8F);
        v.extend_from_slice(&2u32.to_le_bytes());
        for (id, title) in [(0i32, "first"), (1, "second")] {
            v.push(EVENT_HEADER);
            v.extend_from_slice(&id.to_le_bytes());
            v.push(0x20);
            v.extend_from_slice(&2_000_000i32.to_le_bytes());
            v.extend_from_slice(&0i32.to_le_bytes());
            v.extend_from_slice(&[1, 0]);
            let mut b = title.as_bytes().to_vec();
            b.push(0);
            v.extend_from_slice(&(b.len() as u32).to_le_bytes());
            v.extend_from_slice(&b);
            v.extend_from_slice(&0u32.to_le_bytes()); // no commands
            v.extend_from_slice(&[1, 0, 0, 0, 0]);
            v.extend_from_slice(&1u32.to_le_bytes()); // memo
            v.push(0);
            v.push(EVENT_HEADER); // terminator
        }
        v.push(0x8F);
        let parsed = CommonEventDat::parse(&v).unwrap();
        assert_eq!(parsed.events.len(), 2);
        assert_eq!(parsed.events[1].title, "second");
        assert_eq!(parsed.events[0].return_self_index, -1);
        assert!(parsed.events[0].numeric_arg_defaults.is_empty());
    }

    #[test]
    fn parses_legacy_events_and_titles() {
        let data = build_legacy(&[(1, "main01"), (45, "■バトル")]);
        let parsed = CommonEventDat::parse(&data).unwrap();
        assert!(parsed.v3);
        assert_eq!(parsed.events.len(), 2);
        assert_eq!(parsed.events[0].id, 1);
        assert_eq!(parsed.events[0].title, "main01");
        assert_eq!(parsed.events[0].run_condition, 1);
        assert_eq!(parsed.events[1].title, "■バトル");
        assert!(parsed.events[0].commands.is_empty());
    }

    #[test]
    fn recognises_both_v35_revision_bytes() {
        for revision in [REVISION_V35_A, REVISION_V35_B] {
            let mut v = Vec::new();
            v.extend_from_slice(&WolfContainer::CORE_MAGIC);
            v.push(WolfContainer::VERSION_V3);
            v.extend_from_slice(&[b'F', b'C', 0x00]);
            v.push(revision);
            // A payload that decompresses to "zero events + footer".
            let body = [0u8, 0, 0, 0, 0x8F];
            let compressed = literal_block(&body);
            v.extend_from_slice(&(body.len() as u32).to_le_bytes());
            v.extend_from_slice(&(compressed.len() as u32).to_le_bytes());
            v.extend_from_slice(&compressed);

            let parsed = CommonEventDat::parse(&v)
                .unwrap_or_else(|e| panic!("revision 0x{revision:02x} rejected: {e}"));
            assert!(parsed.events.is_empty());
        }
    }

    /// A literal-only LZ4 block, enough for these fixtures.
    fn literal_block(payload: &[u8]) -> Vec<u8> {
        let mut out = vec![(payload.len() as u8) << 4];
        out.extend_from_slice(payload);
        out
    }

    #[test]
    fn rejects_a_wrong_tag() {
        let mut data = build_legacy(&[(1, "x")]);
        data[7] = b'M';
        assert!(CommonEventDat::parse(&data).is_err());
    }

    #[test]
    fn rejects_a_bad_footer() {
        let mut data = build_legacy(&[(1, "x")]);
        let last = data.len() - 1;
        data[last] = 0x00;
        assert!(CommonEventDat::parse(&data).is_err());
    }

    #[test]
    fn rejects_an_invalid_run_condition() {
        let mut data = build_legacy(&[(1, "x")]);
        // The run-condition byte sits right after the 4-byte id of the first
        // event, which follows the 11-byte header, the count and the 0x8E
        // record header byte.
        data[11 + 4 + 1 + 4] = 9;
        assert!(CommonEventDat::parse(&data).is_err());
    }

    #[test]
    fn rejects_a_legacy_event_without_the_header_byte() {
        let mut data = build_legacy(&[(1, "x")]);
        data[11 + 4] = 0; // first record header byte
        assert!(CommonEventDat::parse(&data).is_err());
    }
}
