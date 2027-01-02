package com.sairo.be.domain.property.service;

import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;

final class PhotoOrientation {

  static final int UPRIGHT = 1;
  private static final int TAG = 0x0112;
  private static final int SHORT = 3;
  private static final int LONG = 4;
  private static final byte[] EXIF = "Exif\0\0".getBytes(StandardCharsets.US_ASCII);

  private PhotoOrientation() {}

  static int read(byte[] data, int start, int end) {
    int base = startsWith(data, start, end, "Exif\0") ? start + EXIF.length : start;
    if (end - base < 8) {
      return UPRIGHT;
    }
    boolean little = data[base] == 'I' && data[base + 1] == 'I';
    if ((!little && (data[base] != 'M' || data[base + 1] != 'M'))
        || number(data, base + 2, 2, little) != 42) {
      return UPRIGHT;
    }
    long directory = base + number(data, base + 4, 4, little);
    if (directory + 2 > end) {
      return UPRIGHT;
    }
    long count = number(data, (int) directory, 2, little);
    for (long entry = directory + 2; count > 0 && entry + 12 <= end; count--, entry += 12) {
      int at = (int) entry;
      if (number(data, at, 2, little) == TAG) {
        long type = number(data, at + 2, 2, little);
        long value =
            type == SHORT || type == LONG
                ? number(data, at + 8, type == SHORT ? 2 : 4, little)
                : UPRIGHT;
        return value > UPRIGHT && value <= 8 ? (int) value : UPRIGHT;
      }
    }
    return UPRIGHT;
  }

  static byte[] tiff(int orientation) {
    return new byte[] {
      'M',
      'M',
      0,
      42,
      0,
      0,
      0,
      8,
      0,
      1,
      1,
      0x12,
      0,
      SHORT,
      0,
      0,
      0,
      1,
      0,
      (byte) orientation,
      0,
      0,
      0,
      0,
      0,
      0
    };
  }

  static byte[] jpegSegment(int orientation) {
    byte[] tiff = tiff(orientation);
    byte[] segment = new byte[4 + EXIF.length + tiff.length];
    segment[0] = (byte) 0xFF;
    segment[1] = (byte) 0xE1;
    segment[3] = (byte) (segment.length - 2);
    System.arraycopy(EXIF, 0, segment, 4, EXIF.length);
    System.arraycopy(tiff, 0, segment, 4 + EXIF.length, tiff.length);
    return segment;
  }

  static int of(byte[] content, String extension) {
    return switch (extension) {
      case "jpg" -> ofJpeg(content);
      case "png" -> ofPng(content);
      default -> UPRIGHT;
    };
  }

  private static int ofJpeg(byte[] data) {
    long pos = 2;
    while (pos + 4 <= data.length && (data[(int) pos] & 0xFF) == 0xFF) {
      int at = (int) pos;
      int marker = data[at + 1] & 0xFF;
      if (marker == 0xDA) {
        break;
      }
      long next = pos + 2 + number(data, at + 2, 2, false);
      if (marker == 0xE1 && next <= data.length && startsWith(data, at + 4, (int) next, "Exif\0")) {
        return read(data, at + 4, (int) next);
      }
      pos = next;
    }
    return UPRIGHT;
  }

  private static int ofPng(byte[] data) {
    long pos = 8;
    while (pos + 12 <= data.length) {
      int at = (int) pos;
      long next = pos + 12 + number(data, at, 4, false);
      if (next <= data.length && startsWith(data, at + 4, at + 8, "eXIf")) {
        return read(data, at + 8, (int) next - 4);
      }
      pos = next;
    }
    return UPRIGHT;
  }

  static BufferedImage upright(BufferedImage image, int orientation) {
    if (orientation == UPRIGHT) {
      return image;
    }
    int width = image.getWidth();
    int height = image.getHeight();
    boolean turned = orientation >= 5;
    BufferedImage target =
        new BufferedImage(
            turned ? height : width, turned ? width : height, BufferedImage.TYPE_INT_RGB);
    for (int y = 0; y < target.getHeight(); y++) {
      for (int x = 0; x < target.getWidth(); x++) {
        int rgb =
            switch (orientation) {
              case 2 -> image.getRGB(width - 1 - x, y);
              case 3 -> image.getRGB(width - 1 - x, height - 1 - y);
              case 4 -> image.getRGB(x, height - 1 - y);
              case 5 -> image.getRGB(y, x);
              case 6 -> image.getRGB(y, height - 1 - x);
              case 7 -> image.getRGB(width - 1 - y, height - 1 - x);
              default -> image.getRGB(width - 1 - y, x);
            };
        target.setRGB(x, y, rgb);
      }
    }
    return target;
  }

  static boolean startsWith(byte[] data, int start, int end, String text) {
    if (end - start < text.length()) {
      return false;
    }
    for (int i = 0; i < text.length(); i++) {
      if (data[start + i] != text.charAt(i)) {
        return false;
      }
    }
    return true;
  }

  private static long number(byte[] data, int offset, int size, boolean little) {
    long value = 0;
    for (int i = 0; i < size; i++) {
      value = (value << 8) | (data[offset + (little ? size - 1 - i : i)] & 0xFF);
    }
    return value;
  }
}
