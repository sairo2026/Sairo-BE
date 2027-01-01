package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import org.junit.jupiter.api.Test;

public class PhotoSanitizerTest {

  private static final byte[] EXIF_MARK = "GPSLatitude".getBytes(StandardCharsets.US_ASCII);

  public static byte[] minimalPng() {
    return pngWith(false);
  }

  public static byte[] pngWithMetadata() {
    return pngWith(true);
  }

  private static byte[] pngOf(int width, int height) {
    return png(width, height, false);
  }

  private static byte[] pngWith(boolean metadata) {
    return png(1, 1, metadata);
  }

  private static byte[] png(int width, int height, boolean metadata) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
    ByteArrayOutputStream header = new ByteArrayOutputStream();
    header.writeBytes(intBig(width));
    header.writeBytes(intBig(height));
    header.writeBytes(new byte[] {8, 2, 0, 0, 0});
    out.writeBytes(pngChunk("IHDR", header.toByteArray()));
    if (metadata) {
      out.writeBytes(pngChunk("eXIf", EXIF_MARK));
      out.writeBytes(pngChunk("tEXt", "Comment\0GPS".getBytes(StandardCharsets.US_ASCII)));
    }
    out.writeBytes(pngChunk("IDAT", new byte[] {1, 2, 3}));
    out.writeBytes(pngChunk("IEND", new byte[0]));
    return out.toByteArray();
  }

  private static byte[] pngChunk(String type, byte[] data) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(intBig(data.length));
    out.writeBytes(type.getBytes(StandardCharsets.US_ASCII));
    out.writeBytes(data);
    out.writeBytes(new byte[4]);
    return out.toByteArray();
  }

  public static byte[] jpegWithExif() {
    return jpeg(true, jpegFrame(1, 1));
  }

  public static byte[] jpegWithoutExif() {
    return jpeg(false, jpegFrame(1, 1));
  }

  private static byte[] jpegFrame(int width, int height) {
    return new byte[] {
      8, (byte) (height >> 8), (byte) height, (byte) (width >> 8), (byte) width, 1, 1, 0x11, 0
    };
  }

  private static byte[] jpeg(boolean metadata, byte[] frame) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD8});
    out.writeBytes(jpegSegment(0xE0, "JFIF\0".getBytes(StandardCharsets.US_ASCII)));
    byte[] exif = new byte[EXIF_MARK.length + 6];
    System.arraycopy("Exif\0\0".getBytes(StandardCharsets.US_ASCII), 0, exif, 0, 6);
    System.arraycopy(EXIF_MARK, 0, exif, 6, EXIF_MARK.length);
    if (metadata) {
      out.writeBytes(jpegSegment(0xE1, exif));
    }
    out.writeBytes(jpegSegment(0xDB, new byte[65]));
    if (frame != null) {
      out.writeBytes(jpegSegment(0xC0, frame));
    }
    out.writeBytes(jpegSegment(0xDA, new byte[] {1, 1, 0, 0, 63, 0}));
    out.writeBytes(new byte[] {5, 6, 7, (byte) 0xFF, (byte) 0xD9});
    return out.toByteArray();
  }

  private static byte[] jpegSegment(int marker, byte[] payload) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0xFF);
    out.write(marker);
    int length = payload.length + 2;
    out.write((length >> 8) & 0xFF);
    out.write(length & 0xFF);
    out.writeBytes(payload);
    return out.toByteArray();
  }

  public static byte[] webpWithExif() {
    ByteArrayOutputStream chunks = new ByteArrayOutputStream();
    chunks.writeBytes(webpChunk("VP8X", webpCanvas(0x0C, 1, 1)));
    chunks.writeBytes(webpChunk("VP8 ", webpLossy(1, 1)));
    chunks.writeBytes(webpChunk("EXIF", EXIF_MARK));
    chunks.writeBytes(webpChunk("XMP ", EXIF_MARK));
    return webp(chunks);
  }

  private static byte[] webpCanvas(int flags, int width, int height) {
    byte[] canvas = new byte[10];
    canvas[0] = (byte) flags;
    System.arraycopy(intLittle(width - 1), 0, canvas, 4, 3);
    System.arraycopy(intLittle(height - 1), 0, canvas, 7, 3);
    return canvas;
  }

  private static byte[] webpLossy(int width, int height) {
    byte[] frame = {0x30, 1, 0, (byte) 0x9D, 1, 0x2A, 0, 0, 0, 0};
    System.arraycopy(intLittle(width), 0, frame, 6, 2);
    System.arraycopy(intLittle(height), 0, frame, 8, 2);
    return frame;
  }

  private static byte[] webpLossless(int width, int height) {
    byte[] frame = new byte[6];
    frame[0] = 0x2F;
    System.arraycopy(intLittle((width - 1) | (height - 1) << 14), 0, frame, 1, 4);
    return frame;
  }

  private static byte[] webpOf(String type, byte[] data) {
    ByteArrayOutputStream chunks = new ByteArrayOutputStream();
    chunks.writeBytes(webpChunk(type, data));
    return webp(chunks);
  }

  private static byte[] webp(ByteArrayOutputStream chunks) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes("RIFF".getBytes(StandardCharsets.US_ASCII));
    out.writeBytes(intLittle(chunks.size() + 4));
    out.writeBytes("WEBP".getBytes(StandardCharsets.US_ASCII));
    out.writeBytes(chunks.toByteArray());
    return out.toByteArray();
  }

  private static byte[] webpChunk(String type, byte[] data) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(type.getBytes(StandardCharsets.US_ASCII));
    out.writeBytes(intLittle(data.length));
    out.writeBytes(data);
    if ((data.length & 1) == 1) {
      out.write(0);
    }
    return out.toByteArray();
  }

  private static byte[] intBig(int value) {
    return new byte[] {
      (byte) (value >> 24), (byte) (value >> 16), (byte) (value >> 8), (byte) value
    };
  }

  private static byte[] intLittle(int value) {
    return new byte[] {
      (byte) value, (byte) (value >> 8), (byte) (value >> 16), (byte) (value >> 24)
    };
  }

  private static boolean contains(byte[] data, byte[] needle) {
    for (int i = 0; i + needle.length <= data.length; i++) {
      boolean match = true;
      for (int j = 0; j < needle.length; j++) {
        if (data[i + j] != needle[j]) {
          match = false;
          break;
        }
      }
      if (match) {
        return true;
      }
    }
    return false;
  }

  @Test
  void JPEG의_EXIF_세그먼트를_제거하고_나머지는_보존한다() {
    byte[] original = jpegWithExif();
    assertThat(contains(original, EXIF_MARK)).isTrue();
    PhotoSanitizer.Sanitized result = PhotoSanitizer.sanitize(original);
    assertThat(result.extension()).isEqualTo("jpg");
    assertThat(result.contentType()).isEqualTo("image/jpeg");
    assertThat(contains(result.content(), EXIF_MARK)).isFalse();
    assertThat(contains(result.content(), "JFIF".getBytes(StandardCharsets.US_ASCII))).isTrue();
    assertThat(result.content()).endsWith(new byte[] {5, 6, 7, (byte) 0xFF, (byte) 0xD9});
  }

  @Test
  void JPEG_스캔_사이와_끝의_메타데이터를_제거하고_이스케이프와_재시작_마커를_보존한다() {
    byte[] original = jpegWithExif();
    ByteArrayOutputStream stream = new ByteArrayOutputStream();
    stream.write(original, 0, original.length - 2);
    byte[] encoded = {1, (byte) 0xFF, 0, 2, (byte) 0xFF, (byte) 0xD0, 3};
    stream.writeBytes(encoded);
    stream.writeBytes(jpegSegment(0xE1, EXIF_MARK));
    stream.writeBytes(jpegSegment(0xED, EXIF_MARK));
    stream.writeBytes(jpegSegment(0xFE, EXIF_MARK));
    stream.writeBytes(jpegSegment(0xDA, new byte[] {1, 1, 0, 1, 63, 0}));
    stream.writeBytes(new byte[] {7, (byte) 0xFF, (byte) 0xD9});
    stream.writeBytes(EXIF_MARK);
    byte[] clean = PhotoSanitizer.sanitize(stream.toByteArray()).content();
    assertThat(contains(clean, EXIF_MARK)).isFalse();
    assertThat(contains(clean, encoded)).isTrue();
    assertThat(clean).endsWith(new byte[] {7, (byte) 0xFF, (byte) 0xD9});
    assertThat(PhotoSanitizer.sanitize(clean).content()).isEqualTo(clean);
  }

  @Test
  void 이미지_데이터가_없거나_JPEG_스캔이_끝나지_않으면_거부한다() {
    byte[] jpeg = jpegWithExif();
    byte[] png = minimalPng();
    ByteArrayOutputStream noData = new ByteArrayOutputStream();
    noData.write(png, 0, 8 + 12 + 13);
    noData.writeBytes(pngChunk("IEND", new byte[0]));
    for (byte[] broken :
        new byte[][] {
          java.util.Arrays.copyOf(jpeg, jpeg.length - 1),
          {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9},
          noData.toByteArray(),
          {'R', 'I', 'F', 'F', 4, 0, 0, 0, 'W', 'E', 'B', 'P'}
        }) {
      assertThatThrownBy(() -> PhotoSanitizer.sanitize(broken))
          .isInstanceOf(BusinessException.class);
    }
  }

  @Test
  void PNG의_메타데이터_청크를_제거하고_IEND로_끝난다() {
    PhotoSanitizer.Sanitized result = PhotoSanitizer.sanitize(pngWithMetadata());
    assertThat(result.extension()).isEqualTo("png");
    assertThat(contains(result.content(), EXIF_MARK)).isFalse();
    assertThat(contains(result.content(), "tEXt".getBytes(StandardCharsets.US_ASCII))).isFalse();
    assertThat(contains(result.content(), "IDAT".getBytes(StandardCharsets.US_ASCII))).isTrue();
    assertThat(result.content().length).isLessThan(pngWithMetadata().length);
  }

  @Test
  void WebP의_EXIF와_XMP_청크를_제거하고_크기와_플래그를_고친다() {
    byte[] original = webpWithExif();
    PhotoSanitizer.Sanitized result = PhotoSanitizer.sanitize(original);
    byte[] content = result.content();
    assertThat(result.extension()).isEqualTo("webp");
    assertThat(contains(content, EXIF_MARK)).isFalse();
    long declared =
        (content[4] & 0xFFL)
            | ((content[5] & 0xFFL) << 8)
            | ((content[6] & 0xFFL) << 16)
            | ((content[7] & 0xFFL) << 24);
    assertThat(declared).isEqualTo(content.length - 8);
    assertThat(content[20] & 0x0C).isZero();
    assertThat(original[20] & 0x0C).isEqualTo(0x0C);
    assertThat(PhotoSanitizer.sanitize(content).content()).isEqualTo(content);
  }

  @Test
  void 지원하지_않는_형식이나_손상된_파일은_INVALID_REQUEST이다() {
    byte[] gif = "GIF89a....".getBytes(StandardCharsets.US_ASCII);
    assertThatThrownBy(() -> PhotoSanitizer.sanitize(gif))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
    byte[] truncatedPng = java.util.Arrays.copyOf(minimalPng(), 30);
    assertThatThrownBy(() -> PhotoSanitizer.sanitize(truncatedPng))
        .isInstanceOf(BusinessException.class);
    byte[] truncatedJpeg = java.util.Arrays.copyOf(jpegWithExif(), 12);
    assertThatThrownBy(() -> PhotoSanitizer.sanitize(truncatedJpeg))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> PhotoSanitizer.sanitize(new byte[0]))
        .isInstanceOf(BusinessException.class);
  }

  private static FieldErrorCode rejection(byte[] data) {
    try {
      PhotoSanitizer.sanitize(data);
      return null;
    } catch (BusinessException e) {
      assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
      return e.getFieldErrors().getFirst().code();
    }
  }

  @Test
  void 삼억_화소나_한_변_65535를_넘는_사진은_형식마다_거절한다() {
    ByteArrayOutputStream extended = new ByteArrayOutputStream();
    extended.writeBytes(webpChunk("VP8X", webpCanvas(0, 20_000, 20_000)));
    extended.writeBytes(webpChunk("VP8 ", webpLossy(1, 1)));
    for (byte[] large :
        List.of(
            pngOf(20_000, 20_000),
            pngOf(65_536, 1),
            pngOf(1, Integer.MAX_VALUE),
            jpeg(false, jpegFrame(20_000, 20_000)),
            jpeg(false, jpegFrame(65_535, 4_578)),
            webp(extended))) {
      assertThat(rejection(large)).isEqualTo(FieldErrorCode.OUT_OF_RANGE);
    }
  }

  @Test
  void 이억_화소_휴대전화_사진과_긴_파노라마는_형식마다_받는다() {
    for (byte[] photo :
        List.of(
            pngOf(16_320, 12_240),
            jpeg(true, jpegFrame(16_320, 12_240)),
            jpeg(true, jpegFrame(12_240, 16_320)),
            jpeg(true, jpegFrame(65_535, 4_500)),
            webpOf("VP8 ", webpLossy(16_320, 12_240)),
            webpOf("VP8L", webpLossless(16_383, 16_383)))) {
      assertThat(rejection(photo)).isNull();
    }
  }

  @Test
  void 크기를_읽을_수_없는_이미지는_손상된_파일로_거절한다() {
    byte[] zeroWidth = jpegFrame(0, 1);
    for (byte[] broken :
        List.of(
            pngOf(0, 10),
            pngOf(10, 0),
            jpeg(false, null),
            jpeg(false, zeroWidth),
            jpeg(false, new byte[] {8, 0, 1}),
            webpOf("VP8 ", new byte[] {1, 2, 3}),
            webpOf("VP8 ", new byte[10]),
            webpOf("VP8 ", webpLossy(0, 1)),
            webpOf("VP8L", new byte[6]))) {
      assertThat(rejection(broken)).isEqualTo(FieldErrorCode.INVALID_FORMAT);
    }
  }

  @Test
  void 최종_높이를_알_수_없는_JPEG는_거절하고_스캔_뒤에_적은_높이는_읽는다() {
    byte[] unknown = jpeg(true, jpegFrame(4_000, 0));
    assertThat(rejection(unknown)).isEqualTo(FieldErrorCode.INVALID_FORMAT);
    assertThat(rejection(withHeight(unknown, 0))).isEqualTo(FieldErrorCode.INVALID_FORMAT);
    assertThat(rejection(withHeight(unknown, 3_000))).isNull();
    assertThat(rejection(withHeight(jpeg(true, jpegFrame(65_535, 0)), 65_535)))
        .isEqualTo(FieldErrorCode.OUT_OF_RANGE);
  }

  private static byte[] withHeight(byte[] jpeg, int height) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(jpeg, 0, jpeg.length - 2);
    out.writeBytes(jpegSegment(0xDC, new byte[] {(byte) (height >> 8), (byte) height}));
    out.write(jpeg, jpeg.length - 2, 2);
    return out.toByteArray();
  }

  @Test
  void 캔버스가_없는_움직이는_WebP는_지금처럼_받는다() {
    assertThat(rejection(webpOf("ANMF", new byte[24]))).isNull();
  }

  private static byte[] encoded(String format, BufferedImage image, boolean progressive)
      throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    var writer = ImageIO.getImageWritersByFormatName(format).next();
    ImageWriteParam options = writer.getDefaultWriteParam();
    if (progressive) {
      options.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
    }
    try (var stream = ImageIO.createImageOutputStream(out)) {
      writer.setOutput(stream);
      writer.write(null, new IIOImage(image, null, null), options);
    } finally {
      writer.dispose();
    }
    return out.toByteArray();
  }

  @Test
  void 실제로_만든_JPEG와_PNG는_종류와_상관없이_받고_저장한_파일도_열린다() throws Exception {
    for (int type :
        new int[] {
          BufferedImage.TYPE_3BYTE_BGR,
          BufferedImage.TYPE_BYTE_GRAY,
          BufferedImage.TYPE_4BYTE_ABGR,
          BufferedImage.TYPE_BYTE_INDEXED,
          BufferedImage.TYPE_BYTE_BINARY,
          BufferedImage.TYPE_USHORT_GRAY
        }) {
      var image = new BufferedImage(37, 23, type);
      boolean jpeg = type == BufferedImage.TYPE_3BYTE_BGR || type == BufferedImage.TYPE_BYTE_GRAY;
      for (byte[] photo :
          jpeg
              ? List.of(
                  encoded("png", image, false),
                  encoded("jpeg", image, false),
                  encoded("jpeg", image, true))
              : List.of(encoded("png", image, false))) {
        BufferedImage stored =
            ImageIO.read(new ByteArrayInputStream(PhotoSanitizer.sanitize(photo).content()));
        assertThat(stored.getWidth()).isEqualTo(37);
        assertThat(stored.getHeight()).isEqualTo(23);
      }
    }
  }

  @Test
  void 실제_WebP는_손실과_무손실과_투명과_움직이는_사진을_모두_받는다() {
    for (String photo :
        List.of(
            "UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA",
            "UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==",
            "UklGRkoAAABXRUJQVlA4WAoAAAAQAAAAAAAAAAAAQUxQSAwAAAARBxAR/Q9ERP8DAABWUDggGAAAABQBAJ0BKgEA"
                + "AQAAAP4AAA3AAP7mtQAAAA==",
            "UklGRlIAAABXRUJQVlA4WAoAAAASAAAAAAAAAAAAQU5JTQYAAAD/////AABBTk1GJgAAAAAAAAAAAAAAAAAA"
                + "AGQAAABWUDhMDQAAAC8AAAAQBxAREYiI/gcA")) {
      assertThat(rejection(Base64.getDecoder().decode(photo))).isNull();
    }
  }
}
