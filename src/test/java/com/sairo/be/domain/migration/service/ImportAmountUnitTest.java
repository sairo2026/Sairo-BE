package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ImportAmountUnitTest {

  private static final Map<String, ImportTargetType> FIELDS =
      Map.of(
          ImportTargetFields.MAINTENANCE_FEE_AMOUNT, ImportTargetType.PROPERTY,
          ImportTargetFields.CONTRACT_DEPOSIT, ImportTargetType.CONTRACT);

  private final ImportRowNormalizer normalizer = new ImportRowNormalizer();

  private NormalizedRow row(ImportTargetType type, String field, String header, String cell) {
    return normalizer.normalize(type, Map.of(field, cell), Map.of(field, header));
  }

  private void assertAmount(String header, String cell, Long expected) {
    FIELDS.forEach(
        (field, type) -> {
          NormalizedRow row = row(type, field, header, cell);
          assertThat(row.warnings()).as(field).isEmpty();
          assertThat(row.values().get(field)).as(field).isEqualTo(expected);
        });
  }

  private void assertRejected(String header, String cell, String code) {
    FIELDS.forEach(
        (field, type) -> {
          NormalizedRow row = row(type, field, header, cell);
          assertThat(row.values().get(field)).as(field).isNull();
          assertThat(row.warnings())
              .as(field)
              .anySatisfy(
                  issue -> {
                    assertThat(issue.code()).isEqualTo(code);
                    assertThat(issue.field()).isEqualTo(field);
                    assertThat(issue.severity()).isEqualTo(Severity.ERROR);
                  });
        });
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "관리비|50000|50000",
        "관리비(원)|50,000|50000",
        "관리비(만원)|5|50000",
        "관리비 만원|5.5|55000",
        "관리비(만원, 부가세 포함)|5|50000",
        "관리비(만원단위)|5|50000",
        "관리비(천원)|50,000원|50000",
        "관리비(억)|5만원|50000",
        "관리비(만원)|50000원|50000",
        "관리비(천원)|0|0",
        "인천 관리비|50000|50000",
        "추천 금액|50000|50000",
        "만기 보증금|50000|50000",
        "관리비2|50000|50000",
        "2차 관리비(만원)|5|50000",
        "2026년 관리비(원)|50000|50000",
        "이천 관리비|50000|50000",
        "관리비|50000.00|50000",
        "기억할 금액|50000|50000",
        "KRW|50000|50000"
      })
  void 맞게_읽던_금액은_그대로_읽는다(String header, String cell, Long expected) {
    assertAmount(header, cell, expected);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "관리비(천원)",
        "관리비(천 원)",
        "관리비 천원",
        "관리비천원",
        "관리비(단위: 천원)",
        "관리비[천]",
        "관리비(억)",
        "관리비(억원)",
        "관리비(백만원)",
        "관리비(백만 원)",
        "관리비(천만원)",
        "관리비(만)",
        "관리비(만 원)",
        "관리비(만원/천원)",
        "관리비(원/만원)",
        "관리비(만원, 원)",
        "관리비(원 또는 만원)",
        "관리비(KRW/만원)",
        "관리비(USD)",
        "관리비(달러)",
        "관리비(100만원)",
        "관리비(100 만원)",
        "관리비(100만 원)",
        "관리비(1,000원)",
        "관리비 단위:10만원",
        "관리비(1000만)",
        "관리비(100krw)",
        "관리비(오만원)",
        "관리비(x1000)",
        "관리비(단위 1000)",
        "관리비(1,000)",
        "관리비(10배)",
        "관리비(1/1000)",
        "관리비(÷1,000)",
        "관리비(1e4)",
        "관리비(10의 3승)",
        "관리비(10⁴원)",
        "관리비(100만원기준)",
        "관리비(100만원 기준)",
        "관리비(1억원이상)",
        "관리비(1,000원부터)",
        "관리비(1,000 기준)",
        "관리비(오만원기준)",
        "관리비(10배기준)",
        "관리비(백만원기준)",
        "관리비(천원기준)",
        "관리비(억기준)",
        "관리비(달러기준)",
        "1 만기 보증금"
      })
  void 머리글_단위를_모르면_숫자만_있는_칸을_원으로_저장하지_않는다(String header) {
    assertRejected(header, "50", "AMOUNT_UNIT_UNCLEAR");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {"관리비(100만원)|5만원", "관리비(100만원기준)|50,000원", "관리비(100만원)|1억 2천만원", "관리비(10배)|5만원"})
  void 머리글에_숫자_배율이_있으면_칸에_단위가_있어도_저장하지_않는다(String header, String cell) {
    assertRejected(header, cell, "AMOUNT_UNIT_UNCLEAR");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "5억|500000000",
        "1.5억|150000000",
        "1억 2천|120000000",
        "1억2천5백|125000000",
        "1억 2천만|120000000",
        "1억 2천만원|120000000",
        "1억 2,000만원|120000000",
        "12억 3천5백만|1235000000",
        "1억 500만원|105000000",
        "3천만|30000000",
        "2백만원|2000000",
        "1만5천원|15000",
        "5만 5,000원|55000",
        "5천원|5000"
      })
  void 뜻이_분명한_한글_금액은_정확히_원으로_바꾼다(String cell, Long expected) {
    for (String header : new String[] {"금액", "금액(만원)", "금액(천원)"}) {
      assertAmount(header, cell, expected);
      FIELDS.forEach(
          (field, type) ->
              assertThat(row(type, field, header, cell).unitConversions())
                  .singleElement()
                  .satisfies(
                      conversion -> {
                        assertThat(conversion.sourceValue()).isEqualTo(cell);
                        assertThat(conversion.targetValue()).isEqualTo(expected);
                        assertThat(conversion.ruleCode()).isEqualTo("KOREAN_AMOUNT_TO_WON");
                      }));
    }
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "금액|0.4원",
        "금액|0.5",
        "금액|50000.5",
        "금액(만원)|1.23456",
        "금액|1.23456만원",
        "금액(만원)|0.00001"
      })
  void 원_단위로_떨어지지_않는_거래_금액은_반올림하지_않고_확인_대상으로_남긴다(String header, String cell) {
    Map.of(
            ImportTargetFields.CONTRACT_SALE_PRICE, ImportTargetType.CONTRACT,
            ImportTargetFields.CONTRACT_DEPOSIT, ImportTargetType.CONTRACT,
            ImportTargetFields.CONTRACT_MONTHLY_RENT, ImportTargetType.CONTRACT,
            ImportTargetFields.PROPERTY_SALE_PRICE, ImportTargetType.PROPERTY,
            ImportTargetFields.PROPERTY_DEPOSIT, ImportTargetType.PROPERTY,
            ImportTargetFields.PROPERTY_MONTHLY_RENT, ImportTargetType.PROPERTY)
        .forEach(
            (field, type) -> {
              NormalizedRow row = row(type, field, header, cell);
              assertThat(row.values().get(field)).as(field).isNull();
              assertThat(row.warnings())
                  .as(field)
                  .anySatisfy(
                      issue -> {
                        assertThat(issue.code()).isEqualTo("AMOUNT_NOT_WHOLE_WON");
                        assertThat(issue.field()).isEqualTo(field);
                        assertThat(issue.severity())
                            .isEqualTo(
                                type == ImportTargetType.PROPERTY
                                    ? Severity.WARNING
                                    : Severity.ERROR);
                      });
            });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "5천",
        "1억 500",
        "1억 2천원",
        "1억 20000만",
        "1.5억 2천",
        "5억~6억",
        "5억/1억",
        "억",
        "원",
        " 원 ",
        "만원",
        "약 5억",
        "-5억",
        "1억 2",
        "5억 5억",
        "1,00억",
        "5만 5000",
        "1천2천만",
        "0.000000001억"
      })
  void 두_가지로_읽히는_금액은_추측하지_않는다(String cell) {
    assertRejected("금액", cell, "INVALID_NUMBER");
  }
}
