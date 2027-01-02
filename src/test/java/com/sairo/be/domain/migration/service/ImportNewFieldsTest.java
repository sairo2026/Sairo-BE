package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.util.List;
import org.junit.jupiter.api.Test;

class ImportNewFieldsTest {

  private static final List<String> PROPERTY_DEAL =
      List.of(
          "propertyBuildingName",
          "propertyDealType",
          "propertySalePrice",
          "propertyDepositAmount",
          "propertyMonthlyRentAmount");

  @Test
  void 아무것도_켜지_않으면_새_항목과_계약을_모두_막는다() {
    expect(
        new ImportNewFields(false, false, false, false, false, false), false, false, false, false);
  }

  @Test
  void 네_설정은_서로_다른_것만_켠다() {
    expect(new ImportNewFields(false, true, false, false, false, false), true, false, false, false);
    expect(new ImportNewFields(false, false, true, false, false, false), false, true, false, false);
    expect(new ImportNewFields(false, false, false, true, false, false), false, false, true, false);
    expect(new ImportNewFields(false, false, false, false, true, false), false, false, false, true);
  }

  @Test
  void 예전_설정은_넷을_함께_켠다() {
    expect(new ImportNewFields(true, false, false, false, false, false), true, true, true, true);
  }

  @Test
  void 회수본은_매물과_담당자와_계약을_모두_다시_가져올_수_있을_때만_만든다() {
    assertThat(new ImportNewFields(true, false, false, false, false, false).allowsRecoveryBooks())
        .isTrue();
    assertThat(new ImportNewFields(false, true, true, false, true, false).allowsRecoveryBooks())
        .isTrue();
    assertThat(new ImportNewFields(false, true, true, false, false, false).allowsRecoveryBooks())
        .isFalse();
    assertThat(new ImportNewFields(false, true, false, false, true, false).allowsRecoveryBooks())
        .isFalse();
    assertThat(new ImportNewFields(false, false, true, false, true, false).allowsRecoveryBooks())
        .isFalse();
  }

  private static void expect(
      ImportNewFields fields,
      boolean property,
      boolean manager,
      boolean customer,
      boolean contract) {
    List<String> properties = names(fields, ImportTargetType.PROPERTY);
    if (property) {
      assertThat(properties).containsAll(PROPERTY_DEAL);
    } else {
      assertThat(properties).doesNotContainAnyElementsOf(PROPERTY_DEAL);
    }
    assertThat(properties.contains("propertyManagerName")).isEqualTo(manager);
    assertThat(properties).contains("propertyName", "propertyAddress", "maintenanceFeeAmount");
    List<String> customers = names(fields, ImportTargetType.CUSTOMER);
    assertThat(customers.contains("customerRole")).isEqualTo(customer);
    assertThat(customers.stream().filter(name -> name.startsWith("customerDemand")).count())
        .isEqualTo(customer ? 10 : 0);
    assertThat(customers).contains("customerName", "customerPhone");
    assertThat(fields.allows(ImportTargetType.CONTRACT)).isEqualTo(contract);
    assertThat(fields.allows(ImportTargetType.PROPERTY)).isTrue();
    assertThat(fields.allows(ImportTargetType.CUSTOMER)).isTrue();
  }

  private static List<String> names(ImportNewFields fields, ImportTargetType type) {
    return fields.fields(type).stream().map(ImportTargetField::field).toList();
  }
}
