//! Key derivation and stream ciphers for WOLF `.wolf` (DXArchive) containers.
//!
//! The archive families differ only in how the byte stream is obscured:
//! classic DX8 uses a 7-byte XOR key derived from a key string, legacy
//! DX3-DX6 a fixed 12-byte XOR key, the 3.31+ "modern" family a generated
//! 768-byte stream plus a modified AES-CTR outer layer, and the ChaCha2
//! family plain ChaCha20 with a fixed key/nonce. Pro deployments derive
//! their key material from a sibling key archive instead of a fixed string.
//!
//! Format behaviour follows the public descriptions in UberWolf and
//! wolftools (both MIT); the code here is an independent implementation.

/// MSVC `rand()`: the LCG every WOLF key schedule is built on.
pub struct MsvcRandom {
    state: u32,
}

impl MsvcRandom {
    pub fn new(seed: u32) -> Self {
        Self { state: seed }
    }

    pub fn next(&mut self) -> u32 {
        self.state = self.state.wrapping_mul(214013).wrapping_add(2531011);
        (self.state >> 16) & 0x7fff
    }
}

pub fn rotate_right8(value: u8, bits: u32) -> u8 {
    value.rotate_right(bits)
}

fn crc32(data: &[u8]) -> u32 {
    let mut crc = 0xffff_ffffu32;
    for &byte in data {
        crc ^= u32::from(byte);
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xedb8_8320
            } else {
                crc >> 1
            };
        }
    }
    crc ^ 0xffff_ffff
}

/// Classic DX8 key: CRC-32 of the even-positioned and odd-positioned bytes
/// of the key string, packed into 7 bytes. Sources shorter than four bytes
/// are padded with DxLib's default key string.
pub fn dx8_key(source: &[u8]) -> [u8; 7] {
    let mut padded;
    let source = if source.len() < 4 {
        padded = source.to_vec();
        padded.extend_from_slice(b"DXLIBARC");
        &padded[..]
    } else {
        source
    };
    let even: Vec<u8> = source.iter().step_by(2).copied().collect();
    let odd: Vec<u8> = source.iter().skip(1).step_by(2).copied().collect();
    let even_crc = crc32(&even).to_le_bytes();
    let odd_crc = crc32(&odd).to_le_bytes();
    [
        even_crc[0],
        even_crc[1],
        even_crc[2],
        even_crc[3],
        odd_crc[0],
        odd_crc[1],
        odd_crc[2],
    ]
}

/// Legacy DX3-DX6 key: a fixed per-byte transform of the 12-byte key string.
pub fn legacy_key(source: &[u8; 12]) -> [u8; 12] {
    let mut key = *source;
    key[0] = !key[0];
    key[1] = key[1].rotate_right(4);
    key[2] ^= 0x8a;
    key[3] = !key[3].rotate_right(4);
    key[4] = !key[4];
    key[5] ^= 0xac;
    key[6] = !key[6];
    key[7] = !key[7].rotate_right(3);
    key[8] = key[8].rotate_right(5);
    key[9] ^= 0x7f;
    key[10] = key[10].rotate_right(4) ^ 0xd6;
    key[11] ^= 0xcc;
    key
}

pub fn is_version35(crypt_version: u16) -> bool {
    (0x015e..0x03e8).contains(&crypt_version) || crypt_version >= 0x03fc
}

pub fn is_modern_crypt_version(crypt_version: u16) -> bool {
    (331..1000).contains(&crypt_version) || crypt_version >= 1010
}

/// One archive stream cipher. `apply` XORs in place; `position` is the
/// stream offset the buffer starts at (tables use 0, file data uses the
/// file's uncompressed size, legacy DX3/4 the absolute archive offset).
#[derive(Clone)]
pub enum Cipher {
    Clear,
    Xor7([u8; 7]),
    Legacy12([u8; 12]),
    Wolf {
        key: Box<[u8; 768]>,
        /// Pre-expanded 3.5 keystream table; empty for older versions.
        expanded: Box<[u8; 512]>,
        version35: bool,
    },
    ChaCha20 {
        key: [u8; 32],
        nonce: [u8; 12],
    },
}

impl Cipher {
    pub fn wolf(key: [u8; 768], crypt_version: u16) -> Self {
        let version35 = is_version35(crypt_version);
        let mut expanded = Box::new([0u8; 512]);
        if version35 {
            for (index, slot) in expanded.iter_mut().enumerate() {
                *slot = key[index % 256] ^ ((7 * index) & 0xff) as u8;
            }
        }
        Cipher::Wolf {
            key: Box::new(key),
            expanded,
            version35,
        }
    }

    pub fn apply(&self, data: &mut [u8], position: u64) {
        match self {
            Cipher::Clear => {}
            Cipher::Xor7(key) => {
                let start = (position % 7) as usize;
                for (index, byte) in data.iter_mut().enumerate() {
                    *byte ^= key[(start + index) % 7];
                }
            }
            Cipher::Legacy12(key) => {
                let start = (position % 12) as usize;
                for (index, byte) in data.iter_mut().enumerate() {
                    *byte ^= key[(start + index) % 12];
                }
            }
            Cipher::Wolf {
                key,
                expanded,
                version35,
            } => {
                let mut low = (position % 256) as usize;
                let mut middle = ((position / 256) % 256) as usize;
                if *version35 {
                    for byte in data.iter_mut() {
                        *byte ^= expanded[low] ^ expanded[middle + 256];
                        low += 1;
                        if low == 256 {
                            low = 0;
                            middle = (middle + 1) % 256;
                        }
                    }
                } else {
                    let mut high = ((position / 0x1_0000) % 256) as usize;
                    for byte in data.iter_mut() {
                        *byte ^= key[low] ^ key[middle + 256] ^ key[high + 512];
                        low += 1;
                        if low == 256 {
                            low = 0;
                            middle += 1;
                            if middle == 256 {
                                middle = 0;
                                high = (high + 1) % 256;
                            }
                        }
                    }
                }
            }
            Cipher::ChaCha20 { key, nonce } => {
                chacha20_xor(key, nonce, data, position);
            }
        }
    }
}

