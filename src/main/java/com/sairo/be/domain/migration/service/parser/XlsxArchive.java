package com.sairo.be.domain.migration.service.parser;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipException;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.InputStreamStatistics;
import org.apache.poi.openxml4j.util.ZipEntrySource;

final class XlsxArchive implements ZipEntrySource {

  static final int MAX_ENTRIES = 20_000;
  static final long MAX_SHEET_BYTES = 1024L * 1024 * 1024;
  static final long MAX_SHARED_STRINGS_BYTES = 1024L * 1024 * 1024;
  static final long MAX_TOTAL_BYTES = 1536L * 1024 * 1024;

  private static final long RATIO_GRACE_BYTES = 100L * 1024;
  private static final Pattern PICTURE = Pattern.compile("xl/media/[^/\\\\]+");
  private static final Pattern SHEET = Pattern.compile("xl/worksheets/[^/\\\\]+\\.xml");
  private static final String SHARED_STRINGS = "xl/sharedStrings.xml";

  private final ZipFile file;
  private final Runnable progress;
  private final Map<String, ZipArchiveEntry> entries = new LinkedHashMap<>();
  private final long maxTotal;
  private long sheetsRead;
  private boolean sharedStringsOpened;
  private boolean sheetsStarted;
  private boolean closed;

  private XlsxArchive(ZipFile file, Runnable progress, long maxTotal) {
    this.file = file;
    this.progress = progress;
    this.maxTotal = maxTotal;
  }

  static XlsxArchive open(Path path, Runnable progress) throws IOException {
    return open(path, progress, MAX_TOTAL_BYTES);
  }

  static XlsxArchive open(Path path, Runnable progress, long maxTotal) throws IOException {
    XlsxArchive archive = new XlsxArchive(zip(path), progress, maxTotal);
    try {
      archive.index();
      archive.requireWithinBudget();
      return archive;
    } catch (IOException | RuntimeException failure) {
      SpreadsheetTempFile.closeAfter(failure, archive);
      throw failure;
    }
  }

  private static ZipFile zip(Path path) throws IOException {
    SpreadsheetTempFile content = SpreadsheetTempFile.open(path);
    try {
      return ZipFile.builder().setSeekableByteChannel(content).get();
    } catch (IOException | RuntimeException failure) {
      SpreadsheetTempFile.closeAfter(failure, content);
      throw failure;
    }
  }

  void startSheets() {
    sheetsStarted = true;
  }

  private void index() throws IOException {
    Set<String> names = new HashSet<>();
    int found = 0;
    Enumeration<ZipArchiveEntry> all = file.getEntries();
    while (all.hasMoreElements()) {
      ZipArchiveEntry entry = all.nextElement();
      if (++found > MAX_ENTRIES) {
        throw XlsxSheetReader.tooLarge();
      }
      String name = entry.getName();
      if (!names.add(name.toLowerCase(Locale.ROOT))) {
        throw new ZipException("같은 이름의 항목이 둘 이상입니다.");
      }
      if (PICTURE.matcher(name).matches()) {
        continue;
      }
      if (entries.size() == SpreadsheetParser.MAX_ZIP_ENTRIES) {
        throw XlsxSheetReader.tooLarge();
      }
      entries.put(name.toLowerCase(Locale.ROOT), entry);
    }
  }

  private void requireWithinBudget() throws IOException {
    byte[] buffer = new byte[8192];
    long total = 0;
    for (ZipArchiveEntry entry : entries.values()) {
      try (InputStream input =
          new Bounded(file.getInputStream(entry), limit(entry), false, false)) {
        for (int read = input.read(buffer); read >= 0; read = input.read(buffer)) {
          total += read;
          if (total > maxTotal) {
            throw XlsxSheetReader.tooLarge();
          }
        }
      }
    }
  }

  @Override
  public Enumeration<? extends ZipArchiveEntry> getEntries() {
    return Collections.enumeration(entries.values());
  }

  @Override
  public ZipArchiveEntry getEntry(String path) {
    return entries.get(path.replace('\\', '/').toLowerCase(Locale.ROOT));
  }

  @Override
  public InputStream getInputStream(ZipArchiveEntry entry) throws IOException {
    if (getEntry(entry.getName()) != entry) {
      throw new ZipException("읽지 않는 항목입니다.");
    }
    if (isSheet(entry) && !sheetsStarted) {
      throw new ZipException("시트로만 읽는 항목입니다.");
    }
    if (SHARED_STRINGS.equals(entry.getName())) {
      if (sharedStringsOpened) {
        throw new ZipException("공유 문자열로만 읽는 항목입니다.");
      }
      sharedStringsOpened = true;
    }
    return new Bounded(file.getInputStream(entry), limit(entry), true, isSheet(entry));
  }

  private static boolean isSheet(ZipArchiveEntry entry) {
    return SHEET.matcher(entry.getName()).matches();
  }

  private static long limit(ZipArchiveEntry entry) {
    if (isSheet(entry)) {
      return MAX_SHEET_BYTES;
    }
    return SHARED_STRINGS.equals(entry.getName())
        ? MAX_SHARED_STRINGS_BYTES
        : SpreadsheetParser.MAX_ZIP_ENTRY_BYTES;
  }

  @Override
  public void close() throws IOException {
    closed = true;
    file.close();
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  private final class Bounded extends FilterInputStream {

    private final InputStreamStatistics statistics;
    private final long limit;
    private final boolean sheet;
    private long size;

    private Bounded(InputStream input, long limit, boolean ratio, boolean sheet) {
      super(input);
      this.sheet = sheet;
      this.statistics = ratio && input instanceof InputStreamStatistics counted ? counted : null;
      this.limit = limit;
    }

    @Override
    public int read() throws IOException {
      int value = super.read();
      if (value >= 0) {
        count(1);
      }
      return value;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
      int read = super.read(target, offset, length);
      if (read > 0) {
        count(read);
      }
      return read;
    }

    @Override
    public long skip(long length) throws IOException {
      long skipped = super.skip(length);
      count(skipped);
      return skipped;
    }

    @Override
    public boolean markSupported() {
      return false;
    }

    private void count(long read) {
      progress.run();
      size += read;
      if (sheet) {
        sheetsRead += read;
      }
      if (size > limit
          || sheetsRead > maxTotal
          || (size > RATIO_GRACE_BYTES
              && statistics != null
              && statistics.getCompressedCount() < size * SpreadsheetParser.MIN_INFLATE_RATIO)) {
        throw XlsxSheetReader.tooLarge();
      }
    }
  }
}
