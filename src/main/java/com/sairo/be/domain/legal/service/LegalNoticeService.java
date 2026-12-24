package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.dto.request.LegalNoticeConfirmRequest;
import com.sairo.be.domain.legal.dto.request.LegalNoticeConfirmationInput;
import com.sairo.be.domain.legal.dto.response.LegalNoticeCatalogResponse;
import com.sairo.be.domain.legal.dto.response.LegalNoticeConfirmationResponse;
import com.sairo.be.domain.legal.dto.response.LegalNoticeStatusResponse;
import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.repository.LegalNoticeConfirmationRepository;
import com.sairo.be.domain.legal.repository.LegalNoticeConfirmationRepository.Confirmation;
import com.sairo.be.domain.legal.repository.LegalNoticeConfirmationRepository.NewConfirmation;
import com.sairo.be.domain.legal.repository.LegalNoticeConfirmationRepository.Seen;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog.LegalNotice;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class LegalNoticeService {

  public static final String FIELD = "legalNoticeConfirmation";

  private final LegalNoticeConfirmationRepository repository;
  private final RequestRateLimiter rateLimiter;
  private final Clock clock;
  private final boolean enforced;

  public LegalNoticeService(
      LegalNoticeConfirmationRepository repository,
      RequestRateLimiter rateLimiter,
      Clock clock,
      @Value("${sairo.legal-notice.enforced:false}") boolean enforced) {
    this.repository = repository;
    this.rateLimiter = rateLimiter;
    this.clock = clock;
    this.enforced = enforced;
  }

  public boolean isEnforced() {
    return enforced;
  }

  public LegalNoticeCatalogResponse catalog(String clientIp) {
    rateLimiter.hit(LegalRateLimits.LEGAL_NOTICE_CATALOG_IP, clientIp);
    return new LegalNoticeCatalogResponse(
        LegalNoticeCatalog.all().stream()
            .map(
                notice ->
                    new LegalNoticeCatalogResponse.Item(
                        notice.route().name(),
                        notice.itemCode(),
                        notice.version(),
                        notice.title(),
                        notice.body(),
                        notice.confirmText(),
                        notice.route().method().name(),
                        notice.contentHash()))
            .toList());
  }

  @Transactional(readOnly = true)
  public LegalNoticeStatusResponse status(long userId, Long officeId) {
    if (officeId != null && !repository.hasMembershipRow(userId, officeId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    List<Seen> seen = repository.seen(userId, officeId);
    List<LegalNoticeStatusResponse.Route> routes = new ArrayList<>();
    for (LegalNotice notice : LegalNoticeCatalog.all()) {
      String routeCode = notice.route().name();
      List<String> versions =
          seen.stream()
              .filter(row -> row.routeCode().equals(routeCode))
              .map(Seen::noticeVersion)
              .toList();
      boolean current = versions.contains(notice.version());
      routes.add(
          new LegalNoticeStatusResponse.Route(
              routeCode,
              notice.itemCode(),
              notice.version(),
              current,
              versions.isEmpty() ? null : versions.get(versions.size() - 1),
              !current && !versions.isEmpty()));
    }
    return new LegalNoticeStatusResponse(pending(userId), routes);
  }

  @Transactional(readOnly = true)
  public boolean isRoleChangeNoticePending(long userId) {
    return pending(userId);
  }

  private boolean pending(long userId) {
    return repository.isRoleChangeNoticePending(userId, LegalNoticeCatalog.VERSION);
  }

  @Transactional
  public LegalNoticeConfirmationResponse confirm(long userId, LegalNoticeConfirmRequest request) {
    rateLimiter.hit(LegalRateLimits.LEGAL_NOTICE_CONFIRM_USER, String.valueOf(userId));
    LegalNoticeRoute route =
        LegalNoticeRoute.fromCode(request.routeCode())
            .orElseThrow(
                () -> invalid("routeCode", FieldErrorCode.INVALID_VALUE, "알 수 없는 고지 경로입니다."));
    if (!route.standalone()) {
      throw invalid("routeCode", FieldErrorCode.NOT_ALLOWED, "이 경로는 해당 요청 본문으로만 확인을 기록할 수 있습니다.");
    }
    LegalNotice notice =
        matchCatalog(
            route,
            new LegalNoticeConfirmationInput(
                request.itemCode(), request.version(), request.contentHash()));
    Optional<Confirmation> current = repository.find(userId, route.name(), notice.version(), null);
    if (current.isPresent()) {
      return toResponse(current.get(), true);
    }
    if (!pending(userId)) {
      throw invalid("routeCode", FieldErrorCode.NOT_APPLICABLE, "이 계정은 이 고지의 확인 대상이 아닙니다.");
    }
    return store(userId, notice, null, null);
  }

  public LegalNotice requireMatch(LegalNoticeRoute route, LegalNoticeConfirmationInput input) {
    if (input == null) {
      if (enforced) {
        throw required();
      }
      return null;
    }
    return matchCatalog(route, input);
  }

  public LegalNotice requireFirstApprovalMatch(
      long ownerUserId, long officeId, LegalNoticeConfirmationInput input) {
    if (input == null) {
      if (enforced
          && !repository.hasApprovalInOffice(ownerUserId, officeId, LegalNoticeCatalog.VERSION)) {
        throw required();
      }
      return null;
    }
    return matchCatalog(LegalNoticeRoute.STAFF_APPROVE, input);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(long userId, LegalNotice notice, Long officeId) {
    record(userId, notice, officeId, null);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(long userId, LegalNotice notice, Long officeId, Long registrationId) {
    if (notice != null) {
      store(userId, notice, officeId, registrationId);
    }
  }

  public LegalNotice requireOfficeRegistrationSubmission(
      long userId, long registrationId, String itemCode, String version, String contentHash) {
    if (repository.hasOfficeRegistrationConfirmation(
        userId, registrationId, LegalNoticeCatalog.VERSION)) {
      return null;
    }
    boolean anyGiven = itemCode != null || version != null || contentHash != null;
    if (!anyGiven) {
      if (enforced) {
        throw invalid(FIELD, FieldErrorCode.REQUIRED, "사무소 등록 신청을 새로 시작해 고지를 확인해 주세요.");
      }
      return null;
    }
    if (itemCode == null || itemCode.isBlank()) {
      throw invalid("legalNoticeItemCode", FieldErrorCode.REQUIRED, "법적 고지 항목 코드가 필요합니다.");
    }
    if (version == null || version.isBlank()) {
      throw invalid("legalNoticeVersion", FieldErrorCode.REQUIRED, "법적 고지 문구 버전이 필요합니다.");
    }
    if (contentHash == null || contentHash.isBlank()) {
      throw invalid("legalNoticeContentHash", FieldErrorCode.REQUIRED, "법적 고지 내용 해시가 필요합니다.");
    }
    return matchCatalog(
        LegalNoticeRoute.OFFICE_REGISTER,
        new LegalNoticeConfirmationInput(itemCode.strip(), version.strip(), contentHash.strip()));
  }

  public void requireOfficeRegistrationConfirmed(long userId, long registrationId) {
    if (enforced
        && !repository.hasOfficeRegistrationConfirmation(
            userId, registrationId, LegalNoticeCatalog.VERSION)) {
      throw invalid(FIELD, FieldErrorCode.REQUIRED, "사무소 등록 신청을 새로 시작해 고지를 확인해 주세요.");
    }
  }

  private LegalNoticeConfirmationResponse store(
      long userId, LegalNotice notice, Long officeId, Long registrationId) {
    String routeCode = notice.route().name();
    Optional<Confirmation> existing = findExisting(userId, notice, officeId, registrationId);
    if (existing.isPresent()) {
      return toResponse(existing.get(), true);
    }
    String kind = repository.hasAnyInScope(userId, routeCode, officeId) ? "RECONFIRM" : "INITIAL";
    Optional<Long> id =
        repository.insert(
            new NewConfirmation(
                routeCode,
                notice.itemCode(),
                notice.version(),
                notice.contentHash(),
                userId,
                officeId,
                registrationId,
                kind,
                clock.instant()));
    if (id.isEmpty()) {
      return toResponse(
          findExisting(userId, notice, officeId, registrationId)
              .orElseThrow(() -> new IllegalStateException("확인 기록을 읽을 수 없습니다.")),
          true);
    }
    return toResponse(
        repository
            .findById(id.get())
            .orElseThrow(() -> new IllegalStateException("확인 기록을 읽을 수 없습니다.")),
        false);
  }

  private Optional<Confirmation> findExisting(
      long userId, LegalNotice notice, Long officeId, Long registrationId) {
    if (registrationId != null) {
      return repository.findByRegistration(registrationId, notice.version());
    }
    if (notice.route().idempotent()) {
      return repository.find(userId, notice.route().name(), notice.version(), officeId);
    }
    return Optional.empty();
  }

  private LegalNoticeConfirmationResponse toResponse(Confirmation row, boolean already) {
    return new LegalNoticeConfirmationResponse(
        row.routeCode(),
        row.itemCode(),
        row.noticeVersion(),
        row.contentSha256(),
        row.officeId(),
        row.confirmationKind(),
        TimeRules.toDisplayOffset(row.confirmedAt()),
        already);
  }

  private LegalNotice matchCatalog(LegalNoticeRoute route, LegalNoticeConfirmationInput input) {
    LegalNotice notice = LegalNoticeCatalog.of(route);
    if (!notice.itemCode().equals(input.itemCode())) {
      throw invalid("itemCode", FieldErrorCode.INVALID_VALUE, "경로에 맞지 않는 확인 항목입니다.");
    }
    if (!notice.version().equals(input.version())
        || !constantTimeEquals(notice.contentHash(), input.contentHash())) {
      throw new BusinessException(ErrorCode.LEGAL_NOTICE_STALE);
    }
    return notice;
  }

  private static boolean constantTimeEquals(String expected, String actual) {
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8),
        actual == null ? new byte[0] : actual.getBytes(StandardCharsets.UTF_8));
  }

  private static BusinessException required() {
    return invalid(FIELD, FieldErrorCode.REQUIRED, "법적 고지 확인이 필요합니다.");
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
