//! Theora (OGV) video decoding for video pictures.
//!
//! OGV is the format the WOLF editor recommends for video, and Android
//! has no Theora codec, so the picture is decoded here with `theora_nrp`
//! (a pure-Rust port of libtheora) and handed to the Kotlin overlay as
//! packed RGBA frames. The Vorbis/Opus audio track of the same file goes
//! through [`crate::audio`] as before; the overlay keeps the two in step
//! on one clock. WMA stays undecodable: it is not a WOLF video format
//! and its decoders are LGPL.

use std::fs::File;
use std::io::{self, BufReader, Cursor, Read, Seek, SeekFrom};
use std::path::Path;

use theora_nrp::{ColorMatrix, OgvReader};

/// Frame-size ceiling: 2560x1440. A larger picture is rejected at open
/// (the overlay then falls back to the audio track alone) instead of
/// allocating an unbounded RGBA buffer from a corrupt header. WOLF
/// video is normally at or below the game's own resolution.
pub const MAX_PIXELS: u64 = 2560 * 1440;

/// Where the container bytes come from: an archive entry already in
/// memory, or a loose file streamed from disk so a long movie is never
/// read whole into a Java byte array first.
enum Source {
    Memory(Cursor<Vec<u8>>),
    File(BufReader<File>),
}

impl Read for Source {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            Source::Memory(cursor) => cursor.read(buf),
            Source::File(file) => file.read(buf),
        }
    }
}

impl Seek for Source {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        match self {
            Source::Memory(cursor) => cursor.seek(pos),
            Source::File(file) => file.seek(pos),
        }
    }
}

/// One decoded frame's place on the video timeline.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameInfo {
    /// 0-based frame index in the stream.
    pub index: i64,
    /// Presentation time in milliseconds: when the frame becomes due.
    /// Theora granule times name a frame's end, so this is derived
    /// from the index and the stream's frame rate instead.
    pub pts_ms: i64,
    /// The packet was a dropped frame; the picture is unchanged.
    pub duplicate: bool,
}

/// An opened OGV video stream, decoding one RGBA frame at a time.
pub struct TheoraVideo {
    reader: OgvReader<Source>,
    width: u32,
    height: u32,
    fps_numerator: u32,
    fps_denominator: u32,
    matrix: ColorMatrix,
    rgba: Vec<u8>,
    duration_ms: Option<i64>,
}

impl TheoraVideo {
    /// Opens video bytes from a `.wolf` archive entry.
    pub fn open_bytes(bytes: Vec<u8>) -> Result<Self, String> {
        Self::open(Source::Memory(Cursor::new(bytes)))
    }

    /// Opens a loose video file, streaming it from disk.
    pub fn open_file(path: &Path) -> Result<Self, String> {
        let file =
            File::open(path).map_err(|error| format!("video {}: {error}", path.display()))?;
        Self::open(Source::File(BufReader::new(file)))
            .map_err(|error| format!("video {}: {error}", path.display()))
    }

    fn open(source: Source) -> Result<Self, String> {
        let mut reader = OgvReader::open_with_max_pixels(source, MAX_PIXELS)
            .map_err(|error| error.to_string())?;
        let (width, height) = reader.picture_dimensions();
        if width == 0 || height == 0 || u64::from(width) * u64::from(height) > MAX_PIXELS {
            return Err(format!(
                "OGV picture {width}x{height} is outside the supported size"
            ));
        }
        let info = reader.info();
        // A zero frame rate is undefined in Theora; pace such a stream
        // at a plain 30 fps rather than dividing by it.
        let (fps_numerator, fps_denominator) =
            if info.fps_numerator == 0 || info.fps_denominator == 0 {
                (30, 1)
            } else {
                (info.fps_numerator, info.fps_denominator)
            };
        let matrix = ColorMatrix::for_info(info);
        // Scans the container tail and restores the read position, so
        // playback still starts at the first frame.
        let duration_ms = reader
            .duration_seconds()
            .ok()
            .flatten()
            .filter(|seconds| seconds.is_finite() && *seconds >= 0.0)
            .map(|seconds| (seconds * 1000.0).round() as i64);
        let rgba = vec![0u8; width as usize * height as usize * 4];
        Ok(Self {
            reader,
            width,
            height,
            fps_numerator,
            fps_denominator,
            matrix,
            rgba,
            duration_ms,
        })
    }

