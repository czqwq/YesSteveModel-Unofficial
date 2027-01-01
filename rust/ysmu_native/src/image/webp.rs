//! WebP (VP8L lossless) to PNG normalisation for model textures.
//!
//! Reference: upstream normalises every shipped texture to PNG before it becomes a client-side
//! texture (`natives/image/Image.java` + `YSMClientMapper`). The Java path for WebP is the vendored
//! decoder (`rip.ysm.imagestream.webp.WebpDecoder`), which decodes into a `BufferedImage`, then the
//! caller reads `int[]` ARGB out of it and re-encodes a PNG. This module performs the same
//! transformation without the Java image objects: decode the RIFF/VP8L container with `image-webp`
//! into one Rust buffer, then hand that buffer to the `png` crate with the decoded colour type.
//!
//! Only **lossless, non-animated** WebP is handled here:
//!
//! * lossy VP8 (and VP8X containers carrying VP8/ALPH) stay on the Java decoder, because the two
//!   decoders' chroma upsampling would not match and the model admission path must not change pixels;
//! * animated WebP is declined for the same reason the Java texture path never asked for a frame index;
//! * dimensions follow the PNG limit (`> 0`, `<= 4096`) so the caller's "texture too large" handling
//!   is unchanged.
//!
//! The output is an 8-bit PNG that decodes back to the decoder's pixels (unmultiplied alpha) exactly.
//! The colour type follows the decoded samples: RGBA8 as soon as one sample is not fully opaque, RGB8
//! only when every decoded alpha byte is 255. It is never taken from the VP8L `alpha_is_used` hint,
//! which RFC 9649 §3.4 defines as advisory - the Java reference decoder ignores it too, so a stream
//! that clears the hint can still carry transparency. `rust/parity` compares the pixels with
//! `WebpDecoder#read` + `getRGB`.

use std::io::Cursor;

use image_webp::WebPDecoder;
use jni::objects::{JByteArray, JClass};
use jni::sys::{jbyteArray, jint};
use jni::JNIEnv;
use png::{BitDepth, ColorType, Encoder};

use crate::jni_util;

use super::{compression_for, zeroed_bytes, MAX_DIMENSION};

/// Alpha flag of the VP8X header's feature byte (`image-webp` reads it as `has_alpha` for VP8X).
const VP8X_ALPHA_FLAG: u8 = 0x10;
/// `alpha_is_used` hint inside the VP8L header: bit 28 of the little-endian header, byte 3.
const VP8L_ALPHA_HINT: u8 = 0x10;

/// Byte offsets of the container fields that carry a lossless image's "alpha is used" hint.
struct AlphaHints {
    /// Feature-flags byte of a still VP8X container.
    vp8x_flags: Option<usize>,
    /// First byte after the 0x2f signature of the VP8L payload.
    vp8l_header: Option<usize>,
}

impl AlphaHints {
    /// Turns both hints on. The bitstream itself is untouched: these are container metadata.
    fn set(&self, source: &mut [u8]) {
        if let Some(flags) = self.vp8x_flags {
            source[flags] |= VP8X_ALPHA_FLAG;
        }
        if let Some(header) = self.vp8l_header {
            source[header + 3] |= VP8L_ALPHA_HINT;
        }
    }
}

