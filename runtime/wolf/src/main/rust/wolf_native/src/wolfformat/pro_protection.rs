//! Pro inner protection for `BasicData` files, plus the older v2.0 file
//! encryption loose deployments may carry.
//!
//! Behaviour follows the public MIT descriptions in UberWolf/unwolf; the code
//! here is an independent implementation. A protected file is recognised by
//! `data[1] == 0x50`; the generation byte at offset 5 selects the scheme:
//!
//! - below `0x55` (and `0x56`): Pro 3.1. Three MSVC `rand` XOR passes with
//!   strides 1, 2 and 5, seeded from clear header bytes. The decrypted body
//!   holds a key block before the content. Two storage forms exist (body-only
//!   XOR as the game loads it, whole-file XOR as the editor stores it), so
//!   both are offered as candidates and the parser keeps the one that parses.
//! - `0x55`/`0x56`: Pro 3.3. An MT19937 XOR layer from offset 10, then the
//!   modified AES-CTR over the first bytes of the 143-byte header region.
//!   Content follows the 143-byte header.
//! - from `0x57`: Pro 3.5. A xorshift XOR layer from offset 10, then
//!   AES-CTR keyed by the Wolf SHA-512 of a dynamic plus per-file static
//!   salt. The 143-byte header is replaced by the plain magic.
//!
//! A nonzero indicator byte without the Pro marker is the v2.0 scheme: the
//! 10-byte header stays clear and gives the XOR seeds, the rest is the
//! content in Shift-JIS.
//!
//! Database `.project` sidecars carry no marker; they are XORed with the low
//! byte of each MSVC `rand` draw, seeded from the matching `.dat` key block
//! (Pro 3.1) or with seed 0 (Pro 3.5). [`Unprotected::project_seed`] carries
//! that seed to the database loader.

use super::archive_crypt::{aes_key_gen, AesContext, MsvcRandom, XorShift32};
use super::bounded::{FormatError, Result};
use super::container::WolfContainer;

/// Which `BasicData` file is being unprotected; salts and seed positions
/// differ per kind.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProFileKind {
    GameDat,
    CommonEvent,
    DataBase,
    TileSetData,
}

impl ProFileKind {
    fn seed_indices(self) -> [usize; 3] {
        match self {
            Self::GameDat => [0, 8, 6],
            _ => [0, 3, 9],
        }
    }

    fn static_salt(self) -> &'static [u8] {
        match self {
            Self::GameDat => b"basicD1",
            Self::CommonEvent => b"Commo2",
            Self::DataBase => b"DBase4",
            Self::TileSetData => b"TilesetA",
        }
    }

    /// Plain 10-byte header for this kind. Pro generations are UTF-8; the
    /// v2.0 scheme is Shift-JIS.
    fn magic(self, v3: bool) -> [u8; 10] {
        let version = if v3 { 0x55 } else { 0x00 };
        match self {
            Self::GameDat => [0x00, 0x57, 0x00, 0x00, 0x4F, 0x4C, 0x00, 0x46, 0x4D, version],
            Self::CommonEvent => [0x00, 0x57, 0x00, 0x00, 0x4F, 0x4C, version, 0x46, 0x43, 0x00],
            Self::DataBase | Self::TileSetData => {
                [0x00, 0x57, 0x00, 0x00, 0x4F, 0x4C, version, 0x46, 0x4D, 0x00]
            }
        }
    }
}

/// One plain-file candidate produced from a protected input.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Unprotected {
    pub data: Vec<u8>,
    /// Seed for the matching `.project` XOR, when the scheme defines one.
    pub project_seed: Option<u32>,
}

const HEADER_SIZE: usize = 143;
const AES_OFFSET: usize = 20;
const KEY_LEN_OFFSET: usize = 15;
const KEY_OFFSET: usize = 19;

/// True when `data` (notice prefix already stripped) is a plain dat file.
fn is_plain(data: &[u8]) -> bool {
    data.len() >= 2 && data[0] == 0 && data[1] == 0x57
}