    pub fn width(&self) -> u32 {
        self.width
    }

    pub fn height(&self) -> u32 {
        self.height
    }

    pub fn fps_numerator(&self) -> u32 {
        self.fps_numerator
    }

    pub fn fps_denominator(&self) -> u32 {
        self.fps_denominator
    }

    /// Total duration in milliseconds, when the container states one.
    pub fn duration_ms(&self) -> Option<i64> {
        self.duration_ms
    }

    /// Milliseconds one frame stays on screen, at least 1.
    pub fn frame_duration_ms(&self) -> i64 {
        (i64::from(self.fps_denominator) * 1000 / i64::from(self.fps_numerator)).max(1)
    }

    /// The last decoded frame as packed RGBA, `width * height * 4` bytes.
    pub fn rgba(&self) -> &[u8] {
        &self.rgba
    }

    /// Decodes the next frame into [`Self::rgba`]. `Ok(None)` at the
    /// end of the stream; the previous frame stays in the buffer, so
    /// the caller can keep showing it as WOLF does.
    pub fn next_frame(&mut self) -> Result<Option<FrameInfo>, String> {
        let stride = self.width as usize * 4;
        let matrix = self.matrix;
        let (fps_numerator, fps_denominator) = (self.fps_numerator, self.fps_denominator);
        // The decoded frame borrows the reader, so convert it before
        // touching the rest of `self` again.
        let mut rgba = std::mem::take(&mut self.rgba);
        let decoded = match self.reader.next_video_frame() {
            Ok(Some(frame)) => {
                let converted = frame
                    .picture_rgba_with_matrix(&mut rgba, stride, matrix)
                    .map_err(|error| error.to_string());
                converted.map(|()| {
                    Some(FrameInfo {
                        index: frame.frame,
                        pts_ms: (i128::from(frame.frame.max(0))
                            * i128::from(fps_denominator)
                            * 1000
                            / i128::from(fps_numerator)) as i64,
                        duplicate: frame.duplicate,
                    })
                })
            }
            Ok(None) => Ok(None),
            Err(error) => Err(error.to_string()),
        };
        self.rgba = rgba;
        decoded
    }

    /// Seeks so the next decoded frame is the one due at `ms`
    /// (keyframe bisection, then decode forward). Seeking past the
    /// end lands on the last frame, after which decoding ends.
    pub fn seek_ms(&mut self, ms: i64) -> Result<(), String> {
        self.reader
            .seek_to_time(ms.max(0) as f64 / 1000.0)
            .map(|_| ())
            .map_err(|error| error.to_string())
    }

