package com.sairo.be.domain.property.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;

public final class PhotoSanitizer {

  public static final long MAX_BYTES = 10L * 1024 * 1024;

  private static final Set<String> PNG_KEPT =
      Set.of(
          "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "cICP", "mDCV", "cLLI", "sBIT", "bKGD", "hIST",
          "sPLT", "pHYs", "acTL", "fcTL", "fdAT");
  private static final Set<String> WEBP_KEPT =
      Set.of("VP8X", "VP8 ", "VP8L", "ALPH", "ANIM", "ANMF", "ICCP");
  private static final int JPEG_APP0 = 0xE0;
  private static final int JPEG_APP1 = 0xE1;
  private static final int JPEG_APP2 = 0xE2;
  private static final int JPEG_APP14 = 0xEE;
  private static final int JPEG_APP15 = 0xEF;
  private static final int WEBP_EXIF_FLAG = 0x08;
  private static final int WEBP_XMP_FLAG = 0x04;
  private static final int ORIENTATION_ROOM = 64;
  static final long MAX_STORED_BYTES = MAX_BYTES + ORIENTATION_ROOM;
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
    ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + ORIENTATION_ROOM);
    out.write(data, 0, 2);
    int orientation = PhotoOrientation.UPRIGHT;
    int pos = 2;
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
        if (!scanned) {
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
      if (marker == 0xDA) {
        int scanEnd = jpegScanEnd(data, segmentEnd);
        if (scanEnd == segmentEnd) {
          throw invalid("손상된 이미지입니다.");
        }
        out.write(data, markerStart, scanEnd - markerStart);
        pos = scanEnd;
        scanned = true;
        continue;
      }
      if (keptSegment(data, marker, pos + 2, segmentEnd)) {
        out.write(data, markerStart, segmentEnd - markerStart);
      } else if (marker == JPEG_APP1
          && !scanned
          && orientation == PhotoOrientation.UPRIGHT
          && PhotoOrientation.startsWith(data, pos + 2, segmentEnd, "Exif\0")) {
        orientation = PhotoOrientation.read(data, pos + 2, segmentEnd);
        if (orientation != PhotoOrientation.UPRIGHT) {
          out.writeBytes(PhotoOrientation.jpegSegment(orientation));
        }
      }
      pos = segmentEnd;
    }
    throw invalid("손상된 이미지입니다.");
  }

  private static boolean keptSegment(byte[] data, int marker, int start, int end) {
    if (marker == JPEG_COMMENT) {
      return false;
    }
    if (marker < JPEG_APP0 || marker > JPEG_APP15) {
      return true;
    }
    return switch (marker) {
      case JPEG_APP0 -> PhotoOrientation.startsWith(data, start, end, "JFIF\0");
      case JPEG_APP2 -> PhotoOrientation.startsWith(data, start, end, "ICC_PROFILE\0");
      case JPEG_APP14 -> PhotoOrientation.startsWith(data, start, end, "Adobe");
      default -> false;
    };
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
    ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + ORIENTATION_ROOM);
    out.write(data, 0, 8);
    int orientation = PhotoOrientation.UPRIGHT;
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
      if (type.equals("IDAT") && length > 0) {
        hasData = true;
      }
      if (Character.isUpperCase(type.charAt(0)) || PNG_KEPT.contains(type)) {
        out.write(data, pos, (int) (chunkEnd - pos));
      } else if (type.equals("eXIf") && orientation == PhotoOrientation.UPRIGHT) {
        orientation = PhotoOrientation.read(data, pos + 8, (int) chunkEnd - 4);
        if (orientation != PhotoOrientation.UPRIGHT) {
          writePngOrientation(out, orientation);
        }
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

  private static void writePngOrientation(ByteArrayOutputStream out, int orientation) {
    byte[] tiff = PhotoOrientation.tiff(orientation);
    ByteBuffer chunk = ByteBuffer.allocate(12 + tiff.length);
    chunk.putInt(tiff.length).put("eXIf".getBytes(StandardCharsets.US_ASCII)).put(tiff);
    CRC32 crc = new CRC32();
    crc.update(chunk.array(), 4, 4 + tiff.length);
    chunk.putInt((int) crc.getValue());
    out.writeBytes(chunk.array());
  }

  private static byte[] stripWebp(byte[] data) {
    long declared = readInt(data, 4, true);
    if (declared + 8 > data.length || declared < 4) {
      throw invalid("손상된 이미지입니다.");
    }
    int end = (int) (declared + 8);
    byte[] out = new byte[end + ORIENTATION_ROOM];
    int orientation = PhotoOrientation.UPRIGHT;
    int flags = 0;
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
      if (size > 0 && (type.equals("VP8 ") || type.equals("VP8L") || type.equals("ANMF"))) {
        hasData = true;
      }
      if (type.equals("EXIF") && flags > 0 && orientation == PhotoOrientation.UPRIGHT) {
        orientation = PhotoOrientation.read(data, pos + 8, (int) (pos + 8 + size));
        if (orientation != PhotoOrientation.UPRIGHT) {
          byte[] tiff = PhotoOrientation.tiff(orientation);
          System.arraycopy(data, pos, out, written, 4);
          out[written + 4] = (byte) tiff.length;
          System.arraycopy(tiff, 0, out, written + 8, tiff.length);
          written += 8 + tiff.length;
          out[flags] |= WEBP_EXIF_FLAG;
        }
      } else if (WEBP_KEPT.contains(type)) {
        int length = (int) chunkEnd - pos;
        System.arraycopy(data, pos, out, written, length);
        if (type.equals("VP8X")) {
          flags = written + 8;
          out[flags] &= ~(WEBP_EXIF_FLAG | WEBP_XMP_FLAG);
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
    return Arrays.copyOf(out, written);
  }

  private static long readInt(byte[] data, int offset, boolean littleEndian) {
    long value = 0;
    for (int i = 0; i < 4; i++) {
      int b = data[offset + (littleEndian ? 3 - i : i)] & 0xFF;
      value = (value << 8) | b;
    }
    return value;
  }

  private static String ascii(byte[] data, int offset, int length) {
    return new String(data, offset, length, StandardCharsets.ISO_8859_1);
  }

  private static BusinessException invalid(String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(new FieldErrorItem("file", FieldErrorCode.INVALID_FORMAT, message)));
  }
}
