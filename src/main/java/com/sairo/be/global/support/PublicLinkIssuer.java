package com.sairo.be.global.support;

import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class PublicLinkIssuer {

  private final PublicLinkTokenGenerator tokenGenerator;
  private final String frontendBaseUrl;
  private final boolean fragmentUrlEnabled;

  public PublicLinkIssuer(
      PublicLinkTokenGenerator tokenGenerator,
      @Value("${app.frontend-base-url:http://localhost:3000}") String frontendBaseUrl,
      @Value("${sairo.public-link.fragment-url-enabled:false}") boolean fragmentUrlEnabled) {
    this.tokenGenerator = tokenGenerator;
    this.frontendBaseUrl = frontendBaseUrl;
    this.fragmentUrlEnabled = fragmentUrlEnabled;
  }

  public IssuedLink issue(Long linkId, Instant issuedAt, String pagePath) {
    String token = tokenGenerator.generate(linkId, issuedAt);
    String separator = fragmentUrlEnabled ? "#" : "/";
    return new IssuedLink(
        token, tokenGenerator.hash(token), frontendBaseUrl + pagePath + separator + token);
  }

  public record IssuedLink(String token, String tokenHash, String url) {
    @Override
    public String toString() {
      return "IssuedLink[redacted]";
    }
  }
}
