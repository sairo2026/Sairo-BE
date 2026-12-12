package com.sairo.be.support.fixture;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 마이그레이션이 만든 약관 카탈로그 행과 그 원문이다. 해시는 V15·V30·V31의 INSERT와 V32의 정정 UPDATE를 그대로 읽어 정하고, 원문은 프런트엔드의 버전별
 * 원문 경로가 돌려주는 본문 상수의 사본({@link LegalCatalogSources})이다.
 */
public final class LegalCatalogFixtures {

  public record CatalogRow(String termsCode, String version, String contentHash) {}

  private static final List<String> INSERTS =
      List.of(
          "db/migration/V15__seed_terms_catalog_and_legal_retention_rules.sql",
          "db/migration/V30__add_terms_catalog_tos_privacy_1_1.sql",
          "db/migration/V31__add_terms_catalog_subscription_purchase_1_1.sql",
          "db/migration/V74__add_terms_catalog_privacy_1_1_1.sql",
          "db/migration/V79__add_terms_catalog_privacy_1_1_2.sql");
  private static final String CORRECTION =
      "db/migration/V32__correct_terms_catalog_1_1_content_hash.sql";
  private static final Pattern INSERT_ROW =
      Pattern.compile("\\('([A-Z_]+)', '([0-9.]+)', [^;]*?'([0-9a-f]{64})'");
  private static final Pattern UPDATE_ROW =
      Pattern.compile(
          "SET content_hash = '([0-9a-f]{64})'[^;]*?WHERE terms_code = '([A-Z_]+)' AND"
              + " terms_version = '([0-9.]+)'");

  private LegalCatalogFixtures() {}

  /** 마이그레이션을 모두 적용한 뒤의 카탈로그 행이다. */
  public static List<CatalogRow> migratedCatalog() {
    Map<String, CatalogRow> rows = new LinkedHashMap<>();
    for (String file : INSERTS) {
      Matcher m = INSERT_ROW.matcher(read(file));
      while (m.find()) {
        rows.put(m.group(1) + ":" + m.group(2), new CatalogRow(m.group(1), m.group(2), m.group(3)));
      }
    }
    Matcher m = UPDATE_ROW.matcher(read(CORRECTION));
    while (m.find()) {
      String key = m.group(2) + ":" + m.group(3);
      if (!rows.containsKey(key)) {
        throw new IllegalStateException("정정 대상 행이 없습니다. " + key);
      }
      rows.put(key, new CatalogRow(m.group(2), m.group(3), m.group(1)));
    }
    return List.copyOf(rows.values());
  }

  /** 프런트엔드가 해당 버전으로 게시하는 원문이다. */
  public static String source(String termsCode, String version) {
    String body = LegalCatalogSources.of(termsCode, version);
    if (body == null) {
      throw new IllegalStateException("게시 원문 사본이 없습니다. " + termsCode + ":" + version);
    }
    return body;
  }

  private static String read(String path) {
    try (InputStream in = LegalCatalogFixtures.class.getClassLoader().getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("자료가 없습니다. " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
