package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

public class PhotoOrientationTest {

  private static final String SECRET = "SECRET-GPS-37.5665N-126.9780E";
  private static final byte[] LOSSY_FRAME = {0x30, 1, 0, (byte) 0x9D, 1, 0x2A, 40, 0, 20, 0};

  private static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }

  private static byte[] join(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }

  private static byte[] cameraTiff(int orientation, ByteOrder order) {
    ByteBuffer tiff = ByteBuffer.allocate(8 + 2 + 36 + 4 + SECRET.length()).order(order);
    tiff.put(ascii(order == ByteOrder.LITTLE_ENDIAN ? "II" : "MM")).putShort((short) 42).putInt(8);
    tiff.putShort((short) 3);
    tiff.putShort((short) 0x010F).putShort((short) 2).putInt(SECRET.length()).putInt(50);
    tiff.putShort((short) 0x0112).putShort((short) 3).putInt(1);
    tiff.putShort((short) orientation).putShort((short) 0);
    tiff.putShort((short) 0x8825).putShort((short) 4).putInt(1).putInt(50);
    tiff.putInt(0).put(ascii(SECRET));
    return tiff.array();
  }

  private static byte[] segment(int marker, byte[] payload) {
    int length = payload.length + 2;
    return join(
        new byte[] {(byte) 0xFF, (byte) marker, (byte) (length >> 8), (byte) length}, payload);
  }

  private static byte[] pngChunk(String type, byte[] payload) {
    ByteBuffer chunk = ByteBuffer.allocate(12 + payload.length);
    chunk.putInt(payload.length).put(ascii(type)).put(payload);
    CRC32 crc = new CRC32();
    crc.update(chunk.array(), 4, 4 + payload.length);
    return chunk.putInt((int) crc.getValue()).array();
  }

  private static byte[] webpChunk(String type, byte[] payload) {
    ByteBuffer chunk =
        ByteBuffer.allocate(8 + payload.length + (payload.length & 1))
            .order(ByteOrder.LITTLE_ENDIAN);
    return chunk.put(ascii(type)).putInt(payload.length).put(payload).array();
  }

  private static byte[] webp(byte[]... chunks) {
    byte[] body = join(chunks);
    return join(
        ByteBuffer.allocate(12)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(ascii("RIFF"))
            .putInt(body.length + 4)
            .put(ascii("WEBP"))
            .array(),
        body);
  }

  public static byte[] jpeg(int width, int height, int orientation) throws Exception {
    byte[] image = PhotoThumbnailerTest.image(width, height, BufferedImage.TYPE_INT_RGB, "jpg");
    return insert(
        image,
        2,
        segment(0xE1, join(ascii("Exif\0\0"), cameraTiff(orientation, ByteOrder.LITTLE_ENDIAN))));
  }

  private static byte[] insert(byte[] data, int at, byte[]... added) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(data, 0, at);
    for (byte[] part : added) {
      out.writeBytes(part);
    }
    out.write(data, at, data.length - at);
    return out.toByteArray();
  }

  private static Map<String, byte[]> cameraFiles(int orientation, ByteOrder order)
      throws Exception {
    byte[] tiff = cameraTiff(orientation, order);
    byte[] secret = ascii(SECRET);
    byte[] vp8x = new byte[10];
    vp8x[0] = 0x0C;
    return Map.of(
        "jpg",
        insert(
            PhotoThumbnailerTest.image(40, 20, BufferedImage.TYPE_INT_RGB, "jpg"),
            2,
            segment(0xE1, join(ascii("Exif\0\0"), tiff)),
            segment(0xE1, join(ascii("http://ns.adobe.com/xap/1.0/\0"), secret)),
            segment(0xE2, join(ascii("MPF\0"), secret)),
            segment(0xE2, join(ascii("ICC_PROFILE\0"), new byte[] {1, 1}, ascii("profile"))),
            segment(0xE4, secret),
            segment(0xEB, secret),
            segment(0xED, secret),
            segment(0xFE, secret)),
        "png",
        insert(
            PhotoThumbnailerTest.image(40, 20, BufferedImage.TYPE_INT_RGB, "png"),
            33,
            pngChunk("eXIf", tiff),
            pngChunk("caBX", secret),
            pngChunk("zzZz", secret),
            pngChunk("iTXt", secret),
            pngChunk("gAMA", new byte[] {0, 0, (byte) 0xB1, (byte) 0x8F})),
        "webp",
        webp(
            webpChunk("VP8X", vp8x),
            webpChunk("ICCP", ascii("profile")),
            webpChunk("VP8 ", LOSSY_FRAME),
            webpChunk("EXIF", tiff),
            webpChunk("XMP ", secret),
            webpChunk("C2PA", secret)));
  }

  private static int count(byte[] data, byte[] needle) {
    String text = new String(data, StandardCharsets.ISO_8859_1);
    String wanted = new String(needle, StandardCharsets.ISO_8859_1);
    int found = 0;
    for (int at = text.indexOf(wanted); at >= 0; at = text.indexOf(wanted, at + 1)) {
      found++;
    }
    return found;
  }

  @Test
  void 세_형식_모두_방향만_새로_적고_위치와_기기_정보는_남기지_않는다() throws Exception {
    for (ByteOrder order : List.of(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
      for (int orientation = 2; orientation <= 8; orientation++) {
        for (var file : cameraFiles(orientation, order).entrySet()) {
          assertThat(count(file.getValue(), ascii(SECRET))).isPositive();
          var clean = PhotoSanitizer.sanitize(file.getValue());
          byte[] content = clean.content();
          assertThat(clean.extension()).isEqualTo(file.getKey());
          assertThat(count(content, ascii(SECRET))).as(file.getKey()).isZero();
          assertThat(count(content, ascii("SECRET"))).as(file.getKey()).isZero();
          assertThat(count(content, PhotoOrientation.tiff(orientation)))
              .as("%s %d", file.getKey(), orientation)
              .isOne();
          assertThat(count(content, ascii(file.getKey().equals("png") ? "gAMA" : "profile")))
              .isOne();
          assertThat(PhotoSanitizer.sanitize(content).content()).isEqualTo(content);
          if (!file.getKey().equals("webp")) {
            assertThat(PhotoOrientation.of(content, file.getKey())).isEqualTo(orientation);
            assertThat(ImageIO.read(new ByteArrayInputStream(content)).getWidth()).isEqualTo(40);
          } else {
            assertThat(content[20] & 0x0C).isEqualTo(0x08);
            assertThat(ByteBuffer.wrap(content).order(ByteOrder.LITTLE_ENDIAN).getInt(4))
                .isEqualTo(content.length - 8);
          }
        }
      }
    }
  }

  @Test
  void 바로_선_사진이나_망가진_정보는_방향도_남기지_않는다() throws Exception {
    for (int orientation : new int[] {0, 1, 9, 255}) {
      for (var file : cameraFiles(orientation, ByteOrder.BIG_ENDIAN).entrySet()) {
        byte[] content = PhotoSanitizer.sanitize(file.getValue()).content();
        assertThat(count(content, ascii("MM\0*"))).as(file.getKey()).isZero();
        assertThat(count(content, ascii(SECRET))).as(file.getKey()).isZero();
      }
    }
    byte[] tiff = cameraTiff(6, ByteOrder.LITTLE_ENDIAN);
    for (int length = 0; length < 34; length++) {
      assertThat(PhotoOrientation.read(tiff, 0, length)).isEqualTo(PhotoOrientation.UPRIGHT);
    }
    ByteBuffer.wrap(tiff).order(ByteOrder.LITTLE_ENDIAN).putInt(4, -1);
    assertThat(PhotoOrientation.read(tiff, 0, tiff.length)).isEqualTo(PhotoOrientation.UPRIGHT);
  }

  @ParameterizedTest
  @CsvSource({
    "1,false,TOP", "2,false,TOP", "3,false,BOTTOM", "4,false,BOTTOM",
    "5,true,LEFT", "6,true,RIGHT", "7,true,RIGHT", "8,true,LEFT"
  })
  void 작은_그림은_방향을_화소에_반영한다(int orientation, boolean turned, String redSide) throws Exception {
    byte[] clean = PhotoSanitizer.sanitize(jpeg(800, 400, orientation)).content();
    var image =
        ImageIO.read(new ByteArrayInputStream(PhotoThumbnailer.jpeg(clean, "jpg").orElseThrow()));
    assertThat(image.getWidth()).isEqualTo(turned ? 160 : 320);
    assertThat(image.getHeight()).isEqualTo(turned ? 320 : 160);
    int width = image.getWidth();
    int height = image.getHeight();
    int[] red =
        switch (redSide) {
          case "TOP" -> new int[] {width / 2, height / 5};
          case "BOTTOM" -> new int[] {width / 2, height * 4 / 5};
          case "LEFT" -> new int[] {width / 5, height / 2};
          default -> new int[] {width * 4 / 5, height / 2};
        };
    assertThat(new Color(image.getRGB(red[0], red[1])).getRed()).isGreaterThan(200);
    assertThat(new Color(image.getRGB(width - 1 - red[0], height - 1 - red[1])).getRed())
        .isLessThan(60);
  }

  @Test
  void 화소가_아주_많고_용량이_상한인_사진도_풀지_않아_파일_크기의_세_배_안에서_처리한다() {
    byte[] tiff = cameraTiff(6, ByteOrder.LITTLE_ENDIAN);
    byte[] frame = {8, 0x13, (byte) 0x88, (byte) 0xEA, 0x60, 1, 1, 0x11, 0};
    byte[] header =
        ByteBuffer.allocate(13)
            .putInt(60_000)
            .putInt(5_000)
            .put(new byte[] {8, 2, 0, 0, 0})
            .array();
    byte[] canvas = {0x08, 0, 0, 0, 0x5F, (byte) 0xEA, 0, (byte) 0x87, 0x13, 0};
    int body = (int) PhotoSanitizer.MAX_BYTES - 1_000;
    Map<String, byte[]> files =
        Map.of(
            "jpg",
            join(
                new byte[] {(byte) 0xFF, (byte) 0xD8},
                segment(0xE1, join(ascii("Exif\0\0"), tiff)),
                segment(0xC0, frame),
                segment(0xDA, new byte[] {1, 1, 0, 0, 63, 0}),
                new byte[body],
                new byte[] {(byte) 0xFF, (byte) 0xD9}),
            "png",
            join(
                new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A},
                pngChunk("IHDR", header),
                pngChunk("eXIf", tiff),
                pngChunk("IDAT", new byte[body]),
                pngChunk("IEND", new byte[0])),
            "webp",
            webp(
                webpChunk("VP8X", canvas),
                webpChunk("VP8 ", Arrays.copyOf(LOSSY_FRAME, body)),
                webpChunk("EXIF", tiff)));
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long self = Thread.currentThread().threadId();
    for (var file : files.entrySet()) {
      long before = threads.getThreadAllocatedBytes(self);
      byte[] content = PhotoSanitizer.sanitize(file.getValue()).content();
      long used = threads.getThreadAllocatedBytes(self) - before;
      assertThat(used).as(file.getKey()).isLessThan(3 * PhotoSanitizer.MAX_BYTES);
      assertThat(count(content, PhotoOrientation.tiff(6))).as(file.getKey()).isOne();
      assertThat(count(content, ascii(SECRET))).as(file.getKey()).isZero();
    }
  }
}
