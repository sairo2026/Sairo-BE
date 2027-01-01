package com.sairo.be.global.security.scope;

import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.security.scope.RecordScopeRules.Rule;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.context.annotation.Profile;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractJacksonHttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Component
public class RecordScopeResponseAdvice implements ResponseBodyAdvice<Object> {

  private static final List<String> CUSTOMER_CONTACTS = List.of("phone", "secondaryPhone");
  private static final List<String> PROPERTY_ADDRESSES =
      List.of("propertyAddressDetail", "address", "addressDetail", "buildingName");

  private static final List<String> CONTRACT_SUMMARIES =
      List.of("contracts", "upcomingContracts", "pastContracts");

  private record Link(ObjectNode node, long id, String name) {}

  private final RecordScope scope;
  private final JdbcClient jdbcClient;
  private final JsonMapper jsonMapper;

  public RecordScopeResponseAdvice(
      RecordScope scope, JdbcClient jdbcClient, JsonMapper jsonMapper) {
    this.scope = scope;
    this.jdbcClient = jdbcClient;
    this.jsonMapper = jsonMapper;
  }

  @Override
  public boolean supports(
      MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
    return AbstractJacksonHttpMessageConverter.class.isAssignableFrom(converterType);
  }

  @Override
  public Object beforeBodyWrite(
      Object body,
      MethodParameter returnType,
      MediaType contentType,
      Class<? extends HttpMessageConverter<?>> converterType,
      ServerHttpRequest request,
      ServerHttpResponse response) {
    if (body == null
        || !(request instanceof ServletServerHttpRequest servlet)
        || !(servlet.getServletRequest().getAttribute(RecordScopeInterceptor.RULE)
            instanceof Rule)) {
      return body;
    }
    StaffPrincipal principal = RecordScope.current();
    if (scope.member(principal) == null) {
      return body;
    }
    JsonNode tree = jsonMapper.valueToTree(body);
    List<Link> customers = new ArrayList<>();
    List<Link> properties = new ArrayList<>();
    List<Link> visits = new ArrayList<>();
    List<Link> sources = new ArrayList<>();
    List<Link> parties = new ArrayList<>();
    dropContracts(principal, tree);
    collect(tree, customers, properties, visits, sources);
    collectParties(tree, parties);
    resolveVisitCustomers(visits, customers);
    hideSources(principal, sources);
    Set<Long> visibleCustomers =
        scope.visible(
            principal,
            Target.CUSTOMER,
            Stream.concat(customers.stream(), parties.stream()).map(Link::id).distinct().toList());
    parties.stream()
        .filter(link -> !visibleCustomers.contains(link.id()))
        .forEach(link -> link.node().putNull(link.name()).put("phoneHidden", true));
    Set<Long> visibleProperties =
        scope.readableProperties(principal, properties.stream().map(Link::id).distinct().toList());
    customers.stream()
        .filter(link -> !visibleCustomers.contains(link.id()))
        .forEach(link -> hide(link, RecordScopeSql.HIDDEN_CUSTOMER, CUSTOMER_CONTACTS));
    properties.stream()
        .filter(link -> !visibleProperties.contains(link.id()))
        .forEach(link -> hide(link, RecordScopeSql.HIDDEN_PROPERTY, PROPERTY_ADDRESSES));
    return tree;
  }

  private Set<Long> visible(StaffPrincipal principal, Target target, List<Link> links) {
    return scope.visible(principal, target, links.stream().map(Link::id).distinct().toList());
  }

  private static void hide(Link link, String label, List<String> blanks) {
    link.node().put(link.name(), label);
    blanks.stream().filter(link.node()::has).forEach(link.node()::putNull);
  }

  private static void collect(
      JsonNode node,
      List<Link> customers,
      List<Link> properties,
      List<Link> visits,
      List<Link> sources) {
    if (node instanceof ObjectNode object && !object.has("partyId")) {
      if (!link(object, "customerId", "customerName", customers)) {
        if (!link(object, "customerId", "name", customers) && !object.has("customerId")) {
          link(object, "coordinationId", "customerName", visits);
        }
      }
      link(object, "sourceId", "sourceType", sources);
      link(object, "relatedCustomerId", "relatedCustomerName", customers);
      link(object, "relatedPropertyId", "relatedPropertyName", properties);
      boolean named = link(object, "propertyId", "propertyName", properties);
      boolean addressed = link(object, "propertyId", "propertyAddress", properties);
      if (!named && !addressed && !object.has("customerId")) {
        link(object, "propertyId", "name", properties);
      }
    }
    node.forEach(child -> collect(child, customers, properties, visits, sources));
  }

