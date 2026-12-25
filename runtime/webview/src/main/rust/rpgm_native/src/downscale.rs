//! Area-average downscale for premultiplied RGBA pixels.
//!
//! The caller (Android `BitmapFactory` with `inSampleSize`) has already
//! subsampled during decode, so this pass only has to cover the remaining
//! fractional ratio with a quality filter instead of nearest-neighbour
//! aliasing. Channels are averaged independently, which is correct for
//! premultiplied alpha and makes the byte order inside a pixel irrelevant.
//!
//! Rows are split into bands across worker threads; a single oversized
//! parallax must not stall the WebView resource thread that requested it.

/// Largest source we accept, in pixels. Bounds the transient allocation a
/// hostile or broken asset can force (16384x16384 would be 1 GiB of RGBA).
const MAX_SOURCE_PIXELS: u64 = 96 * 1024 * 1024;
const MAX_WORKERS: usize = 4;

#[derive(Debug, PartialEq, Eq)]
pub struct DownscaleError(pub &'static str);

/// Downscales `src` (`src_w` x `src_h`, 4 bytes per pixel) to
/// `dst_w` x `dst_h`. Both destination dimensions must be smaller than or
/// equal to the source; upscaling is rejected so callers cannot turn this
/// into an accidental blow-up.
pub fn downscale_rgba(
    src: &[u8],
    src_w: u32,
    src_h: u32,
    dst_w: u32,
    dst_h: u32,
) -> Result<Vec<u8>, DownscaleError> {
    if src_w == 0 || src_h == 0 || dst_w == 0 || dst_h == 0 {
        return Err(DownscaleError("dimensions must be non-zero"));
    }
    if dst_w > src_w || dst_h > src_h {
        return Err(DownscaleError("destination must not exceed source"));
    }
    // The sampled decode upstream keeps the remaining ratio near 1; a huge
    // ratio here means the caller skipped sampling, and the u32
    // accumulators below are sized for ratios up to 8.
    if src_w > dst_w * 8 || src_h > dst_h * 8 {
        return Err(DownscaleError("downscale ratio exceeds 8"));
    }
    if u64::from(src_w) * u64::from(src_h) > MAX_SOURCE_PIXELS {
        return Err(DownscaleError("source image is too large"));
    }
    let expected = (src_w as usize)
        .checked_mul(src_h as usize)
        .and_then(|pixels| pixels.checked_mul(4))
        .ok_or(DownscaleError("source size overflow"))?;
    if src.len() != expected {
        return Err(DownscaleError("source buffer size does not match dimensions"));
    }
    if src_w == dst_w && src_h == dst_h {
        return Ok(src.to_vec());
    }

    let x_spans = spans(src_w, dst_w);
    let y_spans = spans(src_h, dst_h);
    let dst_stride = dst_w as usize * 4;
    let mut dst = vec![0u8; dst_stride * dst_h as usize];

    let workers = worker_count(dst_h);
    if workers <= 1 {
        downscale_rows(src, src_w, &x_spans, &y_spans, 0, &mut dst);
        return Ok(dst);
    }
    let rows_per_band = (dst_h as usize).div_ceil(workers);
    std::thread::scope(|scope| {
        let mut rest: &mut [u8] = &mut dst;
        let mut first_row = 0usize;
        while !rest.is_empty() {
            let band_rows = rows_per_band.min(rest.len() / dst_stride);
            let (band, tail) = rest.split_at_mut(band_rows * dst_stride);
            rest = tail;
            let x_spans = &x_spans;
            let y_spans = &y_spans;
            scope.spawn(move || {
                downscale_rows(src, src_w, x_spans, y_spans, first_row, band);
            });
            first_row += band_rows;
        }
    });
    Ok(dst)
}

fn worker_count(dst_h: u32) -> usize {
    // Thread spawn is only worth it for images that take real time; below
    // ~1M destination pixels the single-thread pass finishes in a few ms.
    if dst_h < 512 {
        return 1;
    }
    std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(1)
        .min(MAX_WORKERS)
}

/// For each destination index, the source range it covers as
/// `(first, weights)` where weights are fixed-point coverage in 1/256ths of
/// a source pixel. Precomputing keeps the inner loop integer-only.
fn spans(src_len: u32, dst_len: u32) -> Vec<(u32, Vec<u32>)> {
    let scale = f64::from(src_len) / f64::from(dst_len);
    (0..dst_len)
        .map(|dst| {
            let start = f64::from(dst) * scale;
            let end = start + scale;
            let first = start.floor() as u32;
            let last = (end.ceil() as u32).min(src_len);
            let weights = (first..last)
                .map(|src| {
                    let covered = (end.min(f64::from(src + 1)) - start.max(f64::from(src)))
                        .clamp(0.0, 1.0);
                    (covered * 256.0).round() as u32
                })
                .collect();
            (first, weights)
        })
        .collect()
}

fn downscale_rows(
    src: &[u8],
    src_w: u32,
    x_spans: &[(u32, Vec<u32>)],
    y_spans: &[(u32, Vec<u32>)],
    first_row: usize,
    dst: &mut [u8],
) {
    let src_stride = src_w as usize * 4;
    let dst_w = x_spans.len();
    let rows = dst.len() / (dst_w * 4);
    // Accumulators are u32: weights are coverage in 1/256ths, so a span
    // total is at most (ratio * 256) per axis and the weighted sum stays
    // below 255 * total_x * total_y, which fits u32 at the ratio <= 8
    // enforced by the caller-facing check.
    for row in 0..rows {
        let (src_y0, y_weights) = &y_spans[first_row + row];
        let y_total: u32 = y_weights.iter().sum();
        for (col, (src_x0, x_weights)) in x_spans.iter().enumerate() {
            let x_total: u32 = x_weights.iter().sum();
            let mut acc = [0u32; 4];
            for (dy, &wy) in y_weights.iter().enumerate() {
                if wy == 0 {
                    continue;
                }
                let src_row = (*src_y0 as usize + dy) * src_stride + *src_x0 as usize * 4;
                let pixels = &src[src_row..src_row + x_weights.len() * 4];
                for (pixel, &wx) in pixels.chunks_exact(4).zip(x_weights) {
                    if wx == 0 {
                        continue;
                    }
                    let weight = wx * wy;
                    acc[0] = acc[0] + u32::from(pixel[0]) * weight;
                    acc[1] = acc[1] + u32::from(pixel[1]) * weight;
                    acc[2] = acc[2] + u32::from(pixel[2]) * weight;
                    acc[3] = acc[3] + u32::from(pixel[3]) * weight;
                }
            }
            let total = x_total * y_total;
            let out = (row * dst_w + col) * 4;
            for channel in 0..4 {
                // Round to nearest instead of truncating toward dark.
                dst[out + channel] = ((acc[channel] + total / 2) / total).min(255) as u8;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rgba(pixels: &[[u8; 4]]) -> Vec<u8> {
        pixels.iter().flatten().copied().collect()
    }

    #[test]
    fn identity_returns_a_copy() {
        let src = rgba(&[[1, 2, 3, 4], [5, 6, 7, 8]]);
        assert_eq!(downscale_rgba(&src, 2, 1, 2, 1).unwrap(), src);
    }

    #[test]
    fn two_by_two_averages_all_channels() {
        let src = rgba(&[
            [0, 10, 20, 255],
            [100, 110, 120, 255],
            [200, 210, 220, 255],
            [255, 255, 255, 255],
        ]);
        let dst = downscale_rgba(&src, 2, 2, 1, 1).unwrap();
        assert_eq!(dst, vec![139, 146, 154, 255]);
    }

    #[test]
    fn premultiplied_alpha_does_not_bleed_transparent_rgb() {
        // Opaque red next to fully transparent (premultiplied: rgb = 0).
        let src = rgba(&[[255, 0, 0, 255], [0, 0, 0, 0]]);
        let dst = downscale_rgba(&src, 2, 1, 1, 1).unwrap();
        assert_eq!(dst, vec![128, 0, 0, 128]);
    }

    #[test]
    fn fractional_ratio_weights_edge_pixels() {
        // 3 -> 2: first output covers pixel0 fully and half of pixel1.
        let src = rgba(&[[0, 0, 0, 255], [90, 90, 90, 255], [180, 180, 180, 255]]);
        let dst = downscale_rgba(&src, 3, 1, 2, 1).unwrap();
        assert_eq!(dst[0], 30);
        assert_eq!(dst[4], 150);
    }

    #[test]
    fn constant_image_stays_constant_at_any_ratio() {
        let src = vec![77u8; 999 * 501 * 4];
        let dst = downscale_rgba(&src, 999, 501, 333, 167).unwrap();
        assert!(dst.iter().all(|&byte| byte == 77));
    }

    #[test]
    fn rejects_upscale_mismatch_and_oversize() {
        let src = rgba(&[[0, 0, 0, 0]]);
        assert!(downscale_rgba(&src, 1, 1, 2, 1).is_err());
        assert!(downscale_rgba(&src, 2, 2, 1, 1).is_err());
        assert!(downscale_rgba(&src, 0, 1, 0, 1).is_err());
        let huge = vec![0u8; 16];
        assert!(downscale_rgba(&huge, 20_000, 20_000, 4_096, 4_096).is_err());
    }

    #[test]
    fn multithreaded_bands_match_single_thread_result() {
        // Height >= 512 takes the threaded path; compare against a manual
        // single-band run over the same spans.
        let (src_w, src_h, dst_w, dst_h) = (640u32, 1024u32, 320u32, 512u32);
        let mut src = vec![0u8; (src_w * src_h * 4) as usize];
        for (index, byte) in src.iter_mut().enumerate() {
            *byte = ((index * 31 + index / 7) % 251) as u8;
        }
        let threaded = downscale_rgba(&src, src_w, src_h, dst_w, dst_h).unwrap();
        let x_spans = spans(src_w, dst_w);
        let y_spans = spans(src_h, dst_h);
        let mut single = vec![0u8; (dst_w * dst_h * 4) as usize];
        downscale_rows(&src, src_w, &x_spans, &y_spans, 0, &mut single);
        assert_eq!(threaded, single);
    }

    #[test]
    #[ignore = "timing probe; run with --ignored --nocapture"]
    fn bench_large_parallax() {
        let (src_w, src_h) = (8192u32, 4096u32);
        let mut src = vec![0u8; (src_w * src_h * 4) as usize];
        for (index, byte) in src.iter_mut().enumerate() {
            *byte = (index % 251) as u8;
        }
        for (dst_w, dst_h) in [(4096, 2048), (2048, 1024)] {
            let started = std::time::Instant::now();
            let dst = downscale_rgba(&src, src_w, src_h, dst_w, dst_h).unwrap();
            println!(
                "{src_w}x{src_h} -> {dst_w}x{dst_h}: {:?} ({} bytes)",
                started.elapsed(),
                dst.len()
            );
        }
    }
}
