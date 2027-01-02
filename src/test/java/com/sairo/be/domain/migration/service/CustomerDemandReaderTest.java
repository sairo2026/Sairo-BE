package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.ObjectNode;

class CustomerDemandReaderTest {

  private final ImportRowNormalizer normalizer = new ImportRowNormalizer();

  private NormalizedRow read(String... pairs) {
    Map<String, String> raw = new HashMap<>(Map.of("customerName", "합성고객"));
    Map<String, String> columns = new HashMap<>(Map.of("customerName", "고객명"));
    for (int index = 0; index < pairs.length; index += 2) {
      raw.put(pairs[index], pairs[index + 1]);
      columns.put(pairs[index], "열" + index / 2);
    }
    return normalizer.normalize(ImportTargetType.CUSTOMER, raw, columns);
  }

  private static List<String> demands(NormalizedRow row) {
    return CustomerDemandReader.bodies(row.values()).stream().map(ObjectNode::toString).toList();
  }

  private static List<String> codes(NormalizedRow row) {
    return row.warnings().stream().map(NormalizedRow.RowWarning::code).toList();
  }

  private static String memo(NormalizedRow row) {
    return String.valueOf(row.values().get("customerMemo"));
  }

  @Test
  void 매수_고객의_지역과_가격과_면적을_희망_조건으로_만든다() {
    NormalizedRow row =
        read(
            "customerRole", "매수인",
            "customerDemandRegion", "역삼동, 논현동",
            "customerDemandPriceMax", "3억~4억5천",
            "customerDemandAreaMin", "59.5㎡ 이상");

    assertThat(demands(row))
        .containsExactly(
            "{\"dealType\":\"SALE\",\"priceMin\":300000000,\"priceMax\":450000000,"
                + "\"areaMin\":59.5,\"regions\":[\"역삼동\",\"논현동\"]}");
    assertThat(row.warnings()).isEmpty();
    assertThat(memo(row)).isEqualTo("null");
  }

  @Test
  void 전월세를_찾는_임차_고객은_거래마다_조건을_만들고_어느_쪽인지_모를_보증금은_메모에_남긴다() {
    NormalizedRow row =
        read(
            "customerRole", "임차",
            "customerDemandDealType", "전월세",
            "customerDemandDepositMax", "1억",
            "customerDemandRentMax", "80만원");

    assertThat(demands(row))
        .containsExactly(
            "{\"dealType\":\"JEONSE\"}", "{\"dealType\":\"MONTHLY\",\"rentMax\":800000}");
    assertThat(codes(row)).containsExactly("CUSTOMER_DEMAND_UNCLEAR");
    assertThat(memo(row)).contains("1억");
  }

  @ParameterizedTest
  @CsvSource(
      textBlock =
          """
          3억, , 300000000
          3억 이상, 300000000,
          최대 3억, , 300000000
          3~4억, 300000000, 400000000
          ~4억, , 400000000
          3억-4억, 300000000, 400000000
          300000000, , 300000000
          0, ,
          """)
  void 가격의_최소와_최대를_원문대로_읽는다(String raw, Long min, Long max) {
    NormalizedRow row = read("customerDemandDealType", "매매", "customerDemandPriceMax", raw);

    assertThat(row.values().get("customerDemandPriceMin")).isEqualTo(min);
    assertThat(row.values().get("customerDemandPriceMax")).isEqualTo(max);
    assertThat(row.warnings()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"5000", "3억~4", "4억~3억", "3억 내외", "협의", "3억~4억~5억", "원"})
  void 읽을_수_없는_가격은_비워_두고_원문을_메모에_남긴다(String raw) {
    NormalizedRow row = read("customerDemandDealType", "매매", "customerDemandPriceMax", raw);

    assertThat(demands(row)).containsExactly("{\"dealType\":\"SALE\"}");
    assertThat(codes(row)).containsExactly("CUSTOMER_DEMAND_UNCLEAR");
    assertThat(memo(row)).contains(raw);
    assertThat(row.unitConversions()).isEmpty();
  }

  @Test
  void 내놓는_고객의_조건은_희망_조건으로_만들지_않는다() {
    NormalizedRow row =
        read("customerRole", "매도", "customerDemandDealType", "매매", "customerDemandPriceMax", "5억");

    assertThat(demands(row)).isEmpty();
    assertThat(row.values()).containsEntry("customerRole", "SELLER");
    assertThat(codes(row))
        .containsExactly("CUSTOMER_ROLE_NEEDS_PROPERTY", "CUSTOMER_DEMAND_SIDE_UNCLEAR");
    assertThat(memo(row)).contains("매도", "매매", "5억");
  }

  @ParameterizedTest
  @CsvSource({
    "집주인, 매매, CUSTOMER_ROLE_UNCLEAR",
    "매수, 전세, CUSTOMER_DEMAND_CONFLICT",
    "임차, , CUSTOMER_DEMAND_DEAL_REQUIRED",
    ", 교환, CUSTOMER_DEMAND_UNCLEAR"
  })
  void 확실하지_않은_구분과_거래유형은_짐작하지_않는다(String role, String deal, String code) {
    NormalizedRow row =
        read(
            "customerRole", role,
            "customerDemandDealType", deal,
            "customerDemandRegion", "역삼동");

    assertThat(demands(row)).isEmpty();
    assertThat(codes(row)).containsExactly(code);
    assertThat(memo(row)).contains("역삼동");
    assertThat(row.hasError()).isFalse();
  }

  @Test
  void 구분과_희망_조건이_비어_있으면_아무것도_만들지_않는다() {
    NormalizedRow row = read("customerRole", "", "customerDemandDealType", " ");

    assertThat(demands(row)).isEmpty();
    assertThat(row.warnings()).isEmpty();
  }
}
