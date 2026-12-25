//! DxLib "press" (LZ) and Huffman decompression for DXArchive entries.
//!
//! Press data is a byte stream with one escape byte: a doubled escape is a
//! literal, otherwise the following code byte describes a back-reference
//! (length and distance). Huffman data carries a bit-packed header with
//! per-symbol weights (delta coded) followed by an LSB-first bit stream
//! that walks the tree rebuilt from those weights.

const MIN_COMPRESS: usize = 4;

pub fn decode_lz(source: &[u8], expected_size: usize) -> Result<Vec<u8>, String> {
    if source.len() < 9 {
        return Err("compressed DX data is too short".into());
    }
    let destination_size = u32::from_le_bytes(source[0..4].try_into().unwrap()) as usize;
    let encoded_size = u32::from_le_bytes(source[4..8].try_into().unwrap()) as usize;
    if encoded_size < 9 || encoded_size > source.len() {
        return Err("compressed DX data length is invalid".into());
    }
    if destination_size != expected_size {
        return Err("compressed DX data size does not match its file header".into());
    }
    let key_code = source[8];
    let mut output = Vec::with_capacity(destination_size);
    let mut offset = 9usize;
    while offset < encoded_size {
        let first = source[offset];
        if first != key_code {
            if output.len() >= destination_size {
                return Err("DX data expands beyond its declared size".into());
            }
            output.push(first);
            offset += 1;
            continue;
        }
        if offset + 1 >= encoded_size {
            return Err("DX data ends inside a copy code".into());
        }
        if source[offset + 1] == key_code {
            if output.len() >= destination_size {
                return Err("DX data expands beyond its declared size".into());
            }
            output.push(key_code);
            offset += 2;
            continue;
        }
        let mut code = source[offset + 1];
        if code > key_code {
            code -= 1;
        }
        offset += 2;
        let mut copy_length = usize::from(code >> 3);
        if code & 4 != 0 {
            if offset >= encoded_size {
                return Err("DX data ends inside a copy length".into());
            }
            copy_length |= usize::from(source[offset]) << 5;
            offset += 1;
        }
        copy_length += MIN_COMPRESS;
        let index_size = usize::from(code & 3);
        if index_size == 3 || offset + index_size >= encoded_size {
            return Err("DX data contains an invalid copy distance".into());
        }
        let mut distance = usize::from(source[offset]);
        if index_size >= 1 {
            distance |= usize::from(source[offset + 1]) << 8;
        }
        if index_size == 2 {
            distance |= usize::from(source[offset + 2]) << 16;
        }
        offset += index_size + 1;
        distance += 1;
        if distance > output.len() || output.len() + copy_length > destination_size {
            return Err("DX data contains an out of range copy".into());
        }
        let start = output.len() - distance;
        for index in 0..copy_length {
            let byte = output[start + index];
            output.push(byte);
        }
    }
    if output.len() != destination_size {
        return Err("DX data ended before reaching its declared size".into());
    }
    Ok(output)
}

struct HeaderBitReader<'a> {
    source: &'a [u8],
    byte_offset: usize,
    bit_offset: usize,
}

impl<'a> HeaderBitReader<'a> {
    fn read(&mut self, bit_count: usize) -> Result<u64, String> {
        let mut value = 0u64;
        for _ in 0..bit_count {
            let byte = *self
                .source
                .get(self.byte_offset)
                .ok_or("Huffman header ended unexpectedly")?;
            value = (value << 1) | u64::from((byte >> (7 - self.bit_offset)) & 1);
            self.bit_offset += 1;
            if self.bit_offset == 8 {
                self.byte_offset += 1;
                self.bit_offset = 0;
            }
        }
        Ok(value)
    }

    fn bytes_read(&self) -> usize {
        self.byte_offset + usize::from(self.bit_offset != 0)
    }
}

pub struct HuffmanHeader {
    pub original_size: usize,
    pub compressed_size: usize,
    pub header_size: usize,
    weights: [u16; 256],
}

