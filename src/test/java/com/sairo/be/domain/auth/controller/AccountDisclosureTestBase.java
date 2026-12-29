package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;

import com.sairo.be.domain.auth.service.AuthBackgroundTasks;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.port.stub.StubSmsSender;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.support.AuthIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

abstract class AccountDisclosureTestBase extends AuthIntegrationTestBase {

  protected static final String REGISTERED = "agent@example.com";
  protected static final String UNKNOWN = "agent@example.org";
  protected static final String REGISTERED_PHONE = "010-1234-5678";
  protected static final String UNKNOWN_PHONE = "010-8765-4321";
  private static final int SENDERS = 2;

  @MockitoSpyBean protected StubMailSender mail;
  @MockitoSpyBean protected StubSmsSender sms;
  @Autowired protected RequestRateLimiter rateLimiter;
  @Autowired private AuthBackgroundTasks backgroundTasks;

  protected void awaitQueuedTasks() throws Exception {
    CyclicBarrier finished = new CyclicBarrier(SENDERS + 1);
    for (int i = 0; i < SENDERS; i++) {
      backgroundTasks.run(
          "drain",
          () -> {
            try {
              finished.await(30, TimeUnit.SECONDS);
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          });
    }
    finished.await(30, TimeUnit.SECONDS);
  }

  protected void assertSameWithoutWaitingForMail(
      String url, String registeredBody, String unknownBody, int expectedStatus, int sent)
      throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(blockedUntil(release)).when(mail).send(any());

    assertSameWhileSendingIsBlocked(release, url, registeredBody, unknownBody, expectedStatus);
    verify(mail, timeout(10_000).times(sent)).send(any());
  }

  protected void assertSameWhileSendingIsBlocked(
      CountDownLatch release,
      String url,
      String registeredBody,
      String unknownBody,
      int expectedStatus)
      throws Exception {
    ExecutorService requests = Executors.newSingleThreadExecutor();
    try {
      MockHttpServletResponse registered =
          requests.submit(() -> perform(url, registeredBody)).get(10, TimeUnit.SECONDS);
      MockHttpServletResponse unknown =
          requests.submit(() -> perform(url, unknownBody)).get(10, TimeUnit.SECONDS);
      assertThat(registered.getStatus()).isEqualTo(expectedStatus);
      assertThat(unknown.getStatus()).isEqualTo(expectedStatus);
      assertThat(comparable(unknown)).isEqualTo(comparable(registered));
    } finally {
      release.countDown();
      requests.shutdown();
      assertThat(requests.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  protected static Answer<Object> blockedUntil(CountDownLatch release) {
    return invocation -> {
      assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
      return invocation.callRealMethod();
    };
  }

  protected MockHttpServletResponse perform(String url, String body, Cookie... cookies)
      throws Exception {
    MvcResult result = mockMvc.perform(jsonPost(url, body, cookies)).andReturn();
    if (result.getRequest().isAsyncStarted()) {
      result = mockMvc.perform(asyncDispatch(result)).andReturn();
    }
    return result.getResponse();
  }

  protected static String comparable(MockHttpServletResponse response) throws Exception {
    return response
        .getContentAsString()
        .replaceFirst("\"traceId\":\"[^\"]*\"", "\"traceId\":\"\"")
        .replaceFirst("\"statusTicket\":\"[^\"]*\"", "\"statusTicket\":\"\"")
        .replace("example.org", "example.com");
  }

  protected static String emailBody(String email) {
    return "{\"email\":\"" + email + "\"}";
  }

  protected static String loginBody(String email) {
    return "{\"email\":\"" + email + "\",\"password\":\"Wrong-pass#12\"}";
  }

  protected static String phoneBody(String phone) {
    return "{\"phone\":\"" + phone + "\",\"purpose\":\"SIGNUP\"}";
  }

  protected static String verifyBody(String phone, String code) {
    return "{\"phone\":\"" + phone + "\",\"purpose\":\"SIGNUP\",\"code\":\"" + code + "\"}";
  }
}
