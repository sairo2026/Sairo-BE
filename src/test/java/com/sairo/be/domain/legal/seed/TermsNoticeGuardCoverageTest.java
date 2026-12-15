package com.sairo.be.domain.legal.seed;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class TermsNoticeGuardCoverageTest {

  private static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");
  private static final Pattern MIGRATION = Pattern.compile("V(\\d+)__.+\\.sql");
  private static final Pattern TERMS_CATALOG =
      Pattern.compile("terms_catalog", Pattern.CASE_INSENSITIVE);
  private static final Pattern VERSION_12 = Pattern.compile("'1\\.2'");
  private static final String GUARD =
      "if [ \"${planned}\" -gt \"${current}\" ] && [ \"${planned}\" -gt"
          + " \"${TERMS_NOTICE_GUARD_FROM}\" ]; then";

  @Test
  void 약관_1_2를_다루는_V93_이후_마이그레이션은_가드와_검증_SQL을_갖춘다() throws IOException {
    String deploy = Files.readString(Path.of("deploy/deploy.sh"));
    String split = Files.readString(Path.of("deploy/db-runtime/split-apply.sh"));
    Matcher floor = Pattern.compile("(?m)^TERMS_NOTICE_GUARD_FROM=(\\d+)$").matcher(deploy);
    assertThat(floor.find()).isTrue();
    int guardFrom = Integer.parseInt(floor.group(1));
    assertThat(guardFrom).isLessThanOrEqualTo(93);
    assertThat(deploy).contains(GUARD).contains("agency.sairo.tos-1-2-notice-guard");
    TreeMap<Integer, Path> migrations = migrations();
    assertThat(migrations).doesNotContainKey(94);
    for (var entry : migrations.entrySet()) {
      int version = entry.getKey();
      String sql = Files.readString(entry.getValue());
      if (version <= 93 || !TERMS_CATALOG.matcher(sql).find() || !VERSION_12.matcher(sql).find()) {
        continue;
      }
      assertThat(version).isGreaterThan(guardFrom);
      Path verify = Path.of("deploy/db-runtime/verify-v" + version + ".sql");
      assertThat(verify).exists();
      assertThat(Files.readString(verify)).contains("'1.2'");
      assertThat(split).contains("verify-v" + version + ".sql");
    }
  }

  @Test
  void 이미지가_선언한_런타임_스키마_범위는_가장_최신_마이그레이션과_같다() throws IOException {
    List<String> labels =
        Files.readAllLines(Path.of("Dockerfile")).stream()
            .filter(line -> line.startsWith("LABEL agency.sairo.runtime-schema-through="))
            .toList();
    assertThat(labels)
        .containsExactly(
            "LABEL agency.sairo.runtime-schema-through=\"" + migrations().lastKey() + "\"");
  }

  private static TreeMap<Integer, Path> migrations() throws IOException {
    TreeMap<Integer, Path> versions = new TreeMap<>();
    try (var files = Files.list(MIGRATIONS)) {
      for (Path file : files.toList()) {
        Matcher name = MIGRATION.matcher(file.getFileName().toString());
        if (name.matches()) {
          versions.put(Integer.parseInt(name.group(1)), file);
        }
      }
    }
    return versions;
  }
}
