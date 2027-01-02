package com.sairo.be.global.port.fcm;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class FcmCredentials {

  private static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
  private static final long LIFETIME_SECONDS = 3600;
  private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();

  private final String clientEmail;
  private final String keyId;
  private final PrivateKey key;

  private FcmCredentials(String clientEmail, String keyId, PrivateKey key) {
    this.clientEmail = clientEmail;
    this.keyId = keyId;
    this.key = key;
  }

  static Optional<FcmCredentials> parse(String encoded, JsonMapper mapper) {
    if (encoded == null || encoded.isBlank()) {
      return Optional.empty();
    }
    try {
      JsonNode json = mapper.readTree(Base64.getMimeDecoder().decode(encoded.strip()));
      String email = json.path("client_email").asString("");
      String pem = json.path("private_key").asString("");
      if (email.isBlank() || pem.isBlank()) {
        return Optional.empty();
      }
      String body = pem.replaceAll("-----(BEGIN|END) PRIVATE KEY-----", "").replaceAll("\\s", "");
      PrivateKey key =
          KeyFactory.getInstance("RSA")
              .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
      return Optional.of(new FcmCredentials(email, json.path("private_key_id").asString(""), key));
    } catch (GeneralSecurityException | JacksonException | IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  String assertion(String audience, Instant now, JsonMapper mapper) {
    Map<String, Object> header = new LinkedHashMap<>();
    header.put("alg", "RS256");
    header.put("typ", "JWT");
    if (!keyId.isBlank()) {
      header.put("kid", keyId);
    }
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", clientEmail);
    claims.put("scope", SCOPE);
    claims.put("aud", audience);
    claims.put("iat", now.getEpochSecond());
    claims.put("exp", now.getEpochSecond() + LIFETIME_SECONDS);
    String unsigned =
        URL.encodeToString(mapper.writeValueAsBytes(header))
            + "."
            + URL.encodeToString(mapper.writeValueAsBytes(claims));
    try {
      Signature signature = Signature.getInstance("SHA256withRSA");
      signature.initSign(key);
      signature.update(unsigned.getBytes(StandardCharsets.US_ASCII));
      return unsigned + "." + URL.encodeToString(signature.sign());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("FCM_SIGNING_FAILED", e);
    }
  }
}