/// Generation byte of a Pro-protected file, if it carries the marker.
fn pro_generation(data: &[u8]) -> Option<u8> {
    (data.len() > 5 && data[1] == 0x50).then(|| data[5])
}

/// Returns plain-file candidates for `data`. Plain files yield themselves;
/// protected files yield one candidate per storage form, most likely first.
/// The caller parses candidates in order and keeps the first that succeeds.
pub fn unprotect_candidates(data: &[u8], kind: ProFileKind) -> Result<Vec<Unprotected>> {
    let data = WolfContainer::strip_notice_prefix(data);
    if is_plain(data) || data.is_empty() {
        return Ok(vec![Unprotected {
            data: data.to_vec(),
            project_seed: None,
        }]);
    }
    match pro_generation(data) {
        Some(generation) if generation >= 0x57 => Ok(vec![unprotect_v35(data, kind)?]),
        Some(generation) if (0x55..0x57).contains(&generation) => {
            Ok(vec![unprotect_v33(data, kind)?])
        }
        Some(_) => unprotect_v1(data, kind),
        None if data[0] != 0 => Ok(vec![unprotect_v20(data, kind)?]),
        None => Ok(vec![Unprotected {
            data: data.to_vec(),
            project_seed: None,
        }]),
    }
}

/// XORs a `.project` sidecar with the low byte of each MSVC `rand` draw.
pub fn xor_project(data: &mut [u8], seed: u32) {
    let mut rand = MsvcRandom::new(seed);
    for byte in data {
        *byte ^= rand.next() as u8;
    }
}

fn xor_v20(data: &mut [u8], seeds: [u8; 3]) {
    for (seed, step) in seeds.into_iter().zip([1usize, 2, 5]) {
        let mut rand = MsvcRandom::new(u32::from(seed));
        for byte in data.iter_mut().step_by(step) {
            *byte ^= (rand.next() >> 12) as u8;
        }
    }
}

fn seeds_of(data: &[u8], kind: ProFileKind) -> [u8; 3] {
    kind.seed_indices().map(|i| data[i])
}

fn plain_with(kind: ProFileKind, v3: bool, content: &[u8], project_seed: Option<u32>) -> Unprotected {
    let mut data = kind.magic(v3).to_vec();
    data.extend_from_slice(content);
    Unprotected { data, project_seed }
}

fn unprotect_v20(data: &[u8], kind: ProFileKind) -> Result<Unprotected> {
    if data.len() < 10 {
        return Err(FormatError("encrypted WOLF data file too short".into()));
    }
    let mut body = data[10..].to_vec();
    xor_v20(&mut body, seeds_of(data, kind));
    Ok(plain_with(kind, false, &body, None))
}

/// Pro 3.1: the decrypted stream holds five bytes, a key length, the key,
/// then the content starting at the revision byte.
fn v1_candidate(decrypted: &[u8], kind: ProFileKind, old_size: usize) -> Option<Unprotected> {
    if decrypted.len() < KEY_OFFSET {
        return None;
    }
    let key_len = u32::from_le_bytes(
        decrypted[KEY_LEN_OFFSET..KEY_OFFSET].try_into().ok()?,
    ) as usize;
    let content_start = KEY_OFFSET.checked_add(key_len)?;
    if content_start >= decrypted.len() {
        return None;
    }
    // Sign-extended, matching the editor's cast through a signed byte.
    let project_seed = decrypted[KEY_OFFSET] as i8 as i32 as u32;
    let mut candidate = plain_with(
        kind,
        true,
        &decrypted[content_start..],
        Some(project_seed),
    );
    if kind == ProFileKind::GameDat {
        update_game_dat_size(&mut candidate.data, old_size);
    }
    Some(candidate)
}

