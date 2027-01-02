package com.sairo.be.domain.property.service;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

final class PhotoThumbnailer {

  static final int MAX_EDGE = 320;
  static final int MAX_SIDE = 20_000;
  static final int MAX_WEBP_SIDE = 1_280;
  static final long MAX_PIXELS = 60_000_000L;
  static final long MAX_PROGRESSIVE_PIXELS = 16_000_000L;

  private PhotoThumbnailer() {}

  static Optional<byte[]> jpeg(byte[] source, String extension) {
    String format =
        switch (extension) {
          case "jpg" -> "jpeg";
          case "png" -> "png";
          default -> null;
        };
    if (format == null) {
      return Optional.empty();
    }
    ImageReader reader = ImageIO.getImageReadersByFormatName(format).next();
    try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
      reader.setInput(input, true, true);
      int width = reader.getWidth(0);
      int height = reader.getHeight(0);
      long limit = progressiveJpeg(source) ? MAX_PROGRESSIVE_PIXELS : MAX_PIXELS;
      if (width < 1
          || height < 1
          || Math.max(width, height) > MAX_SIDE
          || (long) width * height > limit) {
        return Optional.empty();
      }
      int step = Math.max(1, Math.max(width, height) / (MAX_EDGE * 2));
      ImageReadParam param = reader.getDefaultReadParam();
      param.setSourceSubsampling(step, step, 0, 0);
      BufferedImage small = shrink(reader.read(0, param));
      return Optional.of(
          encode(PhotoOrientation.upright(small, PhotoOrientation.of(source, extension))));
    } catch (IOException | RuntimeException e) {
      return Optional.empty();
    } finally {
      reader.dispose();
    }
  }

  static boolean smallWebp(byte[] data) {
    if (data.length < 30) {
      return false;
    }
    int width;
    int height;
    switch (new String(data, 12, 4, StandardCharsets.ISO_8859_1)) {
      case "VP8X" -> {
        width = 1 + little(data, 24, 3);
        height = 1 + little(data, 27, 3);
      }
      case "VP8L" -> {
        int bits = little(data, 21, 4);
        width = 1 + (bits & 0x3FFF);
        height = 1 + (bits >>> 14 & 0x3FFF);
      }
      case "VP8 " -> {
        width = little(data, 26, 2) & 0x3FFF;
        height = little(data, 28, 2) & 0x3FFF;
      }
      default -> {
        return false;
      }
    }
    return width > 0 && height > 0 && Math.max(width, height) <= MAX_WEBP_SIDE;
  }

  private static int little(byte[] data, int from, int length) {
    int value = 0;
    for (int i = 0; i < length; i++) {
      value |= (data[from + i] & 0xFF) << 8 * i;
    }
    return value;
  }

  private static BufferedImage shrink(BufferedImage image) {
    double scale = Math.min(1.0, (double) MAX_EDGE / Math.max(image.getWidth(), image.getHeight()));
    int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
    int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
    BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    Graphics2D graphics = target.createGraphics();
    try {
      graphics.setColor(Color.WHITE);
      graphics.fillRect(0, 0, width, height);
      graphics.setRenderingHint(
          RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
      graphics.drawImage(image, 0, 0, width, height, null);
    } finally {
      graphics.dispose();
    }
    return target;
  }

  private static byte[] encode(BufferedImage image) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (var output = new MemoryCacheImageOutputStream(bytes)) {
      if (!ImageIO.write(image, "jpg", output)) {
        throw new IOException("JPEG writer is unavailable");
      }
    }
    return bytes.toByteArray();
  }

  static boolean progressiveJpeg(byte[] data) {
    if (data.length < 4 || (data[0] & 0xFF) != 0xFF || (data[1] & 0xFF) != 0xD8) {
      return false;
    }
    int pos = 2;
    while (pos + 3 < data.length && (data[pos] & 0xFF) == 0xFF) {
      int marker = data[pos + 1] & 0xFF;
      if (marker == 0xFF) {
        pos++;
        continue;
      }
      boolean frame =
          marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
      if (frame) {
        return (marker & 0x03) == 0x02;
      }
      pos += 2 + (((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF));
    }
    return false;
  }
}
