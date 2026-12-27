//! Variable and string reference decoding.
//!
//! Port of the `decodeVariableRef` / `decodeStringRef` helpers in
//! `WolfInterpreter.kt`. WOLF packs a reference's namespace into the millions
//! digit. CSelf and system variables are separate banks in the original:
//! menu scripts poll a key into CSelf13 while gating on Sys13, and the
//! message-window scripts read Sys0/Sys12 while writing CSelf slots, so
//! decoding both to the same key corrupts both.

/// Numeric CSelf keys: `-1_000_000 - n`.
pub fn self_var_key(n: i32) -> i32 {
    -1_000_000 - n
}

/// System variable keys (`Sys n`, raw `9_000_000 + n`): `-2_000_000 - n`.
pub fn sys_var_key(n: i32) -> i32 {
    -2_000_000 - n
}

/// True when `key` is a CSelf slot (used to snapshot/restore per event).
pub fn is_self_var_key(key: i32) -> bool {
    (-1_000_099..=-1_000_000).contains(&key)
}

/// True when `key` is a CSelf string slot.
pub fn is_self_string_key(key: i32) -> bool {
    is_self_var_key(key) || (1_600_000..=1_699_999).contains(&key)
}

/// Maps a raw numeric reference to its decoded variable key.
///
/// * `2_000_000..2_999_999` — normal variables, `raw - 2_000_000`.
/// * `8_000_000..8_999_999` — random-value refs; reads are intercepted by
///   the interpreter, writes land below zero.
/// * `9_000_000..9_000_999` — system variables, their own bank below CSelf.
///   Higher 9M values are position-addressing refs, intercepted before here.
/// * `1_600_000..1_699_999` — CSelf variables used by menu scripts.
/// * anything else — already a plain key.
pub fn decode_variable_ref(raw: i32) -> i32 {
    match raw {
        2_000_000..=2_999_999 => raw - 2_000_000,
        8_000_000..=8_999_999 => -(raw - 8_000_000) - 1,
        9_000_000..=9_000_999 => sys_var_key(raw - 9_000_000),
        1_600_000..=1_699_999 => -1_000_000 - (raw - 1_600_000),
        _ => raw,
    }
}

/// Maps a raw string reference to its decoded string key.
pub fn decode_string_ref(raw: i32) -> i32 {
    match raw {
        3_000_000..=3_999_999 => raw - 3_000_000,
        // CSelf string slots share the 1.6M range with numeric CSelf.
        1_600_000..=1_699_999 => -1_000_000 - (raw - 1_600_000),
        _ => raw,
    }
}

/// System key-name strings the basic system's settings screen reads
/// through 122: 9900001..=9900003 are the keyboard decide/cancel/sub
/// bindings, 9900004..=9900006 the pad ones. No rebinding is stored,
/// so the engine defaults answer.
pub fn system_key_name(raw: i32) -> Option<&'static str> {
    Some(match raw {
        9_900_001 => "Z",
        9_900_002 => "X",
        9_900_003 => "C",
        9_900_004 => "Button 1",
        9_900_005 => "Button 2",
        9_900_006 => "Button 3",
        _ => return None,
    })
}

/// True when a raw operand is a variable reference rather than a literal.
pub fn is_variable_ref(raw: i32) -> bool {
    raw >= 1_000_000
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normal_variables_offset_by_two_million() {
        assert_eq!(decode_variable_ref(2_000_010), 10);
        assert_eq!(decode_variable_ref(2_000_000), 0);
    }

    #[test]
    fn system_variables_are_negative() {
        assert_eq!(decode_variable_ref(8_000_000), -1);
        assert_eq!(decode_variable_ref(8_000_005), -6);
    }

    #[test]
    fn system_variables_do_not_collide_with_cself() {
        assert_eq!(decode_variable_ref(9_000_000), sys_var_key(0));
        assert_eq!(decode_variable_ref(9_000_013), sys_var_key(13));
        assert_ne!(decode_variable_ref(9_000_013), decode_variable_ref(1_600_013));
        assert!(!is_self_var_key(decode_variable_ref(9_000_013)));
    }

    #[test]
    fn self_variables_map_into_the_self_range() {
        assert_eq!(decode_variable_ref(1_600_000), -1_000_000);
        assert_eq!(decode_variable_ref(1_600_023), -1_000_023);
        assert!(is_self_var_key(decode_variable_ref(1_600_023)));
    }

    #[test]
    fn plain_numbers_pass_through() {
        assert_eq!(decode_variable_ref(7), 7);
        assert_eq!(decode_variable_ref(-5), -5);
    }

    #[test]
    fn string_refs_offset_by_three_million() {
        assert_eq!(decode_string_ref(3_000_005), 5);
        assert_eq!(decode_string_ref(1_600_002), -1_000_002);
        assert_eq!(decode_string_ref(42), 42);
    }

    #[test]
    fn self_range_covers_one_hundred_slots() {
        assert!(is_self_var_key(self_var_key(0)));
        assert!(is_self_var_key(self_var_key(99)));
        assert!(!is_self_var_key(self_var_key(100)));
    }
}
