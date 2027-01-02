package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class LateMigrationNumberTest {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));

  @TempDir private Path migrations;

  private Flyway flyway() {
    return Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("filesystem:" + migrations)
        .load();
  }

  @Test
  void 비어_있는_V129는_문제없지만_나중에_채우면_거부되고_다음_번호는_적용된다() throws IOException {
    Path source = Path.of("src/main/resources/db/migration");
    List<Path> files;
    try (var listed = Files.list(source)) {
      files = listed.toList();
    }
    for (Path file : files) {
      Files.copy(file, migrations.resolve(file.getFileName()));
    }
    assertThat(files).noneMatch(file -> file.getFileName().toString().startsWith("V129__"));
    assertThat(Files.readString(Path.of("src/main/resources/application-migrate.yml")))
        .doesNotContain("out-of-order")
        .doesNotContain("ignore-migration-patterns");

    flyway().migrate();
    flyway().validate();
    assertThat(flyway().info().pending()).isEmpty();
    int latest = Integer.parseInt(flyway().info().current().getVersion().getVersion());

    Path late = migrations.resolve("V129__late.sql");
    Files.writeString(late, "SELECT 1;\n");
    assertThatThrownBy(() -> flyway().migrate())
        .isInstanceOf(FlywayValidateException.class)
        .hasMessageContaining("129");

    Files.delete(late);
    Files.writeString(migrations.resolve("V" + (latest + 1) + "__next.sql"), "SELECT 1;\n");
    assertThat(flyway().migrate().migrationsExecuted).isEqualTo(1);
  }
}
