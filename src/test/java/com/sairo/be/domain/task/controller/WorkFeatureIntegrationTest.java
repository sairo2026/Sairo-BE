package com.sairo.be.domain.task.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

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

  @Autowired
  @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping mappings;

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
    var features =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    authedGet("/api/work/features", cookieOf(newStaff(OfficeMembershipRole.OWNER))))
                .andExpect(status().isOk())
                .andReturn());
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
              "propertyBuildingName",
              "taskDetail",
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
              "matchExclusion",
              "deletionEffects",
              "changeHistory",
              "workDelegation",
              "taskCreateRetry");
      assertThat(features.get("myRecordScope").asString()).isEqualTo("ALL");
    }
  }
}
