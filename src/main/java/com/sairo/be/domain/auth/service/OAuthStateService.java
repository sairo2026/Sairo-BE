package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.repository.OAuthStateRepository;
import com.sairo.be.global.support.TokenGenerator;
import java.time.Duration;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
@RequiredArgsConstructor
public class OAuthStateService {

  public static final Duration STATE_TIME_TO_LIVE = Duration.ofMinutes(10);

  private static final String APP_PREFIX = "app\n";
  private static final String SEPARATOR = "\n";

  public record AppBinding(String redirectUri, String codeChallenge) {}

  private final OAuthStateRepository repository;
  private final TokenGenerator tokenGenerator;

  public String issue(String sessionId) {
    String state = tokenGenerator.randomToken();
    repository.save(state, sessionId, STATE_TIME_TO_LIVE);
    return state;
  }

  public String issueApp(String sessionId, AppBinding binding) {
    String state = tokenGenerator.randomToken();
    repository.save(
        state,
        APP_PREFIX
            + sessionId
            + SEPARATOR
            + binding.redirectUri()
            + SEPARATOR
            + binding.codeChallenge(),
        STATE_TIME_TO_LIVE);
    return state;
  }

  public boolean consume(String sessionId, String actualState) {
    if (sessionId == null || actualState == null || actualState.isBlank()) {
      return false;
    }
    return repository.consume(actualState).map(sessionId::equals).orElse(false);
  }

  public boolean isAppState(String state) {
    if (state == null || state.isBlank()) {
      return false;
    }
    return repository.peek(state).filter(value -> value.startsWith(APP_PREFIX)).isPresent();
  }

  public Optional<AppBinding> consumeApp(String sessionId, String actualState) {
    if (sessionId == null || actualState == null || actualState.isBlank()) {
      return Optional.empty();
    }
    return repository
        .consume(actualState)
        .filter(value -> value.startsWith(APP_PREFIX))
        .map(value -> value.substring(APP_PREFIX.length()).split(SEPARATOR, 3))
        .filter(parts -> parts.length == 3 && sessionId.equals(parts[0]))
        .map(parts -> new AppBinding(parts[1], parts[2]));
  }
}
