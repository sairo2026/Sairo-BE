package com.sairo.be.domain.settlement.service;

import com.sairo.be.domain.settlement.dto.response.MonthlySettlementResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.regex.Pattern;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 결산 내보내기 xlsx다. 열 순서와 값은 {@link SettlementCsv}와 같고 숫자는 숫자 칸으로 담는다. */
public final class SettlementXlsx {

  private static final Pattern INTEGER = Pattern.compile("-?\\d{1,15}");

  private SettlementXlsx() {}

  public static byte[] render(MonthlySettlementResponse response) {
    List<String> header = SettlementCsv.HEADER;
    List<String> values = SettlementCsv.values(response);
    try (XSSFWorkbook workbook = new XSSFWorkbook();
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      XSSFSheet sheet = workbook.createSheet("settlement");
      Row head = sheet.createRow(0);
      Row body = sheet.createRow(1);
      for (int i = 0; i < header.size(); i++) {
        head.createCell(i).setCellValue(header.get(i));
        Cell cell = body.createCell(i);
        String value = values.get(i);
        if (i > 1 && INTEGER.matcher(value).matches()) {
          cell.setCellValue(Long.parseLong(value));
        } else {
          cell.setCellValue(value);
        }
      }
      workbook.write(out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
