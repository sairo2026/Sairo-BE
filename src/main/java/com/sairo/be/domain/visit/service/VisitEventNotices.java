package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.repository.VisitEventRepository;
import com.sairo.be.domain.visit.repository.VisitEventRepository.VisitEvent;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.support.NotificationFeed;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class VisitEventNotices {

  static final String FEED = "VISIT";
  static final Duration LONGEST_GAP = Duration.ofHours(1);
  static final Duration LOOK_BACK = Duration.ofHours(2);
  static final int BATCH = 200;

  private static final Logger log = LoggerFactory.getLogger(VisitEventNotices.class);

  private record Message(String type, String text) {}

  private final VisitEventRepository repository;
  private final NotificationPublisher publisher;
  private final NotificationFeed feed;
  private final TransactionTemplate transaction;
  private final Clock clock;

  public VisitEventNotices(
      VisitEventRepository repository,
      NotificationPublisher publisher,
      NotificationFeed feed,
      TransactionTemplate transaction,
      Clock clock) {
    this.repository = repository;
    this.publisher = publisher;
    this.feed = feed;
    this.transaction = transaction;
    this.clock = clock;
  }

  public int run() {
    Instant now = clock.instant();
    Instant activeSince = feed.enter(FEED, now, LONGEST_GAP).activeSince();
    feed.forgetOld(now);
    Instant oldest = now.minus(LOOK_BACK);
    int told = 0;
    for (VisitEvent event :
        repository.untold(activeSince.isAfter(oldest) ? activeSince : oldest, BATCH)) {
      try {
        told += Objects.requireNonNullElse(transaction.execute(status -> tell(event, now)), 0);
      } catch (RuntimeException e) {
        log.warn("방문 알림 저장 실패 historyId={} 유형={}", event.id(), e.getClass().getSimpleName());
      }
    }
    return told;
  }

  private int tell(VisitEvent event, Instant now) {
    if (!feed.once(VisitEventRepository.KEY + event.id(), now)) {
      return 0;
    }
    Message message = message(event);
    if (message == null) {
      return 0;
    }
    Set<Long> recipients = new LinkedHashSet<>();
    (event.toStatus().equals("PENDING")
            ? Stream.of(event.managerMembershipId())
            : Stream.of(event.applicantMembershipId(), event.managerMembershipId()))
        .filter(Objects::nonNull)
        .filter(member -> !member.equals(event.actorMembershipId()))
        .forEach(recipients::add);
    int told = 0;
    for (Long member : recipients) {
      told +=
          publisher
                  .publishToMembership(
                      member,
                      new Notice(
                          event.officeId(),
                          null,
                          message.type(),
                          message.text(),
                          "VISIT_COORDINATION",
                          event.coordinationId()))
                  .isPresent()
              ? 1
              : 0;
    }
    return told;
  }

  private static Message message(VisitEvent event) {
    return switch (event.toStatus()) {
      case "PENDING" ->
          !"PENDING".equals(event.currentStatus())
              ? null
              : new Message(
                  "VISIT_SCHEDULED",
                  event.change()
                      ? "방문 시각을 바꾸는 신청이 들어왔습니다. 방문 조율에서 확인해 주세요."
                      : "새 방문 신청이 들어왔습니다. 방문 조율에서 확인해 주세요.");
      case "CONFIRMED" ->
          !"CONFIRMED".equals(event.currentStatus())
              ? null
              : new Message(
                  "VISIT_CONFIRMED",
                  event.change()
                      ? "바뀐 방문 시각이 확정되었습니다. 방문 조율에서 시각을 확인해 주세요."
                      : "방문이 확정되었습니다. 방문 조율에서 시각을 확인해 주세요.");
      case "TIME_CLOSED" -> reschedule("신청한 시각에 다른 방문이 확정되어 신청이 마감되었습니다. 다른 시각으로 다시 조율해 주세요.");
      case "REVALIDATION_FAILED" ->
          reschedule("방문 조건이 바뀌어 신청을 확정하지 못했습니다. 방문 조율에서 까닭을 확인하고 다시 조율해 주세요.");
      case "EXPIRED" -> reschedule("방문 신청이 기한 안에 확정되지 않아 만료되었습니다. 필요하면 다시 신청해 주세요.");
      case "WITHDRAWN" -> reschedule("방문 신청이 철회되었습니다. 방문 조율에서 확인해 주세요.");
      case "CANCELLED" ->
          ScheduleOutcomeService.CHANGE_REPLACED.equals(event.reason())
              ? null
              : reschedule("확정된 방문이 취소되었습니다. 방문 조율에서 확인하고 필요하면 다시 조율해 주세요.");
      default -> null;
    };
  }

  private static Message reschedule(String text) {
    return new Message("VISIT_RESCHEDULE_NEEDED", text);
  }
}
