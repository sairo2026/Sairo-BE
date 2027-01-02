package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportNewFields {

  private final boolean propertyDeals;
  private final boolean propertyManagers;
  private final boolean customerDemands;
  private final boolean contracts;
  private final boolean sheetFiles;

  public ImportNewFields(
      @Value("${sairo.migration.new-fields-enabled:false}") boolean all,
      @Value("${sairo.migration.property-deal-fields-enabled:false}") boolean propertyDeals,
      @Value("${sairo.migration.property-manager-field-enabled:false}") boolean propertyManagers,
      @Value("${sairo.migration.customer-demand-fields-enabled:false}") boolean customerDemands,
      @Value("${sairo.migration.contract-import-enabled:false}") boolean contracts,
      @Value("${sairo.migration.sheet-files-enabled:false}") boolean sheetFiles) {
    this.propertyDeals = all || propertyDeals;
    this.propertyManagers = all || propertyManagers;
    this.customerDemands = all || customerDemands;
    this.contracts = all || contracts;
    this.sheetFiles = sheetFiles;
  }

  public boolean allows(ImportTargetType type) {
    return contracts || type != ImportTargetType.CONTRACT;
  }

  public boolean allowsSheetFiles() {
    return sheetFiles;
  }

  public void requireSheetFiles() {
    if (!sheetFiles) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  public boolean allowsRecoveryBooks() {
    return propertyDeals && propertyManagers && contracts;
  }

  public void requireAllowed(ImportTargetType type) {
    if (!allows(type)) {
      throw ImportRequestParser.invalid("targetType", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
  }

  public List<ImportTargetField> fields(ImportTargetType type) {
    return ImportTargetFields.forType(type).stream()
        .filter(field -> propertyDeals || !ImportTargetFields.isPropertyDeal(field.field()))
        .filter(
            field ->
                propertyManagers || !ImportTargetFields.PROPERTY_MANAGER_NAME.equals(field.field()))
        .filter(field -> customerDemands || !ImportTargetFields.isCustomerDemand(field.field()))
        .toList();
  }
}
