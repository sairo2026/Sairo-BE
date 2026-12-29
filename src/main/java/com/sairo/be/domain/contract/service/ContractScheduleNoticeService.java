package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.billing.service.SystemJobFailure;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.billing.service.SystemJobSkipped;
import com.sairo.be.domain.contract.entity.ContractNoticeKind;
import com.sairo.be.domain.contract.repository.ContractExpiryNoticeRepository;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository.NoticeTarget;
import com.sairo.be.domain.home.entity.NotificationTargetType;
import com.sairo.be.domain.home.entity.NotificationType;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class ContractScheduleNoticeService {

  static final String JOB_NAME = "contract-schedule-notice";
  private static final int DEFAULT_LONGEST_LEAD = 7;

  private final ContractScheduleRepository schedules;
  private final ContractExpiryNoticeRepository recipients;
  private final NotificationPublisher publisher;
  private final SystemJobRunService jobRunService;
  private final ContractSupport support;
  private final TransactionTemplate transactionTemplate;
  private final ContractNoticeTimings timings;

  private record Due(NoticeTarget target, long daysLeft, int stage) {}

  public ContractScheduleNoticeService(
      ContractScheduleRepository schedules,
      ContractExpiryNoticeRepository recipients,
      NotificationPublisher publisher,
      SystemJobRunService jobRunService,
      ContractSupport support,
      TransactionTemplate transactionTemplate,
      ContractNoticeTimings timings) {
    this.timings = timings;
    this.schedules = schedules;
    this.recipients = recipients;
    this.publisher = publisher;
    this.jobRunService = jobRunService;
    this.support = support;
    this.transactionTemplate = transactionTemplate;
  }

  public int publishDue() {
    if (!support.extendedFollowups()) {
      return 0;
    }
    Instant now = support.now();
    LocalDate today = ContractSupport.today(now);
    ContractNoticeTimings.Plan plan = timings.plan();
    List<Due> candidates = new ArrayList<>();
    LocalDate until = today.plusDays(plan.longestLeadDays(DEFAULT_LONGEST_LEAD));
    for (NoticeTarget target : schedules.noticeTargets(today, until)) {
      List<Integer> stages =
          plan.stages(target.officeId(), ContractNoticeKind.valueOf(target.kind()));
      long daysLeft = ChronoUnit.DAYS.between(today, target.dueDate());
      if (!stages.isEmpty() && daysLeft <= stages.getLast()) {
        candidates.add(
            new Due(target, daysLeft, ContractExpiryNoticeService.stageOf(stages, daysLeft)));
      }
    }
    int done = 0;
    for (Due due : plan.withoutPassed(candidates, ContractScheduleNoticeService::stage)) {
      NoticeTarget target = due.target();
      boolean stillDue =
          Boolean.TRUE.equals(
              transactionTemplate.execute(status -> lockCurrent(target).isPresent()));
      if (!stillDue) {
        continue;
      }
      if (jobRunService.runOnce(
          JOB_NAME,
          target.officeId(),
          key(target, due.stage()),
          now,
          () ->
              transactionTemplate.executeWithoutResult(status -> notify(target, due.daysLeft())))) {
        done++;
      }
    }
    return done;
  }

  private static ContractNoticeTimings.Stage stage(Due due) {
    NoticeTarget target = due.target();
    return new ContractNoticeTimings.Stage(
        target.officeId(),
        ContractNoticeKind.valueOf(target.kind()),
        target.contractId(),
        target.dueDate(),
        due.stage(),
        target.scheduleCreatedAt());
  }

  static String key(NoticeTarget target, int stage) {
    return JOB_NAME
        + ":"
        + target.contractId()
        + ":"
        + target.kind()
        + ":"
        + target.sequenceNo()
        + ":"
        + target.dueDate()
        + ":D"
        + stage;
  }

  static String message(NoticeTarget target, long daysLeft) {
    String name =
        target.propertyName() == null || target.propertyName().isBlank()
            ? "해당"
            : target.propertyName().strip();
    String subject =
        switch (target.kind()) {
          case "INTERIM" -> "중도금 " + target.sequenceNo() + "차 예정일이 ";
          case "BALANCE" -> "잔금 예정일이 ";
          default -> "입주 예정일이 ";
        };
    return name + " 계약의 " + subject + (daysLeft == 0 ? "오늘입니다" : daysLeft + "일 남았습니다");
  }

  private Optional<NoticeTarget> lockCurrent(NoticeTarget target) {
    if (!schedules.lockContract(target.contractId())) {
      return Optional.empty();
    }
    return schedules.noticeTargets(target.contractId(), target.dueDate(), target.dueDate()).stream()
        .filter(row -> row.kind().equals(target.kind()) && row.sequenceNo() == target.sequenceNo())
        .findFirst();
  }

  private void notify(NoticeTarget candidate, long daysLeft) {
    NoticeTarget target =
        lockCurrent(candidate).orElseThrow(() -> new SystemJobFailure("TARGET_CHANGED"));
    List<Long> userIds =
        recipients.recipientUserIds(target.officeId(), target.managingMembershipId());
    if (userIds.isEmpty()) {
      throw new SystemJobSkipped("NO_RECIPIENT");
    }
    String message = message(target, daysLeft);
    for (Long userId : userIds) {
      publisher.publish(
          new Notice(
              target.officeId(),
              userId,
              NotificationType.CONTRACT_SCHEDULE_DUE.name(),
              message,
              NotificationTargetType.CONTRACT.name(),
              target.contractId()));
    }
  }
}
