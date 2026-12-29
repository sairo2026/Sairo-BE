package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.JsonNodeFactory;

class PropertyAreaInputTest {
  @ParameterizedTest
  @ValueSource(
      strings = {
        "exclusiveAreaSqm",
        "commonAreaSqm",
        "supplyAreaSqm",
        "landAreaSqm",
        "grossFloorAreaSqm"
      })
  void 등록과_수정에서_선택한_면적만_검증하고_미상은_null로_보존한다(String field) {
    var body = JsonNodeFactory.instance.objectNode().put("name", "합성매물").put("categoryId", 1L);
    assertThat(PropertyInputParser.parseCreate(body).values()).doesNotContainKey(field);
    assertThat(PropertyInputParser.parseCreate(body.putNull(field)).values())
        .containsEntry(field, null);
    BigDecimal area = new BigDecimal("76.59");
    assertThat(PropertyInputParser.parseCreate(body.put(field, area)).values())
        .containsEntry(field, area);
    var patch = JsonNodeFactory.instance.objectNode().put("registrationStage", "ACTIVE");
    assertThat(PropertyInputParser.parsePatch(patch).values()).doesNotContainKey(field);
    assertThat(PropertyInputParser.parsePatch(patch.putNull(field)).values())
        .containsEntry(field, null);
    for (String invalid : new String[] {"0", "-0.01", "10000000000", "1.999"}) {
      patch.put(field, new BigDecimal(invalid));
      assertThatThrownBy(() -> PropertyInputParser.parsePatch(patch))
          .isInstanceOf(BusinessException.class);
    }
  }
}
