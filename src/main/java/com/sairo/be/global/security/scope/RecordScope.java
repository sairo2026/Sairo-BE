package com.sairo.be.global.security.scope;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

@Profile("!migrate")
@Component
public class RecordScope {

  public enum Target {
    CUSTOMER,
    PROPERTY,
    TASK,
    CONTRACT,
    VISIT
  }

  public enum Level {
    VIEW,
    EDIT,
    MANAGE
  }

  public static final String OVERLAP_MESSAGE = "다른 담당자의 기록과 겹침, 대표에게 확인";
  static final RateLimitRule DUPLICATE_CHECK_MEMBER =
      RateLimitRule.of("record-scope-duplicate-member", 60, Duration.ofHours(1));
  private static final String NARROWED = RecordScope.class.getName() + ".narrowed.";

  private final JdbcClient jdbcClient;
  private final RequestRateLimiter rateLimiter;
  private final boolean enabled;

  public RecordScope(
      JdbcClient jdbcClient,
      RequestRateLimiter rateLimiter,
      @Value("${sairo.record-scope.settings-enabled:false}") boolean enabled) {
    this.jdbcClient = jdbcClient;
    this.rateLimiter = rateLimiter;
    this.enabled = enabled;
  }

  public boolean narrowed(StaffPrincipal principal) {
    if (!enabled || principal == null || principal.role() == StaffRole.OWNER) {
      return false;
    }
    RequestAttributes request = RequestContextHolder.getRequestAttributes();
    String key = NARROWED + principal.membershipId();
    if (request != null
        && request.getAttribute(key, RequestAttributes.SCOPE_REQUEST) instanceof Boolean known) {
      return known;
    }
    boolean narrowed = narrowed(principal.officeId(), principal.membershipId());
    if (request != null) {
      request.setAttribute(key, narrowed, RequestAttributes.SCOPE_REQUEST);
    }
    return narrowed;
  }

  private boolean narrowed(long officeId, long membershipId) {
    return jdbcClient
        .sql(
            "SELECT coalesce((SELECT staff_scope FROM office_record_scope_member WHERE"
                + " membership_id = :member AND office_id = :office), (SELECT staff_scope FROM"
                + " office_record_scope WHERE office_id = :office), 'ALL') ="
                + " 'ASSIGNED_AND_SHARED'")
        .param("member", membershipId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean hidesProperty(long officeId, long membershipId, long propertyId) {
    return enabled
        && jdbcClient
            .sql(
                "SELECT EXISTS (SELECT 1 FROM office_membership WHERE id = :member AND office_id ="
                    + " :office AND role = 'AGENT')")
            .param("member", membershipId)
            .param("office", officeId)
            .query(Boolean.class)
            .single()
        && narrowed(officeId, membershipId)
        && allowed(officeId, membershipId, Target.PROPERTY, List.of(propertyId), Level.VIEW)
            .isEmpty();
  }

  public Long currentMember() {
    return member(current());
  }

  public <T> List<T> readable(Target target, List<T> rows, ToLongFunction<T> id) {
    StaffPrincipal principal = current();
    if (member(principal) == null) {
      return rows;
    }
    Set<Long> visible =
        visible(principal, target, rows.stream().map(id::applyAsLong).distinct().toList());
    return rows.stream().filter(row -> visible.contains(id.applyAsLong(row))).toList();
  }

  public Long member(StaffPrincipal principal) {
    return principal != null && principal.role() == StaffRole.AGENT && narrowed(principal)
        ? principal.membershipId()
        : null;
  }

  static StaffPrincipal current() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null && authentication.getPrincipal() instanceof StaffPrincipal staff
        ? staff
        : null;
  }

  public boolean allows(StaffPrincipal principal, Target target, long id, Level level) {
    return member(principal) == null || allowed(principal, target, List.of(id), level).contains(id);
  }

  public Set<Long> visible(StaffPrincipal principal, Target target, Collection<Long> ids) {
    return member(principal) == null
        ? new HashSet<>(ids)
        : allowed(principal, target, ids, Level.VIEW);
  }

  public void require(StaffPrincipal principal, Target target, long id, Level level) {
    if (!allows(principal, target, id, level)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private Set<Long> allowed(
      StaffPrincipal principal, Target target, Collection<Long> ids, Level level) {
    return allowed(principal.officeId(), principal.membershipId(), target, ids, level);
  }

  private Set<Long> allowed(
      long officeId, long membershipId, Target target, Collection<Long> ids, Level level) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    Map<String, Object> params = new HashMap<>();
    RecordScopeSql.bind(params, officeId, membershipId);
    params.put(
        "scopeIds", ids.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}")));
    return new HashSet<>(
        jdbcClient
            .sql(
                "SELECT asked.id FROM unnest(CAST(:scopeIds AS bigint[])) AS asked(id) WHERE "
                    + RecordScopeSql.allowed(target, "asked.id", level))
            .params(params)
            .query(Long.class)
            .list());
  }

  public Set<Long> readableProperties(StaffPrincipal principal, Collection<Long> ids) {
    Set<Long> readable = new HashSet<>(visible(principal, Target.PROPERTY, ids));
    if (member(principal) != null) {
      readable.addAll(otherOfficeProperties(principal, ids));
    }
    return readable;
  }

  Set<Long> otherOfficeProperties(StaffPrincipal principal, Collection<Long> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    return new HashSet<>(
        jdbcClient
            .sql("SELECT id FROM property WHERE id IN (:ids) AND office_id <> :office")
            .param("ids", ids)
            .param("office", principal.officeId())
            .query(Long.class)
            .list());
  }

  public void countDuplicateCheck(StaffPrincipal principal) {
    if (member(principal) != null) {
      rateLimiter.hit(DUPLICATE_CHECK_MEMBER, String.valueOf(principal.membershipId()));
    }
  }
}