    /// Back to the first frame, for `_loop.` videos.
    pub fn rewind(&mut self) -> Result<(), String> {
        self.seek_ms(0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 48x32, 10 fps, one second of solid red with a 440 Hz Opus track,
    /// generated with ffmpeg's libtheora/libopus encoders:
    /// `color=c=red:size=48x32:rate=10:duration=1` + `sine=440`,
    /// `-c:v libtheora -q:v 1 -g 4 -c:a libopus -b:a 12k`.
    const FIXTURE_B64: &str = concat!(
        "T2dnUwACAAAAAAAAAADhOYU8AAAAABn4dcUBKoB0aGVvcmEDAgEAAwACAAAwAAAgAAAAAAAKAAAA",
        "AQAAAQAAAQAAAAAYwE9nZ1MAAgAAAAAAAAAAbyVnUQAAAAA74jWrARNPcHVzSGVhZAEBOAGAPgAA",
        "AAAAT2dnUwAAAAAAAAAAAADhOYU8AQAAAP4GPzQOP////////////////5CBdGhlb3JhDQAAAExh",
        "dmY2My4xNi4xMDABAAAAHwAAAGVuY29kZXI9TGF2YzYzLjI0LjEwMCBsaWJ0aGVvcmGCdGhlb3Jh",
        "vs0o97nNaxi1qUlKEHOc5jGMUpSkIQgxjGIQhCEIQAAAAAAAAAAAABFtrlNnksj8VhL8eDlbbOYq",
        "9WirVCgTKSRaEP55OZuNZlMJeLJVKZOJJIIZCHw8HY4Go0GAvFYqFAkEYiEIfDwcDIYCwUCIOBUW",
        "2uU2eSyPxWEvx4OVts5ir1aKtUKBMpJFoQ/nk5m41mUwl4slUpk4kkghkIfDwdjgajQYC8VioUCQ",
        "RiIQh8PBwMhgLBQIg4FAsPDw8PDw8PDw8PDw8PDw8PDw8PDw8PDw8PDw8PDw8PDw8PDw8PDw8PDw",
        "8PDw8PDw8PDw8PDw8PDw8PDw8PDw8PDwwMDxIUFBUNDQ4REhUVFA4ODxIUFRUVDhARExQVFRUQER",
        "QVFRUVFRITFBUVFRUVFBUVFRUVFRUVFRUVFRUVFRAMCxAUGRscDQ0OEhUcHBsODRAUGRwcHA4QEx",
        "YbHR0cERMZHBweHh0UGBscHR4eHRscHR0eHh4eHR0dHR4eHh0QCwoQGCgzPQwMDhMaOjw3Dg0QGC",
        "g5RTgOERYdM1dQPhIWJTpEbWdNGCM3QFFocVwxQE5XZ3l4ZUhcX2JwZGdjExMTExMTExMTExMTEx",
        "MTExMTExMTExMTExMTExMTExMTExMTExMTExMTExMTExMTExMTExMTExMTExMTExMTExISFRkaGh",
        "oaEhQWGhoaGhoVFhkaGhoaGhkaGhoaGhoaGhoaGhoaGhoaGhoaGhoaGhoaGhoaGhoaGhoaGhoaGh",
        "oREhYfJCQkJBIUGCIkJCQkFhghJCQkJCQfIiQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJC",
        "QkJCQkJCQkERIYL2NjY2MSFRpCY2NjYxgaOGNjY2NjL0JjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2",
        "NjY2NjY2NjY2NjY2NjYxUVFRUVFRUVFRUVFRUVFRUVFRUVFRUVFRUVFRUVFRUVFRUVFRUVFRUVFR",
        "UVFRUVFRUVFRUVFRUVFRUVFRUVFRUSEhIVFxgZGxISFRcYGRscEhUXGBkbHB0VFxgZGxwdHRcYGR",
        "scHR0dGBkbHB0dHR4ZGxwdHR0eHhscHR0dHh4eERERFBcaHCARERQXGhwgIhEUFxocICIlFBcaHC",
        "AiJSUXGhwgIiUlJRocICIlJSUpHCAiJSUlKSogIiUlJSkqKhAQEBQYHCAoEBAUGBwgKDAQFBgcIC",
        "gwQBQYHCAoMEBAGBwgKDBAQEAcICgwQEBAYCAoMEBAQGCAKDBAQEBggIAHxeXHR9XtzsPy+usBpm",
        "J3yFG8HVE3tyzEW6jjfAfuUSRL3BsZL61VI0zK7F2IQJyMHtHUyXzmG1qw2MqlK8+3cPyTuIaZld",
        "i7EEL5FHhqtQbGS8fnLuYldHtHknCfdVSEGK5qn3VUiuxoIzlNKD2jzruSHAytZjb5w/ivC8EvO3",
        "/Ccdph7R51JExgLq1mZTUGu+GS0hR/aBehTxscy7I0DuUHtHnXKbbXewVwUqjAi+JP+LRaxyD7hE",
        "O5tf7iFpGwzFlaA3TkrkUPdvOpL1VJUI8zhOlazYLjeKEV2BpIHJ4oe7dd//ZMby2CkHs8C06zuO",
        "LFZjD4DKjkaNRNLJtf/UpbnZHFh8HycE0sm0eC3gM+roFlYEWmPJlf/UpbkJrR687AbURf8D2Pl9",
        "CbmE7PpbYK1wJpZNdMUB5k7vVUiAJNfr3L1OJpdqDc6zYRLUNwsrDT/FHkd+cKqSlAXRnWTEo1+F",
        "lYvJyaXaR524cxCHce5sH+ltRSgIrnDF61lFlY8kX9t3ITbUfZiMw6E/+mS2GopQI4RZWbrz7Unm",
        "ftqERLmw6Fpk904LmPiRz3UVUiysXyh974Daif/XpnhGIpBlwxTc2i4703hgC+tZqIDqHht8uqFO",
        "K1uecnaI9JVE0kf5pkYT5hfOrsCH86dxbYrn0ApqaWhw5RhNK9ok81yMN8wauYb2k5XYxuAj2/cH",
        "cQJntEsnnVSnMyfQLWG4Dzs2Cib2WSJrDe3nK8VmYOXUemS4/4+KqVrCAPr2MBPk3GvaLpzCLK1z",
        "AeErYom9kj0LWb/hVSKXxG87/J3GaCwV3N2AakxtR7LJE06LWTmExvqFVIy5Os4T/G4OEYTFDbX2",
        "XTuxXaQbl84SeRYfCCpSRu8LQ/YpPK1jiccuokNzcMwaUNtfZpcr/hS4nGLNoiRkhNLtrcc3nfvg",
        "+tWVgohw/3GXUFQqpDtoCaXaTWjm4Zw3wD60/PUcXVhWeYTtzLHgUiJQDaaXWTSFf0cHuXi0w75H",
        "1isxZx/kCe5vUFldSncJ7iMEzbWXSTKFwX++DoUZ4drfjkxi/gFVJyJMmGPkBu4PYrR18hdziMoB",
        "trNpLneu/WViqkhWvZ9yBw+jHi79ZWdF8nbkYYg0bazZyqMohVS3AZtG2uWMt30JA4eF7BRN+IrF",
        "aTs6WvZ0fIgqUuB6MRtqyaZ0YX92G6FWtT3EaLoeSyCb/7kHDzXdPeYnJE2ohgZ1iylVkXNDp2E0",
        "snsf59haHxD5wxvMtz87R68ziytcaOkQJpdpPaMCmozgtFq+A+cft5wNFBIStptffMLgRxd85Vll",
        "SlizdQh8ywpVH7qGAXMeG9ZZaXgSpm2smkefJ47RPaJw+upVHLINEqZtrJ7G/vB2iUZ+HWHC2wrg",
        "bmMM4gfP+VNQtQzjs9oGY0mbayyZOr6yxd4cGOCKPcbk/67lBUUgZDbVM0zloY4duoqyxD8eIz2S",
        "9xaN0K0XqBk0zNtcWE0/aBXYU1CL46k5H5L7dG84FVI6v4TmGPI+tCGjv9AM0QbapE0ukeXpZWXe",
        "binc84W/ARZQ3QHK8JBNK210zjwfu2NBZWTveqhS+GJINtUrSbPKiFu4deh+YRor/Fdgn5Wru0FQ",
        "3qUwB2ui4Len3ohLyQzNtUrSbJjh/4cp1Eaysb1KUPAR9CRewYshtqmaZy/+wDlOuoLfq3ixF2PK",
        "VTgkL0rAbamUzTPG5PaIUXMA9fKP1lZG763HlSkW/SOfSBCsrIwXkzJpmwNtcbv+oh2nS0cbiM5C",
        "6YvMGWJpm21ot9kVQFI67sVpSf/4hcRN/BSPYTSjqAnYcH+Xw3uMWfNZYERIStptY+/L1tQqpLjL",
        "vwIwTSttdJM0VF/wfuvXDDFBuW2KyHmcVUhGSEppM21zovcscCHz4HbKL+0e9cbie6xXAAoxv/T8",
        "wKahau8BIMzSZtrLlhEj7sK0L3o4+3G50MTJMaZttZVGCS9HypqIDz6ssJ+3txbwfxQjcTyfOYlV",
        "JAhPf7Sysd9RuAoDbVk0zxYTL5bvBuP064GmbbUwoZY3zSRoDk9l+hKqRE8trWHfXAgSOJSFydf9",
        "7lVJZWRCc+G2qhheuMsWmfszy2MHXvFKp9aCgDbVK0mkzjx5Ib7kD92wZRCfyxXuKakDh1CPE/Ku",
        "wF8d3y1QYEglaTG2ueWMTd67/FNQ7+dWwD0ji5WVnm5C/L0jBiNtZSZpnlcT0cBZWRdQqagjfLi8",
        "Mpmmco21xwkcraIDzd6P5++AjcpH0/qqkb+QEJR3EcWKwuSrxpm21MJmWP9vQbxegtf/d8eFlYJV",
        "wyxaZm2qZhfPRyk6IEcKqkpRm7vqIgJHFhW5JQumYX/jbUyxaZ/KFs/h7DUVUoCMWVjjfslciZRO",
        "bav/hli0zLrWF/XpE8khEDy1TUENzn8nMCQTNMzbWXLHuwr3CiNFf84deg6/TkgNtTKZpnKxwvuq",
        "UwDxz8KIrdyxx6rO44RTUQ+lvPhARqEhKGmbbUwmZY33bh/3xYrJ/nUQRgGWLTM21TML7pf0/3Ky",
        "tTUIfIDdEkUWvXDrsenJQtP5gyxaZm2q5hfP3ugqKXjiwjVukvyFFIN4ySGIgHA6DHBnkWzr7kz4",
        "10f7cqO/Syt5KqpG8ZJDEQDgdBjgzyLZ19yZ8a6P9uVHfpZW8lVUjeMkhiIBwOgxwZ5Fs6+5M+Nd",
        "H+3Kjv0sreSqqRVScJ+oARLwTNMzbWXKRjhD4srFvL70XdkdH+4LY4alL1y/oFlcB5uFyQwYjKZp",
        "mbay3z8HfyLoD+fnylUsrB9RF63hQHBIXpRpm21JmWOF3aNb0FlZytfT+EbhJ239IEJ0fpQwmZYr",
        "zTNtrdREpqKTyIH09Hbjn0K7I4BuLT8ZYtMyZheba3S9SQ1CFE9WV0qkA3keAfJl9060a6P9jHBn",
        "lLy7cKOoyBCjJAlF1rC8mUTnfT/6xWDbVzwZYtM9/fIlVJVSgIxZWON+yVyJlE5tq/+GWLTMutYX",
        "9ekTySFPZ2dTAAAAAAAAAAAAAG8lZ1EBAAAAgekniwE+T3B1c1RhZ3MNAAAATGF2ZjYzLjE2LjEw",
        "MAEAAAAdAAAAZW5jb2Rlcj1MYXZjNjMuMjQuMTAwIGxpYm9wdXNPZ2dTAABAAAAAAAAAAOE5hTwC",
        "AAAAFJNHiQEKBgR9ggddClKIAE9nZ1MAAEMAAAAAAAAA4TmFPAMAAADxCDaPAwAAAE9nZ1MAAEAB",
        "AAAAAAAA4TmFPAQAAACYv8YQAQoGBH2CB10KUogAT2dnUwAAQwEAAAAAAADhOYU8BQAAADVrTJkD",
        "AAAAT2dnUwAAQAIAAAAAAADhOYU8BgAAALy0URoBCgYEfYIHXQpSiABPZ2dTAACAuwAAAAAAAG8l",
        "Z1ECAAAA7WVFxjI0KzEmMC4yLCgkLyglKx8lKSIcGhsYKhchKxwnKh0eGx0aHhoaHhseHxwbGx0e",
        "GR4dHkiCW11sVrf0AAGP9pdibIZjZc0ieAAyQlODmBuj2+J/qXXzx5SYAoxhBRyqafy4VvGnwhFI",
        "pIhXrJiFA1wFp1Sko6uMb+F380I1EIhRPIiZDnjWDKCwmxR+a91uIgpASJwbUlOqSHyW0zCIbBPS",
        "Ek1Axrc9RwdsNZbsEPTccs9O4I218Vd5Fcn/2BpQMJlYzUicG1JWziIpfwjf0EWO1fgk9+CG4qfM",
        "pgeomrYirQpg9+AJh/DgSJwbUbQcv6Z0xkqWxhUtH8IXSnrGR7H+wKnixk3iWOF4rpvqlRw9AK8p",
        "xpVX4cynSJwbUlbOIgGgivut9siiE/SDGEDFs6qP8Wo1GeVEnXGKtgdAbWGqZj1EaHNbgEicG1G0",
        "HL+ot/rJF0i+MwhuJFK0D/u4b0idzEwggTpAl5ol827sPZABEbYzqCT9C/hQSJwbUlbOI3Z7OzlK",
        "yk1Cpzn/0EHaN8SZ9n7VFYo5uIGLhZPQSCtbxIdhZ6lInBtSVs4f6hFGjS3n2UIluz4ESZc+KvrU",
        "r2/Soerfccr75AsF5qOCSJxBAFW2UzEFBocFbVjxeEiEXMz0pVLA4cCYrmZk7BNnRbQQSJyTl2ba",
        "UfHJe4rFm8umdeci5e4yYZEfYiDJJrFJ7QT3PXOJ2gplV3y80djXMUBInJOSVs4f6xeGR0TcdpgH",
        "MJaThCvdQxJbEO5bbyxjG/BZTJQ8YI+ASJyTklbOI3ZywyC6jIIcjY+ppcbQQmBbo/EPnuREJSNv",
        "Mu+gkEick5JWziIqRNaPbwmfGWx0NYbCoONU5Qq8WuxJ61xaygGPpjMLYuyIq3hInJOSVs4jdnK7",
        "LABZqR1s1f8qVHaRD7t5GasGSn7gSJyTl2baV3ZXi1flI5cqNIce6akxI76FQ9KEETXW9YXZj1f7",
        "0UicnBfBOlONFuWgwtnF9codIGi3nTZtCZ3DXKgXCIbaXiDHVm+aBgPCSJ1o+XhcjBR54lVNTlrp",
        "WjVWpew6jl5H0J9oZDfO89y/gEidaPl4XII1rj+7zFqaW2/z0GxnBCaVYVyZVH5InWj5eFyH7NwU",
        "zNHJkKLH41qXeDO7rqzls0idaQdLfnkTgXzC4Q7e23bZPnFJXxkjLA8ZIEidYTSANkM7RkGiMmEe",
        "I7lb8eAifv5GaUifKCIZKd+bLm3y5wrFpgr60qEGNbOL5JX6bO7hd+RmgmYLq1TP79RgcEif+pLZ",
        "/R9dPxcwo+55iZA1yv9PTtd4SJ/Dy9eV5VTF9iCGs/7SwHVvE+RAa16IlNxukaSQLr1OSKBvp//B",
        "jYFUBSr6LyOLBpm17r1Scsv8v4jASt+VKLWSLrhYhyP5Zz/HuEif8fSANkM86z6znacUHARPVwqY",
        "aeusKd1zxn9IoG+n/8GNgVQId8do2bIB/LStWgsA1AxCi3lyND9SqUb9Z1OTG5BIoG+n/8GNgVQF",
        "KwGBtNrG3HWBO9ZJXnPsex8UqMPVAyWfiom0C5qa1hhIoFe36vYj+da92db3Giw2yo/9StOnLr6y",
        "bohdeEg5viHccnDDmIDy8fqyHmrlWDjIu0+SEYAl7Yszc0g5viHccoTQSYopwzQM/pl/JJAb/Vxa",
        "Pe4ERUg5viHccne8JWaaBGGyqd94rWM9RpmQaTYMn+MISDm+IdxyfcPxwCDJak8TBOG9QKDYp1BX",
        "Y0RIOb4h3HKFxgq5cKPUefxCx7A0wDKLLv1dWsJ+HchIOb4h3HJvmZL0NGuUGwqsnC31YPtmJa2l",
        "SUg5viHccn2cf5QIIjAeLuYEyExkxqneqbG3SDm+Idxyd6GvMF9ME/txOy7dvqYGdd4XAeLlrINQ",
        "SDm+IdxyfTTGAQELP4Ty90IS5Fqbv8I/RScQSDm+Idxyhhi1I1xpzXIjt8v0rjcAXhnOCvPlxfGA",
        "SDm+IdxycSOpVXr+j5C6GLY8bRwzqdrTiDMfh1uISEg5viHccoTJafTsArjXRXLlYEKKvulxNbOv",
        "AtVIOb4h3HJ2j0X4hZY4Gm2rD5S4G6M3vwywGXBIOb4h3HKETttq7x9bIsFx3pIPl+W72pschoBI",
        "Ob4h3HJxmKypgTgXz/TJemBFJi4iRdxclZp2YEg5viHccnEne0ytIGbmVicbe3Hs0IyFVg0cwG0w",
        "gEg5viHccm/sv1N/aE4mr1mUS4MqOKRFX5tIOb4h3HJ3oa8wX0wT+3E7Lt2+pgZ13hcB4uWsg1BI",
        "Ob4h3HJ+ghlEmff531rdSUOoTJap+H7qISBCKEg5viHccn82j/fqN1iCRG1v4HeNLn9hiBwXDKPF",
        "EE9nZ1MABEECAAAAAAAA4TmFPAcAAADYw3adAQBPZ2dTAAS4vAAAAAAAAG8lZ1EDAAAAVLLfpwEW",
        "SAYmWIZQ+sfeT6BDk0jCwD/fDby7YA==",
    );

    fn fixture() -> Vec<u8> {
        fn value(byte: u8) -> u32 {
            match byte {
                b'A'..=b'Z' => u32::from(byte - b'A'),
                b'a'..=b'z' => u32::from(byte - b'a') + 26,
                b'0'..=b'9' => u32::from(byte - b'0') + 52,
                b'+' => 62,
                b'/' => 63,
                _ => 0,
            }
        }
        let bytes: Vec<u8> = FIXTURE_B64.bytes().filter(|b| *b != b'=').collect();
        let mut out = Vec::with_capacity(bytes.len() * 3 / 4);
        for chunk in bytes.chunks(4) {
            let mut acc = 0u32;
            for (i, byte) in chunk.iter().enumerate() {
                acc |= value(*byte) << (18 - 6 * i);
            }
            out.push((acc >> 16) as u8);
            if chunk.len() > 2 {
                out.push((acc >> 8) as u8);
            }
            if chunk.len() > 3 {
                out.push(acc as u8);
            }
        }
        out
    }

    #[test]
    fn decodes_every_frame_with_pts_and_pixels() {
        let mut video = TheoraVideo::open_bytes(fixture()).unwrap();
        assert_eq!((video.width(), video.height()), (48, 32));
        assert_eq!((video.fps_numerator(), video.fps_denominator()), (10, 1));
        assert_eq!(video.frame_duration_ms(), 100);
        assert_eq!(video.duration_ms(), Some(1000));
        let mut pts = Vec::new();
        while let Some(frame) = video.next_frame().unwrap() {
            pts.push(frame.pts_ms);
            let rgba = video.rgba();
            assert_eq!(rgba.len(), 48 * 32 * 4);
            // Solid red, opaque: exact values depend on the encoder's
            // quantisation, the channel order does not.
            assert!(rgba[0] > 200, "red channel {}", rgba[0]);
            assert!(rgba[1] < 60, "green channel {}", rgba[1]);
            assert!(rgba[2] < 60, "blue channel {}", rgba[2]);
            assert_eq!(rgba[3], 255);
        }
        assert_eq!(pts, (0..10).map(|i| i * 100).collect::<Vec<_>>());
        // End of stream keeps the last frame in the buffer.
        assert!(video.next_frame().unwrap().is_none());
        assert!(video.rgba()[0] > 200);
    }

    #[test]
    fn seek_and_rewind_land_on_the_due_frame() {
        let mut video = TheoraVideo::open_bytes(fixture()).unwrap();
        video.seek_ms(500).unwrap();
        let frame = video.next_frame().unwrap().unwrap();
        assert_eq!((frame.index, frame.pts_ms), (5, 500));
        video.rewind().unwrap();
        let frame = video.next_frame().unwrap().unwrap();
        assert_eq!((frame.index, frame.pts_ms), (0, 0));
        // Past the end: lands on the last frame, then decoding ends,
        // and seeking back still works.
        video.seek_ms(60_000).unwrap();
        assert_eq!(video.next_frame().unwrap().unwrap().pts_ms, 900);
        assert!(video.next_frame().unwrap().is_none());
        video.seek_ms(200).unwrap();
        assert_eq!(video.next_frame().unwrap().unwrap().pts_ms, 200);
    }

    #[test]
    fn audio_track_of_the_same_file_still_decodes() {
        // The overlay plays this track next to the picture; the video
        // demuxer skipping it must not be the only path that sees it.
        let audio = crate::audio::decode_bytes(&fixture(), Some("ogv")).unwrap();
        assert!(audio.frames() > 0);
    }

    #[test]
    fn non_theora_and_truncated_input_fail_cleanly() {
        assert!(TheoraVideo::open_bytes(Vec::new()).is_err());
        assert!(TheoraVideo::open_bytes(b"not an ogg file".to_vec()).is_err());
        let mut truncated = fixture();
        truncated.truncate(64);
        assert!(TheoraVideo::open_bytes(truncated).is_err());
    }
}
