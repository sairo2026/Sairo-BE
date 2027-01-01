package com.sairo.be.global.security.scope;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessInterceptor;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.security.scope.RecordScopeRules.Handling;
import com.sairo.be.global.security.scope.RecordScopeRules.Rule;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

@Profile("!migrate")
@Component
public class RecordScopeInterceptor implements HandlerInterceptor {

  static final String RULE = RecordScopeInterceptor.class.getName() + ".rule";

  private record Ref(Target target, long id) {}

  private final RecordScope scope;
  private final JdbcClient jdbcClient;

  public RecordScopeInterceptor(RecordScope scope, JdbcClient jdbcClient) {
    this.scope = scope;
    this.jdbcClient = jdbcClient;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (!(handler instanceof HandlerMethod method)) {
      return true;
    }
    RequiresAccess access = AccessInterceptor.findAnnotation(method);
    if (access == null || !access.value().requiresApprovedMembership()) {
      return true;
    }
    StaffPrincipal principal = RecordScope.current();
    if (!scope.narrowed(principal)) {
      return true;
    }
    Rule rule =
        RecordScopeRules.find(
                request.getMethod(),
                String.valueOf(
                    request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)))
            .orElse(null);
    if (rule == null || rule.handling() == Handling.BLOCKED) {
      throw new BusinessException(ErrorCode.RECORD_SCOPE_RESTRICTED);
    }
    if (scope.member(principal) == null) {
      return true;
    }
    request.setAttribute(RULE, rule);
    if (rule.source() != null) {
      requireRecord(principal, rule, request);
    }
    return true;
  }

  private void requireRecord(StaffPrincipal principal, Rule rule, HttpServletRequest request) {
    Ref ref = ref(principal, rule.source(), request);
    if (ref == null) {
      return;
    }
    scope.require(principal, ref.target(), ref.id(), rule.level());
    if (rule.handling() == Handling.LINKED_RECORD && hasHiddenLink(principal, ref.id())) {
      throw new BusinessException(ErrorCode.RECORD_SCOPE_RESTRICTED);
    }
  }

  private Ref ref(StaffPrincipal principal, RecordSource source, HttpServletRequest request) {
    if (source == RecordSource.WORK_PATH) {
      return workRef(variable(request, "targetType"), variable(request, "targetId"));
    }
    if (source == RecordSource.WORK_QUERY) {
      return workRef(request.getParameter("targetType"), request.getParameter("targetId"));
    }
    Long id = number(variable(request, source.variable()));
    if (id == null) {
      return null;
    }
    if (source.target() != null) {
      return new Ref(source.target(), id);
    }
    return jdbcClient
        .sql(source.parentSql())
        .param("id", id)
        .query((rs, i) -> new Ref(Target.valueOf(rs.getString("target")), rs.getLong("id")))
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static Ref workRef(String rawType, String rawId) {
    Target target = target(rawType);
    Long id = number(rawId);
    return target == null || id == null ? null : new Ref(target, id);
  }

  static Target target(String raw) {
    if (raw == null) {
      return null;
    }
    try {
      return Target.valueOf(raw.strip().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  static Long number(String raw) {
    try {
      return raw == null ? null : Long.valueOf(raw.strip());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  @SuppressWarnings("unchecked")
  static String variable(HttpServletRequest request, String name) {
    Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    return variables instanceof Map<?, ?> ? ((Map<String, String>) variables).get(name) : null;
  }

  private boolean hasHiddenLink(StaffPrincipal principal, long coordinationId) {
    List<Long> customers =
        jdbcClient
            .sql(
                "SELECT customer_id FROM visit_coordination WHERE id = :id AND customer_id IS NOT"
                    + " NULL")
            .param("id", coordinationId)
            .query(Long.class)
            .list();
    List<Long> properties =
        jdbcClient
            .sql(
                "SELECT property_id FROM visit_candidate_property WHERE coordination_id = :id AND"
                    + " property_office_id = :office")
            .param("id", coordinationId)
            .param("office", principal.officeId())
            .query(Long.class)
            .list();
    return !scope.visible(principal, Target.CUSTOMER, customers).containsAll(customers)
        || !scope.visible(principal, Target.PROPERTY, properties).containsAll(properties);
  }
}
