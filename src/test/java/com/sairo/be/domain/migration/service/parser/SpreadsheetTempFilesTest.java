package com.sairo.be.domain.migration.service.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SpreadsheetTempFilesTest {

  @TempDir private Path directory;

  @Test
  void 끝난_실행이_남긴_파일만_지운다() throws Exception {
    Path left = Files.writeString(directory.resolve("sairo-import-1-123.part"), "x");
    Path strings = Files.writeString(directory.resolve("sairo-import-1-456.strings"), "x");
    Path running = Files.writeString(directory.resolve("sairo-import-77-123.part"), "x");
    Path other = Files.writeString(directory.resolve("sairo-import-note.txt"), "x");
    Path export = Files.writeString(directory.resolve("sairo-export-1-123.part"), "x");

    assertThat(SpreadsheetTempFiles.deleteLeftovers(directory, process -> process == 77))
        .isEqualTo(2);

    assertThat(left).doesNotExist();
    assertThat(strings).doesNotExist();
    assertThat(Set.of(running, other, export)).allMatch(Files::exists);
  }

  @Test
  void 지우지_못한_파일이_있어도_나머지를_지운다() throws Exception {
    List<Path> blocked = new ArrayList<>();
    List<Path> left = new ArrayList<>();
    for (int index = 0; index < 20; index++) {
      Path stuck = directory.resolve("sairo-import-1-" + index + "1.part");
      Files.writeString(Files.createDirectory(stuck).resolve("x"), "x");
      blocked.add(stuck);
      left.add(Files.writeString(directory.resolve("sairo-import-1-" + index + "2.part"), "x"));
    }
    left.add(Files.writeString(directory.resolve("sairo-import-1-3.strings"), "x"));
    Path unreadable = directory.resolve("sairo-import-99999999999999999999-1.part");
    Files.writeString(unreadable, "x");

    assertThat(SpreadsheetTempFiles.deleteLeftovers(directory, process -> false))
        .isEqualTo(left.size());

    assertThat(left).noneMatch(Files::exists);
    assertThat(blocked).allMatch(Files::exists);
    assertThat(unreadable).exists();
  }

  @Test
  void 쓰고_난_파일을_지우지_못해도_하던_일을_막지_않는다() throws Exception {
    Path stuck = Files.createDirectory(directory.resolve("sairo-import-1-1.part"));
    Files.writeString(stuck.resolve("x"), "x");
    Path used = Files.writeString(directory.resolve("sairo-import-1-2.part"), "x");

    SpreadsheetTempFiles.delete(stuck);
    SpreadsheetTempFiles.delete(used);

    assertThat(stuck).exists();
    assertThat(used).doesNotExist();
  }

  @Test
  void 새_파일_이름에는_지금_프로세스_번호가_들어간다() throws Exception {
    Path file = SpreadsheetTempFiles.create(".part");
    try {
      assertThat(file.getFileName().toString())
          .startsWith("sairo-import-" + ProcessHandle.current().pid() + "-");
      SpreadsheetTempFiles.deleteLeftovers(
          file.getParent(), process -> ProcessHandle.of(process).isPresent());
      assertThat(file).exists();
    } finally {
      Files.deleteIfExists(file);
    }
  }

  @Test
  void 디스크_여유가_모자라면_알린다() throws Exception {
    Path file = Files.writeString(directory.resolve("a"), "x");

    SpreadsheetTempFiles.requireFree(file, 0);
    assertThatThrownBy(() -> SpreadsheetTempFiles.requireFree(file, Long.MAX_VALUE / 2))
        .isInstanceOf(IOException.class);
  }
}
