package com.sairo.be.global.security.scope;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope.Level;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.security.scope.RecordScopeRules.Rule;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Type;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Profile("!migrate")
@ControllerAdvice
public class RecordScopeRequestAdvice extends RequestBodyAdviceAdapter {

  private static final Map<String, Target> REFERENCE_KEYS =
      Map.ofEntries(
          Map.entry("customerId", Target.CUSTOMER),
          Map.entry("customerIds", Target.CUSTOMER),
          Map.entry("relatedCustomerId", Target.CUSTOMER),
          Map.entry("propertyId", Target.PROPERTY),
          Map.entry("propertyIds", Target.PROPERTY),
          Map.entry("candidatePropertyIds", Target.PROPERTY),
          Map.entry("relatedPropertyId", Target.PROPERTY),
          Map.entry("contractId", Target.CONTRACT),
          Map.entry("duplicateOfContractId", Target.CONTRACT),
          Map.entry("coordinationId", Target.VISIT));

  private final RecordScope scope;
  private final JdbcClient jdbcClient;
  private final JsonMapper jsonMapper;

  public RecordScopeRequestAdvice(RecordScope scope, JdbcClient jdbcClient, JsonMapper jsonMapper) {
    this.scope = scope;
    this.jdbcClient = jdbcClient;
    this.jsonMapper = jsonMapper;
  }

  @Override
  public boolean supports(
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType) {
    return true;
  }

  @Override
  public Object afterBodyRead(
      Object body,
      HttpInputMessage inputMessage,
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType) {
    if (!(RequestContextHolder.getRequestAttributes()
            instanceof ServletRequestAttributes attributes)
        || !(attributes.getRequest().getAttribute(RecordScopeInterceptor.RULE)
            instanceof Rule rule)) {
      return body;
    }
    StaffPrincipal principal = RecordScope.current();
    if (scope.member(principal) == null || body instanceof byte[]) {
      return body;
    }
    JsonNode tree = body instanceof JsonNode node ? node : jsonMapper.valueToTree(body);
    requireHolderForReassign(principal, rule, attributes.getRequest(), tree);
    if (rule.references() != null) {
      requireReferences(principal, rule, attributes.getRequest(), tree);
    }
    return body;
  }

  private void requireReferences(
      StaffPrincipal principal, Rule rule, HttpServletRequest request, JsonNode tree) {
    Map<Target, Set<Long>> found = new EnumMap<>(Target.class);
    collect(tree, found);
    if (found.isEmpty()) {
      return;
    }
    removeLinked(rule, request, found);
    for (Map.Entry<Target, Set<Long>> entry : found.entrySet()) {
      Set<Long> ids = entry.getValue();
      Set<Long> outside =
          entry.getKey() == Target.PROPERTY
              ? scope.otherOfficeProperties(principal, ids)
              : Set.of();
      for (Long id : ids) {
        if (!outside.contains(id)) {
          scope.require(principal, entry.getKey(), id, rule.references());
        }
      }
    }
  }

  private static void collect(JsonNode node, Map<Target, Set<Long>> found) {
    if (node.isArray()) {
      node.forEach(item -> collect(item, found));
      return;
    }
    if (!node.isObject()) {
      return;
    }
    JsonNode typeNode = node.get("targetType");
    Target typed =
        typeNode != null && typeNode.isString()
            ? RecordScopeInterceptor.target(typeNode.asString())
            : null;
    node.properties()
        .forEach(
            field -> {
              Target target =
                  "targetId".equals(field.getKey()) ? typed : REFERENCE_KEYS.get(field.getKey());
              if (target == null) {
                collect(field.getValue(), found);
              } else {
                add(field.getValue(), found.computeIfAbsent(target, key -> new HashSet<>()));
              }
            });
  }

  private static void add(JsonNode value, Set<Long> ids) {
    if (value.isArray()) {
      value.forEach(item -> add(item, ids));
    } else if (value.isIntegralNumber() && value.canConvertToLong()) {
      ids.add(value.longValue());
    }
  }

  private void removeLinked(Rule rule, HttpServletRequest request, Map<Target, Set<Long>> found) {
    String sql =
        switch (rule.source()) {
          case TASK ->
              "SELECT 'CUSTOMER' AS target, related_customer_id AS id FROM task WHERE id = :id"
                  + " UNION ALL SELECT 'PROPERTY', related_property_id FROM task WHERE id = :id";
          case CONTRACT ->
              "SELECT 'CUSTOMER' AS target, customer_id AS id FROM contract_party WHERE contract_id"
                  + " = :id UNION ALL SELECT 'PROPERTY', property_id FROM contract WHERE id = :id";
          case null, default -> null;
        };
    Long id =
        sql == null
            ? null
            : RecordScopeInterceptor.number(
                RecordScopeInterceptor.variable(request, rule.source().variable()));
    if (id == null) {
      return;
    }
    jdbcClient
        .sql(sql)
        .param("id", id)
        .query(
            rs -> {
              Set<Long> ids = found.get(Target.valueOf(rs.getString("target")));
              if (ids != null) {
                ids.remove(rs.getLong("id"));
              }
            });
  }

  private void requireHolderForReassign(
      StaffPrincipal principal, Rule rule, HttpServletRequest request, JsonNode tree) {
    if (rule.level() != Level.EDIT || rule.source().target() == null) {
      return;
    }
    Target target = rule.source().target();
    String field = target == Target.TASK ? "assigneeMembershipId" : "managingMembershipId";
    JsonNode requested = tree.get(field);
    Long id =
        RecordScopeInterceptor.number(
            RecordScopeInterceptor.variable(request, rule.source().variable()));
    if (requested == null || id == null || scope.allows(principal, target, id, Level.MANAGE)) {
      return;
    }
    Long current =
        jdbcClient
            .sql(
                switch (target) {
                  case CUSTOMER -> "SELECT managing_membership_id FROM customer WHERE id = :id";
                  case PROPERTY -> "SELECT managing_membership_id FROM property WHERE id = :id";
                  default -> "SELECT assignee_membership_id FROM task WHERE id = :id";
                })
            .param("id", id)
            .query((rs, i) -> rs.getObject(1, Long.class))
            .list()
            .getFirst();
    Long next = requested.isIntegralNumber() ? Long.valueOf(requested.longValue()) : null;
    if (!Objects.equals(current, next)) {
      throw new BusinessException(ErrorCode.RECORD_SCOPE_RESTRICTED);
    }
  }
}
