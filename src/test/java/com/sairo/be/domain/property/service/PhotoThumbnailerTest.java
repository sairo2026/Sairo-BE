package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class PhotoThumbnailerTest {

  public static byte[] image(int width, int height, int type, String format) throws IOException {
    BufferedImage image = new BufferedImage(width, height, type);
    for (int x = 0; x < width; x++) {
      for (int y = 0; y < height / 2; y++) {
        image.setRGB(x, y, Color.RED.getRGB());
      }
    }
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    assertThat(ImageIO.write(image, format, bytes)).isTrue();
    return bytes.toByteArray();
  }

  private static byte[] progressive(int width, int height) throws IOException {
    ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (var output = new MemoryCacheImageOutputStream(bytes)) {
      writer.setOutput(output);
      ImageWriteParam param = writer.getDefaultWriteParam();
      param.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
      writer.write(
          null,
          new IIOImage(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), null, null),
          param);
    } finally {
      writer.dispose();
    }
    return bytes.toByteArray();
  }

  private static BufferedImage decode(byte[] content) throws IOException {
    return ImageIO.read(new ByteArrayInputStream(content));
  }

  @Test
  void 큰_사진은_비율을_지켜_긴_변을_320으로_줄이고_작은_사진은_키우지_않는다() throws Exception {
    var wide =
        decode(
            PhotoThumbnailer.jpeg(image(4000, 3000, BufferedImage.TYPE_INT_RGB, "jpg"), "jpg")
                .orElseThrow());
    assertThat(wide.getWidth()).isEqualTo(320);
    assertThat(wide.getHeight()).isEqualTo(240);
    assertThat(new Color(wide.getRGB(160, 40)).getRed()).isGreaterThan(200);
    assertThat(new Color(wide.getRGB(160, 200)).getRed()).isLessThan(60);
    var small =
        decode(
            PhotoThumbnailer.jpeg(image(40, 90, BufferedImage.TYPE_INT_RGB, "png"), "png")
                .orElseThrow());
    assertThat(small.getWidth()).isEqualTo(40);
    assertThat(small.getHeight()).isEqualTo(90);
    var thin =
        decode(
            PhotoThumbnailer.jpeg(image(5000, 2, BufferedImage.TYPE_INT_RGB, "png"), "png")
                .orElseThrow());
    assertThat(thin.getWidth()).isEqualTo(320);
    assertThat(thin.getHeight()).isEqualTo(1);
  }

  @Test
  void 투명한_PNG는_흰_바탕에_그린다() throws Exception {
    var result =
        decode(
            PhotoThumbnailer.jpeg(image(100, 100, BufferedImage.TYPE_INT_ARGB, "png"), "png")
                .orElseThrow());
    assertThat(new Color(result.getRGB(50, 90)).getGreen()).isGreaterThan(240);
  }

  @Test
  void 점진_표시_JPEG를_구분하고_손상되거나_지원하지_않는_파일은_비운다() throws Exception {
    byte[] progressive = progressive(400, 200);
    byte[] baseline = image(400, 200, BufferedImage.TYPE_INT_RGB, "jpg");
    assertThat(PhotoThumbnailer.progressiveJpeg(progressive)).isTrue();
    assertThat(PhotoThumbnailer.progressiveJpeg(baseline)).isFalse();
    assertThat(PhotoThumbnailer.jpeg(progressive, "jpg")).isPresent();
    assertThat(PhotoThumbnailer.jpeg(Arrays.copyOf(baseline, 30), "jpg")).isEmpty();
    assertThat(PhotoThumbnailer.jpeg(PhotoSanitizerTest.minimalPng(), "png")).isEmpty();
    assertThat(PhotoThumbnailer.jpeg(PhotoSanitizerTest.webpWithExif(), "webp")).isEmpty();
  }

  @Test
  void 화소가_지나치게_많은_사진은_풀지_않는다() throws Exception {
    byte[] png = image(10, 10, BufferedImage.TYPE_INT_RGB, "png");
    java.nio.ByteBuffer.wrap(png).putInt(16, 60_000).putInt(20, 60_000);
    var crc = new java.util.zip.CRC32();
    crc.update(png, 12, 17);
    java.nio.ByteBuffer.wrap(png).putInt(29, (int) crc.getValue());
    assertThat(PhotoThumbnailer.jpeg(png, "png")).isEmpty();
  }

  public static byte[] webp(int width, int height) {
    var bytes = java.nio.ByteBuffer.allocate(30).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    bytes.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(22);
    bytes.put("WEBPVP8X".getBytes(StandardCharsets.US_ASCII)).putInt(10).putInt(0);
    bytes.put((byte) (width - 1)).putShort((short) (width - 1 >> 8));
    bytes.put((byte) (height - 1)).putShort((short) (height - 1 >> 8));
    return bytes.array();
  }

  @Test
  void WebP는_세_가지_머리말에서_크기를_읽어_긴_변을_제한한다() {
    assertThat(PhotoThumbnailer.smallWebp(webp(1_280, 720))).isTrue();
    assertThat(PhotoThumbnailer.smallWebp(webp(720, 1_281))).isFalse();
    assertThat(PhotoThumbnailer.smallWebp(webp(70_000, 10))).isFalse();
    byte[] lossless = webp(1, 1);
    lossless[15] = 'L';
    java.nio.ByteBuffer.wrap(lossless)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .putInt(21, 1_279 | 1_279 << 14);
    assertThat(PhotoThumbnailer.smallWebp(lossless)).isTrue();
    java.nio.ByteBuffer.wrap(lossless)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .putInt(21, 1_279 | 1_280 << 14);
    assertThat(PhotoThumbnailer.smallWebp(lossless)).isFalse();
    byte[] lossy = webp(1, 1);
    lossy[15] = ' ';
    var sizes = java.nio.ByteBuffer.wrap(lossy).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    sizes.putShort(26, (short) 1_280).putShort(28, (short) 900);
    assertThat(PhotoThumbnailer.smallWebp(lossy)).isTrue();
    sizes.putShort(26, (short) 4_000);
    assertThat(PhotoThumbnailer.smallWebp(lossy)).isFalse();
    assertThat(PhotoThumbnailer.smallWebp(new byte[29])).isFalse();
    assertThat(PhotoThumbnailer.smallWebp(new byte[40])).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"jpg", "png"})
  void 화소가_적어도_한_변이_지나치게_긴_사진은_풀지_않는다(String format) throws Exception {
    byte[] wide = image(30_000, 8, BufferedImage.TYPE_INT_RGB, format);
    byte[] tall = image(8, 30_000, BufferedImage.TYPE_INT_RGB, format);
    assertThat(PhotoThumbnailer.jpeg(wide, format)).isEmpty();
    assertThat(PhotoThumbnailer.jpeg(tall, format)).isEmpty();
    byte[] panorama = image(16_000, 8, BufferedImage.TYPE_INT_RGB, format);
    assertThat(PhotoThumbnailer.jpeg(panorama, format)).isPresent();
  }
}
