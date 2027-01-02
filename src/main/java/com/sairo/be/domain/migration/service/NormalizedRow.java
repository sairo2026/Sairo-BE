package com.sairo.be.domain.migration.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public record NormalizedRow(
    Map<String, Object> values,
    List<UnitConversion> unitConversions,
    List<RowWarning> warnings,
    String sourceId,
    boolean autoSourceId,
    ContractImportLink contract,
    Long managerMembershipId,
    Long originalManagerPropertyId) {

  public NormalizedRow(
      Map<String, Object> values,
      List<UnitConversion> unitConversions,
      List<RowWarning> warnings,
      String sourceId) {
    this(values, unitConversions, warnings, sourceId, false);
  }

  public NormalizedRow(
      Map<String, Object> values,
      List<UnitConversion> unitConversions,
      List<RowWarning> warnings,
      String sourceId,
      boolean autoSourceId) {
    this(values, unitConversions, warnings, sourceId, autoSourceId, null, null, null);
  }

  NormalizedRow withContract(ContractImportLink link, List<RowWarning> added) {
    List<RowWarning> all = new ArrayList<>(warnings);
    all.addAll(added);
    return new NormalizedRow(
        values, unitConversions, all, sourceId, autoSourceId, link, null, null);
  }

  NormalizedRow withManager(Long membershipId) {
    return withManager(membershipId, null);
  }

  NormalizedRow withManager(Long membershipId, Long originalPropertyId) {
    return new NormalizedRow(
        values,
        unitConversions,
        warnings,
        sourceId,
        autoSourceId,
        contract,
        membershipId,
        originalPropertyId);
  }

  NormalizedRow withIssue(RowWarning issue) {
    List<RowWarning> all = new ArrayList<>(warnings);
    all.add(issue);
    return new NormalizedRow(
        values,
        unitConversions,
        all,
        sourceId,
        autoSourceId,
        contract,
        managerMembershipId,
        originalManagerPropertyId);
  }

  NormalizedRow withUnresolvedManager(Map<String, Object> changed, RowWarning issue) {
    NormalizedRow marked = withIssue(issue);
    return new NormalizedRow(
        changed, unitConversions, marked.warnings(), sourceId, autoSourceId, contract, null, null);
  }

  String managerIssue() {
    return warnings.stream()
        .filter(warning -> warning.severity() == Severity.WARNING)
        .map(RowWarning::code)
        .filter(PropertyManagerLinker.UNRESOLVED::contains)
        .findFirst()
        .orElse(null);
  }

  String customerIssue() {
    return customersToLink().isEmpty()
        ? nameOnlyCustomer()
        : ContractImportLinker.CUSTOMER_LINK_REQUIRED;
  }

  String nameOnlyCustomer() {
    return warnings.stream()
        .map(RowWarning::code)
        .filter(ContractImportLinker.CUSTOMER_NOT_LINKED::equals)
        .findFirst()
        .orElse(null);
  }

  List<RowWarning> customersToLink() {
    return warnings.stream()
        .filter(warning -> ContractImportLinker.CUSTOMER_LINK_REQUIRED.equals(warning.code()))
        .toList();
  }

  String dealIssue() {
    return warnings.stream()
        .filter(warning -> warning.severity() == Severity.WARNING)
        .filter(warning -> ImportTargetFields.isPropertyOffer(warning.field()))
        .map(RowWarning::code)
        .findFirst()
        .orElse(null);
  }

  /** 시스템이 붙인 번호는 사용자에게 원본 번호로 보여 주지 않는다. */
  public String displaySourceId() {
    return autoSourceId ? null : sourceId;
  }

  public enum Severity {
    ERROR,
    WARNING
  }

  public record UnitConversion(
      String field, String sourceValue, Object targetValue, String ruleCode) {}

  public record RowWarning(String code, String field, String message, Severity severity) {}

  public boolean hasError() {
    return warnings.stream().anyMatch(warning -> warning.severity() == Severity.ERROR);
  }

  public boolean hasWarning() {
    return warnings.stream().anyMatch(warning -> warning.severity() == Severity.WARNING);
  }

  public String errorSummary() {
    return summary(
        warnings.stream().filter(warning -> warning.severity() == Severity.ERROR).toList());
  }

  static String summary(List<RowWarning> issues) {
    return issues.stream()
        .map(
            warning ->
                warning.code()
                    + (warning.field() == null ? "" : "(" + warning.field() + ")")
                    + ": "
                    + warning.message())
        .reduce((left, right) -> left + " / " + right)
        .orElse("");
  }
}