/// Walks the RIFF chunks of a lossless still and records where its alpha hints live.
///
/// Returns `None` when no VP8L payload can be found (nothing here could force the alpha channel on, so
/// the input has to stay on the Java decoder). Malformed/truncated envelopes also return `None`; the
/// decoder rejects those independently, and a decline is always safe.
fn alpha_hints(source: &[u8]) -> Option<AlphaHints> {
    if source.len() < 12 || &source[..4] != b"RIFF" || &source[8..12] != b"WEBP" {
        return None;
    }
    let mut hints = AlphaHints { vp8x_flags: None, vp8l_header: None };
    let mut offset = 12usize;
    while offset.checked_add(8)? <= source.len() {
        let kind = source.get(offset..offset + 4)?;
        let size = u32::from_le_bytes(source.get(offset + 4..offset + 8)?.try_into().ok()?) as usize;
        let data_start = offset.checked_add(8)?;
        let data_end = data_start.checked_add(size)?;
        let data = source.get(data_start..data_end)?;
        match kind {
            b"VP8X" if data.len() >= 10 && hints.vp8x_flags.is_none() => hints.vp8x_flags = Some(data_start),
            b"VP8L" if data.len() >= 5 && data[0] == 0x2f && hints.vp8l_header.is_none() => {
                hints.vp8l_header = Some(data_start + 1)
            }
            _ => {}
        }
        offset = data_end.checked_add(size & 1)?;
    }
    hints.vp8l_header?;
    Some(hints)
}

/// Opens a WebP only if this module can reproduce its pixels: lossless, still, within the texture
/// bound. Lossy upsampling and animation stay on the Java decoder, exactly as before.
fn open_lossless(source: &[u8]) -> Option<WebPDecoder<Cursor<&[u8]>>> {
    let mut decoder = WebPDecoder::new(Cursor::new(source)).ok()?;
    let (width, height) = decoder.dimensions();
    if width == 0 || height == 0 || width > MAX_DIMENSION || height > MAX_DIMENSION {
        return None;
    }
    if decoder.is_animated() || decoder.is_lossy() {
        return None;
    }
    Some(decoder)
}

