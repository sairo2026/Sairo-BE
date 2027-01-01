package com.sairo.be.domain.task.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class WorkFeatureIntegrationTest extends CustomerIntegrationTestBase {

  private static final Map<String, List<String>> ROUTES =
      Map.ofEntries(
          Map.entry("quickRecords", List.of("GET /api/quick-records")),
          Map.entry("unclassifiedProperty", List.of("POST /api/quick-records/properties")),
          Map.entry("calendarRange", List.of("GET /api/calendar/days", "GET /api/calendar/items")),
          Map.entry("customerTimeline", List.of("GET /api/customers/{customerId}/timeline")),
          Map.entry("homeOverview", List.of("GET /api/home/overview", "POST /api/home/recent")),
          Map.entry(
              "viewPreferences",
              List.of(
                  "GET /api/view-preferences",
                  "GET /api/view-preferences/{key}",
                  "PUT /api/view-preferences/{key}",
                  "DELETE /api/view-preferences/{key}")),
          Map.entry("listFilters", List.of("POST /api/customers/filter", "POST /api/tasks/slice")),
          Map.entry("taskDetail", List.of("GET /api/tasks/{taskId}")),
          Map.entry(
              "recommendationReasons",
              List.of(
                  "GET /api/demand-conditions/{conditionId}/matching-properties",
                  "GET /api/properties/{propertyId}/matching-customers")),
          Map.entry("propertyFieldSearch", List.of("POST /api/field-search")),
          Map.entry("coverPhoto", List.of("PUT /api/properties/{propertyId}/cover-photo")),
          Map.entry(
              "propertyBuildingName",
              List.of("POST /api/property-buildings/slice", "POST /api/property-buildings/units")),
          Map.entry(
              "handoverPreview",
              List.of(
                  "GET /api/work/handover/preview",
                  "GET /api/work/handover/items",
                  "POST /api/work/handover/transfer",
                  "GET /api/work/history")),
          Map.entry("workDelegation", List.of("GET /api/work/handover/delegations")),
          Map.entry(
              "openTasks",
              List.of(
                  "GET /api/tasks/open",
                  "POST /api/tasks/open",
                  "POST /api/tasks/{taskId}/take",
                  "POST /api/tasks/{taskId}/put-back")),
          Map.entry(
              "inquiryStatus",
              List.of(
                  "GET /api/customers/{customerId}/inquiries",
                  "GET /api/customers/{customerId}/contact-hours")),
          Map.entry("recordScope", List.of("GET /api/offices/current/record-scope")),
          Map.entry("changeHistory", List.of("GET /api/work/changes")),
          Map.entry(
              "matchExclusion",
              List.of("GET /api/demand-conditions/{conditionId}/excluded-properties")),
          Map.entry(
              "deletionEffects",
              List.of(
                  "GET /api/deletion-effects/properties/{propertyId}",
                  "GET /api/deletion-effects/customers/{customerId}")));

  private interface Shown {
    boolean in(Cookie cookie, long member, long customer) throws Exception;
  }

  private final Map<String, Shown> responses =
      Map.of(
          "contactDetails",
              (cookie, member, customer) ->
                  created(
                              "/api/customers/" + customer + "/consultations",
                              "{\"occurredAt\":\"2026-02-01T10:00:00+09:00\","
                                  + "\"consultationType\":\"FOLLOWUP\","
                                  + "\"content\":\"기능 확인\",\"contactMethod\":\"SMS\"}",
                              cookie)
                          .has("contactMethod")
                      && task(member, ",\"taskKind\":\"RECONTACT\"", cookie).has("taskKind"),
          "contactDates",
              (cookie, member, customer) -> {
                JsonNode found = read("/api/customers/" + customer, cookie);
                return found.has("lastContactAt") && found.has("nextContactOn");
              },
          "homeRecontact",
              (cookie, member, customer) -> read("/api/home/overview", cookie).has("recontact"),
          "siteVisitTask",
              (cookie, member, customer) ->
                  mockMvc
                          .perform(
                              jsonPostAs(
                                  "/api/tasks",
                                  taskBody(member, ",\"taskKind\":\"SITE_VISIT\""),
                                  cookie))
                          .andReturn()
                          .getResponse()
                          .getStatus()
                      == 201,
          "taskImportance",
              (cookie, member, customer) -> task(member, "", cookie).has("importance"),
          "assignedEditOnly",
              (cookie, member, customer) -> {
                var owner = newStaff(OfficeMembershipRole.OWNER);
                long record =
                    insertCustomer(owner.office().getId(), owner.membership().getId(), "담당 고객");
                var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
                int answer =
                    mockMvc
                        .perform(
                            jsonPatchAs(
                                "/api/customers/" + record,
                                "{\"memo\":\"기능 확인\"}",
                                cookieOf(agent),
                                customerVersion(record)))
                        .andReturn()
                        .getResponse()
                        .getStatus();
                assertThat(answer).isIn(200, 403);
                return answer == 403;
              },
          "taskCreateRetry",
              (cookie, member, customer) -> {
                String key = UUID.randomUUID().toString();
                List<Long> made = new ArrayList<>();
                for (int attempt = 0; attempt < 2; attempt++) {
                  made.add(
                      AuthFlowSupport.json(
                              mockMvc
                                  .perform(
                                      jsonPostAs("/api/tasks", taskBody(member, ""), cookie)
                                          .header("Idempotency-Key", key))
                                  .andExpect(status().isCreated())
                                  .andReturn())
                          .get("taskId")
                          .longValue());
                }
                return made.getFirst().equals(made.getLast());
              });

  private static String taskBody(long member, String more) {
    return "{\"title\":\"기능 확인\",\"dueDate\":\"2027-02-01\",\"assigneeMembershipId\":"
        + member
        + more
        + "}";
  }

  private JsonNode task(long member, String more, Cookie cookie) throws Exception {
    return created("/api/tasks", taskBody(member, more), cookie);
  }

  private JsonNode created(String url, String body, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(jsonPostAs(url, body, cookie)).andExpect(status().isCreated()).andReturn());
  }

  private JsonNode read(String url, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn());
  }

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping mappings;

  @Test
  void 켜진_기능은_경로가_있고_꺼진_기능은_경로가_없다() throws Exception {
    Set<String> routes =
        mappings.getHandlerMethods().keySet().stream()
            .flatMap(
                info ->
                    info.getMethodsCondition().getMethods().stream()
                        .flatMap(
                            method ->
                                info.getPatternValues().stream()
                                    .map(path -> method.name() + " " + path)))
            .collect(Collectors.toSet());
    var features = read("/api/work/features", cookieOf(newStaff(OfficeMembershipRole.OWNER)));
    ROUTES.forEach(
        (feature, paths) -> {
          if (features.get(feature).booleanValue()) {
            assertThat(routes).as(feature).containsAll(paths);
          } else {
            assertThat(routes).as(feature).doesNotContainAnyElementsOf(paths);
          }
        });
  }

  @Test
  void 경로가_없는_기능은_응답에_나오는지로_확인하고_두_목록이_모든_기능을_덮는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long customer = insertCustomer(owner.office().getId(), member, "기능 고객");
    JsonNode features = read("/api/work/features", cookie);
    Set<String> all =
        features.properties().stream()
            .filter(field -> field.getValue().isBoolean())
            .map(Map.Entry::getKey)
            .collect(Collectors.toSet());
    assertThat(responses.keySet()).doesNotContainAnyElementsOf(ROUTES.keySet());
    assertThat(Stream.concat(ROUTES.keySet().stream(), responses.keySet().stream()))
        .containsExactlyInAnyOrderElementsOf(all);
    for (var feature : responses.entrySet()) {
      assertThat(feature.getValue().in(cookie, member, customer))
          .as(feature.getKey())
          .isEqualTo(features.get(feature.getKey()).booleanValue());
    }
  }

  @Test
  void 이_서버에_있는_기능만_켜진_것으로_알리고_나머지는_꺼진_것으로_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    for (var role : OfficeMembershipRole.values()) {
      var staff = role == OfficeMembershipRole.OWNER ? owner : staffIn(owner.office(), role);
      var features =
          AuthFlowSupport.json(
              mockMvc
                  .perform(authedGet("/api/work/features", cookieOf(staff)))
                  .andExpect(status().isOk())
                  .andReturn());
      Set<String> open = new TreeSet<>();
      Set<String> closed = new TreeSet<>();
      features
          .properties()
          .forEach(
              field -> {
                if (field.getValue().isBoolean()) {
                  (field.getValue().booleanValue() ? open : closed).add(field.getKey());
                }
              });
      assertThat(open)
          .containsExactlyInAnyOrder(
              "calendarRange",
              "customerTimeline",
              "homeOverview",
              "viewPreferences",
              "listFilters",
              "recommendationReasons",
              "propertyFieldSearch",
              "coverPhoto",
              "matchExclusion",
              "propertyBuildingName",
              "taskDetail",
              "deletionEffects",
              "contactDetails",
              "contactDates",
              "homeRecontact",
              "siteVisitTask",
              "taskImportance");
      assertThat(closed)
          .containsExactlyInAnyOrder(
              "quickRecords",
              "handoverPreview",
              "openTasks",
              "inquiryStatus",
              "recordScope",
              "unclassifiedProperty",
              "changeHistory",
              "workDelegation",
              "taskCreateRetry",
              "assignedEditOnly");
      assertThat(features.get("myRecordScope").asString()).isEqualTo("ALL");
    }
  }
}
