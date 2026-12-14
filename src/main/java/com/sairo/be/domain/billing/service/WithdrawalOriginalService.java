package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.RefundRequest;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Determination;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.RecordedDetermination;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository.HoldReason;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository.Kind;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository.Original;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository.RetentionClass;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository.Sealed;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository.Source;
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

  public WithdrawalOriginalService(
      WithdrawalOriginalRepository store,
      @Qualifier("withdrawalOriginalCipher") TextCipher cipher,
      Clock clock,
      @Value("${sairo.billing.withdrawal-originals.enabled:false}") boolean enabled) {
    this.store = store;
    this.cipher = cipher;
    this.clock = clock;
    this.enabled = enabled;
  }

  public record Registration(
      Source source,
      Instant occurredAt,
      String sourceExtract,
      RetentionClass retentionClass,
      Instant businessRetentionDueAt,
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
    Instant retentionDue =
        retentionDueAt(occurredAt, request.retentionClass(), request.businessRetentionDueAt());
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
            retentionDue);
    return store.insert(refund.getId(), original, cipher.encrypt(extract));
  }

  public PageResponse<Original> list(long refundId, PageQuery page) {
    requireEnabled();
    return store.list(refundId, clock.instant(), page);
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
    store
        .lockActive(refundId, originalId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    store.hold(originalId, operator, reason, now, until);
  }

  @Transactional
  public int purgeDue(Instant now) {
    return store.purgeDue(now);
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

  private static Instant retentionDueAt(
      Instant occurredAt, RetentionClass retention, Instant businessDue) {
    if (retention == RetentionClass.BUSINESS_DOCUMENTED) {
      if (businessDue == null || !businessDue.isAfter(occurredAt)) {
        throw invalid();
      }
      return businessDue.truncatedTo(ChronoUnit.MICROS);
    }
    if (businessDue != null) {
      throw invalid();
    }
    int years = retention == RetentionClass.TRANSACTION ? 5 : 3;
    return TimeRules.toDisplayOffset(occurredAt).plusYears(years).toInstant();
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