fn chacha20_xor(key: &[u8; 32], nonce: &[u8; 12], data: &mut [u8], position: u64) {
    fn quarter_round(state: &mut [u32; 16], a: usize, b: usize, c: usize, d: usize) {
        state[a] = state[a].wrapping_add(state[b]);
        state[d] = (state[d] ^ state[a]).rotate_left(16);
        state[c] = state[c].wrapping_add(state[d]);
        state[b] = (state[b] ^ state[c]).rotate_left(12);
        state[a] = state[a].wrapping_add(state[b]);
        state[d] = (state[d] ^ state[a]).rotate_left(8);
        state[c] = state[c].wrapping_add(state[d]);
        state[b] = (state[b] ^ state[c]).rotate_left(7);
    }

    let mut counter = 1u32.wrapping_add((position / 64) as u32);
    let mut offset = (position % 64) as usize;
    let mut done = 0usize;
    while done < data.len() {
        let mut initial = [0u32; 16];
        initial[0] = 0x6170_7865;
        initial[1] = 0x3320_646e;
        initial[2] = 0x7962_2d32;
        initial[3] = 0x6b20_6574;
        for index in 0..8 {
            initial[4 + index] =
                u32::from_le_bytes(key[index * 4..index * 4 + 4].try_into().unwrap());
        }
        initial[12] = counter;
        for index in 0..3 {
            initial[13 + index] =
                u32::from_le_bytes(nonce[index * 4..index * 4 + 4].try_into().unwrap());
        }
        let mut state = initial;
        for _ in 0..10 {
            quarter_round(&mut state, 0, 4, 8, 12);
            quarter_round(&mut state, 1, 5, 9, 13);
            quarter_round(&mut state, 2, 6, 10, 14);
            quarter_round(&mut state, 3, 7, 11, 15);
            quarter_round(&mut state, 0, 5, 10, 15);
            quarter_round(&mut state, 1, 6, 11, 12);
            quarter_round(&mut state, 2, 7, 8, 13);
            quarter_round(&mut state, 3, 4, 9, 14);
        }
        let mut stream = [0u8; 64];
        for index in 0..16 {
            let word = state[index].wrapping_add(initial[index]);
            stream[index * 4..index * 4 + 4].copy_from_slice(&word.to_le_bytes());
        }
        let take = (64 - offset).min(data.len() - done);
        for index in 0..take {
            data[done + index] ^= stream[offset + index];
        }
        done += take;
        counter = counter.wrapping_add(1);
        offset = 0;
    }
}

fn salt_bytes(source: &[u8]) -> [u8; 128] {
    let mut salt = [0u8; 128];
    if source.is_empty() {
        return salt;
    }
    for (index, slot) in salt.iter_mut().enumerate() {
        *slot = ((index / source.len()) as u8).wrapping_add(source[index % source.len()]);
    }
    salt
}

