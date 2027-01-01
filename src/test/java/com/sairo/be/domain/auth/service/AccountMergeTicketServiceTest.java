package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.service.AccountMergeTicketService.MergeTicket;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SecurityProperties;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TokenGenerator;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpSession;

class AccountMergeTicketServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-30T00:00:00Z");

  private final Clock clock = mock(Clock.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final SecurityProperties properties = mock(SecurityProperties.class);
  private final MockHttpSession session = new MockHttpSession(null, "session-abc");
  private AccountMergeTicketService service;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    ValueOperations<String, String> values = mock(ValueOperations.class);
    when(clock.instant()).thenReturn(NOW);
    when(properties.ticketSecret()).thenReturn("test-ticket-secret");
    when(redis.hasKey(anyString())).thenReturn(false);
    when(redis.opsForValue()).thenReturn(values);
    when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true, false);
    service =
        new AccountMergeTicketService(
            new SignedTicketService(properties, redis, new TokenGenerator(), clock),
            new TextCipher("test-cipher-secret"));
  }

  private String issue() {
    return service.issue(session, 5L, "8102010", 77003L).token();
  }

  private void assertRejected(Runnable work, ErrorCode expected) {
    assertThatThrownBy(work::run)
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(expected));
  }

  @Test
  void 확인한_카카오와_닫을_계정을_그대로_돌려주고_한_번만_쓴다() {
    MergeTicket ticket = service.verify(issue(), session, 5L);

    assertThat(ticket.providerKey()).isEqualTo("8102010");
    assertThat(ticket.closingUserId()).isEqualTo(77003L);
    service.consume(ticket);
    assertRejected(() -> service.consume(ticket), ErrorCode.TOKEN_INVALID);
  }

  @Test
  void 십_분이_지나면_만료로_거절한다() {
    String token = issue();
    when(clock.instant()).thenReturn(NOW.plusSeconds(599));
    assertThat(service.verify(token, session, 5L).closingUserId()).isEqualTo(77003L);

    when(clock.instant()).thenReturn(NOW.plusSeconds(600));
    assertRejected(() -> service.verify(token, session, 5L), ErrorCode.TOKEN_EXPIRED);
  }

  @Test
  void 다른_사용자나_다른_세션이면_거절한다() {
    String token = issue();

    assertRejected(() -> service.verify(token, session, 6L), ErrorCode.TOKEN_INVALID);
    assertRejected(
        () -> service.verify(token, new MockHttpSession(null, "another"), 5L),
        ErrorCode.TOKEN_INVALID);
    assertRejected(() -> service.verify(token + "x", session, 5L), ErrorCode.TOKEN_INVALID);
  }

  @Test
  void 토큰을_풀어도_카카오_번호와_닫을_계정과_세션은_보이지_않는다() {
    StringBuilder readable = new StringBuilder();
    for (String part : issue().split("~")[0].split("\\.")) {
      readable
          .append(new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8))
          .append(' ');
    }

    assertThat(readable.toString())
        .doesNotContain("8102010")
        .doesNotContain("77003")
        .doesNotContain("session-abc");
  }

  @Test
  void 이름은_첫_글자와_끝_글자만_남긴다() {
    assertThat(UnusedAccountMergeService.maskName("홍길동")).isEqualTo("홍*동");
    assertThat(UnusedAccountMergeService.maskName("남궁민수")).isEqualTo("남**수");
    assertThat(UnusedAccountMergeService.maskName("홍길")).isEqualTo("홍*");
    assertThat(UnusedAccountMergeService.maskName("홍")).isEqualTo("*");
    assertThat(UnusedAccountMergeService.maskName(null)).isEqualTo("*");
  }
}
