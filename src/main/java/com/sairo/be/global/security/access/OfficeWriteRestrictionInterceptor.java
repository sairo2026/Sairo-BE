package com.sairo.be.global.security.access;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;
import static com.sairo.be.global.port.OfficeConsentRestriction.NEW_VISIT_LINK;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.http.server.PathContainer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * 인증 회수, 결제 전, 미납 제한, 구독 종료로 읽기만 가능한 사무소의 업무 데이터 쓰기를 서버에서 막는다. 화면이 이미 열려 있거나 API를 직접 호출해도 같은 결과다.
 * 결제·내보내기·문의·계정처럼 제한 중에도 써야 하는 경로는 대상에 넣지 않는다.
 */
@Profile("!migrate")
@Component
public class OfficeWriteRestrictionInterceptor implements HandlerInterceptor {

  private static final PathPatternParser PARSER = new PathPatternParser();

  private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
  private static final List<PathPattern> READ_ONLY_POST_PATHS =
      List.of(
              "/api/properties/duplicate-check",
              "/api/properties/search",
              "/api/properties/slice",
              "/api/properties/count",
              "/api/customers/duplicate-candidates",
              "/api/customers/search",
              "/api/customers/slice",
              "/api/customers/count",
              "/api/customers/filter",
              "/api/tasks/slice",
              "/api/properties/count-jobs",
              "/api/customers/count-jobs",
              "/api/contracts/search",
              "/api/bulk-jobs/preview",
              "/api/bulk-jobs/*/cancel",
              "/api/import-batches/*/stop",
              "/api/import-sessions/*/stop")
          .stream()
          .map(PARSER::parse)
          .toList();

  private static final List<PathPattern> READ_ONLY_DELETE_PATHS =
      List.of("/api/properties/count-jobs/*", "/api/customers/count-jobs/*").stream()
          .map(PARSER::parse)
          .toList();

  private static final List<PathPattern> RESTRICTED_PATHS =
      List.of(
              "/api/properties/**",
              "/api/property-categories/**",
              "/api/customers/**",
              "/api/customer-consultations/**",
              "/api/customer-property-interests/**",
              "/api/demand-conditions/**",
              "/api/owner-occupants/**",
              "/api/contracts/**",
              "/api/contract-fees/**",
              "/api/contract-followup-tasks/**",
              "/api/payment-schedules/**",
              "/api/tasks/**",
              "/api/work/**",
              "/api/bulk-jobs/**",
              "/api/view-preferences/**",
              "/api/home/recent",
              "/api/offices/current/memberships/*/work-handover",
              "/api/settlements/**",
              "/api/entity-lifecycle-events/**",
              "/api/import-batches/**",
              "/api/import-relations/**",
              "/api/import-sessions/**",
              "/api/import-uploads/**",
              "/api/import-permissions/**",
              "/api/visit-coordinations/**",
              "/api/visit-requests/**",
              "/api/visit-reviews/**",
              "/api/visit-schedule-items/**",
              "/api/offices/current/expiry-notice-policy",
              "/api/offices/current/contract-notice-timings/**")
          .stream()
          .map(PARSER::parse)
          .toList();

  private record ConsentRule(String method, PathPattern pattern, String kind) {}

  private static ConsentRule rule(String method, String pattern, String kind) {
    return new ConsentRule(method, PARSER.parse(pattern), kind);
  }

  private static final List<ConsentRule> CONSENT_RULES =
      List.of(
          rule("POST", "/api/customers", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/customers/{id}/consultations", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/customers/{id}/demand-conditions", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/customers/{id}/property-interests", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/customers/{id}/restore", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/properties/{id}/owner-occupants", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/properties/{id}/access-approvals", CUSTOMER_DATA_SAVE),
          rule(
              "PUT",
              "/api/properties/{id}/access-approvals/{approvalId}/approver-conditions/proxy",
              CUSTOMER_DATA_SAVE),
          rule("POST", "/api/properties/{id}/contracts", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/properties/{id}/contracts/drafts", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/contracts/{id}/renew", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/contracts/{id}/documents", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/contracts/{id}/documents/{documentId}/revision", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-batches", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-relations/preview", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-relations/confirm", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-batches/google-sheets", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-batches/{id}/execute", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-batches/{id}/retry-failed", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-batches/{id}/property-activation", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-sessions/{id}/execute", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-sessions/{id}/retry-failed", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-uploads", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-uploads/{id}/complete", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/import-support-requests", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/visit-coordinations", NEW_VISIT_LINK),
          rule("POST", "/api/visit-coordinations/{id}/clone", NEW_VISIT_LINK),
          rule("POST", "/api/visit-coordinations/{id}/customer", NEW_VISIT_LINK),
          rule("POST", "/api/visit-coordinations/{id}/customer-link", NEW_VISIT_LINK),
          rule("POST", "/api/visit-coordinations/{id}/customer-availability", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/visit-coordinations/{id}/companions", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/visit-coordinations/{id}/phone-confirmations", CUSTOMER_DATA_SAVE),
          rule("POST", "/api/visit-coordinations/direct-records", NEW_VISIT_LINK),
          rule("POST", "/api/visit-coordinations/{id}/direct-record/customers", NEW_VISIT_LINK),
          rule(
              "POST",
              "/api/properties/{id}/access-approvals/{approvalId}/approver-property-link",
              NEW_VISIT_LINK));

  private final OfficeWriteRestriction writeRestriction;
  private final OfficeConsentRestriction consentRestriction;

  public OfficeWriteRestrictionInterceptor(
      OfficeWriteRestriction writeRestriction, OfficeConsentRestriction consentRestriction) {
    this.writeRestriction = writeRestriction;
    this.consentRestriction = consentRestriction;
  }

  public static Optional<String> consentRestrictedKind(String method, String path) {
    PathContainer container = PathContainer.parsePath(path);
    return CONSENT_RULES.stream()
        .filter(r -> r.method().equalsIgnoreCase(method) && r.pattern().matches(container))
        .map(ConsentRule::kind)
        .findFirst();
  }

  public static boolean isRestrictedPath(String method, String path) {
    if (!MUTATING_METHODS.contains(method.toUpperCase())) {
      return false;
    }
    PathContainer container = PathContainer.parsePath(path);
    return !("POST".equalsIgnoreCase(method)
            && READ_ONLY_POST_PATHS.stream().anyMatch(p -> p.matches(container)))
        && !("DELETE".equalsIgnoreCase(method)
            && READ_ONLY_DELETE_PATHS.stream().anyMatch(p -> p.matches(container)))
        && RESTRICTED_PATHS.stream().anyMatch(p -> p.matches(container));
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    boolean restrictedPath = isRestrictedPath(request.getMethod(), request.getRequestURI());
    Optional<String> consentKind =
        consentRestrictedKind(request.getMethod(), request.getRequestURI());
    if (!restrictedPath && consentKind.isEmpty()) {
      return true;
    }
    AccessSubject subject =
        AccessSubject.from(SecurityContextHolder.getContext().getAuthentication());
    if (!subject.hasApprovedMembership()) {
      return true;
    }
    if (restrictedPath && writeRestriction.businessDataWriteBlocked(subject.officeId())) {
      throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
    }
    consentKind.ifPresent(kind -> consentRestriction.requireWriteAllowed(subject.officeId(), kind));
    return true;
  }
}