/// Generates the 768-byte modern stream key from the 15-byte password stored
/// in the archive header reserve. `other` selects the outer-layer variant,
/// which additionally mixes in a salt derived from the mode key string.
pub fn wolf_crypt_key(
    crypt_version: u16,
    password: &[u8],
    other: bool,
    key_string: &[u8],
    pro_key: Option<[u8; 4]>,
) -> Result<[u8; 768], String> {
    if password.len() < 15 {
        return Err("modern WOLF archive password needs 15 bytes".into());
    }
    let pw = &password[..15];
    let mut key = [0u8; 768];
    let mut factors = [0u8; 3];
    let mut s3 = 0u8;
    let length = usize::from(pw[if other { 8 } else { 11 }]) / if other { 4 } else { 3 };
    for index in 0..length {
        s3 = (index as u8) ^ rotate_right8(s3 ^ pw[index % 15], if other { 2 } else { 3 });
    }
    let seed = u32::from(pw[2]) * u32::from(pw[5]) + u32::from(pw[12]) + u32::from(s3);
    let mut random = MsvcRandom::new(seed);
    factors[usize::from(s3 % 3)] = random.next() as u8;
    if !other && is_version35(crypt_version) {
        factors[1] = (random.next() % 0xfb) as u8;
    }
    for index in 0..256 {
        let random16 = random.next() & 0xffff;
        key[index] = factors[0] ^ (random.next() as u8);
        key[index + 256] = factors[1] ^ ((random16 >> 8) as u8);
        key[index + 512] = factors[2] ^ (random16 as u8);
    }
    if let Some(pro) = pro_key {
        for index in 0..128 {
            let random16 = random.next() & 0xffff;
            key[index] ^= s3 ^ pro[2] ^ ((random16 >> 8) as u8);
            key[index + 256] ^= s3 ^ pro[0] ^ (random16 as u8);
        }
    }
    if !other {
        return Ok(key);
    }
    let salt = if crypt_version == 0x015e {
        salt_bytes(b"958")
    } else {
        if key_string.is_empty() {
            return Err("modern WOLF archive key cannot be empty".into());
        }
        salt_bytes(key_string)
    };
    let mut factor = 7u32;
    if is_version35(crypt_version) {
        s3 = s3.wrapping_add(0x22);
        factor = 16;
    }
    for part in 0..3usize {
        let mut running = u32::from(s3);
        for index in 0..256usize {
            let current_salt = salt[index & 0x7f];
            let second_salt = salt[(index + part) & 0x7f];
            let current_key = key[part * 256 + index];
            let salt_xor_key = current_salt ^ current_key;
            let round = (u32::from(second_salt) | (u32::from(current_salt) << 8)) % factor;
            let mut next_key = u32::from(salt_xor_key);
            let mut skip = false;
            match round {
                1 => {
                    if second_salt % 0x0b == 0 {
                        next_key = u32::from(current_key);
                    }
                }
                2 => {
                    if current_salt % 0x1d == 0 {
                        next_key = u32::from(!salt_xor_key);
                    }
                }
                3 => {
                    if (round as usize + index) % 0x25 == 0 {
                        next_key = u32::from(second_salt ^ salt_xor_key);
                    }
                }
                4 => {
                    if (u32::from(current_salt) + u32::from(second_salt)) % 97 == 0 {
                        next_key = u32::from(current_salt) + u32::from(salt_xor_key);
                    }
                }
                5 => {
                    if (index * round as usize) % 0x7b == 0 {
                        next_key = u32::from(salt_xor_key) ^ running;
                    }
                }
                6 => {
                    if current_salt == 0xff && second_salt == 0 {
                        next_key = 0;
                        skip = true;
                    }
                }
                7 => {
                    if crypt_version >= 0x0154
                        && !(crypt_version > 0x03e8 && crypt_version < 0x03fc)
                        && ((round as usize + index) % 0x33 == 0 || crypt_version >= 0x03fc)
                    {
                        next_key ^= u32::from(current_salt);
                    }
                }
                8 => {
                    if crypt_version >= 0x0154
                        && !(crypt_version > 0x03e8 && crypt_version < 0x03fc)
                        && (current_salt % 0x1d == 0 || crypt_version >= 0x03fc)
                    {
                        next_key ^= u32::from(current_salt);
                    }
                }
                _ => {}
            }
            if (index + part) % (usize::from(current_salt % 5) + 1) == 0 {
                next_key ^= running;
            } else if skip {
                next_key = u32::from(!salt_xor_key);
            }
            key[part * 256 + index] = next_key as u8;
            running = running.wrapping_add(part as u32);
        }
    }
    Ok(key)
}

/// Modern archives store the header address fields XORed with an MSVC
/// random stream seeded from the reserve password. Symmetric.
pub fn crypt_modern_header(header: &mut [u8; 64], crypt_version: u16) {
    let password: [u8; 15] = header[49..64].try_into().unwrap();
    fn xor_u16(header: &mut [u8; 64], offset: usize, value: u32) {
        let current = u16::from_le_bytes([header[offset], header[offset + 1]]);
        let next = current ^ (value as u16);
        header[offset..offset + 2].copy_from_slice(&next.to_le_bytes());
    }
    if is_version35(crypt_version) {
        let seed = 0x0c + u32::from(password[9]) * u32::from(password[10]) + u32::from(password[3]);
        let mut random = MsvcRandom::new(seed);
        let mut offset = 8usize;
        for _ in 0..2 {
            for index in (0..4).rev() {
                xor_u16(header, offset + index * 2, random.next());
            }
            offset += 8;
        }
        let r0 = u64::from(random.next()) << 17;
        let r1 = u64::from(random.next()) << 31;
        let value0 = (r0 | r1 | u64::from(random.next())) as u32;
        let value1 = ((r0 >> 32) | (r1 >> 32)) as u32;
        for (at, value) in [(offset, value0), (offset + 4, value1)] {
            let current = u32::from_le_bytes(header[at..at + 4].try_into().unwrap());
            header[at..at + 4].copy_from_slice(&(current ^ value).to_le_bytes());
        }
        offset += 8;
        for index in (0..4).rev() {
            xor_u16(header, offset + index * 2, random.next());
        }
    } else {
        let seed = u32::from(password[0]) + u32::from(password[7]) * u32::from(password[12]);
        let mut random = MsvcRandom::new(seed);
        let mut offset = 8usize;
        for _ in 0..4 {
            for index in (0..4).rev() {
                xor_u16(header, offset + index * 2, random.next());
            }
            offset += 8;
        }
    }
}

const AES_SBOX: [u8; 256] = [
    0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
    0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
    0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
    0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
    0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
    0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
    0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
    0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
    0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
    0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
    0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
    0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
    0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
    0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
    0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
    0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16,
];

/// Modified AES-128-CTR used as the modern outer layer. The key schedule
/// deliberately deviates from standard AES; do not "fix" it.
#[derive(Clone)]
pub struct AesContext {
    round_key: [u8; 176],
    iv: [u8; 16],
}

impl AesContext {
    pub fn from_key_iv(key: &[u8; 16], iv: &[u8; 16]) -> Self {
        const RCON: [u8; 11] = [
            0x8d, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36,
        ];
        let mut round_key = [0u8; 176];
        round_key[..16].copy_from_slice(key);
        for index in 4..44 {
            let previous = (index - 1) * 4;
            let mut temp: [u8; 4] = round_key[previous..previous + 4].try_into().unwrap();
            if index % 4 == 0 {
                temp.rotate_left(1);
                temp[0] = AES_SBOX[temp[0] as usize] ^ RCON[index / 4];
                temp[1] = AES_SBOX[temp[1] as usize] >> 4;
                temp[2] = !AES_SBOX[temp[2] as usize];
                temp[3] = rotate_right8(AES_SBOX[temp[3] as usize], 7);
            }
            let target = index * 4;
            for byte in 0..4 {
                round_key[target + byte] = round_key[target + byte - 16] ^ temp[byte];
            }
        }
        Self { round_key, iv: *iv }
    }

