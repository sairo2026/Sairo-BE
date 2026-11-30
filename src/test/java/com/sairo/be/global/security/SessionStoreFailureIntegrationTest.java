package com.sairo.be.global.security;

import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.SessionTestSupport;
import io.lettuce.core.RedisCommandTimeoutException;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.MediaType;
import org.springframework.session.data.redis.RedisIndexedSessionRepository;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/** 세션 저장소(Redis) 명령이 실패하면 HTML 기본 오류 페이지 대신 공통 오류 형식의 503으로 막고 다시 시도하도록 안내한다. */
@IntegrationTest
class SessionStoreFailureIntegrationTest {

  private static final StaffPrincipal PRINCIPAL =
      new StaffPrincipal(9101L, 9201L, 9001L, "박직원", StaffRole.AGENT);

  @Autowired private MockMvc mockMvc;
  @MockitoSpyBean private RedisIndexedSessionRepository sessionRepository;

  private SessionTestSupport sessions;

  @BeforeEach
  void setUp() {
    sessions = new SessionTestSupport(sessionRepository);
  }

  @Test
  void 세션_조회가_시간_초과되면_인증이_필요한_요청을_503_JSON으로_막는다() throws Exception {
    String sessionId = sessions.createMemberSession(PRINCIPAL, Instant.now(), Instant.now());
    doThrow(
            new QueryTimeoutException(
                "Redis command timed out", new RedisCommandTimeoutException("Command timed out")))
        .when(sessionRepository)
        .findById(sessionId);

    mockMvc
        .perform(get("/api/probe/authenticated").cookie(sessions.cookie(sessionId)))
        .andExpect(status().isServiceUnavailable())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
        .andExpect(header().string("Retry-After", "5"))
        .andExpect(jsonPath("$.code").value("SESSION_STORE_UNAVAILABLE"))
        .andExpect(jsonPath("$.message").isNotEmpty())
        .andExpect(jsonPath("$.traceId").isNotEmpty())
        .andExpect(jsonPath("$.retryAfterSeconds").value(5));
  }

  @Test
  void 세션_저장소_연결이_끊겨도_공개_요청까지_HTML_오류_대신_503_JSON으로_답한다() throws Exception {
    String sessionId = sessions.createMemberSession(PRINCIPAL, Instant.now(), Instant.now());
    doThrow(new RedisConnectionFailureException("Unable to connect to Redis"))
        .when(sessionRepository)
        .findById(sessionId);

    mockMvc
        .perform(get("/api/probe/public").cookie(sessions.cookie(sessionId)))
        .andExpect(status().isServiceUnavailable())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
        .andExpect(jsonPath("$.code").value("SESSION_STORE_UNAVAILABLE"));
  }

  @Test
  void 세션_쿠키가_없는_공개_요청은_세션_저장소를_거치지_않아_그대로_처리된다() throws Exception {
    mockMvc
        .perform(get("/api/probe/public"))
        .andExpect(status().isOk())
        .andExpect(content().string("public"));
  }

  @Test
  void 세션_저장소가_정상이면_기존처럼_인증_요청을_처리한다() throws Exception {
    String sessionId = sessions.createMemberSession(PRINCIPAL, Instant.now(), Instant.now());

    mockMvc
        .perform(get("/api/probe/authenticated").cookie(sessions.cookie(sessionId)))
        .andExpect(status().isOk())
        .andExpect(content().string("9101"));
  }
}
