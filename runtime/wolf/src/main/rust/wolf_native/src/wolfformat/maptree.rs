//! `MapTree.dat` and `SysDataBaseBasic.dat`.
//!
//! Port of `core/wolfformat/BasicDataFile.kt`. Both files share a framing that
//! differs from every other WOLF `.dat`: ten zero bytes instead of the core
//! magic, then a marker byte, a `u4` count, the records, and a footer.
//!
//! `MapTree.dat` records are `[s32 parentId][s32 mapId]`. That layout is
//! verified against the deployment: 240 records, ids 0..239 with no duplicates,
//! and every id has a matching `MapNNN.mps` on disk.
//!
//! `SysDataBaseBasic.dat` holds the editor's built-in system database types
//! (map settings, BGM/BGS/SE lists, variable-name tables, ...). Each record
//! is a database type body without the sub-header: property positions, then
//! entries of numbers followed by strings, exactly as in `database.rs`. That
//! layout parses shipped files to the byte, footer included. The file is a
//! fixed editor template with empty values; the original runtime never reads
//! it, so neither does this one — it is decoded so the file is no longer an
//! opaque boundary.

use super::bounded::{BoundedReader, FormatError, Result};
use super::database::{read_bare_type, DbType};

pub const ZERO_HEADER: usize = 10;
pub const MARKER_MAP_TREE: u8 = 0x90;
pub const MARKER_SYSTEM_BASICS: u8 = 0xC0;
/// Observed closing byte of the shipped `MapTree.dat`.
pub const FOOTER_MAP_TREE: u8 = 0xBC;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MapTreeNode {
    /// Negative means the node sits at the top level.
    pub parent_id: i32,
    /// Map id, selecting `Data/MapData/MapNNN.mps`.
    pub map_id: i32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MapTree {
    pub marker: u8,
    pub nodes: Vec<MapTreeNode>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SystemBasics {
    pub marker: u8,
    pub types: Vec<DbType>,
}

impl SystemBasics {
    pub fn declared_count(&self) -> usize {
        self.types.len()
    }
}

/// True when `data` starts with the ten zero bytes these files use.
pub fn is_basic_data(data: &[u8]) -> bool {
    data.len() > ZERO_HEADER && data[..ZERO_HEADER].iter().all(|b| *b == 0)
}

fn open_framed<'a>(data: &'a [u8], what: &str) -> Result<(u8, BoundedReader<'a>)> {
    if !is_basic_data(data) {
        return Err(FormatError(format!(
            "not a {what} file: expected {ZERO_HEADER} zero bytes"
        )));
    }
    let marker = data[ZERO_HEADER];
    let reader = BoundedReader::at(data, ZERO_HEADER + 1)?;
    Ok((marker, reader))
}

fn require_footer(r: &mut BoundedReader<'_>, marker: u8, what: &str) -> Result<()> {
    let footer = r.u8()?;
    // The shipped files close with a value that may differ from the marker:
    // MapTree.dat ends 0xBC behind a 0x90 marker, SysDataBaseBasic.dat ends 0xC0
    // behind a 0xC0 marker.
    let accepted = [
        marker,
        FOOTER_MAP_TREE,
        0xC1,
        0xC2,
        0xC3,
        0xC4,
    ];
    if !accepted.contains(&footer) {
        return Err(FormatError(format!(
            "{what} has unexpected footer 0x{footer:02x} (marker 0x{marker:02x})"
        )));
    }
    if r.remaining() != 0 {
        return Err(FormatError(format!(
            "{what} has {} trailing byte(s)",
            r.remaining()
        )));
    }
    Ok(())
}

impl MapTree {
    pub fn parse(data: &[u8]) -> Result<Self> {
        let (marker, mut r) = open_framed(data, "MapTree.dat")?;
        let count = r.count("map tree node")?;
        let expected = count * 8;
        if expected > r.remaining() {
            return Err(FormatError(format!(
                "MapTree.dat declares {count} nodes ({expected} bytes) but only {} remain",
                r.remaining()
            )));
        }
        let mut nodes = Vec::with_capacity(count);
        for _ in 0..count {
            nodes.push(MapTreeNode {
                parent_id: r.i32()?,
                map_id: r.i32()?,
            });
        }
        require_footer(&mut r, marker, "MapTree.dat")?;
        Ok(Self { marker, nodes })
    }
}

impl SystemBasics {
    /// The file carries no version byte, so the string encoding comes from
    /// the caller: `v3` for UTF-8 games, Shift-JIS otherwise.
    pub fn parse(data: &[u8], v3: bool) -> Result<Self> {
        let (marker, mut r) = open_framed(data, "SysDataBaseBasic.dat")?;
        let count = r.count("system basics type")?;
        let mut types = Vec::with_capacity(count);
        for _ in 0..count {
            types.push(read_bare_type(&mut r, v3)?);
        }
        require_footer(&mut r, marker, "SysDataBaseBasic.dat")?;
        Ok(Self { marker, types })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn map_tree(nodes: &[(i32, i32)], footer: u8) -> Vec<u8> {
        let mut v = vec![0u8; ZERO_HEADER];
        v.push(MARKER_MAP_TREE);
        v.extend_from_slice(&(nodes.len() as u32).to_le_bytes());
        for (parent, id) in nodes {
            v.extend_from_slice(&parent.to_le_bytes());
            v.extend_from_slice(&id.to_le_bytes());
        }
        v.push(footer);
        v
    }

    #[test]
    fn parses_map_tree_nodes() {
        let data = map_tree(&[(-1, 0), (-1, 1), (0, 2)], FOOTER_MAP_TREE);
        let tree = MapTree::parse(&data).unwrap();
        assert_eq!(tree.marker, MARKER_MAP_TREE);
        assert_eq!(tree.nodes.len(), 3);
        assert_eq!(tree.nodes[0], MapTreeNode { parent_id: -1, map_id: 0 });
        assert_eq!(tree.nodes[2], MapTreeNode { parent_id: 0, map_id: 2 });
    }

    #[test]
    fn accepts_the_shipped_footer_byte() {
        // 0xBC is what the real file ends with, despite the 0x90 marker.
        let data = map_tree(&[(-1, 0)], FOOTER_MAP_TREE);
        assert!(MapTree::parse(&data).is_ok());
    }

    #[test]
    fn rejects_a_wrong_footer() {
        let data = map_tree(&[(-1, 0)], 0x00);
        assert!(MapTree::parse(&data).is_err());
    }

    #[test]
    fn rejects_a_truncated_node_list() {
        let mut data = map_tree(&[(-1, 0), (-1, 1)], FOOTER_MAP_TREE);
        // Remove the last node's second word so the declared count cannot fit.
        data.remove(data.len() - 2);
        assert!(MapTree::parse(&data).is_err());
    }

    #[test]
    fn rejects_a_file_without_the_zero_header() {
        assert!(MapTree::parse(b"\x00W\x00\x00OL").is_err());
    }

    fn system_basics(types: &[(&[u32], &[(Vec<i32>, Vec<&str>)])]) -> Vec<u8> {
        let mut v = vec![0u8; ZERO_HEADER];
        v.push(MARKER_SYSTEM_BASICS);
        v.extend_from_slice(&(types.len() as u32).to_le_bytes());
        for (positions, entries) in types {
            v.extend_from_slice(&(positions.len() as u32).to_le_bytes());
            for position in *positions {
                v.extend_from_slice(&position.to_le_bytes());
            }
            v.extend_from_slice(&(entries.len() as u32).to_le_bytes());
            for (numbers, strings) in *entries {
                for number in numbers {
                    v.extend_from_slice(&number.to_le_bytes());
                }
                for string in strings {
                    let mut b = string.as_bytes().to_vec();
                    b.push(0);
                    v.extend_from_slice(&(b.len() as u32).to_le_bytes());
                    v.extend_from_slice(&b);
                }
            }
        }
        v.push(MARKER_SYSTEM_BASICS);
        v
    }

    #[test]
    fn decodes_system_basics_types() {
        // Shapes mirror a shipped file: a string+number type, a fieldless
        // name table, and a numbers-only type.
        let data = system_basics(&[
            (
                &[2000, 1000],
                &[
                    (vec![7], vec!["sample"]),
                    (vec![-1], vec![""]),
                ],
            ),
            (&[], &[(vec![], vec![]), (vec![], vec![])]),
            (&[1000, 1001, 1002], &[(vec![1, 2, 3], vec![])]),
        ]);
        let basics = SystemBasics::parse(&data, true).unwrap();
        assert_eq!(basics.marker, MARKER_SYSTEM_BASICS);
        assert_eq!(basics.declared_count(), 3);
        assert_eq!(basics.types[0].property_positions, vec![2000, 1000]);
        assert_eq!(basics.types[0].entries[0].numbers, vec![7]);
        assert_eq!(basics.types[0].entries[0].strings, vec!["sample"]);
        assert_eq!(basics.types[0].entries[1].numbers, vec![-1]);
        assert_eq!(basics.types[1].entries.len(), 2);
        assert_eq!(basics.types[2].entries[0].numbers, vec![1, 2, 3]);
    }

    #[test]
    fn rejects_system_basics_with_a_bad_footer_or_trailing_bytes() {
        let mut data = system_basics(&[(&[2000], &[(vec![], vec!["x"])])]);
        let last = data.len() - 1;
        data[last] = 0x00;
        assert!(SystemBasics::parse(&data, true).is_err());

        let mut data = system_basics(&[]);
        data.push(0xFF);
        assert!(SystemBasics::parse(&data, true).is_err());
    }
}