    pub fn for_archive(crypt_version: u16, password: &[u8], pro_key: [u8; 4]) -> Self {
        let pw = &password[..15.min(password.len())];
        let mut key = [0u8; 16];
        let mut iv = [0u8; 16];
        if is_version35(crypt_version) {
            for index in 0..15usize {
                let pro = pro_key[index % 4];
                let key_index =
                    ((index * (usize::from(pro % 5) + 7)) ^ (3 * usize::from(pw[index]))) % 15;
                let iv_index = ((index * (usize::from(pro_key[(index + 1) % 4] % 7) + 0x0b))
                    ^ (5 * usize::from(pw[(index + 3) % 15])))
                    % 15;
                key[index] ^= (((index ^ usize::from(pro))
                    + (usize::from(pw[key_index]) << (index % 3)))
                    % 0xfb) as u8;
                iv[index] ^= ((usize::from(pw[iv_index] >> (index % 2))
                    + ((index * index) ^ usize::from(pro_key[(index + 2) % 4])))
                    % 0xf6) as u8;
                key[15] ^=
                    (7 * (usize::from(pw[index]) + ((index + 1) ^ usize::from(pro))) % 0xfd) as u8;
                let difference = (i32::from(pw[index])
                    - ((index * 2) ^ usize::from(pro_key[(index + 2) % 4])) as i32)
                    & 0xffff;
                iv[15] ^= (11 * difference) as u8;
            }
        } else if crypt_version == 0x03f2 {
            for index in 0..15usize {
                key[index] ^= ((usize::from(pw[(index * 7) % 15])
                    + usize::from(pro_key[index & 3]))
                    * index
                    * index) as u8;
                iv[index] ^= (usize::from(pw[(index * 11) % 15])
                    + usize::from(pro_key[(index + 2) % 4]))
                .wrapping_sub(index * index) as u8;
                key[15] ^=
                    (index * 3 + usize::from(pw[index]) + usize::from(pro_key[index & 3])) as u8;
                iv[15] ^= (index * 5
                    + usize::from(pw[index])
                    + usize::from(pro_key[(index + 2) % 4])) as u8;
            }
        } else {
            for index in 0..15usize {
                key[index] ^= ((usize::from(pw[(index * 7) % 15]) + index * index) & 0xff) as u8;
                iv[index] ^= usize::from(pw[(index * 11) % 15]).wrapping_sub(index * index) as u8;
                key[15] ^= (usize::from(pw[index]) + index * 3) as u8;
                iv[15] ^= (usize::from(pw[index]) + index * 5) as u8;
            }
        }
        key[0] ^= pro_key[0];
        iv[10] ^= pro_key[0];
        key[4] ^= pro_key[1];
        iv[1] ^= pro_key[1];
        key[8] ^= pro_key[2];
        iv[4] ^= pro_key[2];
        key[12] ^= pro_key[3];
        iv[7] ^= pro_key[3];
        Self::from_key_iv(&key, &iv)
    }

    fn block(&self, source: &[u8; 16]) -> [u8; 16] {
        fn add_round_key(state: &mut [u8; 16], round: usize, round_key: &[u8; 176]) {
            for index in 0..16 {
                state[index] ^= round_key[round * 16 + index];
            }
        }
        fn shift_rows(state: &mut [u8; 16]) {
            let temp = state[1];
            state[1] = state[5];
            state[5] = state[9];
            state[9] = state[13];
            state[13] = temp;
            state.swap(2, 10);
            state.swap(6, 14);
            let temp = state[3];
            state[3] = state[15];
            state[15] = state[11];
            state[11] = state[7];
            state[7] = temp;
        }
        fn xtime(value: u8) -> u8 {
            (value << 1) ^ (((value >> 7) & 1) * 0x1b)
        }
        fn mix_columns(state: &mut [u8; 16]) {
            for column in 0..4 {
                let offset = column * 4;
                let first = state[offset];
                let combined =
                    state[offset + 1] ^ state[offset] ^ state[offset + 2] ^ state[offset + 3];
                state[offset] ^= combined ^ xtime(state[offset + 1] ^ state[offset]);
                state[offset + 1] ^= combined ^ xtime(state[offset + 2] ^ state[offset + 1]);
                state[offset + 2] ^= combined ^ xtime(state[offset + 2] ^ state[offset + 3]);
                state[offset + 3] ^= combined ^ xtime(state[offset + 3] ^ first);
            }
        }
        let mut state = *source;
        add_round_key(&mut state, 0, &self.round_key);
        for round in 1..10 {
            for byte in state.iter_mut() {
                *byte = AES_SBOX[*byte as usize];
            }
            shift_rows(&mut state);
            mix_columns(&mut state);
            add_round_key(&mut state, round, &self.round_key);
        }
        for byte in state.iter_mut() {
            *byte = AES_SBOX[*byte as usize];
        }
        shift_rows(&mut state);
        add_round_key(&mut state, 10, &self.round_key);
        state
    }

