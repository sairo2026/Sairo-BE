package com.sairo.be.global.config;

import com.sairo.be.global.security.PathAwareSessionIdResolver;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

enum DatabaseRuntimeMode {
  LEGACY(null),
  MEMBER("sairo_member_runtime"),
  OPERATOR("sairo_operator_runtime");

  private static final PathPatternRequestMatcher.Builder PATHS =
      PathPatternRequestMatcher.withDefaults();
  private static final RequestMatcher API_REQUESTS = PATHS.matcher("/api/**");
  private static final RequestMatcher OPERATOR_REQUESTS =
      new OrRequestMatcher(
          PATHS.matcher(PathAwareSessionIdResolver.OPERATOR_PATH_PREFIX + "**"),
          PATHS.matcher(HttpMethod.POST, PathAwareSessionIdResolver.OPERATOR_ARCHIVE_GRANT_PATH));

  final String databaseRole;

  DatabaseRuntimeMode(String databaseRole) {
    this.databaseRole = databaseRole;
  }

  RequestMatcher blockedRequests() {
    return switch (this) {
      case LEGACY -> request -> false;
      case MEMBER -> OPERATOR_REQUESTS;
      case OPERATOR ->
          request -> API_REQUESTS.matches(request) && !OPERATOR_REQUESTS.matches(request);
    };
  }
}
