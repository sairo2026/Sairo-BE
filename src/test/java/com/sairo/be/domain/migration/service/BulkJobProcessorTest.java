package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.entity.BulkJobStatus;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Item;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Job;
import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository;
import com.sairo.be.domain.property.service.PropertyCommandService;
import com.sairo.be.domain.property.service.PropertyLifecycleService;
import com.sairo.be.domain.task.service.WorkAssignmentService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class BulkJobProcessorTest {

  private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");
  private static final StaffPrincipal ACTOR = new StaffPrincipal(1L, 2L, 3L, "합성", StaffRole.OWNER);
  private static final Job JOB =
      new Job(
          9L,
          3L,
          BulkJobKind.PROPERTY_ASSIGN,
          BulkJobStatus.RUNNING,
          2L,
          null,
          false,
          null,
          2L,
          2L,
          "OWNER",
          1,
          1,
          0,
          0,
          0,
          0,
          0,
          null,
          NOW,
          NOW,
          null,
          null,
          null);

  private final BulkJobRepository repository = mock(BulkJobRepository.class);
  private final WorkAssignmentService assignments = mock(WorkAssignmentService.class);
  private final OfficeConsentRestriction consent = mock(OfficeConsentRestriction.class);
  private final BulkJobProcessor processor =
      new BulkJobProcessor(
          repository,
          mock(ImportPermissions.class),
          mock(PropertyCommandService.class),
          mock(PropertyLifecycleService.class),
          assignments,
          mock(OfficeMembershipLock.class),
          new ImportWriteGate(
              mock(ImportPermissions.class), mock(OfficeWriteRestriction.class), consent),
          mock(ImportPropertyActivationRepository.class),
          mock(NotificationPublisher.class),
          mock(PlatformTransactionManager.class),
          Clock.fixed(NOW, ZoneOffset.UTC));

  @BeforeEach
  void setUp() {
    when(repository.lock(JOB.id())).thenReturn(Optional.of(JOB));
  }

  private void assertStoppedWithoutRecord() {
    verify(repository)
        .close(
            JOB.id(), BulkJobStatus.FAILED, ErrorCode.SUBPROCESSING_CONSENT_REQUIRED.name(), NOW);
    assertThat(mockingDetails(repository).getInvocations())
        .noneMatch(call -> call.getMethod().getName().equals("record"));
  }

  @Test
  void 동의_철회와_같은_잠금을_거쳐_막히면_항목을_건드리지_않고_멈춘다() {
    doThrow(new BusinessException(ErrorCode.SUBPROCESSING_CONSENT_REQUIRED))
        .when(consent)
        .requireWriteAllowed(eq(JOB.officeId()), anyString());

    assertThat(processor.processItem(JOB, ACTOR, 1, new Item(1, 5L, 1L))).isFalse();

    assertStoppedWithoutRecord();
    verifyNoInteractions(assignments);
  }

  @Test
  void 실패를_남기기_직전에_동의가_철회되면_실패로_적지_않고_멈춘다() {
    doNothing()
        .doThrow(new BusinessException(ErrorCode.SUBPROCESSING_CONSENT_REQUIRED))
        .when(consent)
        .requireWriteAllowed(eq(JOB.officeId()), anyString());
    when(assignments.assignInBulk(any(), anyString(), anyLong(), anyLong(), anyLong(), eq(false)))
        .thenThrow(new BusinessException(ErrorCode.VERSION_CONFLICT));

    assertThat(processor.processItem(JOB, ACTOR, 1, new Item(1, 5L, 1L))).isFalse();

    assertStoppedWithoutRecord();
  }
}
