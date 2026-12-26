package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ImportRequestParserMappingLimitTest {

  private static JsonNode body(int mappings) {
    StringBuilder json = new StringBuilder("{\"sourceSystem\":\"엑셀\",\"mappings\":[");
    for (int i = 0; i < mappings; i++) {
      json.append(i == 0 ? "" : ",")
          .append("{\"sourceColumn\":\"c")
          .append(i)
          .append("\",\"targetField\":\"EXCLUDED:NOT_NEEDED\"}");
    }
    json.append("]}");
    return new JsonMapper().readTree(json.toString());
  }

  @Test
  void 열_100개_원본의_실패_CSV_보조_열_세_개까지_매핑으로_받는다() {
    assertThat(ImportRequestParser.mappingConfirm(body(103)).mappings()).hasSize(103);
  }

  @Test
  void 매핑이_103개를_넘으면_거절한다() {
    assertThatThrownBy(() -> ImportRequestParser.mappingConfirm(body(104)))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
  }
}
