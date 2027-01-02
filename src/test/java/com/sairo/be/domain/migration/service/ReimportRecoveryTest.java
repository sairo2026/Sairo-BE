package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.contract.service.ContractImportService;
import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportMappingVersion;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository.NamedMember;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import com.sairo.be.domain.property.service.PropertyImportService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReimportRecoveryTest {

  private final ImportSupportJdbcRepository members = mock(ImportSupportJdbcRepository.class);
  private final PropertyManagerLinker managers =
      new PropertyManagerLinker(members, mock(OfficeMembershipLock.class));
  private final NamedMember first = new NamedMember(3L, 4L, "합성담당", true);
  private final NamedMember other = new NamedMember(5L, 6L, "합성담당", true);

  private NormalizedRow property(String id, String name) {
    return new NormalizedRow(
        Map.of(ImportTargetFields.PROPERTY_MANAGER_NAME, name), List.of(), List.of(), id);
  }

  @Test
  void 기존_담당자는_동명이인이_있어도_원본_매물과_대조하고_변경되면_중단한다() {
    when(members.findNamedMembers(1L)).thenReturn(List.of(other, first));
    when(members.originalManagers(1L, List.of(17L), false)).thenReturn(Map.of(17L, 3L));
    var rows =
        managers.linkRecovery(
            1L,
            List.of(property("17", "합성담당"), property("17", "잘못된이름"), property("잘못된번호", "합성담당")));
    assertThat(rows.getFirst().managerMembershipId()).isEqualTo(3L);
    assertThat(rows.get(1).errorSummary()).contains("MANAGER_SOURCE_MISMATCH");
    assertThat(rows.get(2).errorSummary()).contains("MANAGER_SOURCE_INVALID");
    var erased = new NormalizedRow(Map.of(), List.of(), List.of(), "17");
    assertThat(managers.linkRecovery(1L, List.of(erased)).getFirst().errorSummary())
        .contains("MANAGER_SOURCE_MISMATCH");
    when(members.lockNamedMembers(1L)).thenReturn(List.of(first, other));
    when(members.originalManagers(1L, List.of(17L), true))
        .thenReturn(Map.of(17L, 3L))
        .thenReturn(Map.of(17L, 5L));
    managers.requireUnchanged(1L, rows.getFirst());
    assertThatThrownBy(() -> managers.requireUnchanged(1L, rows.getFirst()))
        .isInstanceOf(ImportRowRejectedException.class)
        .hasMessageContaining("MANAGER_CHANGED");
  }

  @Test
  void 원본_매물이_없는_사무소에서는_동명이인과_이름_오류를_알리고_명시적인_담당자만_허용한다() {
    var unavailable = new NamedMember(7L, 8L, "합성비활성", false);
    when(members.findNamedMembers(1L))
        .thenReturn(List.of(first))
        .thenReturn(List.of(first, other, unavailable));
    var source = property("17", "합성담당");
    var single = managers.linkRecovery(1L, List.of(source)).getFirst();
    assertThat(single.warnings().getFirst().message()).contains("이름만");
    var rows =
        managers.linkRecovery(
            1L, List.of(source, property("17", "잘못된이름"), property("17", "합성비활성")));
    assertThat(rows.getFirst().warnings().getFirst().message()).contains("동명이인");
    assertThat(rows.get(1).warnings().getFirst().message()).contains("찾지 못했습니다");
    assertThat(rows.get(2).warnings().getFirst().message()).contains("담당할 수 없습니다");
    when(members.lockNamedMembers(1L)).thenReturn(List.of(first, unavailable));
    for (var row : List.of(single, rows.getFirst(), rows.get(1), rows.get(2))) {
      assertThat(row.managerMembershipId()).isNull();
      assertThatThrownBy(() -> managers.requireRecoveryChoice(1L, row, null))
          .isInstanceOf(ImportRowRejectedException.class)
          .hasMessageContaining("RECOVERY_MANAGER_REQUIRED");
      assertThatThrownBy(() -> managers.requireRecoveryChoice(1L, row, 7L))
          .isInstanceOf(ImportRowRejectedException.class);
      assertThatThrownBy(() -> managers.requireRecoveryChoice(1L, row, 5L))
          .isInstanceOf(ImportRowRejectedException.class);
      managers.requireRecoveryChoice(1L, row, 3L);
    }
  }

  private ImportLoadedData data(ReimportSheets kind, List<String> headers) {
    var version = mock(ImportMappingVersion.class);
    when(version.getSourceSystem()).thenReturn("SOURCE");
    var batch = ImportBatch.upload(1L, 1L, kind.type, "file", "renamed.xlsx", kind.sheet);
    var items =
        new RuleBasedHeaderMappingSuggester()
            .suggest(ImportTargetFields.forType(kind.type), headers).stream()
                .map(
                    item -> ImportMappingItem.of(1L, item.sourceColumn(), item.targetField(), null))
                .toList();
    return new ImportLoadedData(
        batch, version, items, new ParsedSheet(kind.sheet, 1, headers.size(), headers, List.of()));
  }

  @Test
  void 이전_회수본도_열_구성과_연결을_검사하고_누락과_대조표는_일반_반입으로_처리하지_않는다() {
    for (var kind : List.of(ReimportSheets.PROPERTY, ReimportSheets.CONTRACT)) {
      var old = new ArrayList<>(kind.headers);
      old.set(0, old.getFirst().substring("회수V2".length()));
      var legacy = data(kind, old.reversed());
      assertThat(ReimportSheets.verify(kind.type, legacy.sheet().headers(), legacy::targetOf))
          .isTrue();
      var marked = data(kind, kind.headers);
      assertThatThrownBy(
              () ->
                  ReimportSheets.verify(
                      kind.type, kind.headers.subList(1, kind.headers.size()), marked::targetOf))
          .isInstanceOf(BusinessException.class);
      assertThatThrownBy(
              () ->
                  ReimportSheets.verify(
                      kind.type,
                      kind.headers.subList(0, kind.headers.size() - 1),
                      marked::targetOf))
          .isInstanceOf(BusinessException.class);
      assertThatThrownBy(
              () ->
                  ReimportSheets.verify(ImportTargetType.CUSTOMER, kind.headers, marked::targetOf))
          .isInstanceOf(BusinessException.class);
      assertThatThrownBy(
              () ->
                  ReimportSheets.verify(
                      kind.type,
                      kind.headers,
                      h -> h.equals(kind.headers.getFirst()) ? null : marked.targetOf(h)))
          .isInstanceOf(BusinessException.class);
    }
    assertThat(
            ReimportSheets.verify(
                ImportTargetType.PROPERTY, List.of("매물번호", "매물명", "담당자"), h -> null))
        .isFalse();
    for (var ref : List.of(ReimportSheets.CONTACTS, ReimportSheets.SOURCE_IDS)) {
      assertThatThrownBy(
              () -> ReimportSheets.verify(ImportTargetType.CUSTOMER, ref.headers, h -> null))
          .isInstanceOf(BusinessException.class);
    }
  }

  @Test
  void 명시한_원본번호를_찾을_수_없으면_중단하고_번호가_없으면_관계가_저장되지_않음을_알린다() {
    var links = mock(ImportLinkJdbcRepository.class);
    var customers = mock(CustomerImportService.class);
    var properties = mock(PropertyImportService.class);
    var linker =
        new ContractImportLinker(
            links,
            properties,
            customers,
            mock(ContractImportService.class),
            managers,
            Clock.systemUTC());
    var data = data(ReimportSheets.CONTRACT, ReimportSheets.CONTRACT.headers);
    var row =
        new NormalizedRow(
            Map.of(
                ImportTargetFields.CONTRACT_PROPERTY_SOURCE_ID, "17",
                ImportTargetFields.CONTRACT_SELLER_NAME, "합성매도",
                ImportTargetFields.CONTRACT_SELLER_PHONE, "010-0000-0000",
                ImportTargetFields.CONTRACT_BUYER_NAME, "합성매수",
                ImportTargetFields.CONTRACT_BUYER_SOURCE_ID, "11",
                ImportTargetFields.CONTRACT_DEAL_TYPE, "SALE",
                ImportTargetFields.CONTRACT_SIGNED_DATE, LocalDate.of(2020, 1, 1),
                ImportTargetFields.CONTRACT_ENDED, false),
            List.of(),
            List.of(),
            "13");
    var failed = linker.link(1L, data, List.of(row)).getFirst();
    assertThat(failed.errorSummary())
        .contains("PROPERTY_SOURCE_UNRESOLVED", "CUSTOMER_SOURCE_UNRESOLVED");
    when(links.findActiveProperties(1L, "SOURCE", List.of("17"))).thenReturn(Map.of("17", 22L));
    when(links.findActiveCustomers(1L, "SOURCE", List.of("11"))).thenReturn(Map.of("11", 23L));
    var retried = linker.link(1L, data, List.of(row)).getFirst();
    assertThat(retried.errorSummary()).isEmpty();
    assertThat(retried.contract().propertyId()).isEqualTo(22L);
    assertThat(retried.contract().buyerCustomerId()).isEqualTo(23L);
    assertThat(retried.contract().sellerCustomerId()).isNull();
    assertThat(retried.warnings().getFirst().code()).isEqualTo("CUSTOMER_NOT_LINKED");
    verifyNoInteractions(customers, properties);
  }
}
