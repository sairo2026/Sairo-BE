package com.sairo.be.domain.migration.service.parser;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler.SheetContentsHandler;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;

final class XlsxSheetReader {

  static {
    ZipSecureFile.setMinInflateRatio(SpreadsheetParser.MIN_INFLATE_RATIO);
    ZipSecureFile.setMaxEntrySize(SpreadsheetParser.MAX_ZIP_ENTRY_BYTES);
    ZipSecureFile.setMaxFileCount(SpreadsheetParser.MAX_ZIP_ENTRIES);
  }

  private XlsxSheetReader() {}

  static void read(byte[] content, SheetRows rows) throws Exception {
    requireWithinBudget(new ByteArrayInputStream(content));
    try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(content))) {
      read(pkg, rows);
    }
  }

  static void read(Path file, SheetRows rows) throws Exception {
    try (InputStream input = new BufferedInputStream(Files.newInputStream(file))) {
      requireWithinBudget(input);
    }
    try (OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ)) {
      read(pkg, rows);
    }
  }

  private static void read(OPCPackage pkg, SheetRows rows) throws Exception {
    ReadOnlySharedStringsTable strings = new BoundedSharedStrings(pkg);
    XSSFReader reader = new XSSFReader(pkg);
    StylesTable styles = reader.getStylesTable();
    DataFormatter rawFormatter = new RawValueFormatter(uses1904Dates(reader));
    XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
    while (sheets.hasNext()) {
      try (InputStream stream = sheets.next()) {
        rows.start(sheets.getSheetName());
        XMLReader parser = XMLHelper.newXMLReader();
        parser.setContentHandler(
            new XSSFSheetXMLHandler(styles, strings, new RowCollector(rows), rawFormatter, false));
        parser.parse(new InputSource(stream));
        rows.end();
      }
    }
  }

  private static boolean uses1904Dates(XSSFReader reader) throws Exception {
    boolean[] found = new boolean[1];
    XMLReader parser = XMLHelper.newXMLReader();
    parser.setContentHandler(
        new org.xml.sax.helpers.DefaultHandler() {
          @Override
          public void startElement(String uri, String localName, String qName, Attributes attrs)
              throws SAXException {
            String name = localName == null || localName.isEmpty() ? qName : localName;
            if (name != null && name.substring(name.indexOf(':') + 1).equals("workbookPr")) {
              String value = attrs.getValue("date1904");
              found[0] = "1".equals(value) || "true".equalsIgnoreCase(value);
              throw new StopParsing();
            }
          }
        });
    try (InputStream stream = reader.getWorkbookData()) {
      parser.parse(new InputSource(stream));
    } catch (StopParsing stop) {
      return found[0];
    }
    return found[0];
  }

  private static final class StopParsing extends SAXException {
    private static final long serialVersionUID = 1L;
  }

  private static void requireWithinBudget(InputStream content) throws IOException {
    byte[] buffer = new byte[8192];
    long total = 0;
    int entries = 0;
    try (ZipInputStream zip = new ZipInputStream(content)) {
      for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
        if (++entries > SpreadsheetParser.MAX_ZIP_ENTRIES) {
          throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
        }
        long size = 0;
        for (int read = zip.read(buffer); read > 0; read = zip.read(buffer)) {
          size += read;
          total += read;
          if (size > SpreadsheetParser.MAX_ZIP_ENTRY_BYTES
              || total > SpreadsheetParser.MAX_ZIP_TOTAL_BYTES) {
            throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
          }
        }
      }
    }
  }

  private static final class BoundedSharedStrings extends ReadOnlySharedStringsTable {

    private int items;
    private long textLength;

    private BoundedSharedStrings(OPCPackage pkg) throws IOException, SAXException {
      super(pkg);
    }

    @Override
    public void startElement(String uri, String localName, String qName, Attributes attributes)
        throws SAXException {
      if ("si".equals(localName) && ++items > SpreadsheetParser.MAX_SHARED_STRINGS) {
        throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
      }
      super.startElement(uri, localName, qName, attributes);
    }

    @Override
    public void characters(char[] ch, int start, int length) throws SAXException {
      textLength += length;
      if (textLength > SpreadsheetParser.MAX_SHARED_STRING_CHARACTERS) {
        throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
      }
      super.characters(ch, start, length);
    }
  }

  private static final class RawValueFormatter extends DataFormatter {

    private final boolean use1904;

    private RawValueFormatter(boolean use1904) {
      this.use1904 = use1904;
    }

    @Override
    public String formatRawCellContents(double value, int formatIndex, String formatString) {
      if (DateUtil.isADateFormat(formatIndex, formatString)) {
        return CellValues.date(value, use1904);
      }
      return CellValues.plain(value);
    }
  }

  private static final class RowCollector implements SheetContentsHandler {

    private final SheetRows rows;
    private final List<String> cells = new ArrayList<>();

    private RowCollector(SheetRows rows) {
      this.rows = rows;
    }

    @Override
    public void startRow(int rowNum) {
      cells.clear();
    }

    @Override
    public void endRow(int rowNum) {
      rows.row(rowNum + 1, new ArrayList<>(cells));
    }

    @Override
    public void cell(String cellReference, String formattedValue, XSSFComment comment) {
      if (formattedValue == null) {
        return;
      }
      int column = cellReference == null ? cells.size() : new CellReference(cellReference).getCol();
      while (cells.size() <= column) {
        cells.add(null);
      }
      cells.set(column, formattedValue);
    }
  }
}
