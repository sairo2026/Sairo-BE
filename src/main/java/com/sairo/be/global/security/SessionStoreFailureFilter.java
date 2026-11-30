package com.sairo.be.global.security;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.ErrorResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 세션 저장소(Redis) 조회·저장이 실패하면 로그인 상태를 확인할 수 없으므로 요청을 처리하지 않고 공통 오류 형식의 503과 재시도 안내로 막는다. 세션 필터 바깥에 두어
 * 세션 조회(요청 처리 전)와 세션 저장(요청 처리 뒤) 실패를 모두 받는다. 인증 실패(401)로 답하면 화면이 로그인 만료로 보고 로그아웃 처리하므로 쓰지 않는다.
 */
@Slf4j
public class SessionStoreFailureFilter extends OncePerRequestFilter {

  static final long RETRY_AFTER_SECONDS = 5;

  private final ErrorResponseWriter errorResponseWriter;

  public SessionStoreFailureFilter(ErrorResponseWriter errorResponseWriter) {
    this.errorResponseWriter = errorResponseWriter;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    try {
      filterChain.doFilter(request, response);
    } catch (RuntimeException e) {
      if (!isSessionStoreFailure(e)) {
        throw e;
      }
      log.warn(
          "세션 저장소 접근 실패로 요청을 503으로 막음 method={} error={}",
          request.getMethod(),
          e.getClass().getSimpleName());
      if (response.isCommitted()) {
        return;
      }
      response.resetBuffer();
      errorResponseWriter.write(
          response,
          BusinessException.withDetails(
              ErrorCode.SESSION_STORE_UNAVAILABLE,
              Map.of("retryAfterSeconds", RETRY_AFTER_SECONDS)));
    }
  }

  /**
   * Redis 연결 실패, 명령 시간 초과, Redis 명령 오류다. 컨트롤러 안의 예외는 공통 예외 처리기가 먼저 받으므로 여기에는 필터 단계 예외만 온다. Redis 명령
   * 시간 초과는 Spring의 질의 시간 초과 예외로 바뀌어 오지만 원인에 Redis 클라이언트 예외가 남으므로 그 원인으로 가린다. 같은 예외를 쓰는 DB 질의 시간 초과는
   * 세션 저장소 실패가 아니다.
   */
  static boolean isSessionStoreFailure(Throwable error) {
    for (Throwable current = error; current != null; current = current.getCause()) {
      if (current instanceof RedisConnectionFailureException
          || current instanceof RedisSystemException
          || current.getClass().getName().startsWith("io.lettuce.core.")) {
        return true;
      }
    }
    return false;
  }
}
