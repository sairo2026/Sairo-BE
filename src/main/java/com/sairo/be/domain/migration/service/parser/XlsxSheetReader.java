package com.sairo.be.domain.migration.service.parser;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.poi.openxml4j.opc.OPCPackage;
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

  static void read(byte[] content, SheetCollector collector) throws Exception {
    requireWithinBudget(content);
    try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(content))) {
      ReadOnlySharedStringsTable strings = new BoundedSharedStrings(pkg);
      XSSFReader reader = new XSSFReader(pkg);
      StylesTable styles = reader.getStylesTable();
      XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
      while (sheets.hasNext()) {
        try (InputStream stream = sheets.next()) {
          SheetAccumulator accumulator = collector.start(sheets.getSheetName());
          XMLReader parser = XMLHelper.newXMLReader();
          RawValueFormatter formatter = new RawValueFormatter();
          parser.setContentHandler(
              new XSSFSheetXMLHandler(
                  styles, strings, new RowCollector(accumulator, formatter), formatter, false));
          parser.parse(new InputSource(stream));
          collector.finish(accumulator);
        }
      }
    }
  }

  private static void requireWithinBudget(byte[] content) throws IOException {
    byte[] buffer = new byte[8192];
    long total = 0;
    int entries = 0;
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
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

    private final CellValues.PaddingFormats paddingFormats = new CellValues.PaddingFormats();
    private String pendingPadded;

    @Override
    public String formatRawCellContents(double value, int formatIndex, String formatString) {
      pendingPadded = null;
      if (DateUtil.isADateFormat(formatIndex, formatString)) {
        return CellValues.date(value);
      }
      pendingPadded = paddingFormats.zeroPadded(value, formatString);
      return CellValues.plain(value);
    }

    private String takePadded() {
      String padded = pendingPadded;
      pendingPadded = null;
      return padded;
    }
  }

  private static final class RowCollector implements SheetContentsHandler {

    private final SheetAccumulator accumulator;
    private final RawValueFormatter formatter;
    private final List<String> cells = new ArrayList<>();
    private final Map<Integer, String> paddedCells = new HashMap<>();

    private RowCollector(SheetAccumulator accumulator, RawValueFormatter formatter) {
      this.accumulator = accumulator;
      this.formatter = formatter;
    }

    @Override
    public void startRow(int rowNum) {
      cells.clear();
      paddedCells.clear();
      formatter.takePadded();
    }

    @Override
    public void endRow(int rowNum) {
      accumulator.addRow(rowNum + 1, new ArrayList<>(cells), new HashMap<>(paddedCells));
    }

    @Override
    public void cell(String cellReference, String formattedValue, XSSFComment comment) {
      String padded = formatter.takePadded();
      if (formattedValue == null) {
        return;
      }
      int column = cellReference == null ? cells.size() : new CellReference(cellReference).getCol();
      while (cells.size() <= column) {
        cells.add(null);
      }
      cells.set(column, formattedValue);
      if (padded != null) {
        paddedCells.put(column, padded);
      } else {
        paddedCells.remove(column);
      }
    }
  }
}
