package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.property.entity.PropertyAttributes;
import com.sairo.be.global.support.RecordChangeEvents;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PropertyChangeFieldsTest {

  private static PropertyAttributes attributes(BigDecimal area, String memo) {
    return new PropertyAttributes(
        "매물", null, null, 1L, area, null, null, null, null, null, false, null, null, null, null,
        memo, null, null, null);
  }

  @Test
  void 담당자를_뺀_모든_매물_항목을_비교한다() {
    assertThat(PropertyChangeFields.of(attributes(null, null)).keySet())
        .containsExactlyInAnyOrderElementsOf(
            Arrays.stream(PropertyAttributes.class.getRecordComponents())
                .map(RecordComponent::getName)
                .filter(name -> !"managingMembershipId".equals(name))
                .toList());
  }

  @Test
  void 소수_자릿수만_다른_값은_바뀐_것으로_보지_않는다() {
    Map<String, Object> before = PropertyChangeFields.of(attributes(new BigDecimal("84.50"), "메모"));
    assertThat(
            RecordChangeEvents.changed(
                before, PropertyChangeFields.of(attributes(new BigDecimal("84.5"), "메모"))))
        .isEmpty();
    assertThat(
            RecordChangeEvents.changed(
                before, PropertyChangeFields.of(attributes(new BigDecimal("84.6"), null))))
        .containsExactly("exclusiveAreaSqm", "memo");
  }
}
