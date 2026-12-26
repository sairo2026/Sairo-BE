package com.sairo.be.domain.migration.service.parser;

import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.sairo.be.domain.migration.service.ImportTargetFields;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SpreadsheetExportedHeaderLimitTest {

  private static List<String> exportedHeader(int sourceColumns) {
    List<String> header = new ArrayList<>();
    header.add("원본 행 번호");
    for (int i = 0; i < sourceColumns; i++) {
      header.add("c" + i);
    }
    header.add("실패 원인");
    header.add("고치는 방법");
    return header;
  }

  private static List<String> plainHeader(int columns) {
    List<String> header = new ArrayList<>();
    for (int i = 0; i < columns; i++) {
      header.add("c" + i);
    }
    return header;
  }

  private static byte[] csv(List<String> header) {
    List<String> data = new ArrayList<>();
    for (int i = 0; i < header.size(); i++) {
      data.add("v" + i);
    }
    return (String.join(",", header) + "\n" + String.join(",", data))
        .getBytes(StandardCharsets.UTF_8);
  }

  private static void assertLimitExceeded(byte[] bytes) {
    assertThatThrownBy(() -> SpreadsheetParser.parse(bytes, "a.csv", "Sheet1"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.IMPORT_LIMIT_EXCEEDED));
  }

  @Test
  void 일반_파일은_103열까지_받고_104열부터_거절한다() {
    assertThat(
            SpreadsheetParser.parse(csv(plainHeader(103)), "a.csv", "Sheet1")
                .sheets()
                .get(0)
                .columnCount())
        .isEqualTo(103);
    assertLimitExceeded(csv(plainHeader(104)));
  }

  @Test
  void 열_100개_원본의_실패_CSV는_보조_열을_더한_103열로_다시_올릴_수_있다() {
    ParsedSheet sheet =
        SpreadsheetParser.parse(csv(exportedHeader(100)), "a.csv", "Sheet1").sheets().get(0);

    assertThat(sheet.columnCount()).isEqualTo(103);
    assertThat(sheet.headers().get(0)).isEqualTo("원본 행 번호");
    assertThat(sheet.headers().get(102)).isEqualTo("고치는 방법");
  }

  @Test
  void 열_100개를_넘는_원본의_실패_CSV는_거절한다() {
    assertLimitExceeded(csv(exportedHeader(101)));
  }

  @Test
  void 전각_숫자_접미사는_보조_열로_보지_않아_업로드와_내보내기_판정이_같다() {
    List<String> header = exportedHeader(98);
    header.set(header.size() - 2, "실패 원인 (\uFF11)");

    assertThat(ExportedFailureHeader.matches(header, header.size())).isFalse();
    assertThat(ImportTargetFields.isExportOnlyHeader(0, header)).isFalse();
  }

  @Test
  void 영문_공백이_아닌_공백_문자_뒤_접미사는_예전_판정처럼_보조_열로_보지_않는다() {
    List<String> header = exportedHeader(98);
    header.set(header.size() - 2, "실패 원인\u2003(2)");

    assertThat(ExportedFailureHeader.matches(header, header.size())).isFalse();
    assertThat(ImportTargetFields.isExportOnlyHeader(0, header)).isFalse();
  }

  @Test
  void 업로드와_내보내기의_보조_열_판정은_모든_열에서_같다() {
    List<String> header = exportedHeader(98);
    header.set(header.size() - 1, "고치는 방법 (2)");

    assertThat(ExportedFailureHeader.matches(header, header.size())).isTrue();
    for (int index = 0; index < header.size(); index++) {
      boolean helper = index == 0 || index >= header.size() - 2;
      assertThat(ImportTargetFields.isExportOnlyHeader(index, header)).isEqualTo(helper);
    }
  }

  @Test
  void 매우_긴_헤더_셀도_보조_열_판정이_오래_걸리지_않는다() {
    String longReason = "실패 원인" + " ".repeat(20_000) + "x";
    List<String> header = List.of("원본 행 번호", "성명", longReason, "고치는 방법");

    assertTimeoutPreemptively(
        Duration.ofSeconds(2), () -> ExportedFailureHeader.matches(header, header.size()));
  }

  @Test
  void XLSX도_103열까지_받고_104열은_거절한다() {
    List<Object> acceptedHeader = new ArrayList<>(plainHeader(103));
    List<Object> acceptedData = new ArrayList<>();
    for (int i = 0; i < 103; i++) {
      acceptedData.add("v" + i);
    }
    byte[] accepted = xlsx(sheets("S", List.of(acceptedHeader, acceptedData)));

    assertThat(SpreadsheetParser.parse(accepted, "a.xlsx", "S").sheets().get(0).columnCount())
        .isEqualTo(103);

    List<Object> plainCells = new ArrayList<>(plainHeader(104));
    byte[] rejected = xlsx(sheets("S", List.of(plainCells, row("x"))));
    assertThatThrownBy(() -> SpreadsheetParser.parse(rejected, "a.xlsx", "S"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.IMPORT_LIMIT_EXCEEDED));
  }
}