fn unprotect_v1(data: &[u8], kind: ProFileKind) -> Result<Vec<Unprotected>> {
    if data.len() < KEY_OFFSET {
        return Err(FormatError("Pro v1 data file too short".into()));
    }
    let seeds = seeds_of(data, kind);
    let mut candidates = Vec::new();

    // Game form: clear 10-byte header, XOR over the body only.
    let mut body = data[10..].to_vec();
    xor_v20(&mut body, seeds);
    let mut game_form = data[..10].to_vec();
    game_form.extend_from_slice(&body);
    if let Some(candidate) = v1_candidate(&game_form, kind, data.len()) {
        candidates.push(candidate);
    }

    // Editor form: XOR over the whole file, seed bytes stored clear.
    let mut whole = data.to_vec();
    xor_v20(&mut whole, seeds);
    if let Some(candidate) = v1_candidate(&whole, kind, data.len()) {
        if !candidates.contains(&candidate) {
            candidates.push(candidate);
        }
    }

    // A v2.0 file can carry 0x50 at offset 1 by chance; keep it as a
    // last-resort candidate so the parser can still recognise it.
    if let Ok(candidate) = unprotect_v20(data, kind) {
        candidates.push(candidate);
    }

    if candidates.is_empty() {
        return Err(FormatError("Pro v1 data file has an invalid key length".into()));
    }
    Ok(candidates)
}

fn unprotect_v33(data: &[u8], kind: ProFileKind) -> Result<Unprotected> {
    if data.len() <= HEADER_SIZE {
        return Err(FormatError("Pro v3.3 data file too short".into()));
    }
    let mut bytes = data.to_vec();
    let mut mt = Mt19937::new(gen_mt_seed(seeds_of(&bytes, kind)));
    let rounds: [u32; 128] = std::array::from_fn(|_| mt.next_u32());
    for (i, byte) in bytes.iter_mut().enumerate().skip(10) {
        *byte ^= rounds[i % 128] as u8;
    }
    let k = [bytes[11], bytes[12], bytes[13], bytes[14]];
    let d7 = bytes[7];
    let seed_bytes = [
        d7.wrapping_add(k[0].wrapping_mul(3)),
        k[1] ^ k[2],
        k[3] ^ d7,
        k[2].wrapping_add(d7).wrapping_sub(k[0]),
    ];
    let (key, iv) = aes_key_gen(seed_bytes);
    let aes = AesContext::from_key_iv(&key, &iv);
    let end = AES_OFFSET + (bytes.len() - AES_OFFSET).min(326);
    aes.apply(&mut bytes[AES_OFFSET..end], 0);
    Ok(plain_with(kind, true, &bytes[HEADER_SIZE..], None))
}

fn gen_mt_seed(seeds: [u8; 3]) -> u32 {
    let x = (u32::from(seeds[0]) << 16) | (u32::from(seeds[1]) << 8) | u32::from(seeds[2]);
    let y = (x << 13) ^ x;
    let z = (y >> 17) ^ y;
    z ^ (z << 5)
}

fn unprotect_v35(data: &[u8], kind: ProFileKind) -> Result<Unprotected> {
    if data.len() < HEADER_SIZE {
        return Err(FormatError("Pro v3.5 data file too short".into()));
    }
    let old_size = data.len();
    let mut bytes = data.to_vec();
    xor_v35_stream(&mut bytes, kind);

    let mut rand = MsvcRandom::new(u32::from(bytes[12]));
    let mut aes_size = bytes.len() - AES_OFFSET;
    // The original draws twice: once for the test, once for the size.
    if aes_size >= (rand.next() % 126 + 200) as usize {
        aes_size = aes_size.min((rand.next() % 126 + 200) as usize);
    }

    let (key, iv) = v35_key(&bytes, kind);
    let aes = AesContext::from_key_iv(&key, &iv);
    aes.apply(&mut bytes[AES_OFFSET..AES_OFFSET + aes_size], 0);

    let mut candidate = plain_with(kind, true, &bytes[HEADER_SIZE..], Some(0));
    if kind == ProFileKind::GameDat {
        update_game_dat_size(&mut candidate.data, old_size);
    }
    Ok(candidate)
}