  private static boolean link(ObjectNode node, String idKey, String nameKey, List<Link> links) {
    JsonNode id = node.get(idKey);
    JsonNode name = node.get(nameKey);
    if (id == null || !id.isIntegralNumber() || name == null || name.isNull()) {
      return false;
    }
    links.add(new Link(node, id.longValue(), nameKey));
    return true;
  }

  private void dropContracts(StaffPrincipal principal, JsonNode tree) {
    List<JsonNode> summaries = new ArrayList<>();
    CONTRACT_SUMMARIES.stream()
        .map(tree::get)
        .filter(node -> node != null && node.isArray())
        .forEach(array -> array.forEach(summaries::add));
    List<Long> ids =
        summaries.stream()
            .map(item -> item.get("contractId"))
            .filter(id -> id != null && id.isIntegralNumber())
            .map(JsonNode::longValue)
            .toList();
    Set<Long> visible = scope.visible(principal, Target.CONTRACT, ids);
    CONTRACT_SUMMARIES.stream()
        .map(tree::get)
        .filter(ArrayNode.class::isInstance)
        .map(ArrayNode.class::cast)
        .forEach(
            array -> {
              for (int i = array.size() - 1; i >= 0; i--) {
                JsonNode id = array.get(i).get("contractId");
                if (id != null && id.isIntegralNumber() && !visible.contains(id.longValue())) {
                  array.remove(i);
                }
              }
            });
  }

  private static void collectParties(JsonNode node, List<Link> parties) {
    if (node instanceof ObjectNode object && object.has("partyId")) {
      link(object, "customerId", "phone", parties);
    }
    node.forEach(child -> collectParties(child, parties));
  }

  private void hideSources(StaffPrincipal principal, List<Link> sources) {
    List<Link> contracts =
        sources.stream()
            .filter(link -> link.node().get(link.name()).asString().startsWith("CONTRACT_"))
            .toList();
    List<Link> items =
        sources.stream()
            .filter(link -> "VISIT".equals(link.node().get(link.name()).asString()))
            .toList();
    Set<Long> visibleContracts = visible(principal, Target.CONTRACT, contracts);
    contracts.stream()
        .filter(link -> !visibleContracts.contains(link.id()))
        .forEach(link -> link.node().putNull("sourceId"));
    if (items.isEmpty()) {
      return;
    }
    Map<Long, Long> visitByItem = new HashMap<>();
    jdbcClient
        .sql("SELECT id, coordination_id FROM visit_schedule_item WHERE id IN (:ids)")
        .param("ids", items.stream().map(Link::id).distinct().toList())
        .query(
            rs -> {
              visitByItem.put(rs.getLong("id"), rs.getLong("coordination_id"));
            });
    Set<Long> visibleVisits = scope.visible(principal, Target.VISIT, visitByItem.values());
    items.stream()
        .filter(link -> !visibleVisits.contains(visitByItem.get(link.id())))
        .forEach(
            link -> {
              link.node().putNull("sourceId");
              if (link.node().has("parentId")) {
                link.node().putNull("parentId");
              }
            });
  }

  private void resolveVisitCustomers(List<Link> visits, List<Link> customers) {
    if (visits.isEmpty()) {
      return;
    }
    Map<Long, Long> byVisit = new HashMap<>();
    jdbcClient
        .sql(
            "SELECT id, customer_id FROM visit_coordination WHERE id IN (:ids) AND customer_id IS"
                + " NOT NULL")
        .param("ids", visits.stream().map(Link::id).distinct().toList())
        .query(
            rs -> {
              byVisit.put(rs.getLong("id"), rs.getLong("customer_id"));
            });
    visits.stream()
        .filter(link -> byVisit.containsKey(link.id()))
        .forEach(link -> customers.add(new Link(link.node(), byVisit.get(link.id()), link.name())));
  }
}