    pub fn apply(&self, data: &mut [u8], stream_position: u64) {
        let mut block_index = stream_position / 16;
        let mut offset = (stream_position % 16) as usize;
        let mut done = 0usize;
        while done < data.len() {
            let mut counter = self.iv;
            let mut carry = block_index;
            for index in (0..16).rev() {
                if carry == 0 {
                    break;
                }
                let sum = u64::from(counter[index]) + (carry & 0xff);
                counter[index] = sum as u8;
                carry = (carry >> 8) + (sum >> 8);
            }
            let stream = self.block(&counter);
            let take = (16 - offset).min(data.len() - done);
            for index in 0..take {
                data[done + index] ^= stream[offset + index];
            }
            done += take;
            block_index += 1;
            offset = 0;
        }
    }
}

pub(crate) struct XorShift32 {
    state: u32,
}

impl XorShift32 {
    pub(crate) fn new(seed: u32) -> Self {
        Self { state: seed }
    }

    pub(crate) fn next(&mut self) -> u32 {
        self.state ^= self.state << 11;
        self.state ^= self.state >> 19;
        self.state ^= self.state << 7;
        self.state
    }
}

fn modern_body_size(
    crypt_version: u16,
    password: &[u8],
    archive_size: u64,
    pro_key: [u8; 4],
) -> u64 {
    if !is_version35(crypt_version) {
        return 0x400.min(archive_size.saturating_sub(64));
    }
    let mut seed = if crypt_version >= 1020 {
        u32::from(pro_key[0]) * u32::from(pro_key[1])
            + u32::from(password[2]) * u32::from(password[4])
            + u32::from(password[11])
    } else {
        u32::from(password[2]) * u32::from(password[4]) + u32::from(password[12])
    };
    if seed == 0 {
        seed = 1;
    }
    let mut random = XorShift32 { state: seed };
    random.next();
    if archive_size >= u64::from(random.next() % 500) + 800 {
        random.next();
    }
    let mut size = archive_size.saturating_sub(64);
    if size >= u64::from(random.next() % 500) + 800 {
        size = u64::from(random.next() % 500) + 800;
    }
    size
}

/// The modern outer layer: a generated stream over most of the file plus
/// AES-CTR over the first body block range and over the table range.
#[derive(Clone)]
pub struct ModernOuter {
    crypt_version: u16,
    archive_size: u64,
    body_size: u64,
    name_table_start: u64,
    outer: Cipher,
    aes: AesContext,
}

impl ModernOuter {
    pub fn new(
        crypt_version: u16,
        password: &[u8],
        mode_key: &[u8],
        pro_key: Option<[u8; 4]>,
        archive_size: u64,
        name_table_start: u64,
    ) -> Result<(Self, [u8; 768]), String> {
        let inner = wolf_crypt_key(crypt_version, password, false, mode_key, pro_key)?;
        let outer_key = wolf_crypt_key(crypt_version, password, true, mode_key, None)?;
        let effective_pro = pro_key.unwrap_or([0; 4]);
        Ok((
            Self {
                crypt_version,
                archive_size,
                body_size: modern_body_size(crypt_version, password, archive_size, effective_pro),
                name_table_start,
                outer: Cipher::wolf(outer_key, crypt_version),
                aes: AesContext::for_archive(crypt_version, password, effective_pro),
            },
            inner,
        ))
    }

    pub fn apply(&self, data: &mut [u8], absolute_position: u64) {
        fn intersect(
            data: &mut [u8],
            absolute_position: u64,
            start: u64,
            end: u64,
            mut transform: impl FnMut(&mut [u8], u64),
        ) {
            let data_end = absolute_position + data.len() as u64;
            let overlap_start = absolute_position.max(start);
            let overlap_end = data_end.min(end);
            if overlap_start >= overlap_end {
                return;
            }
            let local_start = (overlap_start - absolute_position) as usize;
            let local_end = (overlap_end - absolute_position) as usize;
            transform(&mut data[local_start..local_end], overlap_start);
        }
        let _ = self.crypt_version;
        intersect(
            data,
            absolute_position,
            64,
            self.archive_size.saturating_sub(64),
            |slice, position| self.outer.apply(slice, position),
        );
        intersect(
            data,
            absolute_position,
            64,
            64 + self.body_size,
            |slice, position| self.aes.apply(slice, position - 64),
        );
        let table_stream_start = self.body_size.div_ceil(16) * 16;
        intersect(
            data,
            absolute_position,
            self.name_table_start,
            self.archive_size,
            |slice, position| {
                self.aes
                    .apply(slice, table_stream_start + position - self.name_table_start)
            },
        );
    }
}

/// Key material derived from a Pro key archive.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ProMode {
    /// Legacy Pro: classic DX8 cipher with this key string (crypt 1000).
    Dx8Key(Vec<u8>),
    /// Pro ChaCha2 (crypt 0xc8).
    ChaCha { key: [u8; 32], nonce: [u8; 12] },
    /// Pro 3.x modern (crypt 1010/1020).
    Modern { key: Vec<u8>, pro_key: [u8; 4] },
}

fn derive_pro_v1_key(source: &[u8]) -> Result<Vec<u8>, String> {
    if source.len() < 0x5cb8 {
        return Err("WOLF Pro key archive is too small".into());
    }
    let mut bytes = source.to_vec();
    let mut random = MsvcRandom::new(u32::from(bytes[4]));
    for byte in bytes.iter_mut().skip(20) {
        *byte ^= (random.next() >> 12) as u8;
    }
    let key_length = usize::from(bytes[19]);
    if key_length == 0 || key_length > 63 {
        return Err("WOLF Pro archive key length is invalid".into());
    }
    let step = 0x58b1 / key_length;
    let mut key = Vec::with_capacity(key_length);
    let mut offset = 30usize;
    for _ in 0..key_length {
        let byte = *bytes
            .get(offset)
            .ok_or("WOLF Pro archive key is truncated")?;
        key.push(byte);
        offset += step;
    }
    Ok(key)
}

