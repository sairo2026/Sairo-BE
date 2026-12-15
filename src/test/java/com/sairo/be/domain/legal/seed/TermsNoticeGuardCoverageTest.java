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
  private static final Pattern TOS_12 = Pattern.compile("'TOS'\\s*,\\s*'1\\.2'");
  private static final String GUARD =
      "if [ \"${current}\" -ge \"${TERMS_NOTICE_GUARD_FROM}\" ] && [ \"${planned}\" -gt"
          + " \"${current}\" ]; then";

  @Test
  void 이용약관_1_2를_넣는_마이그레이션은_직전_버전부터_가드와_검증_SQL을_갖춘다() throws IOException {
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
      if (!TOS_12.matcher(Files.readString(entry.getValue())).find()) {
        continue;
      }
      Integer previous = migrations.lowerKey(version);
      assertThat(previous).isNotNull().isGreaterThanOrEqualTo(guardFrom);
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
