package com.sairo.be.global.config;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.ErrorResponseWriter;
import com.sairo.be.global.security.AbsoluteSessionTimeoutFilter;
import com.sairo.be.global.security.CsrfCookieFilter;
import com.sairo.be.global.security.ExternalWebhookAuthenticationFilter;
import com.sairo.be.global.security.GuestLinkAuthenticationFilter;
import com.sairo.be.global.support.SecurityEventLog;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.HstsHeaderWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Profile("!migrate")
@Configuration
public class SecurityConfig {

  static final long HSTS_MAX_AGE_SECONDS = 63_072_000L;

  // TLS는 Cloudflare와 nginx에서 끝나 애플리케이션은 평문 요청으로 보므로, 보안 연결 여부와 무관하게 항상 내려준다.
  static HstsHeaderWriter hstsHeaderWriter() {
    HstsHeaderWriter writer = new HstsHeaderWriter();
    writer.setRequestMatcher(AnyRequestMatcher.INSTANCE);
    writer.setMaxAgeInSeconds(HSTS_MAX_AGE_SECONDS);
    writer.setIncludeSubDomains(true);
    writer.setPreload(false);
    return writer;
  }

  // 화면이 document.cookie로 값을 읽어 헤더에 다시 보내는 이중 제출 방식이라 HttpOnly는 붙이지 않는다. 그 밖의 속성은 세션 쿠키와 같게 Secure,
  // SameSite=Lax로 둔다.
  static CookieCsrfTokenRepository csrfTokenRepository() {
    CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
    repository.setCookieCustomizer(cookie -> cookie.secure(true).sameSite("Lax"));
    return repository;
  }

  static RequestMatcher probeRequests(boolean probesOnMainPort) {
    if (!probesOnMainPort) {
      return request -> false;
    }
    return new OrRequestMatcher(
        PathPatternRequestMatcher.pathPattern("/livez"),
        PathPatternRequestMatcher.pathPattern("/readyz"),
        EndpointRequest.to("prometheus"));
  }

  @Bean
  SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      ErrorResponseWriter errorResponseWriter,
      Clock clock,
      DatabaseRuntimeMode databaseRuntimeMode,
      @Value("${kakao.admin-key:}") String kakaoAdminKey,
      @Value("${management.endpoint.health.probes.add-additional-paths:false}")
          boolean probesOnMainPort)
      throws Exception {
    return http.authorizeHttpRequests(
            authorize ->
                authorize
                    .requestMatchers(databaseRuntimeMode.blockedRequests())
                    .denyAll()
                    .requestMatchers("/actuator/health", "/actuator/health/**")
                    .permitAll()
                    .requestMatchers(probeRequests(probesOnMainPort))
                    .permitAll()
                    .requestMatchers("/api/**")
                    .permitAll()
                    .requestMatchers(
                        "/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs", "/v3/api-docs/**")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .csrf(
            csrf ->
                csrf.csrfTokenRepository(csrfTokenRepository())
                    .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                    .ignoringRequestMatchers("/api/public/**", "/api/webhooks/**"))
        .headers(
            headers -> {
              headers.httpStrictTransportSecurity(hsts -> hsts.disable());
              headers.addHeaderWriter(hstsHeaderWriter());
              headers.addHeaderWriter(
                  new DelegatingRequestMatcherHeaderWriter(
                      PathPatternRequestMatcher.pathPattern("/api/public/**"),
                      (request, response) -> {
                        if (!response.containsHeader("Cache-Control")) {
                          response.setHeader("Cache-Control", "no-store");
                        }
                        response.setHeader("Referrer-Policy", "no-referrer");
                      }));
            })
        .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
        .addFilterBefore(new AbsoluteSessionTimeoutFilter(clock), AuthorizationFilter.class)
        .addFilterBefore(
            new ExternalWebhookAuthenticationFilter(() -> kakaoAdminKey), AuthorizationFilter.class)
        .addFilterBefore(new GuestLinkAuthenticationFilter(), AuthorizationFilter.class)
        .exceptionHandling(
            exceptionHandling ->
                exceptionHandling
                    .authenticationEntryPoint(
                        (request, response, authException) ->
                            errorResponseWriter.write(response, ErrorCode.UNAUTHENTICATED))
                    .accessDeniedHandler(
                        (request, response, accessDeniedException) -> {
                          if (accessDeniedException instanceof CsrfException) {
                            SecurityEventLog.of(SecurityEventLog.Type.CSRF_REJECTED).log();
                          }
                          errorResponseWriter.write(response, ErrorCode.FORBIDDEN);
                        }))
        .build();
  }
}