fn derive_pro_chacha_material(file_size: usize) -> [u8; 64] {
    let size = (file_size as u32).wrapping_sub(31);
    let remainder = size % 0x064b;
    let xor = size ^ 0x70;
    let sum = remainder.wrapping_add(152);
    let divide4 = (size / 4).wrapping_add(1285);
    let divide2 = (size / 2).wrapping_add(171);
    let data = [
        (divide4 ^ divide2) as u8,
        xor.wrapping_add(sum) as u8,
        xor.wrapping_sub(divide4) as u8,
        divide4.wrapping_mul(xor) as u8,
    ];
    let mod1 = [0x3fu8, 0xa7, 0xd2, 0x1c];
    let mod2 = [0xb4u8, 0xe1, 0x9d, 0x58];
    let mod3 = [0x6au8, 0x2b, 0x4c, 0x8e];
    let mut key = [0u8; 64];
    for (index, slot) in key.iter_mut().enumerate() {
        let part = index % 4;
        let mut value =
            data[part].wrapping_add(mod2[part]) ^ mod1[part].wrapping_add((17 * index) as u8);
        value = if index % 2 == 0 {
            rotate_right8(value, 5)
        } else {
            rotate_right8(value, 2)
        };
        *slot = !(value ^ data[part] ^ mod3[part]);
    }
    key
}

struct ProRng {
    seed1: u32,
    seed2: u32,
    counter: u32,
    data: [[u32; 256]; 32],
}

impl ProRng {
    fn new() -> Self {
        Self {
            seed1: 0,
            seed2: 0,
            counter: 0,
            data: [[0; 256]; 32],
        }
    }

    fn rng1(&mut self) -> u32 {
        let seed1 = self.seed1;
        let shifted = (seed1 << 11) ^ seed1;
        let seed_part = seed1 ^ (shifted >> 8);
        let seed = (seed1 << 11) ^ seed_part;
        let mut state = seed.wrapping_mul(1664525).wrapping_add(1013904223);
        let mut modifier = if (13u32.wrapping_mul(seed_part).wrapping_add(95)) & 1 != 0 {
            state.wrapping_mul(4)
        } else {
            state >> 3
        };
        state ^= modifier;
        if state & 0x400 != 0 {
            state ^= state << 21;
            modifier = state >> 9;
        } else {
            state ^= state.wrapping_mul(4);
            modifier = state >> 22;
        }
        state ^= modifier;
        if state & 0xfffff == 0 {
            state = state.wrapping_add(256);
        }
        self.seed1 = state;
        state
    }

    fn rng2(&mut self) -> u32 {
        let seed = self.seed1;
        let mut state = seed.wrapping_mul(1664525).wrapping_add(1013904223);
        let modifier = (seed & 7) + 1;
        if state % 3 != 0 {
            if state % 3 == 1 {
                state ^= state >> modifier;
            } else {
                state = (!state).wrapping_add(state << modifier);
            }
        } else {
            state ^= state << modifier;
        }
        if state != 0 {
            if state & 0xffff == 0 {
                state ^= 0x55aa_55aa;
            }
        } else {
            state = 0x0017_3bef;
        }
        self.seed1 = state;
        state
    }

    fn rng3(&mut self) -> u32 {
        let seed = self.seed2;
        let mut state = seed.wrapping_mul(1566083941) ^ seed.wrapping_mul(292331520);
        state = state ^ (state >> 17) ^ 32u32.wrapping_mul(state ^ (state >> 17));
        state = 69069u32.wrapping_mul(state ^ ((state ^ (state >> 11)) & 0x3fff_ffff));
        if state != 0 {
            if state & 0xffff == 0 {
                state ^= 0x59a6_f141;
            }
            if state & 0xfffff == 0 {
                state = state.wrapping_add(256);
            }
        } else {
            state = 1566083941;
        }
        self.seed2 = state;
        state
    }

    fn chain(&mut self, row: usize) {
        for position in 0..256usize {
            let random = self.rng2();
            let mut value = random ^ self.rng3();
            self.counter = self.counter.wrapping_add(1);
            if self.counter & 1 == 0 {
                value = value.wrapping_add(self.rng3());
            }
            let counter = self.counter;
            if counter % 3 == 0 {
                value ^= self.rng1().wrapping_add(3);
            }
            if counter % 7 == 0 {
                value = value.wrapping_add(self.rng3()).wrapping_add(1);
            }
            if counter & 7 == 0 {
                value = value.wrapping_mul(self.rng1());
            }
            if (position as u32).wrapping_add(self.seed1) % 5 == 0 {
                value ^= self.rng1();
            }
            if counter % 9 == 0 {
                value = value.wrapping_add(self.rng2()).wrapping_add(4);
            }
            if counter % 0x18 == 0 {
                value = value.wrapping_add(self.rng2()).wrapping_add(7);
            }
            if counter % 0x1f == 0 {
                value = value.wrapping_add(3u32.wrapping_mul(self.rng3()));
            }
            if counter % 0x3d == 0 {
                value = value.wrapping_add(self.rng3()).wrapping_add(1);
            }
            if counter % 0xa1 == 0 {
                value = value.wrapping_add(self.rng2());
            }
            if random & 0xffff == 256 {
                value = value.wrapping_add(3u32.wrapping_mul(self.rng3()));
            }
            self.data[row][position] = value;
        }
    }

