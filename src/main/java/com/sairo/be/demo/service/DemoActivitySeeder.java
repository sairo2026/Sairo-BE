package com.sairo.be.demo.service;

import com.sairo.be.demo.repository.DemoWorkspaceRepository;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("demo")
@Component
public class DemoActivitySeeder {

  private record NoticePlan(
      DemoPersona recipient,
      String type,
      String message,
      String targetType,
      Long targetId,
      Duration age,
      boolean read) {}

  private final NotificationPublisher publisher;
  private final DemoWorkspaceRepository repository;

  public DemoActivitySeeder(NotificationPublisher publisher, DemoWorkspaceRepository repository) {
    this.publisher = publisher;
    this.repository = repository;
  }

  int seedGaon(DemoWorkspace workspace, Map<String, Long> visits, DemoTimeline time) {
    return publish(
        workspace,
        List.of(
            visit(
                DemoPersona.OWNER,
                "VISIT_CONFIRMED",
                "오늘 16:30 시연 가온프라자 상가 103호 방문이 확정되었습니다.",
                visits.get("V09"),
                5,
                false),
            visit(
                DemoPersona.AGENT,
                "VISIT_CONFIRMED",
                "오늘 14:00 시연 가온마을 1단지 105동 1102호 외 1건 방문이 확정되었습니다.",
                visits.get("V08"),
                4,
                false),
            visit(
                DemoPersona.AGENT2,
                "VISIT_RESCHEDULE_NEEDED",
                "시연 새봄 오피스텔 1103호 방문 일정을 다시 조율해야 합니다.",
                visits.get("V11"),
                1,
                false),
            visit(
                DemoPersona.OWNER,
                "VISIT_RESCHEDULE_NEEDED",
                "시연 새봄 오피스텔 1103호 방문 일정을 다시 조율해야 합니다.",
                visits.get("V11"),
                1,
                false),
            visit(
                DemoPersona.ASSISTANT,
                "VISIT_SCHEDULED",
                "시연 나래뜰 아파트 208동 604호 방문 일정이 잡혔습니다.",
                visits.get("V10"),
                20,
                false),
            visit(
                DemoPersona.AGENT,
                "VISIT_COMPLETION_PENDING",
                "어제 방문 결과를 기록해 주세요: 시연 하람빌라 C동 101호",
                visits.get("V15"),
                16,
                true),
            contract(
                DemoPersona.AGENT2,
                "임대차 만기 1일 전입니다: 시연 가온마을 1단지 103동 1801호",
                workspace.contract("K3"),
                2,
                false),
            contract(
                DemoPersona.OWNER,
                "임대차 만기 1일 전입니다: 시연 가온마을 1단지 103동 1801호",
                workspace.contract("K3"),
                2,
                false),
            contract(
                DemoPersona.AGENT,
                "임대차 만기 7일 전입니다: 시연 가온마을 1단지 102동 504호",
                workspace.contract("K2"),
                26,
                true),
            contract(
                DemoPersona.OWNER,
                "임대차 만기 30일 전입니다: 시연 가온마을 1단지 101동 1203호",
                workspace.contract("K1"),
                50,
                true),
            new NoticePlan(
                DemoPersona.AGENT2,
                "ASSIGNEE_CHANGED",
                "고객 담당자로 지정되었습니다: 시연 임차인 명하준",
                "CUSTOMER",
                workspace.customer("C29"),
                Duration.ofDays(3),
                true)),
        time);
  }

  int seedNarae(DemoWorkspace workspace, Map<String, Long> visits, DemoTimeline time) {
    return publish(
        workspace,
        List.of(
            visit(
                DemoPersona.PAID_AGENT,
                "VISIT_CONFIRMED",
                "내일 10:30 시연 나래숲 아파트 303동 1203호 방문이 확정되었습니다.",
                visits.get("NV1"),
                6,
                false),
            contract(
                DemoPersona.PAID_OWNER,
                "임대차 만기 45일 전입니다: 시연 나래숲 아파트 301동 1001호",
                workspace.contract("NK1"),
                30,
                true)),
        time);
  }

  private int publish(DemoWorkspace workspace, List<NoticePlan> plans, DemoTimeline time) {
    int count = 0;
    for (NoticePlan plan : plans) {
      Optional<Long> id =
          publisher.publishToMembership(
              workspace.office().membershipId(plan.recipient()),
              new Notice(
                  workspace.officeId(),
                  null,
                  plan.type(),
                  plan.message(),
                  plan.targetType(),
                  plan.targetId()));
      if (id.isPresent()) {
        Instant createdAt = time.ago(plan.age());
        Instant readAt =
            plan.read() ? time.earlierOf(createdAt.plus(Duration.ofMinutes(40))) : null;
        repository.backdateNotification(id.get(), createdAt, readAt);
        count++;
      }
    }
    return count;
  }

  private static NoticePlan visit(
      DemoPersona recipient,
      String type,
      String message,
      Long coordinationId,
      int hours,
      boolean read) {
    return new NoticePlan(
        recipient,
        type,
        message,
        "VISIT_COORDINATION",
        coordinationId,
        Duration.ofHours(hours),
        read);
  }

  private static NoticePlan contract(
      DemoPersona recipient, String message, long contractId, int hours, boolean read) {
    return new NoticePlan(
        recipient,
        "CONTRACT_EXPIRY",
        message,
        "CONTRACT",
        contractId,
        Duration.ofHours(hours),
        read);
  }
}
