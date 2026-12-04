package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitReviewTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.visit.review.enabled=false")
class VisitReviewDisabledIntegrationTest extends VisitReviewTestBase {

  @Test
  void 평가를_중지해도_방문_비교와_확정은_가능하다() throws Exception {
    SelectionFixture fixture = selectionFixture();

    compare(fixture.token())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].applicantTrust").value(nullValue()));
    selectNow(fixture.token(), fixture.requestId()).andExpect(status().isOk());

    assertThat(
            count(
                "SELECT count(*) FROM visit_request_selection WHERE request_id = ?",
                fixture.requestId()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM visit_selection_trust_snapshot WHERE compared_request_id = ?",
                fixture.requestId()))
        .isZero();

    long item = scheduledItem(fixture.coordinationId());
    recordResult(fixture, item, completedBody(30)).andExpect(status().isOk());
    reviewList(fixture.token()).andExpect(status().isNotFound());
    putReview(fixture.token(), item, reviewBody("YES", "YES", "YES"), null)
        .andExpect(status().isNotFound());
    assertThat(count("SELECT count(*) FROM visit_review WHERE schedule_item_id = ?", item))
        .isZero();

    mockMvc
        .perform(get("/api/visit-trust/me").cookie(fixture.cookie()))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(get("/api/visit-reviews/received").cookie(fixture.cookie()))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            get("/api/visit-reviews/received").param("scope", "OFFICE").cookie(fixture.cookie()))
        .andExpect(status().isForbidden());
  }
}