    fn run_chain(&mut self, seed1: u32, seed2: u32) {
        self.seed1 = seed1;
        self.seed2 = seed2;
        self.counter = 0;
        for row in 0..32 {
            self.chain(row);
        }
    }

    fn mix_one(&mut self, initial2: u32, initial3: u32, output_index: usize, out: &mut [u8; 48]) {
        let mut value2 = initial2;
        let mut value3 = initial3;
        let mut iterations = 20usize;
        let mut index = 0usize;
        while index < iterations {
            let index1 = ((value2 ^ self.rng1()) & 0x1f) as usize;
            let index2 = ((value3 ^ self.rng2()) & 0xff) as usize;
            value3 = self.data[index1][index2];
            match (value2.wrapping_add(self.counter)) % 0x14 {
                1 => {
                    let row = ((value2.wrapping_add(5)) & 0x1f) as usize;
                    self.chain(row);
                }
                2 => value3 ^= self.rng1(),
                5 => {
                    if value2 & 0xfffff == 0 {
                        out[output_index] ^= self.rng3() as u8;
                    }
                }
                9 | 0x0e => {
                    let target = (self.rng2() % 0x30) as usize;
                    out[target] = out[target].wrapping_add(value3 as u8);
                }
                0x0b => out[output_index] ^= self.rng1() as u8,
                0x11 => iterations += 1,
                0x13 => {
                    if value2 & 0xffff == 0 {
                        out[output_index] ^= self.rng2() as u8;
                    }
                }
                _ => {}
            }
            value2 = value2.wrapping_add(self.rng3());
            if iterations > 50 {
                iterations = 50;
            }
            index += 1;
        }
        out[output_index] = out[output_index].wrapping_add(value3 as u8);
    }
}

fn derive_pro_modern_key(source: &[u8]) -> Result<(Vec<u8>, [u8; 4]), String> {
    if source.len() < 32 {
        return Err("WOLF Pro key archive is too small".into());
    }
    let mut bytes = source.to_vec();
    let data_size = bytes.len() - 31;
    let size_div = (data_size / 3) as u32;
    let value1 = size_div.wrapping_add(71).wrapping_add(size_div >> 31);
    let value2 = (data_size as u32) ^ 0x70;
    let value3 = ((data_size % 1200) as u32).wrapping_add(152);
    let value4 = (3u32.wrapping_mul(data_size as u32)).wrapping_add(85);
    let key_bytes = [
        (value4 ^ value1) as u8,
        value3.wrapping_add(value2) as u8,
        value2.wrapping_sub(value4) as u8,
        value2.wrapping_mul(value4) as u8,
    ];
    let seed_bytes = [
        value1.wrapping_add(u32::from(bytes[3])) as u8,
        value3.wrapping_add(u32::from(bytes[7])) as u8,
        value2.wrapping_add(u32::from(bytes[5])) as u8,
        value4.wrapping_add(u32::from(bytes[6])) as u8,
    ];
    let mut rng = ProRng::new();
    rng.run_chain(value1, value3);
    // AES key/IV generation re-seeds the chain from the seed bytes.
    rng.run_chain(u32::from(seed_bytes[0]), u32::from(seed_bytes[1]));
    let mut generated = [0u8; 48];
    for index in 0..48usize {
        rng.mix_one(
            (index as u32).wrapping_add(u32::from(seed_bytes[3])),
            u32::from(seed_bytes[2]).wrapping_sub(index as u32),
            index,
            &mut generated,
        );
    }
    let mut indexes: [usize; 48] = std::array::from_fn(|index| index);
    let mut random = MsvcRandom::new(u32::from(seed_bytes[1]) ^ u32::from(seed_bytes[2]));
    for index in 0..48 {
        let target = (random.next() as usize) % indexes.len();
        indexes.swap(index, target);
    }
    let mut shuffled = [0u8; 48];
    for (index, slot) in shuffled.iter_mut().enumerate() {
        *slot = generated[indexes[index]];
    }
    let aes = AesContext::from_key_iv(
        shuffled[..16].try_into().unwrap(),
        shuffled[16..32].try_into().unwrap(),
    );
    aes.apply(&mut bytes[30..30 + data_size], 0);

    fn gcd(mut left: usize, mut right: usize) -> usize {
        while right != 0 {
            (left, right) = (right, left % right);
        }
        left
    }
    let mut step =
        usize::from(bytes[4]) + ((usize::from(bytes[3]) * usize::from(bytes[6])) & 0x03ff);
    while gcd(data_size, step) > 1 {
        step += 1;
    }
    let key_length = usize::from(bytes[19]);
    if key_length == 0 || key_length > 63 {
        return Err("WOLF Pro archive key length is invalid".into());
    }
    let mut key = Vec::with_capacity(key_length);
    for index in 0..key_length {
        let offset = ((index * step) % data_size) + 30 + usize::from(bytes[7]);
        key.push(
            *bytes
                .get(offset)
                .ok_or("WOLF Pro archive key is truncated")?,
        );
    }
    Ok((key, key_bytes))
}

