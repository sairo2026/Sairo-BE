package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.migration.entity.ImportSkipReason;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportRecordLinkRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ImportDuplicateClassifierTest {

  private final ImportRecordLinkRepository linkRepository = mock(ImportRecordLinkRepository.class);
  private final CustomerImportService customerImportService = mock(CustomerImportService.class);
  private final ImportDuplicateClassifier classifier =
      new ImportDuplicateClassifier(linkRepository, customerImportService);

  private static NormalizedRow customer(String sourceId, String name, String phone) {
    Map<String, Object> values = new HashMap<>();
    values.put(ImportTargetFields.CUSTOMER_NAME, name);
    values.put(ImportTargetFields.CUSTOMER_PHONE, phone);
    return new NormalizedRow(values, List.of(), List.of(), sourceId);
  }

  @Test
  void 묶음_판정은_원본과_연락처_중복을_거르고_커밋_전에는_생성으로_기록하지_않는다() {
    var first = customer("A", "합성", "010-0000-0001");
    var second = customer("B", "합성", "010-0000-0002");
    var sameContact = customer("C", "합성", "01000000001");
    var sameSource = customer("A", "다름", "010-0000-0003");
    var session = classifier.open(1L, ImportTargetType.CUSTOMER, "source", List.of(first, second));
    assertThat(session.allNewCustomers(List.of(first, second))).isTrue();
    assertThat(session.allNewCustomers(List.of(first, sameContact))).isFalse();
    assertThat(session.allNewCustomers(List.of(first, sameSource))).isFalse();
    assertThat(session.judge(first).skipped()).isFalse();
    session.markCreated(first);
    assertThat(session.allNewCustomers(List.of(second, sameSource))).isFalse();
    assertThat(session.allNewCustomers(List.of(second, sameContact))).isFalse();
  }

  @Test
  void 기존_고객은_이름_2000개씩_원본_ID는_500개씩_조회한다() {
    List<NormalizedRow> rows = new ArrayList<>();
    for (int i = 0; i < 2200; i++) {
      rows.add(customer("C-" + i, "고객" + i, "010-0000-" + String.format("%04d", i)));
    }
    when(linkRepository.findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
            anyLong(), any(), any(), anyCollection()))
        .thenReturn(List.of());
    when(customerImportService.findExistingMatches(anyLong(), anyCollection(), anyCollection()))
        .thenReturn(List.of());

    classifier.open(1L, ImportTargetType.CUSTOMER, "양셀", rows);

    verify(customerImportService, times(2))
        .findExistingMatches(anyLong(), anyCollection(), anyCollection());
    verify(linkRepository, times(5))
        .findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
            anyLong(), any(), any(), anyCollection());
  }

  @Test
  void 이름이나_전화번호가_없는_행은_기존_고객_조회_대상이_아니다() {
    List<NormalizedRow> rows =
        List.of(customer("C-1", "홍길동", null), customer("C-2", "", "010-1234-5678"));
    when(linkRepository.findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
            anyLong(), any(), any(), anyCollection()))
        .thenReturn(List.of());

    ImportDuplicateClassifier.Session session =
        classifier.open(1L, ImportTargetType.CUSTOMER, "양셀", rows);

    verify(customerImportService, times(0))
        .findExistingMatches(anyLong(), anyCollection(), anyCollection());
    assertThat(session.judge(rows.get(0)).skipped()).isFalse();
    assertThat(session.judge(rows.get(1)).skipped()).isFalse();
  }

  @Test
  void 같은_이름_전화번호의_두_번째_행은_첫_행을_만든_경우에만_파일_안_중복이다() {
    NormalizedRow first = customer("C-1", "홍 길동", "010-1234-5678");
    NormalizedRow second = customer("C-2", "홍길동", "01012345678");
    when(linkRepository.findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
            anyLong(), any(), any(), anyCollection()))
        .thenReturn(List.of());
    when(customerImportService.findExistingMatches(anyLong(), anyCollection(), anyCollection()))
        .thenReturn(List.of());

    ImportDuplicateClassifier.Session session =
        classifier.open(1L, ImportTargetType.CUSTOMER, "양셀", List.of(first, second));

    assertThat(session.judge(first).skipped()).isFalse();
    assertThat(session.judge(second).skipped()).isFalse();
    session.markCreated(first);
    ImportDuplicateClassifier.Judgement judgement = session.judge(second);
    assertThat(judgement.reason()).isEqualTo(ImportSkipReason.DUPLICATE_IN_FILE);
  }

  @Test
  void 매물은_원본_ID만_보고_이름_전화번호_규칙을_적용하지_않는다() {
    NormalizedRow row = customer("P-1", "홍길동", "010-1234-5678");
    when(linkRepository.findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
            anyLong(), any(), any(), anyCollection()))
        .thenReturn(List.of());

    ImportDuplicateClassifier.Session session =
        classifier.open(1L, ImportTargetType.PROPERTY, "양셀", List.of(row, row));

    verify(customerImportService, times(0))
        .findExistingMatches(anyLong(), anyCollection(), anyCollection());
    session.markCreated(row);
    assertThat(session.judge(customer("P-2", "홍길동", "010-1234-5678")).skipped()).isFalse();
    assertThat(session.judge(row).reason()).isEqualTo(ImportSkipReason.DUPLICATE_IN_FILE);
  }
}