fn xor_v35_stream(data: &mut [u8], kind: ProFileKind) {
    let indices = kind.seed_indices();
    let seed = (0x0B << 24)
        | (u32::from(data[indices[0]]) << 16)
        | (u32::from(data[indices[1]]) << 8)
        | u32::from(data[indices[2]]);
    // Seeding steps the generator once; the state is then signed.
    let mut rn = XorShift32::new(seed).next() as i32;
    for byte in data.iter_mut().skip(10) {
        let v1 = (((rn << 15) ^ rn) >> 21) ^ (rn << 15) ^ rn;
        rn = (v1 << 9) ^ v1;
        *byte ^= (rn % 0xF9) as u8;
    }
}

fn v35_key(data: &[u8], kind: ProFileKind) -> ([u8; 16], [u8; 16]) {
    let (d0, d1, d2) = (data[7], data[11], data[13]);
    let dynamic = [
        ((u32::from(d0) + 2 * u32::from(d1)) % 0xF6) as u8,
        d2 ^ data[14],
        d0 ^ data[12],
        d0.wrapping_add(d2).wrapping_sub(d1),
    ]
    .map(|c| if c == 0 { 1 } else { c });
    let mut password = dynamic.to_vec();
    password.extend_from_slice(kind.static_salt());
    let digest = wolf_sha512_hex(&password);
    let bytes = digest.as_bytes();
    let mut key = [0u8; 16];
    let mut iv = [0u8; 16];
    key.copy_from_slice(&bytes[12..28]);
    iv.copy_from_slice(&bytes[73..89]);
    (key, iv)
}

/// `Game.dat` stores its file size minus one after the header strings;
/// splicing the protected header out changes the size, so rewrite the field
/// when it can be located. Best effort: the parser tolerates its absence
/// only when the stored value still fits, so a miss surfaces as a parse
/// error on the candidate rather than silent corruption.
fn update_game_dat_size(bytes: &mut [u8], old_size: usize) {
    fn read(bytes: &[u8], off: usize) -> Option<usize> {
        bytes
            .get(off..off + 4)
            .map(|s| u32::from_le_bytes([s[0], s[1], s[2], s[3]]) as usize)
    }
    let mut off = 10usize;
    let Some(block) = read(bytes, off) else { return };
    off += block + 4;
    off += 4;
    for _ in 0..4 {
        let Some(len) = read(bytes, off) else { return };
        off += len + 4;
    }
    let target = old_size.wrapping_sub(1);
    loop {
        let Some(value) = read(bytes, off) else { return };
        if value == target {
            break;
        }
        off += value + 4;
        if off >= bytes.len() {
            return;
        }
    }
    let new = (bytes.len() as u32).wrapping_sub(1);
    bytes[off..off + 4].copy_from_slice(&new.to_le_bytes());
}

/// MT19937, bit-identical to C++ `std::mt19937`.
struct Mt19937 {
    state: [u32; 624],
    index: usize,
}

impl Mt19937 {
    fn new(seed: u32) -> Self {
        let mut state = [0u32; 624];
        state[0] = seed;
        for i in 1..624 {
            state[i] = 1812433253u32
                .wrapping_mul(state[i - 1] ^ (state[i - 1] >> 30))
                .wrapping_add(i as u32);
        }
        Self { state, index: 624 }
    }

    fn next_u32(&mut self) -> u32 {
        if self.index >= 624 {
            self.twist();
        }
        let mut y = self.state[self.index];
        self.index += 1;
        y ^= y >> 11;
        y ^= (y << 7) & 0x9D2C_5680;
        y ^= (y << 15) & 0xEFC6_0000;
        y ^= y >> 18;
        y
    }

    fn twist(&mut self) {
        for i in 0..624 {
            let y = (self.state[i] & 0x8000_0000) | (self.state[(i + 1) % 624] & 0x7FFF_FFFF);
            let mut next = self.state[(i + 397) % 624] ^ (y >> 1);
            if y & 1 != 0 {
                next ^= 0x9908_B0DF;
            }
            self.state[i] = next;
        }
        self.index = 0;
    }
}

