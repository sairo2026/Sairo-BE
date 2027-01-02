package com.sairo.be.domain.migration.service.parser;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.ss.usermodel.RichTextString;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.model.SharedStrings;
import org.apache.poi.xssf.usermodel.XSSFRelation;
import org.apache.poi.xssf.usermodel.XSSFRichTextString;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

final class SpooledSharedStrings extends DefaultHandler implements SharedStrings, Closeable {

  static final int MAX_ITEMS = 6_000_000;
  static final int MAX_CHARACTERS = 300_000_000;
  static final int MAX_ITEM_CHARACTERS = 1_000_000;

  private static final int PAGE = 1 << 16;
  private static final int WINDOW = 1 << 16;
  private static final int SCATTERED = 1 << 12;
  private static final int CHECKED_BYTES = 16 * 1024 * 1024;
  private static final int CACHED = 1 << 12;
  private static final int CACHED_CHARACTERS = 64;

  private final Path path;
  private final FileChannel file;
  private final List<int[]> ends = new ArrayList<>();
  private final byte[] window = new byte[WINDOW];
  private final int[] cachedItems = new int[CACHED];
  private final String[] cached = new String[CACHED];
  private StringBuilder text;
  private boolean textOpen;
  private boolean phonetic;
  private int count;
  private int uniqueCount;
  private int items;
  private int characters;
  private int buffered;
  private long written;
  private long windowStart;
  private int windowLength;

  SpooledSharedStrings(Path path, FileChannel file) {
    this.path = path;
    this.file = file;
    Arrays.fill(cachedItems, -1);
  }

  static SpooledSharedStrings read(OPCPackage pkg) throws Exception {
    Path path;
    SpooledSharedStrings strings;
    try {
      path = SpreadsheetTempFiles.create(".strings");
      try {
        SpreadsheetTempFiles.requireFree(path, 0);
        strings =
            new SpooledSharedStrings(
                path,
                FileChannel.open(
                    path,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.DELETE_ON_CLOSE));
      } catch (IOException | RuntimeException failure) {
        Files.deleteIfExists(path);
        throw failure;
      }
    } catch (IOException failure) {
      throw new SpreadsheetTempFile.Failure(failure);
    }
    try {
      List<PackagePart> parts =
          pkg.getPartsByContentType(XSSFRelation.SHARED_STRINGS.getContentType());
      if (!parts.isEmpty()) {
        strings.parse(parts.get(0));
      }
      return strings;
    } catch (Exception failure) {
      try {
        strings.close();
      } catch (RuntimeException closing) {
        failure.addSuppressed(closing);
      }
      throw failure;
    }
  }

  private void parse(PackagePart part) throws Exception {
    try (InputStream input = part.getInputStream();
        PushbackInputStream content = new PushbackInputStream(input, 1)) {
      int first = content.read();
      if (first < 0) {
        return;
      }
      content.unread(first);
      XMLReader parser = XMLHelper.newXMLReader();
      parser.setContentHandler(this);
      parser.parse(new InputSource(content));
    }
    flush();
    text = null;
  }

  private static boolean foreign(String uri) {
    return uri != null && !uri.equals(XSSFRelation.NS_SPREADSHEETML);
  }

  @Override
  public void startElement(String uri, String localName, String qName, Attributes attributes) {
    if (foreign(uri)) {
      return;
    }
    switch (localName) {
      case "sst" -> {
        count = number(attributes.getValue("count"), count);
        uniqueCount = number(attributes.getValue("uniqueCount"), uniqueCount);
        text = new StringBuilder(64);
      }
      case "si" -> {
        if (text != null) {
          text.setLength(0);
        }
      }
      case "t" -> textOpen = true;
      case "rPh" -> {
        phonetic = true;
        if (text != null && !text.isEmpty()) {
          text.append(' ');
        }
      }
      default -> {}
    }
  }

  private static int number(String value, int fallback) {
    return value == null ? fallback : (int) Long.parseLong(value);
  }

