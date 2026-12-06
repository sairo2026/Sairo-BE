package com.sairo.be.global.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.support.SecurityEventLogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

class SecurityEventHandlerLogTest {

  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    mockMvc =
        MockMvcBuilders.standaloneSetup(new Probe())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
  }

  @Test
  void 본인_승인_차단은_라우트_템플릿만_담아_한_줄로_남긴다() throws Exception {
    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      mockMvc.perform(get("/approvals/987654/approve")).andExpect(status().isForbidden());

      assertThat(capture.lines())
          .containsExactly(
              "SECURITY_EVENT type=SELF_APPROVAL_DENIED outcome=DENIED"
                  + " route=/approvals/{id}/approve");
    }
  }

  @Test
  void 다른_업무_예외는_보안_이벤트로_남기지_않는다() throws Exception {
    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      mockMvc.perform(get("/approvals/1/missing")).andExpect(status().isNotFound());

      assertThat(capture.lines()).isEmpty();
    }
  }

  @RestController
  static class Probe {

    @GetMapping("/approvals/{id}/approve")
    void approve(@PathVariable String id) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }

    @GetMapping("/approvals/{id}/missing")
    void missing(@PathVariable String id) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }
}
