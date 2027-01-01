package com.sairo.be.domain.task.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

@IntegrationTest
class WorkFeatureIntegrationTest extends CustomerIntegrationTestBase {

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