  @Override
  public void endElement(String uri, String localName, String qName) {
    if (foreign(uri)) {
      return;
    }
    switch (localName) {
      case "si" -> {
        if (text != null) {
          add();
        }
      }
      case "t" -> textOpen = false;
      case "rPh" -> phonetic = false;
      default -> {}
    }
  }

  @Override
  public void characters(char[] source, int start, int length) {
    if (!textOpen || text == null) {
      return;
    }
    if (text.length() + length > MAX_ITEM_CHARACTERS) {
      throw XlsxSheetReader.tooLarge();
    }
    text.append(source, start, length);
  }

  private void add() {
    if (items == MAX_ITEMS || text.length() > MAX_CHARACTERS - characters) {
      throw XlsxSheetReader.tooLarge();
    }
    for (int index = 0; index < text.length(); index++) {
      if (buffered == WINDOW) {
        flush();
      }
      char value = text.charAt(index);
      window[buffered++] = (byte) (value >> 8);
      window[buffered++] = (byte) value;
    }
    characters += text.length();
    if (items % PAGE == 0) {
      ends.add(new int[PAGE]);
    }
    ends.get(items / PAGE)[items % PAGE] = characters;
    items++;
  }

  private void flush() {
    try {
      if (written / CHECKED_BYTES != (written + buffered) / CHECKED_BYTES) {
        SpreadsheetTempFiles.requireFree(path.toAbsolutePath().getParent(), 0);
      }
      ByteBuffer content = ByteBuffer.wrap(window, 0, buffered);
      while (content.hasRemaining()) {
        written += file.write(content, written);
      }
      buffered = 0;
    } catch (IOException failure) {
      throw new SpreadsheetTempFile.Failure(failure);
    }
  }

  private int end(int item) {
    return item < 0 ? 0 : ends.get(item / PAGE)[item % PAGE];
  }

  @Override
  public RichTextString getItemAt(int item) {
    if (item < 0) {
      throw new IndexOutOfBoundsException(item);
    }
    if (item >= items) {
      throw new IllegalStateException("없는 공유 문자열입니다. 번호 " + item + ", 개수 " + items);
    }
    return new XSSFRichTextString(value(item));
  }

  private String value(int item) {
    int start = end(item - 1);
    int length = end(item) - start;
    if (length > CACHED_CHARACTERS) {
      return load(2L * start, 2 * length);
    }
    int slot = item % CACHED;
    if (cachedItems[slot] != item) {
      cached[slot] = load(2L * start, 2 * length);
      cachedItems[slot] = item;
    }
    return cached[slot];
  }

  private String load(long start, int length) {
    if (length > WINDOW) {
      byte[] content = new byte[length];
      fill(content, start, length);
      return new String(content, StandardCharsets.UTF_16BE);
    }
    if (start < windowStart || start + length > windowStart + windowLength) {
      boolean forward = start >= windowStart && start <= windowStart + windowLength + WINDOW;
      int wanted = forward ? WINDOW : Math.max(SCATTERED, length);
      int available = (int) Math.min(wanted, written - start);
      windowLength = 0;
      fill(window, start, available);
      windowStart = start;
      windowLength = available;
    }
    return new String(window, (int) (start - windowStart), length, StandardCharsets.UTF_16BE);
  }

  private void fill(byte[] target, long start, int length) {
    try {
      ByteBuffer content = ByteBuffer.wrap(target, 0, length);
      while (content.hasRemaining()) {
        if (file.read(content, start + content.position()) < 0) {
          throw new IOException("공유 문자열 임시 파일이 짧습니다.");
        }
      }
    } catch (IOException failure) {
      throw new SpreadsheetTempFile.Failure(failure);
    }
  }

  @Override
  public int getCount() {
    return count;
  }

  @Override
  public int getUniqueCount() {
    return uniqueCount;
  }

  @Override
  public void close() {
    try {
      file.close();
    } catch (IOException failure) {
      throw new SpreadsheetTempFile.Failure(failure);
    }
  }
}