/// SHA-512 with the Wolf modifications: custom initial state, the choice
/// term XORed with `e >> 3` each round, and each working variable XORed
/// with a constant before it is added back into the state. Returns the
/// lowercase hex digest.
fn wolf_sha512_hex(message: &[u8]) -> String {
    const K: [u64; 80] = [
        0x428a2f98d728ae22, 0x7137449123ef65cd, 0xb5c0fbcfec4d3b2f, 0xe9b5dba58189dbbc,
        0x3956c25bf348b538, 0x59f111f1b605d019, 0x923f82a4af194f9b, 0xab1c5ed5da6d8118,
        0xd807aa98a3030242, 0x12835b0145706fbe, 0x243185be4ee4b28c, 0x550c7dc3d5ffb4e2,
        0x72be5d74f27b896f, 0x80deb1fe3b1696b1, 0x9bdc06a725c71235, 0xc19bf174cf692694,
        0xe49b69c19ef14ad2, 0xefbe4786384f25e3, 0x0fc19dc68b8cd5b5, 0x240ca1cc77ac9c65,
        0x2de92c6f592b0275, 0x4a7484aa6ea6e483, 0x5cb0a9dcbd41fbd4, 0x76f988da831153b5,
        0x983e5152ee66dfab, 0xa831c66d2db43210, 0xb00327c898fb213f, 0xbf597fc7beef0ee4,
        0xc6e00bf33da88fc2, 0xd5a79147930aa725, 0x06ca6351e003826f, 0x142929670a0e6e70,
        0x27b70a8546d22ffc, 0x2e1b21385c26c926, 0x4d2c6dfc5ac42aed, 0x53380d139d95b3df,
        0x650a73548baf63de, 0x766a0abb3c77b2a8, 0x81c2c92e47edaee6, 0x92722c851482353b,
        0xa2bfe8a14cf10364, 0xa81a664bbc423001, 0xc24b8b70d0f89791, 0xc76c51a30654be30,
        0xd192e819d6ef5218, 0xd69906245565a910, 0xf40e35855771202a, 0x106aa07032bbd1b8,
        0x19a4c116b8d2d0c8, 0x1e376c085141ab53, 0x2748774cdf8eeb99, 0x34b0bcb5e19b48a8,
        0x391c0cb3c5c95a63, 0x4ed8aa4ae3418acb, 0x5b9cca4f7763e373, 0x682e6ff3d6b2b8a3,
        0x748f82ee5defb2fc, 0x78a5636f43172f60, 0x84c87814a1f0ab72, 0x8cc702081a6439ec,
        0x90befffa23631e28, 0xa4506cebde82bde9, 0xbef9a3f7b2c67915, 0xc67178f2e372532b,
        0xca273eceea26619c, 0xd186b8c721c0c207, 0xeada7dd6cde0eb1e, 0xf57d4f7fee6ed178,
        0x06f067aa72176fba, 0x0a637dc5a2c898a6, 0x113f9804bef90dae, 0x1b710b35131c471b,
        0x28db77f523047d84, 0x32caab7b40c72493, 0x3c9ebe0a15c9bebc, 0x431d67c49c100d4c,
        0x4cc5d4becb3e42b6, 0x597f299cfc657e2a, 0x5fcb6fab3ad6faec, 0x6c44198c4a475817,
    ];
    let mut state: [u64; 8] = [
        0x123456789ABCDEF0,
        0xFEDCBA9876543210,
        0x0F1E2D3C4B5A6978,
        0x89ABCDEF01234567,
        0x13579BDF02468ACE,
        0xF0E1D2C3B4A59687,
        0x5A6B7C8D9E0F1A2B,
        0x1A2B3C4D5E6F7890,
    ];

    let bit_len = (message.len() as u128) * 8;
    let mut padded = message.to_vec();
    padded.push(0x80);
    while padded.len() % 128 != 112 {
        padded.push(0);
    }
    padded.extend_from_slice(&bit_len.to_be_bytes());

    for block in padded.chunks_exact(128) {
        let mut w = [0u64; 80];
        for i in 0..16 {
            w[i] = u64::from_be_bytes(block[i * 8..i * 8 + 8].try_into().unwrap());
        }
        for i in 16..80 {
            let s0 = w[i - 15].rotate_right(1) ^ w[i - 15].rotate_right(8) ^ (w[i - 15] >> 7);
            let s1 = w[i - 2].rotate_right(19) ^ w[i - 2].rotate_right(61) ^ (w[i - 2] >> 6);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = state;
        for i in 0..80 {
            let s1 = e.rotate_right(14) ^ e.rotate_right(18) ^ e.rotate_right(41);
            let ch = ((e & f) ^ (!e & g)) ^ (e >> 3);
            let temp1 = h
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(28) ^ a.rotate_right(34) ^ a.rotate_right(39);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);
            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        for (slot, value) in state.iter_mut().zip([a, b, c, d, e, f, g, h]) {
            *slot = slot.wrapping_add(value ^ 0x123456789ABCDEF0);
        }
    }

    let mut hex = String::with_capacity(128);
    for word in state {
        hex.push_str(&format!("{word:016x}"));
    }
    hex
}

#[cfg(test)]
mod tests {
    use super::*;

    fn content() -> Vec<u8> {
        // Revision byte plus recognisable body.
        let mut v = vec![0xC3];
        v.extend((0..600u32).map(|i| (i * 7 + 3) as u8));
        v
    }

    #[test]
    fn plain_files_pass_through() {
        let mut plain = ProFileKind::DataBase.magic(true).to_vec();
        plain.extend_from_slice(&content());
        let candidates = unprotect_candidates(&plain, ProFileKind::DataBase).unwrap();
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].data, plain);
        assert_eq!(candidates[0].project_seed, None);
    }

    #[test]
    fn v20_body_round_trips() {
        let mut file = vec![0x11, 1, 2, 0x33, 4, 5, 6, 7, 8, 0x99];
        let mut body = content();
        xor_v20(&mut body, [0x11, 0x33, 0x99]);
        file.extend_from_slice(&body);
        let candidates = unprotect_candidates(&file, ProFileKind::CommonEvent).unwrap();
        let mut expected = ProFileKind::CommonEvent.magic(false).to_vec();
        expected.extend_from_slice(&content());
        assert_eq!(candidates[0].data, expected);
    }

    #[test]
    fn v1_game_form_round_trips_with_project_seed() {
        let key = b"sample-key";
        let mut body = vec![0u8; 5];
        body.extend_from_slice(&(key.len() as u32).to_le_bytes());
        body.extend_from_slice(key);
        body.extend_from_slice(&content());
        xor_v20(&mut body, [0x11, 0x33, 0x99]);
        let mut file = vec![0x11, 0x50, 2, 0x33, 4, 0x54, 6, 7, 8, 0x99];
        file.extend_from_slice(&body);

        let candidates = unprotect_candidates(&file, ProFileKind::DataBase).unwrap();
        let mut expected = ProFileKind::DataBase.magic(true).to_vec();
        expected.extend_from_slice(&content());
        assert_eq!(candidates[0].data, expected);
        assert_eq!(candidates[0].project_seed, Some(b's' as i8 as i32 as u32));
    }

    #[test]
    fn v1_whole_file_form_is_a_candidate() {
        let key = b"sample-key";
        let mut plain = vec![0u8; KEY_OFFSET];
        plain[0] = 0x11;
        plain[3] = 0x33;
        plain[9] = 0x99;
        plain[KEY_LEN_OFFSET..KEY_OFFSET]
            .copy_from_slice(&(key.len() as u32).to_le_bytes());
        plain.extend_from_slice(key);
        plain.extend_from_slice(&content());
        let mut file = plain.clone();
        xor_v20(&mut file, [0x11, 0x33, 0x99]);
        for i in [0, 3, 9] {
            file[i] = plain[i];
        }
        file[1] = 0x50;
        file[5] = 0x54;

        let candidates = unprotect_candidates(&file, ProFileKind::DataBase).unwrap();
        let mut expected = ProFileKind::DataBase.magic(true).to_vec();
        expected.extend_from_slice(&content());
        assert!(candidates.iter().any(|c| c.data == expected));
    }

    #[test]
    fn v33_round_trips() {
        let kind = ProFileKind::CommonEvent;
        let mut file = vec![0u8; HEADER_SIZE];
        file[1] = 0x50;
        file[5] = 0x55;
        for (i, byte) in file.iter_mut().enumerate().skip(6) {
            *byte = (i * 13) as u8;
        }
        file.extend_from_slice(&content());
        // Encrypt: AES region first (keys from the clear header), then MT.
        let k = [file[11], file[12], file[13], file[14]];
        let d7 = file[7];
        let seed_bytes = [
            d7.wrapping_add(k[0].wrapping_mul(3)),
            k[1] ^ k[2],
            k[3] ^ d7,
            k[2].wrapping_add(d7).wrapping_sub(k[0]),
        ];
        let (key, iv) = aes_key_gen(seed_bytes);
        let aes = AesContext::from_key_iv(&key, &iv);
        let end = AES_OFFSET + (file.len() - AES_OFFSET).min(326);
        aes.apply(&mut file[AES_OFFSET..end], 0);
        let mut mt = Mt19937::new(gen_mt_seed(seeds_of(&file, kind)));
        let rounds: [u32; 128] = std::array::from_fn(|_| mt.next_u32());
        for (i, byte) in file.iter_mut().enumerate().skip(10) {
            *byte ^= rounds[i % 128] as u8;
        }

        let candidates = unprotect_candidates(&file, kind).unwrap();
        let mut expected = kind.magic(true).to_vec();
        expected.extend_from_slice(&content());
        assert_eq!(candidates[0].data, expected);
    }

    #[test]
    fn v35_round_trips_for_each_kind() {
        for kind in [
            ProFileKind::GameDat,
            ProFileKind::CommonEvent,
            ProFileKind::DataBase,
            ProFileKind::TileSetData,
        ] {
            let mut file = vec![0u8; HEADER_SIZE];
            file[1] = 0x50;
            file[5] = 0x57;
            for (i, byte) in file.iter_mut().enumerate().skip(6) {
                *byte = (i * 13) as u8;
            }
            file.extend_from_slice(&content());
            // Encrypt: keys from the clear header, AES, then xorshift.
            let mut rand = MsvcRandom::new(u32::from(file[12]));
            let mut aes_size = file.len() - AES_OFFSET;
            if aes_size >= (rand.next() % 126 + 200) as usize {
                aes_size = aes_size.min((rand.next() % 126 + 200) as usize);
            }
            let (key, iv) = v35_key(&file, kind);
            let aes = AesContext::from_key_iv(&key, &iv);
            aes.apply(&mut file[AES_OFFSET..AES_OFFSET + aes_size], 0);
            xor_v35_stream(&mut file, kind);

            let candidates = unprotect_candidates(&file, kind).unwrap();
            let mut expected = kind.magic(true).to_vec();
            expected.extend_from_slice(&content());
            assert_eq!(candidates[0].data, expected, "{kind:?}");
            assert_eq!(candidates[0].project_seed, Some(0));
        }
    }

    #[test]
    fn mt19937_matches_the_reference_sequence() {
        // First outputs of std::mt19937 seeded with 5489.
        let mut mt = Mt19937::new(5489);
        assert_eq!(mt.next_u32(), 3499211612);
        assert_eq!(mt.next_u32(), 581869302);
        assert_eq!(mt.next_u32(), 3890346734);
    }

    #[test]
    fn project_xor_is_an_involution() {
        let mut data = b"project sidecar".to_vec();
        xor_project(&mut data, 0);
        assert_ne!(data, b"project sidecar");
        xor_project(&mut data, 0);
        assert_eq!(data, b"project sidecar");
    }

    #[test]
    fn rejects_truncated_protected_files() {
        let mut file = vec![0u8; 40];
        file[1] = 0x50;
        file[5] = 0x57;
        assert!(unprotect_candidates(&file, ProFileKind::DataBase).is_err());
        file[5] = 0x55;
        assert!(unprotect_candidates(&file, ProFileKind::DataBase).is_err());
    }
}
