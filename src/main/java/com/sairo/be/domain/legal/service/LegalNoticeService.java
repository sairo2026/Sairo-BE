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
    return new LegalNoticeStatusResponse(repository.isRoleChangeNoticePending(userId), routes);
  }

  @Transactional(readOnly = true)
  public boolean isRoleChangeNoticePending(long userId) {
    return repository.isRoleChangeNoticePending(userId);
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
    Long officeId = request.officeId();
    requireOfficeScope(userId, route, officeId);
    return store(userId, notice, officeId);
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
    if (notice != null) {
      store(userId, notice, officeId);
    }
  }

  private LegalNoticeConfirmationResponse store(long userId, LegalNotice notice, Long officeId) {
    String routeCode = notice.route().name();
    Optional<Confirmation> existing =
        repository.find(userId, routeCode, notice.version(), officeId);
    if (existing.isPresent()) {
      return toResponse(existing.get(), true);
    }
    String kind = repository.hasAnyInScope(userId, routeCode, officeId) ? "RECONFIRM" : "INITIAL";
    repository.insert(
        new NewConfirmation(
            routeCode,
            notice.itemCode(),
            notice.version(),
            notice.contentHash(),
            userId,
            officeId,
            kind,
            clock.instant()));
    Confirmation stored =
        repository
            .find(userId, routeCode, notice.version(), officeId)
            .orElseThrow(() -> new IllegalStateException("확인 기록을 읽을 수 없습니다."));
    return toResponse(stored, false);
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

  private void requireOfficeScope(long userId, LegalNoticeRoute route, Long officeId) {
    switch (route.officeRule()) {
      case NONE -> {
        if (officeId != null) {
          throw invalid("officeId", FieldErrorCode.NOT_ALLOWED, "이 경로는 사무소와 묶이지 않습니다.");
        }
      }
      case REQUIRED -> {
        if (officeId == null) {
          throw invalid("officeId", FieldErrorCode.REQUIRED, "사무소를 지정해야 합니다.");
        }
      }
      case OPTIONAL -> {}
    }
    if (officeId == null) {
      return;
    }
    boolean allowed =
        switch (route) {
          case STAFF_APPROVE -> repository.isApprovedOwner(userId, officeId);
          case INVITE_ACCEPT -> repository.hasInvitation(userId, officeId);
          default -> repository.hasMembershipRow(userId, officeId);
        };
    if (!allowed) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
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
