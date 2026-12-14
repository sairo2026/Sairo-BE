package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.legal.repository.GuestPrivacyDeadlineSql;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.TimeRules;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("!migrate")
public class GuestPrivacyFollowupService {
  private static final int BATCH_SIZE = 100;
  private static final String ACCESS_POSTPONEMENT_FORM = "PIPC_ACCESS_POSTPONEMENT";
  private static final String ACCESS_POSTPONEMENT_BASIS = "PIPA_ART_35_3_DECREE_ART_42_2";
  private static final String UNCONFIRMED_REQUESTER_NOTICE =
      """
      FROM guest_privacy_unconfirmed_notice
      WHERE scheduled_at <= :now AND (suppress_until IS NULL OR suppress_until <= :now)
      """;

  private final JdbcClient jdbc;
  private final NotificationPublisher notifications;
  private final Clock clock;
  private final boolean enabled;

  public GuestPrivacyFollowupService(
      JdbcClient jdbc,
      NotificationPublisher notifications,
      Clock clock,
      @Value("${sairo.privacy.guest-followup.enabled:false}") boolean enabled) {
    this.jdbc = jdbc;
    this.notifications = notifications;
    this.clock = clock;
    this.enabled = enabled;
  }

  @Transactional(readOnly = true)
  public PageResponse<PendingRequesterNotice> pendingRequesterNotices(PageQuery page) {
    requireEnabled();
    Instant now = clock.instant();
    var items =
        jdbc.sql(
                "SELECT privacy_request_id, action, scheduled_at, result_due_at, contact_channel "
                    + UNCONFIRMED_REQUESTER_NOTICE
                    + " ORDER BY scheduled_at, intake_id, action LIMIT :size OFFSET :offset")
            .param("now", Timestamp.from(now))
            .param("size", page.size())
            .param("offset", (long) page.page() * page.size())
            .query(
                (rs, row) ->
                    new PendingRequesterNotice(
                        rs.getLong("privacy_request_id"),
                        rs.getString("action"),
                        rs.getTimestamp("scheduled_at").toInstant(),
                        optionalInstant(rs.getTimestamp("result_due_at")),
                        rs.getString("contact_channel")))
            .list();
    return PageResponse.of(items, page.page(), page.size(), pendingRequesterNoticeCount(now));
  }

