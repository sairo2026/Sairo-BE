package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.port.MailDeliveryException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;

class MailNetworkFailureTest {

  private static SdkClientException wrapping(Throwable cause) {
    return SdkClientException.builder().message("요청 실패").cause(cause).build();
  }

  @Test
  void 요청이_가기_전에_끝난_연결_실패는_보내지_않았음으로_분류한다() {
    for (Throwable cause :
        new Throwable[] {
          new UnknownHostException("host"),
          new ConnectException("refused"),
          new NoRouteToHostException("route"),
          new SSLHandshakeException("handshake")
        }) {
      assertThat(MailNetworkFailure.requestNotSent(wrapping(new IOException("io", cause))))
          .as(cause.getClass().getSimpleName())
          .isTrue();
    }
  }

  @Test
  void 연결_시간_초과_예외는_보내지_않았음으로_분류한다() {
    class ConnectTimeoutException extends IOException {}
    assertThat(MailNetworkFailure.requestNotSent(wrapping(new ConnectTimeoutException()))).isTrue();
  }

  @Test
  void 자격증명이나_서명_단계에서_난_오류는_보내지_않았음으로_분류한다() {
    SdkClientException failure = SdkClientException.builder().message("자격증명 없음").build();
    failure.setStackTrace(
        new StackTraceElement[] {
          new StackTraceElement(
              "software.amazon.awssdk.auth.credentials.AwsCredentialsProviderChain",
              "resolveCredentials",
              "AwsCredentialsProviderChain.java",
              1)
        });

    assertThat(MailNetworkFailure.requestNotSent(failure)).isTrue();
  }

  @Test
  void 요청이_간_뒤의_읽기_시간_초과와_연결_끊김은_확인_불가로_남긴다() {
    for (Throwable failure :
        new Throwable[] {
          wrapping(new SocketTimeoutException("Read timed out")),
          wrapping(new SocketException("Connection reset")),
          wrapping(new IOException("The server failed to respond with a valid HTTP response")),
          ApiCallTimeoutException.builder().message("전체 시간 초과").build(),
          ApiCallAttemptTimeoutException.builder().message("시도 시간 초과").build(),
          SdkClientException.builder().message("원인 없음").build()
        }) {
      assertThat(MailNetworkFailure.requestNotSent(failure))
          .as(failure.getClass().getSimpleName())
          .isFalse();
    }
  }

  @Test
  void 메일_발송_예외는_보냈는지_불명확한_경우만_확인_불가가_된다() {
    SdkClientException notSent = wrapping(new UnknownHostException("host"));
    SdkClientException unknown = wrapping(new SocketTimeoutException("Read timed out"));

    MailDeliveryException a = SesMailSender.classify(notSent);
    MailDeliveryException b = SesMailSender.classify(unknown);

    assertThat(a.isPermanent()).isFalse();
    assertThat(a.requestNotSent()).isTrue();
    assertThat(a.outcomeUnknown()).isFalse();
    assertThat(b.requestNotSent()).isFalse();
    assertThat(b.outcomeUnknown()).isTrue();
    assertThat(a.getCause()).isNull();
  }

  @Test
  void 연결_풀_대기_시간_초과는_보내지_않았음으로_분류한다() {
    class ConnectTimeoutException extends IOException {}
    class ConnectionPoolTimeoutException extends ConnectTimeoutException {}

    assertThat(MailNetworkFailure.requestNotSent(wrapping(new ConnectionPoolTimeoutException())))
        .isTrue();
  }
}
