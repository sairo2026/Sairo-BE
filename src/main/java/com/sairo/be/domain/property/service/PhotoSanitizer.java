package com.sairo.be.domain.property.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

public final class PhotoSanitizer {

  public static final long MAX_BYTES = 10L * 1024 * 1024;
  private static final long MAX_PIXELS = 300_000_000;
  private static final int MAX_SIDE = 65_535;

  private static final Set<String> PNG_DROPPED = Set.of("eXIf", "tEXt", "zTXt", "iTXt");
  private static final Set<String> WEBP_DROPPED = Set.of("EXIF", "XMP ");
  private static final int JPEG_APP1 = 0xE1;
  private static final int JPEG_APP13 = 0xED;
  private static final int JPEG_COMMENT = 0xFE;

  public record Sanitized(String extension, String contentType, byte[] content) {}

  private PhotoSanitizer() {}

  static void requireSize(long bytes) {
    if (bytes > MAX_BYTES) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(new FieldErrorItem("file", FieldErrorCode.TOO_LONG, "파일은 10MB 이하여야 합니다.")));
    }
  }

  private static void requireDimensions(long width, long height) {
    if (width > MAX_SIDE || height > MAX_SIDE || width * height > MAX_PIXELS) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  "file", FieldErrorCode.OUT_OF_RANGE, "사진은 한 변 65,535픽셀, 전체 3억 화소 이하여야 합니다.")));
    }
  }

  public static Sanitized sanitize(byte[] data) {
    requireSize(data.length);
    if (data.length >= 3
        && (data[0] & 0xFF) == 0xFF
        && (data[1] & 0xFF) == 0xD8
        && (data[2] & 0xFF) == 0xFF) {
      return new Sanitized("jpg", "image/jpeg", stripJpeg(data));
    }
    if (data.length >= 8 && isPngSignature(data)) {
      return new Sanitized("png", "image/png", stripPng(data));
    }
    if (data.length >= 12 && ascii(data, 0, 4).equals("RIFF") && ascii(data, 8, 4).equals("WEBP")) {
      return new Sanitized("webp", "image/webp", stripWebp(data));
    }
    throw invalid("JPG, PNG, WebP 형식만 올릴 수 있습니다.");
  }

  private static byte[] stripJpeg(byte[] data) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
    out.write(data, 0, 2);
    int pos = 2;
    boolean framed = false;
    int width = 0;
    int height = 0;
    boolean scanned = false;
    while (pos < data.length) {
      if ((data[pos] & 0xFF) != 0xFF) {
        throw invalid("손상된 이미지입니다.");
      }
      while (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
        pos++;
      }
      if (pos >= data.length) {
        throw invalid("손상된 이미지입니다.");
      }
      int marker = data[pos] & 0xFF;
      int markerStart = pos - 1;
      pos++;
      if (marker == 0xD9) {
        if (!scanned || height == 0) {
          throw invalid("손상된 이미지입니다.");
        }
        out.write(data, markerStart, pos - markerStart);
        return out.toByteArray();
      }
      if (marker == 0x01 || marker == 0x00 || (marker >= 0xD0 && marker <= 0xD7)) {
        out.write(data, markerStart, pos - markerStart);
        continue;
      }
      if (pos + 2 > data.length) {
        throw invalid("손상된 이미지입니다.");
      }
      int length = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
      int segmentEnd = pos + length;
      if (length < 2 || segmentEnd > data.length) {
        throw invalid("손상된 이미지입니다.");
      }
      if (isJpegFrame(marker)) {
        if (length < 8) {
          throw invalid("손상된 이미지입니다.");
        }
        height = (int) readBig(data, pos + 3, 2);
        width = (int) readBig(data, pos + 5, 2);
        if (width == 0) {
          throw invalid("손상된 이미지입니다.");
        }
        requireDimensions(width, height);
        framed = true;
      }
      if (marker == 0xDC && height == 0 && length == 4) {
        height = (int) readBig(data, pos + 2, 2);
        requireDimensions(width, height);
      }
      if (marker == 0xDA) {
        if (!framed) {
          throw invalid("손상된 이미지입니다.");
        }
        int scanEnd = jpegScanEnd(data, segmentEnd);
        if (scanEnd == segmentEnd) {
          throw invalid("손상된 이미지입니다.");
        }
        out.write(data, markerStart, scanEnd - markerStart);
        pos = scanEnd;
        scanned = true;
        continue;
      }
      boolean dropped = marker == JPEG_APP1 || marker == JPEG_APP13 || marker == JPEG_COMMENT;
      if (!dropped) {
        out.write(data, markerStart, segmentEnd - markerStart);
      }
      pos = segmentEnd;
    }
    throw invalid("손상된 이미지입니다.");
  }

  private static boolean isJpegFrame(int marker) {
    return marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
  }

  // Progressive JPEG는 스캔 사이에도 메타데이터를 담을 수 있다. FF00과 재시작 마커는 스캔에 남긴다.
  private static int jpegScanEnd(byte[] data, int pos) {
    while (pos < data.length) {
      if ((data[pos++] & 0xFF) != 0xFF) {
        continue;
      }
      int start = pos - 1;
      while (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
        pos++;
      }
      if (pos == data.length) {
        break;
      }
      int marker = data[pos++] & 0xFF;
      if (marker != 0 && (marker < 0xD0 || marker > 0xD7)) {
        return start;
      }
    }
    throw invalid("손상된 이미지입니다.");
  }

  private static boolean isPngSignature(byte[] data) {
    int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    for (int i = 0; i < signature.length; i++) {
      if ((data[i] & 0xFF) != signature[i]) {
        return false;
      }
    }
    return true;
  }

  private static byte[] stripPng(byte[] data) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
    out.write(data, 0, 8);
    int pos = 8;
    boolean ended = false;
    boolean hasData = false;
    while (pos < data.length) {
      if (pos + 12 > data.length) {
        throw invalid("손상된 이미지입니다.");
      }
      long length = readInt(data, pos, false);
      String type = ascii(data, pos + 4, 4);
      long chunkEnd = pos + 12L + length;
      if (length < 0 || chunkEnd > data.length) {
        throw invalid("손상된 이미지입니다.");
      }
      if (pos == 8 && (!type.equals("IHDR") || length != 13)) {
        throw invalid("손상된 이미지입니다.");
      }
      if (pos == 8) {
        long width = readInt(data, pos + 8, false);
        long height = readInt(data, pos + 12, false);
        if (width == 0 || height == 0) {
          throw invalid("손상된 이미지입니다.");
        }
        requireDimensions(width, height);
      }
      if (type.equals("IDAT") && length > 0) {
        hasData = true;
      }
      if (!PNG_DROPPED.contains(type)) {
        out.write(data, pos, (int) (chunkEnd - pos));
      }
      pos = (int) chunkEnd;
      if (type.equals("IEND")) {
        ended = length == 0;
        break;
      }
    }
    if (!ended || !hasData) {
      throw invalid("손상된 이미지입니다.");
    }
    return out.toByteArray();
  }

  private static byte[] stripWebp(byte[] data) {
    long declared = readInt(data, 4, true);
    if (declared + 8 > data.length || declared < 4) {
      throw invalid("손상된 이미지입니다.");
    }
    int end = (int) (declared + 8);
    byte[] out = new byte[end];
    System.arraycopy(data, 0, out, 0, 12);
    int written = 12;
    boolean hasData = false;
    int pos = 12;
    while (pos < end) {
      if (pos + 8 > end) {
        throw invalid("손상된 이미지입니다.");
      }
      String type = ascii(data, pos, 4);
      long size = readInt(data, pos + 4, true);
      long padded = size + (size & 1);
      long chunkEnd = pos + 8L + padded;
      if (chunkEnd > end) {
        throw invalid("손상된 이미지입니다.");
      }
      if (type.equals("VP8X") && size != 10) {
        throw invalid("손상된 이미지입니다.");
      }
      requireWebpDimensions(data, pos + 8, type, size);
      if (size > 0 && (type.equals("VP8 ") || type.equals("VP8L") || type.equals("ANMF"))) {
        hasData = true;
      }
      if (!WEBP_DROPPED.contains(type)) {
        int length = (int) chunkEnd - pos;
        System.arraycopy(data, pos, out, written, length);
        if (type.equals("VP8X")) {
          out[written + 8] &= ~0x0C;
        }
        written += length;
      }
      pos = (int) chunkEnd;
    }
    if (!hasData) {
      throw invalid("손상된 이미지입니다.");
    }
    for (int i = 0; i < 4; i++) {
      out[4 + i] = (byte) ((written - 8) >>> (8 * i));
    }
    return written == end ? out : Arrays.copyOf(out, written);
  }

  private static void requireWebpDimensions(byte[] data, int start, String type, long size) {
    if (type.equals("VP8X")) {
      requireDimensions(1 + readLittle(data, start + 4, 3), 1 + readLittle(data, start + 7, 3));
    } else if (type.equals("VP8L")) {
      if (size < 5 || data[start] != 0x2F) {
        throw invalid("손상된 이미지입니다.");
      }
      long bits = readLittle(data, start + 1, 4);
      requireDimensions(1 + (bits & 0x3FFF), 1 + ((bits >> 14) & 0x3FFF));
    } else if (type.equals("VP8 ")) {
      if (size < 10 || (data[start] & 1) != 0 || readBig(data, start + 3, 3) != 0x9D012A) {
        throw invalid("손상된 이미지입니다.");
      }
      long width = readLittle(data, start + 6, 2) & 0x3FFF;
      long height = readLittle(data, start + 8, 2) & 0x3FFF;
      if (width == 0 || height == 0) {
        throw invalid("손상된 이미지입니다.");
      }
      requireDimensions(width, height);
    }
  }

  private static long readInt(byte[] data, int offset, boolean littleEndian) {
    return littleEndian ? readLittle(data, offset, 4) : readBig(data, offset, 4);
  }

  private static long readBig(byte[] data, int offset, int length) {
    long value = 0;
    for (int i = 0; i < length; i++) {
      value = (value << 8) | (data[offset + i] & 0xFF);
    }
    return value;
  }

  private static long readLittle(byte[] data, int offset, int length) {
    long value = 0;
    for (int i = length - 1; i >= 0; i--) {
      value = (value << 8) | (data[offset + i] & 0xFF);
    }
    return value;
  }

  private static String ascii(byte[] data, int offset, int length) {
    return new String(data, offset, length, java.nio.charset.StandardCharsets.ISO_8859_1);
  }

  private static BusinessException invalid(String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(new FieldErrorItem("file", FieldErrorCode.INVALID_FORMAT, message)));
  }
}
