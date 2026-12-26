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
  void 전각_숫자_접미사는_보조_열로_보지_않아_업로드와_내보내기_판정이_같다() {
    List<String> header = exportedHeader(98);
    header.set(header.size() - 2, "실패 원인 (\uFF11)");

    assertThat(ExportedFailureHeader.matches(header, header.size())).isFalse();
    assertThat(ImportTargetFields.isExportOnlyHeader(0, header)).isFalse();
    assertLimitExceeded(csv(header));
  }

  @Test
  void 업로드의_보조_열_판정과_내보내기의_보조_열_판정은_모든_열에서_같다() {
    List<String> header = exportedHeader(98);
    header.set(header.size() - 1, "고치는 방법 (2)");

    assertThat(ExportedFailureHeader.matches(header, header.size())).isTrue();
    for (int index = 0; index < header.size(); index++) {
      boolean helper = index == 0 || index >= header.size() - 2;
      assertThat(ImportTargetFields.isExportOnlyHeader(index, header)).isEqualTo(helper);
    }
  }

  @Test
  void 열_98개_원본의_실패_CSV는_보조_열을_더해도_다시_올릴_수_있다() {
    ParsedSheet sheet =
        SpreadsheetParser.parse(csv(exportedHeader(98)), "a.csv", "Sheet1").sheets().get(0);

    assertThat(sheet.columnCount()).isEqualTo(101);
    assertThat(sheet.headers().get(0)).isEqualTo("원본 행 번호");
    assertThat(sheet.headers().get(100)).isEqualTo("고치는 방법");
  }

  @Test
  void 열_100개_원본의_실패_CSV도_보조_열_세_개까지_받는다() {
    ParsedSheet sheet =
        SpreadsheetParser.parse(csv(exportedHeader(100)), "a.csv", "Sheet1").sheets().get(0);

    assertThat(sheet.columnCount()).isEqualTo(103);
  }

  @Test
  void 보조_열_세_개를_넘는_내보내기_모양은_거절한다() {
    assertLimitExceeded(csv(exportedHeader(101)));
  }

  @Test
  void 보조_열_모양이_아닌_101열_파일은_계속_거절한다() {
    assertLimitExceeded(csv(plainHeader(101)));
  }

  @Test
  void 첫_열만_원본_행_번호이고_끝이_다르면_거절한다() {
    List<String> header = plainHeader(101);
    header.set(0, "원본 행 번호");

    assertLimitExceeded(csv(header));
  }

  @Test
  void 내보내기_헤더보다_긴_데이터_행은_100열을_넘으면_거절한다() {
    List<String> header = exportedHeader(98);
    List<String> longer = new ArrayList<>();
    for (int i = 0; i < header.size() + 1; i++) {
      longer.add("v" + i);
    }
    byte[] bytes =
        (String.join(",", header) + "\n" + String.join(",", longer))
            .getBytes(StandardCharsets.UTF_8);

    assertLimitExceeded(bytes);
  }

  @Test
  void 매우_긴_헤더_셀도_보조_열_판정이_오래_걸리지_않는다() {
    String longReason = "실패 원인" + " ".repeat(20_000) + "x";
    byte[] bytes =
        ("원본 행 번호,성명," + longReason + ",고치는 방법\n1,홍길동,a,b").getBytes(StandardCharsets.UTF_8);

    assertTimeoutPreemptively(
        Duration.ofSeconds(2), () -> SpreadsheetParser.parse(bytes, "a.csv", "Sheet1"));
  }

  @Test
  void 중복_접미사가_붙은_보조_열도_내보내기_모양으로_본다() {
    List<String> header = exportedHeader(98);
    header.set(header.size() - 2, "실패 원인 (2)");
    header.set(header.size() - 1, "고치는 방법 (2)");

    assertThat(
            SpreadsheetParser.parse(csv(header), "a.csv", "Sheet1").sheets().get(0).columnCount())
        .isEqualTo(101);
  }

  @Test
  void XLSX도_내보내기_모양이면_101열을_받고_일반_101열은_거절한다() {
    List<String> header = exportedHeader(98);
    List<Object> headerCells = new ArrayList<>(header);
    List<Object> dataCells = new ArrayList<>();
    for (int i = 0; i < header.size(); i++) {
      dataCells.add("v" + i);
    }
    byte[] accepted = xlsx(sheets("S", List.of(headerCells, dataCells)));

    assertThat(SpreadsheetParser.parse(accepted, "a.xlsx", "S").sheets().get(0).columnCount())
        .isEqualTo(101);

    List<Object> plainCells = new ArrayList<>(plainHeader(101));
    byte[] rejected = xlsx(sheets("S", List.of(plainCells, row("x"))));
    assertThatThrownBy(() -> SpreadsheetParser.parse(rejected, "a.xlsx", "S"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.IMPORT_LIMIT_EXCEEDED));
  }
}
