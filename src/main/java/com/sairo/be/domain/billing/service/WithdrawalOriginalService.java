package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.dto.WithdrawalOriginals.HoldReason;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Kind;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Original;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.RetentionBasis;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.RetentionClass;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Schedule;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Sealed;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Source;
import com.sairo.be.domain.billing.entity.RefundRequest;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Determination;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.RecordedDetermination;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TimeRules;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("!migrate")
@Transactional(propagation = Propagation.MANDATORY)
public class WithdrawalOriginalService {
  private static final int MAX_EXTRACT_BYTES = 4096;
  private static final Pattern RESTRICTED_VALUES =
      Pattern.compile(
          "(?i)-----BEGIN |\\b(?:cvc|cvv|password|secret|bearer)\\s*[:=]|"
              + "(?<![0-9])[0-9](?:[ -]?[0-9]){12,18}(?![0-9])");
  private final WithdrawalOriginalRepository store;
  private final TextCipher cipher;
  private final Clock clock;
  private final boolean enabled;
  private final boolean syntheticSchedules;

  public WithdrawalOriginalService(
      WithdrawalOriginalRepository store,
      @Qualifier("withdrawalOriginalCipher") TextCipher cipher,
      Clock clock,
      Environment environment,
      @Value("${sairo.billing.withdrawal-originals.enabled:false}") boolean enabled) {
    this.store = store;
    this.cipher = cipher;
    this.clock = clock;
    this.enabled = enabled;
    boolean syntheticSchedules =
        environment.getProperty(
            "sairo.billing.withdrawal-originals.synthetic-schedules", Boolean.class, false);
    if (syntheticSchedules && environment.acceptsProfiles(Profiles.of("prod"))) {
      throw new IllegalStateException(
          "Synthetic withdrawal retention schedules are disabled in production");
    }
    this.syntheticSchedules = syntheticSchedules;
  }

  public record Registration(
      Source source,
      Instant occurredAt,
      String sourceExtract,
      RetentionClass retentionClass,
      UUID retentionScheduleId,
      Instant documentedBasisUntil,
      boolean minimizationConfirmed) {}

  public record OriginalContent(Original original, String sourceExtract) {}

  public Original attach(RefundRequest refund, long actor, Registration request) {
    requireEnabled();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Instant occurredAt;
    String extract;
    if (request.source() == Source.APP_RECEIPT) {
      if (request.sourceExtract() != null || request.occurredAt() != null) {
        throw invalid();
      }
      occurredAt = refund.getRequestedAt();
      extract =
          "REFUND_APP_RECEIPT\nrefund="
              + refund.getId()
              + "\ninvoice="
              + refund.getInvoiceId()
              + "\nreceivedAt="
              + occurredAt;
    } else {
      if (request.occurredAt() == null || !isMinimizedExtract(request)) {
        throw invalid();
      }
      occurredAt = request.occurredAt().truncatedTo(ChronoUnit.MICROS);
      extract = request.sourceExtract();
    }
    if (occurredAt.isAfter(now)) {
      throw invalid();
    }
    Instant documentedBasisUntil =
        request.documentedBasisUntil() == null
            ? null
            : request.documentedBasisUntil().truncatedTo(ChronoUnit.MICROS);
    if (request.source().kind() == Kind.RETENTION_BASIS) {
      if (request.retentionClass() != RetentionClass.OPERATIONAL_SHORT
          || documentedBasisUntil == null
          || !documentedBasisUntil.isAfter(occurredAt)) {
        throw invalid();
      }
    } else if (documentedBasisUntil != null) {
      throw invalid();
    }
    Schedule schedule = approvedSchedule(refund.getId(), request, occurredAt);
    Instant retentionDue =
        retentionDueAt(refund.getId(), occurredAt, request.retentionClass(), schedule);
    if (!retentionDue.isAfter(now)) {
      throw invalid();
    }
    RetentionBasis basis = schedule == null ? null : schedule.basis();
    var original =
        new Original(
            UUID.randomUUID(),
            request.source().kind(),
            request.source(),
            occurredAt,
            now,
            actor,
            HmacSupport.sha256Hex(extract),
            request.retentionClass(),
            retentionDue,
            basis,
            schedule == null ? null : schedule.basisOriginalId(),
            schedule == null ? null : schedule.id(),
            documentedBasisUntil);
    return store.insert(refund.getId(), original, cipher.encrypt(extract));
  }