/// Decodes a VP8L lossless WebP and re-encodes it as PNG, or `None` when the input is outside this
/// module's contract (lossy, animated, oversized, malformed/truncated, no locatable VP8L payload) or
/// encoding failed.
///
/// `level` is the deflate effort hint, see [`compression_for`](super::compression_for).
pub fn webp_to_png(source: &[u8], level: i32) -> Option<Vec<u8>> {
    if source.is_empty() {
        return None;
    }

    let decoder = open_lossless(source)?;
    // `image-webp` sizes its output from the VP8L alpha hint, and then drops the alpha channel when the
    // hint says the image is opaque. The hint is advisory (RFC 9649 §3.4) and the Java reference
    // decoder ignores it, so a cleared hint must not change a single sample: force it on in a private
    // copy and let the decoded samples decide the colour type. The caller's bytes are never modified.
    let mut forced = Vec::new();
    let mut decoder = if decoder.has_alpha() {
        decoder
    } else {
        let hints = alpha_hints(source)?;
        forced.try_reserve_exact(source.len()).ok()?;
        forced.extend_from_slice(source);
        hints.set(&mut forced);
        open_lossless(&forced)?
    };
    if !decoder.has_alpha() {
        return None;
    }

    let (width, height) = decoder.dimensions();
    let pixels = (width as usize).checked_mul(height as usize)?;
    let expected = pixels.checked_mul(4)?;
    if decoder.output_buffer_size() != Some(expected) {
        return None;
    }

    // Decode straight into the buffer the encoder consumes. `read_image` requires exactly
    // `output_buffer_size()` bytes and returns an error (not a panic) for truncated bitstreams.
    let mut rgba = zeroed_bytes(expected)?;
    decoder.read_image(&mut rgba).ok()?;

    // Only an image whose every decoded sample is opaque may lose its alpha channel.
    let opaque = rgba.chunks_exact(4).all(|pixel| pixel[3] == 255);
    let image_data: &[u8] = if opaque {
        // Pack RGBA to RGB in place: pixel i moves from 4i..4i+3 to 3i..3i+3, always backwards, so no
        // sample is overwritten before it is read.
        for index in 0..pixels {
            let source = index * 4;
            rgba.copy_within(source..source + 3, index * 3);
        }
        rgba.truncate(pixels.checked_mul(3)?);
        &rgba
    } else {
        &rgba
    };

    let mut encoded = Vec::new();
    let mut encoder = Encoder::new(&mut encoded, width, height);
    encoder.set_color(if opaque { ColorType::Rgb } else { ColorType::Rgba });
    encoder.set_depth(BitDepth::Eight);
    encoder.set_compression(compression_for(level));
    let mut writer = encoder.write_header().ok()?;
    writer.write_image_data(image_data).ok()?;
    writer.finish().ok()?;
    Some(encoded)
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeImages_encodeWebpAsPngNative<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    source: JByteArray<'local>,
    level: jint,
) -> jbyteArray {
    let encoded = jni_util::guard(&mut env, None::<JByteArray<'local>>, |env| {
        // Borrow the compressed payload from the Java heap: the source is already in memory and this
        // pass never calls back into Java while the borrow is alive. The PNG output is the only copy.
        let png = jni_util::with_bytes(env, &source, |input| webp_to_png(input, level))?;
        match png {
            Some(bytes) => Ok(Some(jni_util::new_bytes(env, &bytes)?)),
            None => Ok(None),
        }
    });
    encoded
        .map(|array| array.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use std::path::{Path, PathBuf};

    use image_webp::{ColorType as WebpColorType, WebPDecoder, WebPEncoder};
    use png::{ColorType, Decoder};

    use super::webp_to_png;
    use crate::image::decode_png;

    /// Uncompressed pixels for the synthetic lossless fixtures.
    struct Fixture {
        width: u32,
        height: u32,
        color: WebpColorType,
        data: Vec<u8>,
    }

    impl Fixture {
        fn rgba(width: u32, height: u32) -> Self {
            let mut data = Vec::with_capacity((width * height * 4) as usize);
            for y in 0..height {
                for x in 0..width {
                    data.push(((x * 37 + y * 11) & 0xFF) as u8);
                    data.push(((x * 7 + y * 53 + 3) & 0xFF) as u8);
                    data.push(((x * 13 + y * 5 + 29) & 0xFF) as u8);
                    // Vary alpha across the full range; every third pixel is fully transparent so alpha 0 is
                    // covered as well as partial alpha.
                    data.push(if (x + y) % 3 == 0 { 0 } else { ((x * 31 + y * 17 + 1) & 0xFF) as u8 });
                }
            }
            Self { width, height, color: WebpColorType::Rgba8, data }
        }

        fn rgb(width: u32, height: u32) -> Self {
            let mut data = Vec::with_capacity((width * height * 3) as usize);
            for y in 0..height {
                for x in 0..width {
                    data.push(((x * 17 + y * 41) & 0xFF) as u8);
                    data.push(((x * 59 + y * 3) & 0xFF) as u8);
                    data.push(((x * 23 + y * 71) & 0xFF) as u8);
                }
            }
            Self { width, height, color: WebpColorType::Rgb8, data }
        }

        fn encode(&self) -> Vec<u8> {
            let mut encoded = Vec::new();
            WebPEncoder::new(&mut encoded)
                .encode(&self.data, self.width, self.height, self.color)
                .expect("test WebP encoder");
            encoded
        }
    }

    fn decoded_pixels(webp: &[u8]) -> Vec<i32> {
        let png = webp_to_png(webp, 6).expect("lossless WebP must encode");
        let decoded = decode_png(&png).expect("native PNG must decode");
        assert_eq!(decoded.len(), 2 + (decoded[0] * decoded[1]) as usize);
        decoded
    }

    /// Builds an RGBA fixture whose pixels come from `pixel(x, y)`.
    fn rgba_fixture(width: u32, height: u32, pixel: impl Fn(u32, u32) -> [u8; 4]) -> Fixture {
        let mut data = Vec::with_capacity((width * height * 4) as usize);
        for y in 0..height {
            for x in 0..width {
                data.extend_from_slice(&pixel(x, y));
            }
        }
        Fixture { width, height, color: WebpColorType::Rgba8, data }
    }

    /// Sets or clears the VP8L `alpha_is_used` hint bit in a copy of `file`.
    fn with_alpha_hint(file: &[u8], alpha: bool) -> Vec<u8> {
        let payload = vp8l_payload_offset(file).expect("fixture must carry a VP8L chunk");
        let hint_byte = payload + 1 + 3; // bit 28 of the 32-bit header, i.e. bit 4 of its top byte
        let mut patched = file.to_vec();
        if alpha {
            patched[hint_byte] |= 0x10;
        } else {
            patched[hint_byte] &= !0x10;
        }
        patched
    }

    fn png_color_type(png: &[u8]) -> ColorType {
        Decoder::new(std::io::Cursor::new(png))
            .read_info()
            .expect("PNG header")
            .info()
            .color_type
    }

    /// Compares a produced PNG against the exact pixels the test fed to the encoder, which is
    /// independent of the decoder under test.
    fn assert_pixels_match(fixture: &Fixture, png: &[u8], label: &str) {
        let decoded = decode_png(png).unwrap_or_else(|| panic!("{label}: PNG must decode"));
        assert_eq!(decoded[0], fixture.width as i32, "{label}: width");
        assert_eq!(decoded[1], fixture.height as i32, "{label}: height");
        assert_eq!(
            decoded.len(),
            2 + (fixture.width * fixture.height) as usize,
            "{label}: pixel count"
        );
        for (index, rgba) in fixture.data.chunks_exact(4).enumerate() {
            let argb = (u32::from(rgba[3]) << 24)
                | (u32::from(rgba[0]) << 16)
                | (u32::from(rgba[1]) << 8)
                | u32::from(rgba[2]);
            assert_eq!(decoded[index + 2] as u32, argb, "{label}: pixel {index}");
        }
    }

    /// The VP8L `alpha_is_used` bit is a hint (RFC 9649 §3.4), not a decoder directive: a stream that
    /// clears it can still carry transparent samples, and the Java reference decoder never reads it.
    /// The native path must return the decoded samples for both hint values and only drop the alpha
    /// channel when every decoded sample is opaque.
    #[test]
    fn alpha_hint_never_changes_decoded_samples() {
        let semi = rgba_fixture(4, 4, |_, _| [1, 2, 3, 0x6F]);
        let transparent = rgba_fixture(8, 4, |x, y| [(x * 37 + 1) as u8, (y * 53 + 2) as u8, 7, 0]);
        let partial = Fixture::rgba(33, 17);
        let opaque = rgba_fixture(9, 5, |x, y| [(x * 11) as u8, (y * 7) as u8, 0x40, 255]);
        let cases = [
            ("semi-transparent", &semi, ColorType::Rgba),
            ("fully-transparent", &transparent, ColorType::Rgba),
            ("partial-alpha", &partial, ColorType::Rgba),
            ("opaque", &opaque, ColorType::Rgb),
        ];
        for (name, fixture, expected_color) in cases {
            let encoded = fixture.encode();
            for hint in [false, true] {
                let webp = with_alpha_hint(&encoded, hint);
                let label = format!("{name} hint={}", u8::from(hint));
                let png = webp_to_png(&webp, 6).unwrap_or_else(|| panic!("{label}: must encode"));
                assert_pixels_match(fixture, &png, &label);
                assert_eq!(png_color_type(&png), expected_color, "{label}: colour type");
            }
        }
    }

    /// A still VP8X container carries the alpha flag in its header, so the same rule has to hold when
    /// the flag is clear but the VP8L payload has transparent samples.
    #[test]
    fn alpha_flag_in_a_still_vp8x_container_is_advisory_too() {
        let fixture = rgba_fixture(6, 3, |x, y| {
            [(x * 29 + 3) as u8, (y * 17 + 5) as u8, 0x21, if x == 0 { 0 } else { 0x80 }]
        });
        let still = fixture.encode();
        for alpha in [false, true] {
            let container = extended_container(&still, fixture.width, fixture.height, alpha);
            let label = format!("VP8X alpha={}", u8::from(alpha));
            let png = webp_to_png(&container, 6).unwrap_or_else(|| panic!("{label}: must encode"));
            assert_pixels_match(&fixture, &png, &label);
        }
    }

    fn assert_matches_reference(fixture: &Fixture, webp: &[u8]) {
        // Reference: the same decoder the module uses, read into its native layout.
        let mut decoder = WebPDecoder::new(std::io::Cursor::new(webp)).expect("fixture must parse");
        assert_eq!(decoder.dimensions(), (fixture.width, fixture.height));
        assert!(!decoder.is_animated());
        assert!(!decoder.is_lossy());
        let mut reference = vec![0u8; decoder.output_buffer_size().unwrap()];
        decoder.read_image(&mut reference).expect("fixture must decode");
        assert_eq!(reference, fixture.data, "the lossless fixture must preserve its pixels");

        let pixels = decoded_pixels(webp);
        assert_eq!(pixels[0], fixture.width as i32);
        assert_eq!(pixels[1], fixture.height as i32);
        if fixture.color == WebpColorType::Rgba8 {
            for (index, rgba) in fixture.data.chunks_exact(4).enumerate() {
                let argb = (u32::from(rgba[3]) << 24)
                    | (u32::from(rgba[0]) << 16)
                    | (u32::from(rgba[1]) << 8)
                    | u32::from(rgba[2]);
                assert_eq!(pixels[index + 2] as u32, argb, "pixel {index} differs");
            }
        } else {
            for (index, rgb) in fixture.data.chunks_exact(3).enumerate() {
                let argb = 0xFF00_0000u32
                    | (u32::from(rgb[0]) << 16)
                    | (u32::from(rgb[1]) << 8)
                    | u32::from(rgb[2]);
                assert_eq!(pixels[index + 2] as u32, argb, "pixel {index} differs");
            }
        }
    }

    #[test]
    fn lossless_rgba_round_trips_at_every_level() {
        let fixture = Fixture::rgba(33, 17);
        let webp = fixture.encode();
        let rgba = decoded_pixels(&webp);
        let mut reference = None;
        for level in 0..=9 {
            let png = webp_to_png(&webp, level).unwrap_or_else(|| panic!("level {level} must encode"));
            let decoded = decode_png(&png).unwrap_or_else(|| panic!("level {level} must decode"));
            assert_eq!(decoded, rgba, "level {level} changed pixels");
            if let Some(reference) = &reference {
                assert_eq!(&decoded, reference, "levels must be pixel-identical");
            } else {
                reference = Some(decoded);
            }
        }
        assert_matches_reference(&fixture, &webp);
    }

    #[test]
    fn lossless_rgb_uses_an_opaque_rgb_png() {
        let fixture = Fixture::rgb(19, 11);
        let webp = fixture.encode();
        let png = webp_to_png(&webp, 6).expect("lossless RGB must encode");
        // No alpha in the bitstream -> RGB8 output, not RGBA with invented 255s.
        let reader = Decoder::new(std::io::Cursor::new(&png))
            .read_info()
            .expect("PNG header");
        assert_eq!(reader.info().color_type, ColorType::Rgb);
        assert_eq!(reader.info().bit_depth, png::BitDepth::Eight);
        assert_matches_reference(&fixture, &webp);

        let rgba_png = webp_to_png(&Fixture::rgba(8, 5).encode(), 6).expect("lossless RGBA must encode");
        let reader = Decoder::new(std::io::Cursor::new(&rgba_png))
            .read_info()
            .expect("PNG header");
        assert_eq!(reader.info().color_type, ColorType::Rgba);
    }

    #[test]
    fn declines_lossy_and_animated_containers() {
        let mut checked = 0usize;
        for path in builtin_webp_files() {
            let bytes = std::fs::read(&path)
                .unwrap_or_else(|error| panic!("cannot read {}: {error}", path.display()));
            let Ok(mut decoder) = WebPDecoder::new(std::io::Cursor::new(&bytes)) else {
                continue; // Not something this module could ever accept; other tests cover garbage.
            };
            let lossy_or_animated = decoder.is_animated() || decoder.is_lossy();
            if lossy_or_animated {
                assert!(
                    webp_to_png(&bytes, 6).is_none(),
                    "{} is lossy/animated and must stay on the Java decoder",
                    path.display()
                );
            } else {
                assert!(
                    webp_to_png(&bytes, 6).is_some(),
                    "{} is lossless and must be accepted",
                    path.display()
                );
            }
            checked += 1;
        }
        assert!(checked > 0, "expected at least one built-in WebP avatar");
    }

    #[test]
    fn declines_animated_lossless_images() {
        let fixture = Fixture::rgba(6, 3);
        let still = fixture.encode();
        let animated = animated_container(&still, fixture.width, fixture.height, true);
        let decoder = WebPDecoder::new(std::io::Cursor::new(&animated)).expect("animated fixture parses");
        assert!(decoder.is_animated(), "test fixture must be a real animated container");
        assert!(webp_to_png(&animated, 6).is_none(), "animated WebP must be declined");
    }

    #[test]
    fn declines_oversized_truncated_and_garbage_input() {
        let fixture = Fixture::rgba(9, 7);
        let webp = fixture.encode();

        assert!(webp_to_png(&[], 6).is_none(), "empty input");
        assert!(webp_to_png(b"not a webp at all", 6).is_none(), "garbage");
        assert!(webp_to_png(b"RIFF\x00\x00\x00\x00WEBP", 6).is_none(), "header only");

        let payload = vp8l_payload_offset(&webp).expect("VP8L chunk");
        let payload_end = payload + webp_chunk_size(&webp, payload);
        assert!(payload_end <= webp.len());
        for cut in [12usize, 16, 20, payload + 1, payload_end - 1] {
            if cut < webp.len() {
                assert!(
                    webp_to_png(&webp[..cut], 6).is_none(),
                    "truncated at {cut} of {} bytes",
                    webp.len()
                );
            }
        }

        for (width, height) in [(4097u32, 1u32), (1, 4097)] {
            let patched = with_declared_dimensions(&webp, payload, width, height);
            assert!(
                webp_to_png(&patched, 6).is_none(),
                "{width}x{height} exceeds the legacy texture bound"
            );
        }
    }

    fn builtin_webp_files() -> Vec<PathBuf> {
        let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../src/main/resources/assets/ysmu/builtin");
        let mut files = Vec::new();
        collect_webp(&root, &mut files);
        files.sort();
        files
    }

    fn collect_webp(directory: &Path, files: &mut Vec<PathBuf>) {
        let entries = match std::fs::read_dir(directory) {
            Ok(entries) => entries,
            Err(_) => return,
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                collect_webp(&path, files);
            } else if path.extension().is_some_and(|extension| extension.eq_ignore_ascii_case("webp")) {
                files.push(path);
            }
        }
    }

    /// Byte offset of the VP8L payload (after `VP8L` and its 32-bit size) of a single-frame file.
    fn vp8l_payload_offset(file: &[u8]) -> Option<usize> {
        let mut offset = 12usize;
        while offset + 8 <= file.len() {
            let kind = &file[offset..offset + 4];
            let size = u32::from_le_bytes(file[offset + 4..offset + 8].try_into().ok()?) as usize;
            let data = offset + 8;
            if data + size > file.len() {
                return None;
            }
            if kind == b"VP8L" {
                return Some(data);
            }
            offset = data + size + (size & 1);
        }
        None
    }

    fn webp_chunk_size(file: &[u8], payload: usize) -> usize {
        u32::from_le_bytes(file[payload - 4..payload].try_into().unwrap()) as usize
    }

    /// Rewrites the 14-bit width/height fields in the VP8L header. The bitstream is untouched, which is
    /// fine because the dimension check must reject before any pixel decode.
    fn with_declared_dimensions(file: &[u8], payload: usize, width: u32, height: u32) -> Vec<u8> {
        let mut patched = file.to_vec();
        let header_at = payload + 1; // skip the 0x2f lossless signature
        let header = u32::from_le_bytes(patched[header_at..header_at + 4].try_into().unwrap());
        let header = (header & !0x0FFF_FFFF)
            | ((width - 1) & 0x3FFF)
            | (((height - 1) & 0x3FFF) << 14);
        patched[header_at..header_at + 4].copy_from_slice(&header.to_le_bytes());
        patched
    }

    /// Wraps a single-frame VP8L image as the first frame of an animated WebP container.
    fn animated_container(still: &[u8], width: u32, height: u32, alpha: bool) -> Vec<u8> {
        let payload_at = vp8l_payload_offset(still).expect("VP8L chunk");
        let payload = &still[payload_at..payload_at + webp_chunk_size(still, payload_at)];

        let mut vp8x = Vec::new();
        vp8x.push(0x02u8 | if alpha { 0x10 } else { 0 }); // animation (+ alpha) flags
        vp8x.extend_from_slice(&[0, 0, 0]);
        vp8x.extend_from_slice(&(width - 1).to_le_bytes()[..3]);
        vp8x.extend_from_slice(&(height - 1).to_le_bytes()[..3]);

        let mut anim = Vec::new();
        anim.extend_from_slice(&[0, 0, 0, 0]); // background colour
        anim.extend_from_slice(&[0, 0]); // loop forever

        let mut anmf = Vec::new();
        anmf.extend_from_slice(&[0, 0, 0]); // frame x / 2
        anmf.extend_from_slice(&[0, 0, 0]); // frame y / 2
        anmf.extend_from_slice(&(width - 1).to_le_bytes()[..3]);
        anmf.extend_from_slice(&(height - 1).to_le_bytes()[..3]);
        anmf.extend_from_slice(&[0x10, 0x00, 0x00]); // duration
        anmf.push(0x02); // do not blend
        push_chunk(&mut anmf, b"VP8L", payload);

        let mut body = Vec::new();
        push_chunk(&mut body, b"VP8X", &vp8x);
        push_chunk(&mut body, b"ANIM", &anim);
        push_chunk(&mut body, b"ANMF", &anmf);

        riff_file(body)
    }

    /// Wraps a single-frame VP8L image as a still (non-animated) extended WebP with a VP8X header,
    /// which is how encoders store lossless files that also carry metadata. The VP8X alpha flag is
    /// the only alpha hint the container has; the nested VP8L header keeps its own bit.
    fn extended_container(still: &[u8], width: u32, height: u32, alpha: bool) -> Vec<u8> {
        let payload_at = vp8l_payload_offset(still).expect("VP8L chunk");
        let payload = &still[payload_at..payload_at + webp_chunk_size(still, payload_at)];

        let mut vp8x = Vec::new();
        vp8x.push(if alpha { 0x10u8 } else { 0 }); // alpha flag
        vp8x.extend_from_slice(&[0, 0, 0]);
        vp8x.extend_from_slice(&(width - 1).to_le_bytes()[..3]);
        vp8x.extend_from_slice(&(height - 1).to_le_bytes()[..3]);

        let mut body = Vec::new();
        push_chunk(&mut body, b"VP8X", &vp8x);
        push_chunk(&mut body, b"VP8L", payload);

        riff_file(body)
    }

    fn riff_file(body: Vec<u8>) -> Vec<u8> {
        let mut file = Vec::with_capacity(body.len() + 12);
        file.extend_from_slice(b"RIFF");
        file.extend_from_slice(&((body.len() + 4) as u32).to_le_bytes());
        file.extend_from_slice(b"WEBP");
        file.extend_from_slice(&body);
        file
    }

    fn push_chunk(out: &mut Vec<u8>, fourcc: &[u8; 4], payload: &[u8]) {
        out.extend_from_slice(fourcc);
        out.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        out.extend_from_slice(payload);
        if payload.len() % 2 == 1 {
            out.push(0);
        }
    }
}