pub fn inspect_huffman(source: &[u8], max_original_size: usize) -> Result<HuffmanHeader, String> {
    let mut bits = HeaderBitReader {
        source,
        byte_offset: 0,
        bit_offset: 0,
    };
    let original_bits = bits.read(6)? as usize + 1;
    let original_size = bits.read(original_bits)?;
    let compressed_bits = bits.read(6)? as usize + 1;
    let compressed_size = bits.read(compressed_bits)?;
    if original_size > max_original_size as u64 {
        return Err("Huffman stream expands beyond the size limit".into());
    }
    if compressed_size > source.len() as u64 {
        return Err("Huffman stream ended before its declared size".into());
    }
    let mut weights = [0u16; 256];
    for index in 0..256 {
        let bit_count = (bits.read(3)? as usize + 1) * 2;
        let minus = bits.read(1)? == 1;
        let delta = bits.read(bit_count)? as i64;
        let previous = if index == 0 {
            0
        } else {
            i64::from(weights[index - 1])
        };
        weights[index] = (previous + if minus { -delta } else { delta }) as u16;
    }
    let header_size = bits.bytes_read();
    if header_size + compressed_size as usize > source.len() {
        return Err("Huffman stream ended before its declared size".into());
    }
    Ok(HuffmanHeader {
        original_size: original_size as usize,
        compressed_size: compressed_size as usize,
        header_size,
        weights,
    })
}

/// Rebuilds the Huffman tree exactly as the format defines it: repeatedly
/// merge the two lightest parentless nodes, scanning in index order so ties
/// resolve toward lower indexes. Returns children per node; leaves are
/// 0..256 and the root is node 510.
fn create_tree(weights: &[u16; 256]) -> [[i32; 2]; 511] {
    let mut weight = [0u32; 511];
    let mut parent = [-1i32; 511];
    let mut children = [[-1i32; 2]; 511];
    for index in 0..256 {
        weight[index] = u32::from(weights[index]);
    }
    let mut active = 256usize;
    let mut next_node = 256usize;
    while active > 1 {
        let mut first = -1i32;
        let mut second = -1i32;
        let mut seen = 0usize;
        let mut node_index = 0usize;
        while seen < active {
            if parent[node_index] == -1 {
                seen += 1;
                if first == -1 || weight[first as usize] > weight[node_index] {
                    second = first;
                    first = node_index as i32;
                } else if second == -1 || weight[second as usize] > weight[node_index] {
                    second = node_index as i32;
                }
            }
            node_index += 1;
        }
        weight[next_node] = weight[first as usize].wrapping_add(weight[second as usize]);
        children[next_node] = [first, second];
        parent[first as usize] = next_node as i32;
        parent[second as usize] = next_node as i32;
        next_node += 1;
        active -= 1;
    }
    children
}

pub fn decode_huffman(source: &[u8], expected_size: usize) -> Result<Vec<u8>, String> {
    let header = inspect_huffman(source, expected_size)?;
    if header.original_size != expected_size {
        return Err("Huffman data size does not match its file header".into());
    }
    if expected_size == 0 {
        return Ok(Vec::new());
    }
    let children = create_tree(&header.weights);
    let data = &source[header.header_size..header.header_size + header.compressed_size];
    let mut output = Vec::with_capacity(expected_size);
    let mut bit_position = 0usize;
    let total_bits = data.len() * 8;
    for _ in 0..expected_size {
        let mut node = 510usize;
        while node > 255 {
            if bit_position >= total_bits {
                return Err("Huffman data ended before reaching its declared size".into());
            }
            let branch = usize::from((data[bit_position >> 3] >> (bit_position & 7)) & 1);
            bit_position += 1;
            let next = children[node][branch];
            if next < 0 {
                return Err("Huffman data contains an invalid tree path".into());
            }
            node = next as usize;
        }
        output.push(node as u8);
    }
    Ok(output)
}

#[cfg(test)]
pub(crate) mod test_encode {
    use super::create_tree;

