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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class ContractScheduleNoticeService {

  static final String JOB_NAME = "contract-schedule-notice";
  static final Duration STALE_JOB_AFTER = Duration.ofMinutes(30);
  static final int PAGE = 1_000;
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
    return publishDue(PAGE);
  }

  public int publishDue(int pageSize) {
    if (!support.extendedFollowups()) {
      return 0;
    }
    Instant now = support.now();
    jobRunService.reclaimStale(List.of(JOB_NAME), now.minus(STALE_JOB_AFTER));
    int done = 0;
    long after = 0;
    Optional<Long> last = schedules.pageEnd(after, pageSize);
    while (last.isPresent()) {
      done += publishPage(after, last.get(), now);
      after = last.get();
      last = schedules.pageEnd(after, pageSize);
    }
    return done;
  }

  private int publishPage(long after, long last, Instant now) {
    LocalDate today = ContractSupport.today(now);
    List<Due> candidates = current(targets(after, last, today), today);
    Set<String> finished =
        jobRunService.succeededKeys(
            candidates.stream().map(due -> key(due.target(), due.stage())).toList());
    int done = 0;
    for (Due due : candidates) {
      String key = key(due.target(), due.stage());
      if (!finished.contains(key)
          && jobRunService.runOnceAtomically(
              JOB_NAME,
              due.target().officeId(),
              key,
              now,
              transactionTemplate,
              () -> notify(due, today))) {
        done++;
      }
    }
    return done;
  }

  private List<NoticeTarget> targets(long after, long last, LocalDate today) {
    return schedules.noticeTargets(after, last, today, timings.enabled(), DEFAULT_LONGEST_LEAD);
  }

  private List<Due> current(List<NoticeTarget> targets, LocalDate today) {
    ContractNoticeTimings.Plan plan =
        timings.plan(targets.stream().map(NoticeTarget::officeId).collect(Collectors.toSet()));
    List<Due> dues = new ArrayList<>();
    for (NoticeTarget target : targets) {
      List<Integer> stages =
          plan.stages(target.officeId(), ContractNoticeKind.valueOf(target.kind()));
      long daysLeft = ChronoUnit.DAYS.between(today, target.dueDate());
      if (!stages.isEmpty() && daysLeft <= stages.getLast()) {
        dues.add(new Due(target, daysLeft, ContractExpiryNoticeService.stageOf(stages, daysLeft)));
      }
    }
    return plan.withoutPassed(dues, ContractScheduleNoticeService::stage);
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

  private NoticeTarget lockCurrent(NoticeTarget target, LocalDate today) {
    long id = target.contractId();
    return (schedules.lockContract(id) ? targets(id - 1, id, today) : List.<NoticeTarget>of())
        .stream()
            .filter(row -> row.kind().equals(target.kind()))
            .filter(row -> row.sequenceNo() == target.sequenceNo())
            .filter(row -> row.dueDate().equals(target.dueDate()))
            .findFirst()
            .orElseThrow(() -> new SystemJobFailure("TARGET_CHANGED"));
  }

  private void notify(Due candidate, LocalDate today) {
    support.lockOffice(candidate.target().officeId());
    NoticeTarget target = lockCurrent(candidate.target(), today);
    if (current(List.of(target), today).stream()
        .noneMatch(due -> due.stage() == candidate.stage())) {
      throw new SystemJobFailure(ContractNoticeTimings.SETTING_CHANGED);
    }
    List<Long> userIds =
        recipients.recipientUserIds(target.officeId(), target.managingMembershipId());
    if (userIds.isEmpty()) {
      throw new SystemJobSkipped("NO_RECIPIENT");
    }
    String message = message(target, candidate.daysLeft());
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
