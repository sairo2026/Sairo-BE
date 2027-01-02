package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.import.activation-undo-enabled=false")
class ImportActivationUndoDisabledIntegrationTest extends ImportIntegrationTestBase {

  private String body(long property, boolean confirm, String fields) {
    return "{\"confirm\":"
        + confirm
        + ",\"items\":[{\"propertyId\":"
        + property
        + ",\"version\":"
        + propertyVersion(property)
        + fields
        + "}]}";
  }

  private String state() {
    return jdbcTemplate.queryForObject(
        "SELECT concat_ws(' ', p.registration_stage, p.version, p.address,"
            + " p.managing_membership_id, l.saved_values->'activation')"
            + " FROM property p JOIN import_record_link l ON l.target_entity_id = p.id",
        String.class);
  }

  @Test
  void 되돌리기가_꺼져_있으면_직원이_활성화는_하고_되돌리기는_아무것도_바꾸지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    long batch = readyPropertyBatch(agent, "P-1,직원매물,,,,,,");
    executeBatch(agent, batch);
    long property = jdbcTemplate.queryForObject("SELECT id FROM property", Long.class);
    String url = "/api/import-batches/" + batch + "/property-activation";
    mockMvc
        .perform(jsonPostAs(url, body(property, true, ",\"address\":\"가상로 1\""), agent))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("ACTIVATED"));
    String activated = state();
    assertThat(activated).startsWith("ACTIVE ").contains("\"version\"", "\"fields\"", "address");

    mockMvc
        .perform(authedGet(url, agent))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.activeCount").value(1))
        .andExpect(jsonPath("$.items[0].undoable").value(false));
    for (boolean confirm : new boolean[] {false, true}) {
      assertError(
          mockMvc.perform(jsonPostAs(url + "/undo", body(property, confirm, ""), agent)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }

    assertThat(state()).isEqualTo(activated);
  }

  @Test
  void 활성_등록_작업이_꺼져_있으면_모르는_주소처럼_404를_답하고_아무것도_만들지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyPropertyBatch(cookie, "P-1,합성초안,,,,,,");
    executeBatch(cookie, batch);
    String body = "{\"scope\":{\"type\":\"IMPORT_BATCH\",\"batchId\":" + batch + "}}";
    for (String base : new String[] {"/api/property-activations", "/api/no-such-path"}) {
      for (String path : new String[] {"", "/1", "/1/files", "/1/items"}) {
        assertError(mockMvc.perform(authedGet(base + path, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
      }
      for (String path : new String[] {"", "/preview", "/1/cancel", "/1/undo"}) {
        assertError(
            mockMvc.perform(jsonPostAs(base + path, body, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
      }
    }
    assertThat(count("property_activation")).isZero();
    assertThat(count("bulk_job")).isZero();
  }
}