  public PageResponse<Original> list(long refundId, PageQuery page) {
    requireEnabled();
    return store.list(refundId, clock.instant(), page);
  }

  public List<Schedule> schedules(long refundId) {
    requireEnabled();
    return store.approvedSchedules(refundId, syntheticSchedules);
  }

  public String retentionAuditDetail(long refundId, Original original) {
    String detail = "original=" + original.id() + ",retention=" + original.retentionClass();
    if (original.retentionScheduleId() == null) {
      return detail;
    }
    Schedule schedule =
        store.approvedSchedule(refundId, original.retentionScheduleId()).orElseThrow();
    return detail + ",basis=" + schedule.basis() + ",policy=" + schedule.policyVersion();
  }

  public OriginalContent read(long refundId, UUID originalId) {
    requireEnabled();
    return decrypt(active(refundId, originalId));
  }

  public void validate(long refundId, Determination determination) {
    reviewedContents(refundId, determination);
  }

  public boolean recordReview(
      long refundId,
      RecordedDetermination determination,
      long reviewer,
      List<String> confirmedDigests) {
    requireIndependent(determination, reviewer);
    List<Original> originals = reviewedContents(refundId, determination.determination());
    List<String> actual = originals.stream().map(Original::digest).toList();
    if (!actual.equals(confirmedDigests)
        || originals.stream().anyMatch(original -> original.recordedBy() == reviewer)) {
      throw invalid();
    }
    return store.review(determination.id(), reviewer, reviewDigest(originals), clock.instant());
  }