    /// Literal/copy press encoder used only to build synthetic fixtures.
    pub fn encode_lz(data: &[u8]) -> Vec<u8> {
        let mut counts = [0usize; 256];
        for &byte in data {
            counts[byte as usize] += 1;
        }
        let key_code = (0..256).min_by_key(|&index| counts[index]).unwrap() as u8;
        let mut body = Vec::new();
        let mut offset = 0usize;
        let mut last_seen: std::collections::HashMap<[u8; 4], usize> =
            std::collections::HashMap::new();
        while offset < data.len() {
            // Find a usable back-reference from the last same 4-byte run.
            let mut best: Option<(usize, usize)> = None;
            if offset + 4 <= data.len() {
                let probe: [u8; 4] = data[offset..offset + 4].try_into().unwrap();
                if let Some(&start) = last_seen.get(&probe) {
                    if offset - start <= 0x10000 {
                        let mut length = 0usize;
                        while offset + length < data.len()
                            && length < 8195
                            && data[start + length % (offset - start)] == data[offset + length]
                        {
                            length += 1;
                        }
                        if length >= 4 {
                            best = Some((offset - start, length));
                        }
                    }
                }
                last_seen.insert(probe, offset);
            }
            if let Some((distance, length)) = best.filter(|&(_, length)| length >= 6) {
                let length_code = length - 4;
                let distance_code = distance - 1;
                let index_size = if distance_code < 256 {
                    0
                } else if distance_code < 65536 {
                    1
                } else {
                    2
                };
                let extra = length_code > 31;
                let code =
                    (((length_code & 31) as u8) << 3) | if extra { 4 } else { 0 } | index_size;
                body.push(key_code);
                body.push(if code >= key_code { code + 1 } else { code });
                if extra {
                    body.push((length_code >> 5) as u8);
                }
                body.extend_from_slice(&distance_code.to_le_bytes()[..index_size as usize + 1]);
                offset += length;
            } else {
                let byte = data[offset];
                body.push(byte);
                if byte == key_code {
                    body.push(key_code);
                }
                offset += 1;
            }
        }
        let mut output = Vec::with_capacity(9 + body.len());
        output.extend_from_slice(&(data.len() as u32).to_le_bytes());
        output.extend_from_slice(&((9 + body.len()) as u32).to_le_bytes());
        output.push(key_code);
        output.extend_from_slice(&body);
        output
    }

    struct MsbBitWriter {
        bytes: Vec<u8>,
        bit_offset: usize,
    }

    impl MsbBitWriter {
        fn write(&mut self, value: u64, bit_count: usize) {
            for shift in (0..bit_count).rev() {
                if self.bit_offset == 0 {
                    self.bytes.push(0);
                }
                if (value >> shift) & 1 == 1 {
                    let last = self.bytes.len() - 1;
                    self.bytes[last] |= 1 << (7 - self.bit_offset);
                }
                self.bit_offset = (self.bit_offset + 1) % 8;
            }
        }
    }

    fn bits_needed(value: usize) -> usize {
        (usize::BITS - value.leading_zeros()).max(1) as usize
    }