  @Transactional(readOnly = true)
  public long pendingRequesterNoticeCount(Instant now) {
    if (!enabled) {
      return 0;
    }
    return jdbc.sql("SELECT count(*) " + UNCONFIRMED_REQUESTER_NOTICE)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public record PendingRequesterNotice(
      long requestId,
      String action,
      Instant scheduledAt,
      Instant resultDueAt,
      String verifiedChannel) {}

  @Transactional(readOnly = true)
  public List<RequesterNotice> requesterNotices(long requestId) {
    requireEnabled();
    return jdbc.sql(
            """
            SELECT CASE WHEN f.action = 'RESULT_PROGRESS_REQUESTER'
                     THEN 'RESULT_DUE_REQUESTER' ELSE f.action END AS action,
                   f.scheduled_at, f.result_due_at, r.request_type, c.channel,
                   c.notified_at, c.recorded_at, c.notice_outcome, c.delay_reason,
                   c.extended_due_at, c.notice_kind, c.form_code, c.appeal_method_included,
                   c.evidence_reference, i.contact_channel,
                   (r.status IN ('RECEIVED','FORWARDED','WAITING_FOR_INFO','REVIEWING')
                     AND i.status = 'CONVERTED' AND i.verification_status = 'VERIFIED'
                     AND i.contact_encrypted IS NOT NULL
                     AND NOT EXISTS (SELECT 1 FROM guest_privacy_notice_confirmation previous
                       WHERE previous.intake_id = f.intake_id AND previous.action = 'RESULT_DUE_REQUESTER'
                         AND previous.notice_outcome = 'EXTENSION')) AS eligible
              FROM guest_privacy_followup f
              JOIN privacy_request r ON r.id = f.privacy_request_id AND r.office_id = f.office_id
              JOIN legal_guest_privacy_intake i ON i.id = f.intake_id AND i.office_id = f.office_id
              LEFT JOIN guest_privacy_notice_confirmation c
                ON c.intake_id = f.intake_id AND c.action = f.action
             WHERE f.privacy_request_id = :request
               AND f.action IN ('LATE_REQUESTER','DUE_REQUESTER','RESULT_DUE_REQUESTER','RESULT_PROGRESS_REQUESTER')
             ORDER BY f.scheduled_at, f.action, c.recorded_at, c.notice_kind
            """)
        .param("request", requestId)
        .query(
            (rs, row) -> {
              Instant due = optionalInstant(rs.getTimestamp("result_due_at"));
              String requestType = rs.getString("request_type");
              boolean accessResult = due != null && "ACCESS".equals(requestType);
              return new RequesterNotice(
                  rs.getString("action"),
                  rs.getTimestamp("scheduled_at").toInstant(),
                  rs.getString("channel"),
                  optionalInstant(rs.getTimestamp("notified_at")),
                  optionalInstant(rs.getTimestamp("recorded_at")),
                  due,
                  rs.getString("notice_outcome"),
                  rs.getString("delay_reason"),
                  optionalInstant(rs.getTimestamp("extended_due_at")),
                  requestType,
                  accessResult
                      && rs.getBoolean("eligible")
                      && "EMAIL".equals(rs.getString("contact_channel"))
                      && !clock.instant().isAfter(due),
                  rs.getString("notice_kind"),
                  accessResult ? ACCESS_POSTPONEMENT_BASIS : null,
                  accessResult ? ACCESS_POSTPONEMENT_FORM : null,
                  rs.getString("form_code"),
                  rs.getObject("appeal_method_included", Boolean.class),
                  rs.getObject("evidence_reference", UUID.class));
            })
        .list();
  }

  @Transactional
  public RequesterNotice confirmRequesterNotice(
      long operatorId,
      long requestId,
      String action,
      String channel,
      Instant notifiedAt,
      boolean verifiedChannel,
      String noticeOutcome,
      String delayReason,
      Instant extendedDueAt,
      PostponementEvidence evidence) {
    requireEnabled();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Instant reported = notifiedAt.truncatedTo(ChronoUnit.MICROS);
    if (!verifiedChannel
        || !List.of("EMAIL", "PHONE").contains(channel)
        || reported.isAfter(now)
        || !List.of("LATE_REQUESTER", "DUE_REQUESTER", "RESULT_DUE_REQUESTER").contains(action)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    var eligible =
        jdbc.sql(
                """
            SELECT f.intake_id, f.scheduled_at, f.result_due_at, i.received_at, i.contact_channel,
                   r.request_type, r.status, r.completed_at
              FROM privacy_request r
              JOIN guest_privacy_followup f ON f.privacy_request_id = r.id AND f.office_id = r.office_id
              JOIN legal_guest_privacy_intake i ON i.id = f.intake_id
                   AND i.office_id = f.office_id AND i.privacy_request_id = f.privacy_request_id
             WHERE f.privacy_request_id = :request AND f.action = :action
               AND i.status = 'CONVERTED' AND i.verification_status = 'VERIFIED'
               AND i.contact_encrypted IS NOT NULL
             FOR UPDATE OF r, i
            """)
            .param("request", requestId)
            .param("action", action)
            .query(
                (rs, row) ->
                    new NoticeTarget(
                        rs.getLong("intake_id"),
                        rs.getTimestamp("scheduled_at").toInstant(),
                        optionalInstant(rs.getTimestamp("result_due_at")),
                        rs.getTimestamp("received_at").toInstant(),
                        rs.getString("contact_channel"),
                        rs.getString("request_type"),
                        rs.getString("status"),
                        optionalInstant(rs.getTimestamp("completed_at"))))
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    Instant earliest =
        eligible.resultDueAt() == null ? eligible.scheduledAt() : eligible.receivedAt();
    if (!channel.equals(eligible.channel()) || reported.isBefore(earliest)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    if (List.of("COMPLETED", "REJECTED").contains(eligible.status())
        && (eligible.completedAt() == null || !reported.isBefore(eligible.completedAt()))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant extension = extendedDueAt == null ? null : extendedDueAt.truncatedTo(ChronoUnit.MICROS);
    String noticeKind =
        noticeKind(eligible, reported, now, noticeOutcome, delayReason, extension, evidence);
    String recordAction = action;
    if ("PROGRESS".equals(noticeKind)) {
      recordAction = "RESULT_PROGRESS_REQUESTER";
      jdbc.sql(
              """
              INSERT INTO guest_privacy_followup
                (intake_id, privacy_request_id, office_id, action, scheduled_at, recorded_at,
                 notified_owner_count, result_due_at)
              SELECT intake_id, privacy_request_id, office_id, 'RESULT_PROGRESS_REQUESTER',
                     scheduled_at, :recorded, 0, result_due_at
              FROM guest_privacy_followup WHERE intake_id = :intake AND action = 'RESULT_DUE_REQUESTER'
              ON CONFLICT (intake_id, action) DO NOTHING
              """)
          .param("intake", eligible.intakeId())
          .param("recorded", Timestamp.from(now))
          .update();
    }
    jdbc.sql(
            """
            INSERT INTO guest_privacy_notice_confirmation
                   (intake_id, action, operator_id, channel, notified_at, recorded_at,
                    notice_outcome, delay_reason, extended_due_at, notice_kind, form_code,
                    appeal_method_included, evidence_reference)
            VALUES (:intake, :action, :actor, :channel, :notified, :recorded,
                    :outcome, :reason, :extendedDueAt, :kind, :form, :appeal, :evidenceReference)
            ON CONFLICT (intake_id, action) DO NOTHING
            """)
        .param("intake", eligible.intakeId())
        .param("action", recordAction)
        .param("actor", operatorId)
        .param("channel", channel)
        .param("notified", Timestamp.from(reported))
        .param("recorded", Timestamp.from(now))
        .param("outcome", noticeOutcome, Types.VARCHAR)
        .param("reason", delayReason, Types.VARCHAR)
        .param(
            "extendedDueAt", extension == null ? null : Timestamp.from(extension), Types.TIMESTAMP)
        .param("kind", noticeKind)
        .param("form", evidence == null ? null : evidence.formCode(), Types.VARCHAR)
        .param("appeal", evidence == null ? null : evidence.appealMethodIncluded(), Types.BOOLEAN)
        .param(
            "evidenceReference",
            evidence == null ? null : evidence.evidenceReference(),
            Types.OTHER)
        .update();
    var confirmed =
        requesterNotices(requestId).stream()
            .filter(
                item ->
                    action.equals(item.action())
                        && Objects.equals(noticeOutcome, item.noticeOutcome()))
            .findFirst()
            .orElseThrow();
    if (!channel.equals(confirmed.channel())
        || !reported.equals(confirmed.notifiedAt())
        || !Objects.equals(noticeOutcome, confirmed.noticeOutcome())
        || !Objects.equals(delayReason, confirmed.delayReason())
        || !Objects.equals(extension, confirmed.extendedDueAt())
        || (evidence != null
            && !evidence.evidenceReference().equals(confirmed.evidenceReference()))) {
      throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }
    return confirmed;
  }

  private static String noticeKind(
      NoticeTarget target,
      Instant reported,
      Instant recorded,
      String outcome,
      String reason,
      Instant extension,
      PostponementEvidence evidence) {
    Instant due = target.resultDueAt();
    if (due == null) {
      if (outcome != null || reason != null || extension != null || evidence != null) {
        throw new BusinessException(ErrorCode.INVALID_REQUEST);
      }
      return "GENERAL";
    }
    if ("PROGRESS".equals(outcome)
        && extension == null
        && evidence == null
        && reason != null
        && List.of(
                "OFFICE_REVIEW", "RECORD_COLLECTION", "IDENTITY_VERIFICATION", "OTHER_DOCUMENTED")
            .contains(reason)) {
      return "PROGRESS";
    }
    if (!"EXTENSION".equals(outcome)
        || !"ACCESS".equals(target.requestType())
        || !"EMAIL".equals(target.channel())
        || !"DOCUMENTED_JUSTIFIABLE_GROUND".equals(reason)
        || extension == null
        || !extension.isAfter(due)
        || !extension.isAfter(reported)
        || evidence == null
        || !ACCESS_POSTPONEMENT_FORM.equals(evidence.formCode())
        || !evidence.appealMethodIncluded()
        || evidence.evidenceReference() == null) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return reported.isAfter(due) || recorded.isAfter(due)
        ? "ACCESS_POSTPONEMENT_LATE"
        : "ACCESS_POSTPONED_ON_TIME";
  }

  private void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private static Instant optionalInstant(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant();
  }

  public record RequesterNotice(
      String action,
      Instant scheduledAt,
      String channel,
      Instant notifiedAt,
      Instant recordedAt,
      Instant resultDueAt,
      String noticeOutcome,
      String delayReason,
      Instant extendedDueAt,
      String requestType,
      boolean extensionEligible,
      String noticeKind,
      String extensionLegalBasis,
      String requiredPostponementForm,
      String formCode,
      Boolean appealMethodIncluded,
      UUID evidenceReference) {}

  public record PostponementEvidence(
      String formCode, boolean appealMethodIncluded, UUID evidenceReference) {}

  private record NoticeTarget(
      long intakeId,
      Instant scheduledAt,
      Instant resultDueAt,
      Instant receivedAt,
      String channel,
      String requestType,
      String status,
      Instant completedAt) {}

  @Transactional
  public int runDue(Instant now) {
    if (!enabled) {
      return 0;
    }
    var due =
        jdbc.sql(
                """
                SELECT i.id, i.office_id, i.request_type, i.received_at, r.id AS request_id,
                       phase.action, phase.due_at,
                       CASE WHEN phase.action = 'RESULT_DUE_REQUESTER'
                            THEN result.due_at END AS result_due_at
                FROM privacy_request r
                JOIN legal_guest_privacy_intake i ON i.privacy_request_id = r.id
                     AND i.office_id = r.office_id AND i.status = 'CONVERTED'
                     AND i.verification_status = 'VERIFIED'
                LEFT JOIN LATERAL (
                  SELECT min(e.occurred_at) AS at
                  FROM privacy_request_event e
                  WHERE e.privacy_request_id = r.id AND e.event_type = 'FORWARD'
                ) forwarded ON TRUE
                CROSS JOIN LATERAL (SELECT %s AS converted_at) formal
                CROSS JOIN LATERAL (
                    SELECT least(i.received_at + interval '240 hours',
                                 formal.converted_at + interval '168 hours') AS due_at
                ) result
                CROSS JOIN LATERAL (
                    VALUES ('FORWARD_OWNER', forwarded.at),
                           ('LATE_OWNER', forwarded.at + interval '120 hours'),
                           ('FINAL_OWNER', i.received_at + interval '192 hours'),
                           ('LATE_REQUESTER', forwarded.at + interval '120 hours'),
                           ('DUE_REQUESTER', i.received_at + interval '240 hours'),
                           ('RESULT_DUE_REQUESTER',
                               greatest(formal.converted_at, result.due_at - interval '24 hours'))
                ) phase(action, due_at)
                WHERE r.handler_type = 'OFFICE'
                  AND r.status IN ('RECEIVED', 'FORWARDED', 'WAITING_FOR_INFO', 'REVIEWING')
                  AND phase.due_at <= :now
                  AND (phase.action <> 'FINAL_OWNER' OR forwarded.at IS NOT NULL)
                  AND (phase.action <> 'RESULT_DUE_REQUESTER'
                       OR formal.converted_at IS NOT NULL)
                  AND (phase.action IN ('LATE_REQUESTER','DUE_REQUESTER','RESULT_DUE_REQUESTER')
                       OR EXISTS (
                         SELECT FROM office_membership m JOIN app_user u ON u.id = m.user_id
                         JOIN office o ON o.id = m.office_id
                         WHERE m.office_id = i.office_id AND m.role = 'OWNER'
                           AND m.status = 'APPROVED' AND u.account_status = 'ACTIVE'
                           AND o.closed_at IS NULL))
                  AND NOT EXISTS (SELECT FROM guest_privacy_followup f
                                   WHERE f.intake_id = i.id AND f.action = phase.action)
                ORDER BY phase.due_at, i.id, phase.action
                LIMIT :limit
                FOR UPDATE OF r SKIP LOCKED
                """
                    .formatted(GuestPrivacyDeadlineSql.FOLLOWUP_CONVERTED_AT))
            .param("now", Timestamp.from(now))
            .param("limit", BATCH_SIZE)
            .query(
                (rs, row) ->
                    new Due(
                        rs.getLong("id"),
                        rs.getLong("request_id"),
                        rs.getLong("office_id"),
                        rs.getString("request_type"),
                        rs.getTimestamp("received_at").toInstant(),
                        Action.valueOf(rs.getString("action")),
                        rs.getTimestamp("due_at").toInstant(),
                        optionalInstant(rs.getTimestamp("result_due_at"))))
            .list();
    int recorded = 0;
    for (Due item : due) {
      int recipients = item.action().ownerNotice() ? notifyOwner(item) : 0;
      if (!item.action().ownerNotice() || recipients > 0) {
        record(item, recipients, now);
        recorded++;
      }
    }
    return recorded;
  }

  private int notifyOwner(Due item) {
    String description =
        switch (item.requestType()) {
          case "ACCESS" -> "열람";
          case "CORRECTION" -> "정정";
          case "DELETION" -> "삭제";
          case "SUSPENSION" -> "처리정지";
          case "CONSENT_WITHDRAWAL" -> "동의 철회";
          default -> "개인정보 권리 행사";
        };
    String text =
        switch (item.action()) {
          case FORWARD_OWNER -> "비회원 개인정보 권리 요청이 전달되었습니다.";
          case LATE_OWNER -> "전달된 개인정보 권리 요청의 처리 지시를 회신해 주세요.";
          case FINAL_OWNER -> "개인정보 권리 요청의 처리 지시를 회신해 주세요. 최종 재촉입니다.";
          default -> throw new IllegalArgumentException("Expected an office notice");
        };
    String message =
        text
            + " 접수 번호 "
            + item.intakeId()
            + ", 요청 유형 "
            + description
            + ", 접수일 "
            + TimeRules.displayDate(item.receivedAt())
            + ".";
    var owners =
        jdbc.sql(
                """
                SELECT u.id
                FROM office_membership m JOIN app_user u ON u.id = m.user_id
                JOIN office o ON o.id = m.office_id
                WHERE m.office_id = :office AND m.role = 'OWNER' AND m.status = 'APPROVED'
                  AND u.account_status = 'ACTIVE' AND o.closed_at IS NULL
                ORDER BY m.id
                FOR SHARE OF m, u, o
                """)
            .param("office", item.officeId())
            .query(Long.class)
            .list();
    int notified = 0;
    for (Long owner : owners) {
      if (notifications
          .publish(new Notice(item.officeId(), owner, "PRIVACY_REQUEST", message, "NONE", null))
          .isPresent()) {
        notified++;
      }
    }
    return notified;
  }

  private void record(Due item, int recipients, Instant now) {
    jdbc.sql(
            """
            INSERT INTO guest_privacy_followup
              (intake_id, privacy_request_id, office_id, action, scheduled_at, recorded_at,
               notified_owner_count, result_due_at)
            VALUES (:intake, :request, :office, :action, :scheduled, :recorded, :ownerCount, :resultDueAt)
            """)
        .param("intake", item.intakeId())
        .param("request", item.requestId())
        .param("office", item.officeId())
        .param("action", item.action().name())
        .param("scheduled", Timestamp.from(item.dueAt()))
        .param("recorded", Timestamp.from(now))
        .param("ownerCount", recipients)
        .param(
            "resultDueAt",
            item.resultDueAt() == null ? null : Timestamp.from(item.resultDueAt()),
            Types.TIMESTAMP)
        .update();
  }

  private enum Action {
    FORWARD_OWNER,
    LATE_OWNER,
    FINAL_OWNER,
    LATE_REQUESTER,
    DUE_REQUESTER,
    RESULT_DUE_REQUESTER;

    boolean ownerNotice() {
      return this == FORWARD_OWNER || this == LATE_OWNER || this == FINAL_OWNER;
    }
  }

  private record Due(
      long intakeId,
      long requestId,
      long officeId,
      String requestType,
      Instant receivedAt,
      Action action,
      Instant dueAt,
      Instant resultDueAt) {}
}