  public void requireReview(long refundId, RecordedDetermination determination, long reviewer) {
    requireIndependent(determination, reviewer);
    if (!store.hasReview(
        determination.id(),
        reviewer,
        reviewDigest(reviewedContents(refundId, determination.determination())))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  public void revoke(long refundId, UUID originalId) {
    requireEnabled();
    active(refundId, originalId);
    store.revoke(originalId, clock.instant());
  }

  public void hold(
      long refundId, UUID originalId, long operator, HoldReason reason, Instant until) {
    requireEnabled();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    if (!until.isAfter(now) || until.isAfter(now.plus(90, ChronoUnit.DAYS))) {
      throw invalid();
    }
    if (active(refundId, originalId).original().retentionClass() == RetentionClass.OPERATIONAL_SHORT
        || !store.hold(refundId, originalId, operator, reason, until)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  public void releaseHold(long refundId, UUID originalId, long operator) {
    requireEnabled();
    if (!store.lockUnpurgedOriginal(refundId, originalId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (!store.releaseHold(refundId, originalId, operator)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  @Transactional
  public int purgeDue() {
    return store.purgeDue();
  }

  private List<Original> reviewedContents(long refundId, Determination determination) {
    requireEnabled();
    var originals = new ArrayList<Original>(3);
    Original receipt = checkOriginal(refundId, determination.receiptEvidenceId(), Kind.RECEIPT);
    Source expectedSource =
        switch (determination.channel()) {
          case APP -> Source.APP_RECEIPT;
          case WRITTEN -> Source.WRITTEN_EXTRACT;
          case CUSTOMER_SUPPORT -> Source.SUPPORT_EXTRACT;
        };
    if (receipt.source() != expectedSource
        || !TimeRules.displayDate(receipt.occurredAt()).equals(determination.effectiveDate())) {
      throw invalid();
    }
    originals.add(receipt);
    originals.add(checkOriginal(refundId, determination.decisionEvidenceId(), Kind.DECISION));
    if (determination.calendarEvidenceId() != null) {
      originals.add(checkOriginal(refundId, determination.calendarEvidenceId(), Kind.CALENDAR));
    }
    return originals;
  }

  private Original checkOriginal(long refundId, UUID id, Kind kind) {
    Sealed original = active(refundId, id);
    if (original.original().kind() != kind) {
      throw invalid();
    }
    return decrypt(original).original();
  }

  private Sealed active(long refundId, UUID id) {
    Sealed original =
        store
            .lockActive(refundId, id)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!original.original().retentionDueAt().isAfter(clock.instant())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return original;
  }

  private OriginalContent decrypt(Sealed sealed) {
    String actual = cipher.decrypt(sealed.ciphertext());
    if (!sealed.original().digest().equals(HmacSupport.sha256Hex(actual))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return new OriginalContent(sealed.original(), actual);
  }

  private static void requireIndependent(RecordedDetermination determination, long reviewer) {
    if (determination.operatorId() == reviewer) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
  }

  private static String reviewDigest(List<Original> originals) {
    return HmacSupport.sha256Hex(
        originals.stream()
            .map(original -> original.kind() + ":" + original.id() + ":" + original.digest())
            .collect(java.util.stream.Collectors.joining("\n")));
  }

  private Schedule approvedSchedule(long refundId, Registration request, Instant occurredAt) {
    if (request.retentionClass() == RetentionClass.OPERATIONAL_SHORT) {
      if (request.retentionScheduleId() != null) {
        throw invalid();
      }
      return null;
    }
    if (request.retentionScheduleId() == null
        && syntheticSchedules
        && request.retentionClass() != RetentionClass.BUSINESS_DOCUMENTED) {
      return null;
    }
    if (request.retentionScheduleId() == null) {
      throw invalid();
    }
    return store
        .approvedSchedule(refundId, request.retentionScheduleId())
        .filter(schedule -> schedule.anchorAt().equals(occurredAt))
        .filter(schedule -> schedule.recordKind() == request.source().kind())
        .filter(schedule -> applicableBasis(request.retentionClass(), schedule.basis()))
        .filter(schedule -> !schedule.syntheticOnly() || syntheticSchedules)
        .orElseThrow(WithdrawalOriginalService::invalid);
  }

  private static boolean applicableBasis(RetentionClass retention, RetentionBasis basis) {
    return switch (retention) {
      case TRANSACTION ->
          basis == RetentionBasis.CONSUMER_WITHDRAWAL_RECORD
              || basis == RetentionBasis.CONSUMER_LIKE_WITHDRAWAL_RECORD;
      case COMPLAINT ->
          basis == RetentionBasis.CONSUMER_COMPLAINT_RECORD
              || basis == RetentionBasis.CONSUMER_LIKE_COMPLAINT_RECORD;
      case BUSINESS_DOCUMENTED ->
          basis == RetentionBasis.BUSINESS_CONTRACT
              || basis == RetentionBasis.BUSINESS_DISPUTE
              || basis == RetentionBasis.OTHER_OBLIGATION;
      case OPERATIONAL_SHORT -> false;
    };
  }

  private Instant retentionDueAt(
      long refundId, Instant occurredAt, RetentionClass retention, Schedule schedule) {
    var anchor = TimeRules.toDisplayOffset(occurredAt);
    if (retention == RetentionClass.OPERATIONAL_SHORT) {
      return anchor.plusDays(30).toInstant();
    }
    Instant statutoryDue =
        switch (retention) {
          case TRANSACTION -> anchor.plusYears(5).toInstant();
          case COMPLAINT -> anchor.plusYears(3).toInstant();
          default -> null;
        };
    if (schedule == null && statutoryDue != null) {
      return statutoryDue;
    }
    OriginalContent provedBasis = read(refundId, schedule.basisOriginalId());
    if (provedBasis.original().kind() != Kind.RETENTION_BASIS) {
      throw invalid();
    }
    Instant policyCap = anchor.plusDays(schedule.maximumDays()).toInstant();
    Instant documentedCap = provedBasis.original().documentedBasisUntil();
    Instant cap = documentedCap.isBefore(policyCap) ? documentedCap : policyCap;
    if (statutoryDue == null) {
      return cap;
    }
    if (cap.isBefore(statutoryDue)) {
      throw invalid();
    }
    return statutoryDue;
  }

  private static boolean isMinimizedExtract(Registration request) {
    String extract = request.sourceExtract();
    return request.minimizationConfirmed()
        && extract != null
        && !extract.isBlank()
        && extract.getBytes(StandardCharsets.UTF_8).length <= MAX_EXTRACT_BYTES
        && !RESTRICTED_VALUES.matcher(extract).find();
  }

  private void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private static BusinessException invalid() {
    return new BusinessException(ErrorCode.INVALID_REQUEST);
  }
}