/// Derives Pro key material from the bytes of a sibling key archive. The
/// first byte selects the generation: `0xa0` legacy, `0xf1` ChaCha2,
/// anything else the 3.x modern derivation.
pub fn pro_mode_from_key_archive(source: &[u8]) -> Result<ProMode, String> {
    let first = *source.first().ok_or("WOLF Pro key archive is empty")?;
    match first {
        0xa0 => Ok(ProMode::Dx8Key(derive_pro_v1_key(source)?)),
        0xf1 => {
            let material = derive_pro_chacha_material(source.len());
            Ok(ProMode::ChaCha {
                key: material[..32].try_into().unwrap(),
                nonce: material[34..46].try_into().unwrap(),
            })
        }
        _ => {
            let (key, pro_key) = derive_pro_modern_key(source)?;
            Ok(ProMode::Modern { key, pro_key })
        }
    }
}

/// File names WOLF Pro uses for the key archive sitting next to the data
/// archives.
pub fn is_pro_key_archive_name(file_name: &str) -> bool {
    let lower = file_name.to_ascii_lowercase();
    let Some((stem, extension)) = lower.rsplit_once('.') else {
        return false;
    };
    matches!(
        extension,
        "wolf" | "wolfx" | "data" | "pak" | "bin" | "assets" | "content" | "res" | "resource"
    ) && matches!(stem, "game" | "list" | "data2" | "gamefile" | "basicdata2")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dx8_key_is_deterministic_and_short_sources_pad() {
        assert_eq!(dx8_key(b"BasicData"), dx8_key(b"BasicData"));
        assert_ne!(dx8_key(b"BasicData"), dx8_key(b"MapData"));
        // Short source pads with the default string, so "" and a bare
        // 3-byte prefix differ but both produce a usable key.
        assert_eq!(dx8_key(b""), dx8_key(b"DXLIBARC"));
        assert_eq!(dx8_key(b"abcd").len(), 7);
    }

    #[test]
    fn cipher_round_trips_at_offsets() {
        let ciphers = [
            Cipher::Xor7(dx8_key(b"TESTKEY")),
            Cipher::Legacy12(legacy_key(b"123456789012")),
            Cipher::wolf([7u8; 768], 0x014b),
            Cipher::wolf([9u8; 768], 0x015e),
            Cipher::ChaCha20 {
                key: [3u8; 32],
                nonce: [5u8; 12],
            },
        ];
        for cipher in ciphers {
            for position in [0u64, 1, 63, 64, 255, 4097, 1_000_000] {
                let original: Vec<u8> = (0..300u32).map(|value| (value * 37) as u8).collect();
                let mut data = original.clone();
                cipher.apply(&mut data, position);
                assert_ne!(data, original);
                cipher.apply(&mut data, position);
                assert_eq!(data, original);
            }
        }
    }

    #[test]
    fn chacha20_matches_rfc8439_block() {
        // RFC 8439 block-function example (counter 1, which is where the
        // WOLF stream starts): keystream begins 10f1e7e4 d13b5915...
        let key: [u8; 32] = std::array::from_fn(|index| index as u8);
        let nonce = [0u8, 0, 0, 9, 0, 0, 0, 0x4a, 0, 0, 0, 0];
        let mut data = [0u8; 16];
        chacha20_xor(&key, &nonce, &mut data, 0);
        assert_eq!(
            data,
            [
                0x10, 0xf1, 0xe7, 0xe4, 0xd1, 0x3b, 0x59, 0x15, 0x50, 0x0f, 0xdd, 0x1f, 0xa3, 0x20,
                0x71, 0xc4
            ]
        );
    }

    #[test]
    fn modern_header_crypt_round_trips() {
        for crypt_version in [0x014b, 0x015e, 1010, 1020] {
            let mut header = [0u8; 64];
            header[..2].copy_from_slice(b"DX");
            header[8..16].copy_from_slice(&64u64.to_le_bytes());
            header[49..64].copy_from_slice(b"0123456789abcde");
            let original = header;
            crypt_modern_header(&mut header, crypt_version);
            assert_ne!(header, original);
            crypt_modern_header(&mut header, crypt_version);
            assert_eq!(header, original);
        }
    }

    #[test]
    fn pro_key_archive_names() {
        assert!(is_pro_key_archive_name("Game.wolf"));
        assert!(is_pro_key_archive_name("basicdata2.WOLF"));
        assert!(!is_pro_key_archive_name("BasicData.wolf"));
        assert!(!is_pro_key_archive_name("Game.exe"));
    }
}

/// AES key/IV derivation for Pro data files: run the generator chain from
/// the first two seed bytes, mix 48 output bytes, then shuffle them with an
/// MSVC `rand` seeded from the middle seed bytes.
pub(crate) fn aes_key_gen(seed_bytes: [u8; 4]) -> ([u8; 16], [u8; 16]) {
    let mut rng = ProRng::new();
    rng.run_chain(u32::from(seed_bytes[0]), u32::from(seed_bytes[1]));
    let mut generated = [0u8; 48];
    for i in 0..48u32 {
        rng.mix_one(
            i.wrapping_add(u32::from(seed_bytes[3])),
            u32::from(seed_bytes[2]).wrapping_sub(i),
            i as usize,
            &mut generated,
        );
    }
    let mut indexes: [u8; 48] = std::array::from_fn(|i| i as u8);
    let mut rand = MsvcRandom::new(u32::from(seed_bytes[1] ^ seed_bytes[2]));
    for i in 0..48 {
        let j = (rand.next() % 48) as usize;
        indexes.swap(i, j);
    }
    let shuffled: [u8; 48] = std::array::from_fn(|i| generated[indexes[i] as usize]);
    let mut key = [0u8; 16];
    let mut iv = [0u8; 16];
    key.copy_from_slice(&shuffled[..16]);
    iv.copy_from_slice(&shuffled[16..32]);
    (key, iv)
}
