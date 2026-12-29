package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitRequestIntegrationTestBase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

@IntegrationTest
class StaffCoordinationDisabledIntegrationTest extends VisitRequestIntegrationTestBase {

  @Test
  void 스위치가_꺼져_있으면_쓰기는_막히고_조회는_빈_상태다() throws Exception {
    RequestFixture f = requestFixture();
    String base = "/api/visit-coordinations/" + f.coordinationId();
    String skip = "/candidate-properties/" + f.candidateId() + "/skip";

    for (String path :
        List.of("/customer-availability", "/phone-confirmations", skip, "/companions")) {
      assertError(
          mockMvc.perform(jsonPostAs(base + path, "{}", f.cookie()).header("If-Match", "1")),
          ErrorCode.FEATURE_NOT_OPEN);
    }
    mockMvc
        .perform(MockMvcRequestBuilders.get(base + "/staff-coordination").cookie(f.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.customerAvailability").isEmpty())
        .andExpect(jsonPath("$.phoneConfirmations.length()").value(0));
  }
}
