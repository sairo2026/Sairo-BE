package com.sairo.be.domain.migration.service.parser;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;

public final class SpreadsheetParser {

  public static final int MAX_ROWS = 10_000;
  public static final int MAX_COLUMNS = 100;
  public static final long MAX_BYTES = 20L * 1024 * 1024;
  public static final int MAX_SHEETS = 50;
  public static final int MAX_CELL_CHARACTERS = 32_767;
  public static final long MAX_RETAINED_CHARACTERS = 20_000_000L;
  public static final int MAX_SHARED_STRINGS = 500_000;
  public static final long MAX_SHARED_STRING_CHARACTERS = 20_000_000L;
  public static final long MAX_ZIP_ENTRY_BYTES = 64L * 1024 * 1024;
  public static final long MAX_ZIP_TOTAL_BYTES = 128L * 1024 * 1024;
  public static final long MAX_ZIP_ENTRIES = 1_000;
  public static final double MIN_INFLATE_RATIO = 0.01d;
  public static final String CONTENT_FIELD = "content";

  private static final int NUL_SCAN_LIMIT = 64 * 1024;
  private static final int[] OLE = {0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1};

  private enum Format {
    CSV,
    XLS,
    XLSX
  }

  private SpreadsheetParser() {}

  public static ParsedFile parse(byte[] content, String fileName, String keepSheet) {
    Format format = detect(content, fileName);
    SheetCollector collector = new SheetCollector(keepSheet);
    try {
      switch (format) {
        case CSV -> CsvSheetReader.read(content, collector);
        case XLSX -> XlsxSheetReader.read(content, collector);
        case XLS -> XlsSheetReader.read(content, collector);
      }
    } catch (Exception | StackOverflowError e) {
      throw rejected(e);
    }
    if (collector.sheets().isEmpty()) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(new FieldErrorItem("file", FieldErrorCode.INVALID_VALUE, "읽을 수 있는 데이터가 없습니다.")));
    }
    return new ParsedFile(List.copyOf(collector.sheets()));
  }

  public static void stream(Path file, String fileName, SheetRows rows) {
    stream(file, fileName, rows, () -> {});
  }

  public static void stream(Path file, String fileName, SheetRows rows, Runnable progress) {
    Relay relay = new Relay(rows);
    try {
      byte[] head;
      try (InputStream input = Files.newInputStream(file)) {
        head = input.readNBytes(NUL_SCAN_LIMIT);
      }
      if (startsWith(head, OLE)) {
        rejectEncrypted(file);
        if (!"xls".equals(extensionOf(fileName))) {
          throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        }
        XlsEventSheetReader.read(file, relay);
        return;
      }
      switch (detect(head, fileName)) {
        case CSV -> CsvSheetReader.read(file, relay);
        case XLSX -> XlsxSheetReader.read(file, relay, () -> relay.pass(progress));
        case XLS -> throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
      }
    } catch (Exception | StackOverflowError e) {
      throw relay.failure != null ? relay.failure : rejected(e);
    }
  }

  public static String csvCell(String value) {
    return CsvSheetReader.guarded(value);
  }

  public static BusinessException limitExceeded(String field, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.IMPORT_LIMIT_EXCEEDED,
        List.of(new FieldErrorItem(field, FieldErrorCode.OUT_OF_RANGE, message)));
  }

  private static final class Relay implements SheetRows {

    private final SheetRows target;
    private RuntimeException failure;

    private Relay(SheetRows target) {
      this.target = target;
    }

    @Override
    public void start(String sheetName) {
      pass(() -> target.start(sheetName));
    }

    @Override
    public void row(int rowNumber, List<String> cells) {
      pass(() -> target.row(rowNumber, cells));
    }

    @Override
    public void end() {
      pass(target::end);
    }

    private void pass(Runnable step) {
      try {
        step.run();
      } catch (RuntimeException e) {
        failure = e;
        throw e;
      }
    }
  }

  private static RuntimeException rejected(Throwable error) {
    if (error instanceof BusinessException business) {
      return business;
    }
    if (error instanceof UncheckedIOException storage) {
      return storage;
    }
    if (error instanceof EncryptedDocumentException) {
      return new BusinessException(ErrorCode.ENCRYPTED_FILE_REJECTED);
    }
    BusinessException cause = businessCause(error);
    return cause != null ? cause : new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
  }

  private static BusinessException businessCause(Throwable error) {
    for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
      if (cause instanceof BusinessException business) {
        return business;
      }
      if (cause == cause.getCause()) {
        return null;
      }
    }
    return null;
  }

  private static Format detect(byte[] content, String fileName) {
    String extension = extensionOf(fileName);
    boolean zip = startsWith(content, 0x50, 0x4B, 0x03, 0x04);
    boolean ole = startsWith(content, OLE);
    switch (extension) {
      case "xlsx" -> {
        if (zip) {
          return Format.XLSX;
        }
        if (ole) {
          rejectEncrypted(content);
        }
        throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
      }
      case "xls" -> {
        if (ole) {
          rejectEncrypted(content);
          return Format.XLS;
        }
        throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
      }
      case "csv" -> {
        if (zip || ole || containsNul(content)) {
          throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        }
        return Format.CSV;
      }
      default -> throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
    }
  }

  private static void rejectEncrypted(byte[] content) {
    try (POIFSFileSystem fileSystem = new POIFSFileSystem(new ByteArrayInputStream(content))) {
      rejectEncrypted(fileSystem);
    } catch (IOException | RuntimeException e) {
      throw rejected(e);
    }
  }

  private static void rejectEncrypted(Path file) {
    try (POIFSFileSystem fileSystem = new POIFSFileSystem(file.toFile(), true)) {
      rejectEncrypted(fileSystem);
    } catch (IOException | RuntimeException e) {
      throw rejected(e);
    }
  }

  private static void rejectEncrypted(POIFSFileSystem fileSystem) throws IOException {
    if (fileSystem.getRoot().hasEntry("EncryptedPackage")
        || fileSystem.getRoot().hasEntry("EncryptionInfo")) {
      throw new BusinessException(ErrorCode.ENCRYPTED_FILE_REJECTED);
    }
  }

  private static String extensionOf(String fileName) {
    if (fileName == null) {
      return "";
    }
    int dot = fileName.lastIndexOf('.');
    return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
  }

  private static boolean startsWith(byte[] content, int... signature) {
    if (content.length < signature.length) {
      return false;
    }
    for (int i = 0; i < signature.length; i++) {
      if ((content[i] & 0xFF) != signature[i]) {
        return false;
      }
    }
    return true;
  }

  private static boolean containsNul(byte[] content) {
    int limit = Math.min(content.length, NUL_SCAN_LIMIT);
    for (int i = 0; i < limit; i++) {
      if (content[i] == 0) {
        return true;
      }
    }
    return false;
  }
}
