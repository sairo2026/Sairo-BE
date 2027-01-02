package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class ImportExecutionSlotLockOrderTest {

  private static final long OFFICE_ID = 7L;
  private static final long BATCH_ID = 11L;

  private ImportGuard guard;
  private ImportTechnicalProtection technicalProtection;
  private AdvisoryLock advisoryLock;
  private ImportRowResultRepository rowResultRepository;
  private ImportBatch batch;
  private ImportExecutionService service;
  private StaffPrincipal principal;

  @BeforeEach
  void setUp() {
    guard = mock(ImportGuard.class);
    technicalProtection = mock(ImportTechnicalProtection.class);
    advisoryLock = mock(AdvisoryLock.class);
    rowResultRepository = mock(ImportRowResultRepository.class);
    batch = mock(ImportBatch.class);
    service =
        new ImportExecutionService(
            guard,
            mock(ImportMonthlyPolicy.class),
            mock(ImportBatchRepository.class),
            rowResultRepository,
            technicalProtection,
            mock(ImportRunDispatcher.class),
            mock(ImportRunTransactions.class),
            java.time.Clock.systemUTC(),
            advisoryLock,
            mock(OfficeConsentRestriction.class),
            mock(ImportFileReader.class));
    principal = new StaffPrincipal(1L, 2L, OFFICE_ID, "대표", null);
    when(guard.lock(OFFICE_ID, BATCH_ID)).thenReturn(batch);
    doThrow(new BusinessException(ErrorCode.RATE_LIMITED))
        .when(technicalProtection)
        .requireExecutionSlot(OFFICE_ID);
  }

  @Test
  void 실행은_사무소_락을_먼저_잡고_슬롯을_확인한다() {
    when(batch.getStatus()).thenReturn(ImportBatchStatus.MAPPING);

    assertThatThrownBy(() -> service.execute(principal, BATCH_ID, null))
        .isInstanceOf(BusinessException.class);

    InOrder order = inOrder(advisoryLock, guard, technicalProtection);
    order.verify(advisoryLock).lockForTransaction("import-quota:" + OFFICE_ID);
    order.verify(guard).lock(OFFICE_ID, BATCH_ID);
    order.verify(technicalProtection).requireExecutionSlot(OFFICE_ID);
  }

  @Test
  void 실패분_재처리도_같은_사무소_락을_먼저_잡고_슬롯을_확인한다() {
    when(batch.getStatus()).thenReturn(ImportBatchStatus.COMPLETED);
    when(batch.getRowCount()).thenReturn(5);
    when(rowResultRepository.countByBatchIdAndResult(eq(BATCH_ID), any())).thenReturn(0L);

    assertThatThrownBy(() -> service.retryFailed(principal, BATCH_ID, null))
        .isInstanceOf(BusinessException.class);

    InOrder order = inOrder(advisoryLock, guard, technicalProtection);
    order.verify(advisoryLock).lockForTransaction("import-quota:" + OFFICE_ID);
    order.verify(guard).lock(OFFICE_ID, BATCH_ID);
    order.verify(technicalProtection).requireExecutionSlot(OFFICE_ID);
  }
}