    /// Huffman encoder used only to build synthetic fixtures.
    pub fn encode_huffman(data: &[u8]) -> Vec<u8> {
        let mut weights = [0u16; 256];
        for &byte in data {
            weights[byte as usize] = weights[byte as usize].saturating_add(1);
        }
        let children = create_tree(&weights);
        let mut parent = [-1i32; 511];
        let mut branch = [0u8; 511];
        for (node, pair) in children.iter().enumerate() {
            for (side, &child) in pair.iter().enumerate() {
                if child >= 0 {
                    parent[child as usize] = node as i32;
                    branch[child as usize] = side as u8;
                }
            }
        }
        let mut codes: Vec<Vec<u8>> = vec![Vec::new(); 256];
        for symbol in 0..256 {
            let mut path = Vec::new();
            let mut node = symbol as i32;
            while parent[node as usize] >= 0 {
                path.push(branch[node as usize]);
                node = parent[node as usize];
            }
            path.reverse();
            codes[symbol] = path;
        }
        let mut packed = Vec::new();
        let mut bit_position = 0usize;
        for &byte in data {
            for &bit in &codes[byte as usize] {
                if bit_position % 8 == 0 {
                    packed.push(0);
                }
                if bit == 1 {
                    let last = packed.len() - 1;
                    packed[last] |= 1 << (bit_position % 8);
                }
                bit_position += 1;
            }
        }
        let mut header = MsbBitWriter {
            bytes: Vec::new(),
            bit_offset: 0,
        };
        let original_bits = bits_needed(data.len());
        header.write((original_bits - 1) as u64, 6);
        header.write(data.len() as u64, original_bits);
        let compressed_bits = bits_needed(packed.len());
        header.write((compressed_bits - 1) as u64, 6);
        header.write(packed.len() as u64, compressed_bits);
        for index in 0..256 {
            let previous = if index == 0 { 0 } else { weights[index - 1] };
            let mut diff = i32::from(weights[index]) - i32::from(previous);
            if diff > 32768 {
                diff -= 65536;
            } else if diff < -32768 {
                diff += 65536;
            }
            let magnitude = diff.unsigned_abs() as u64;
            let mut bit_count = 2usize;
            while bit_count < 16 && magnitude >= (1u64 << bit_count) {
                bit_count += 2;
            }
            header.write((bit_count / 2 - 1) as u64, 3);
            header.write(u64::from(diff < 0), 1);
            header.write(magnitude, bit_count);
        }
        let mut output = header.bytes;
        output.extend_from_slice(&packed);
        output
    }
}

#[cfg(test)]
mod tests {
    use super::test_encode::{encode_huffman, encode_lz};
    use super::*;

    fn sample(size: usize) -> Vec<u8> {
        let mut data = Vec::with_capacity(size);
        let mut state = 0x1234_5678u32;
        while data.len() < size {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            // Skewed alphabet so Huffman coding actually compresses.
            data.push(b"aaaaabbbccdef"[(state >> 24) as usize % 13]);
            if data.len() % 97 == 0 {
                data.extend_from_slice(b"repeated pattern repeated pattern ");
            }
        }
        data.truncate(size);
        data
    }

    #[test]
    fn lz_round_trips_literals_copies_and_escapes() {
        for size in [0usize, 1, 9, 100, 5000, 70000] {
            let data = sample(size);
            let encoded = encode_lz(&data);
            assert_eq!(decode_lz(&encoded, size).unwrap(), data);
        }
        let all_bytes: Vec<u8> = (0..=255u8).cycle().take(4096).collect();
        assert_eq!(
            decode_lz(&encode_lz(&all_bytes), all_bytes.len()).unwrap(),
            all_bytes
        );
    }

    #[test]
    fn lz_rejects_corrupt_streams() {
        assert!(decode_lz(&[0; 8], 0).is_err());
        let mut encoded = encode_lz(b"hello hello hello");
        encoded[0] = 99;
        assert!(decode_lz(&encoded, 17).is_err());
        // Copy distance beyond produced output.
        let bogus = [10, 0, 0, 0, 13, 0, 0, 0, 0xff, 0xff, 0x00, 200, 0];
        assert!(decode_lz(&bogus, 10).is_err());
    }

    #[test]
    fn huffman_round_trips() {
        for size in [1usize, 10, 1000, 60000] {
            let data = sample(size);
            let encoded = encode_huffman(&data);
            assert_eq!(decode_huffman(&encoded, size).unwrap(), data);
            let header = inspect_huffman(&encoded, size).unwrap();
            assert_eq!(header.original_size, size);
        }
        assert_eq!(decode_huffman(&encode_huffman(b""), 0).unwrap(), b"");
        let single = vec![b'x'; 500];
        assert_eq!(
            decode_huffman(&encode_huffman(&single), 500).unwrap(),
            single
        );
    }

    #[test]
    fn huffman_rejects_wrong_size_and_truncation() {
        let encoded = encode_huffman(&sample(100));
        assert!(decode_huffman(&encoded, 99).is_err());
        assert!(decode_huffman(&encoded[..encoded.len() / 2], 100).is_err());
    }
}
