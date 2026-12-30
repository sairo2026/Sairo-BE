package com.sairo.be.domain.migration.service.parser;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.poi.hssf.eventusermodel.FormatTrackingHSSFListener;
import org.apache.poi.hssf.eventusermodel.HSSFEventFactory;
import org.apache.poi.hssf.eventusermodel.HSSFListener;
import org.apache.poi.hssf.eventusermodel.HSSFRequest;
import org.apache.poi.hssf.record.BOFRecord;
import org.apache.poi.hssf.record.BlankRecord;
import org.apache.poi.hssf.record.BoolErrRecord;
import org.apache.poi.hssf.record.BoundSheetRecord;
import org.apache.poi.hssf.record.CellValueRecordInterface;
import org.apache.poi.hssf.record.DateWindow1904Record;
import org.apache.poi.hssf.record.EOFRecord;
import org.apache.poi.hssf.record.FormulaRecord;
import org.apache.poi.hssf.record.LabelRecord;
import org.apache.poi.hssf.record.LabelSSTRecord;
import org.apache.poi.hssf.record.MulRKRecord;
import org.apache.poi.hssf.record.NumberRecord;
import org.apache.poi.hssf.record.RKRecord;
import org.apache.poi.hssf.record.Record;
import org.apache.poi.hssf.record.SSTRecord;
import org.apache.poi.hssf.record.StringRecord;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;

/**
 * BIFF8 rows for the resumable upload path. Retains the shared strings, not a workbook of cells.
 */
final class XlsEventSheetReader implements HSSFListener {
  private final SheetRows rows;
  private final FormatTrackingHSSFListener formats = new FormatTrackingHSSFListener(this);
  private final List<BoundSheetRecord> sheets = new ArrayList<>();
  private BoundSheetRecord[] order;
  private SSTRecord strings;
  private int sheet;
  private int depth;
  private boolean started;
  private boolean use1904;
  private FormulaRecord stringFormula;
  private int currentRow = -1;
  private List<String> cells;

  private XlsEventSheetReader(SheetRows rows) {
    this.rows = rows;
  }

  static void read(Path file, SheetRows rows) throws IOException {
    if (Files.size(file) > SpreadsheetParser.MAX_BYTES) {
      throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
    }
    var reader = new XlsEventSheetReader(rows);
    try (POIFSFileSystem fs = new POIFSFileSystem(file.toFile(), true)) {
      var request = new HSSFRequest();
      request.addListenerForAllRecords(reader.formats);
      new HSSFEventFactory().processWorkbookEvents(request, fs);
    }
    if (reader.started
        || reader.depth != 0
        || reader.sheet == 0
        || reader.sheet != reader.sheets.size()) {
      throw unreadable();
    }
  }

  private static BusinessException unreadable() {
    return new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
  }

  @Override
  public void processRecord(Record record) {
    if (record instanceof BOFRecord bof) {
      if (++depth != 1) return;
      if (bof.getType() == BOFRecord.TYPE_WORKBOOK) return;
      if (bof.getType() != BOFRecord.TYPE_WORKSHEET || sheet >= sheets.size()) throw unreadable();
      if (order == null) order = BoundSheetRecord.orderByBofPosition(sheets);
      rows.start(order[sheet++].getSheetname());
      started = true;
      currentRow = -1;
      return;
    }
    if (record instanceof EOFRecord) {
      if (--depth < 0) throw unreadable();
      if (depth == 0 && started) {
        if (stringFormula != null) throw unreadable();
        flush();
        rows.end();
        started = false;
      }
      return;
    }
    if (depth != 1) return;
    if (!started) {
      if (record instanceof BoundSheetRecord bound) {
        if (sheets.size() >= SpreadsheetParser.MAX_SHEETS)
          throw SpreadsheetParser.limitExceeded("sheets", "허용한 시트 수를 초과했습니다.");
        sheets.add(bound);
      } else if (record instanceof DateWindow1904Record date) {
        use1904 = date.getWindowing() != 0;
      } else if (record instanceof SSTRecord sst) {
        if (strings != null) throw unreadable();
        if (sst.getNumUniqueStrings() > SpreadsheetParser.MAX_SHARED_STRINGS)
          throw SpreadsheetParser.limitExceeded("file", "공유 문자열 수가 너무 많습니다.");
        long length = 0;
        for (int i = 0; i < sst.getNumUniqueStrings(); i++) {
          length += sst.getString(i).getString().length();
          if (length > SpreadsheetParser.MAX_SHARED_STRING_CHARACTERS)
            throw SpreadsheetParser.limitExceeded("file", "공유 문자열이 너무 깁니다.");
        }
        strings = sst;
      }
      return;
    }
    if (record instanceof StringRecord text) {
      if (stringFormula == null) throw unreadable();
      put(stringFormula, text.getString());
      stringFormula = null;
    } else if (record instanceof MulRKRecord run) {
      if (stringFormula != null) throw unreadable();
      for (int i = 0; i < run.getNumColumns(); i++) {
        var n = new NumberRecord();
        n.setRow(run.getRow());
        n.setColumn((short) (run.getFirstColumn() + i));
        n.setXFIndex(run.getXFAt(i));
        put(n, number(n, run.getRKNumberAt(i)));
      }
    } else if (record instanceof CellValueRecordInterface cell) {
      if (stringFormula != null) throw unreadable();
      if (record instanceof FormulaRecord f
          && f.getCachedResultTypeEnum() == CellType.STRING
          && f.hasCachedResultString()) {
        stringFormula = f;
        return;
      }
      String value =
          switch (record) {
            case FormulaRecord f ->
                switch (f.getCachedResultTypeEnum()) {
                  case NUMERIC -> number(f, f.getValue());
                  case BOOLEAN -> String.valueOf(f.getCachedBooleanValue());
                  case STRING -> "";
                  default -> null;
                };
            case NumberRecord n -> number(n, n.getValue());
            case RKRecord n -> number(n, n.getRKNumber());
            case BoolErrRecord b -> b.isBoolean() ? String.valueOf(b.getBooleanValue()) : null;
            case LabelSSTRecord s -> strings.getString(s.getSSTIndex()).getString();
            case LabelRecord l -> l.getValue();
            case BlankRecord ignored -> null;
            default -> throw unreadable();
          };
      put(cell, value);
    }
  }

  private String number(CellValueRecordInterface cell, double value) {
    return DateUtil.isValidExcelDate(value)
            && DateUtil.isADateFormat(formats.getFormatIndex(cell), formats.getFormatString(cell))
        ? CellValues.date(value, use1904)
        : CellValues.plain(value);
  }

  private void put(CellValueRecordInterface cell, String value) {
    if (cell.getRow() < currentRow) throw unreadable();
    if (currentRow != cell.getRow()) {
      flush();
      cells = new ArrayList<>();
      currentRow = cell.getRow();
    }
    int column = cell.getColumn();
    if (column >= SpreadsheetParser.MAX_COLUMNS) {
      if (value != null && !value.isBlank())
        throw SpreadsheetParser.limitExceeded("columns", "허용한 열 수를 초과했습니다.");
      return;
    }
    if (column < cells.size()) throw unreadable();
    if (value != null && value.length() > SpreadsheetParser.MAX_CELL_CHARACTERS)
      throw SpreadsheetParser.limitExceeded("file", "허용한 셀 길이를 초과했습니다.");
    while (cells.size() < column) cells.add(null);
    cells.add(value);
  }

  private void flush() {
    if (cells != null) rows.row(currentRow + 1, cells);
    cells = null;
  }
}
