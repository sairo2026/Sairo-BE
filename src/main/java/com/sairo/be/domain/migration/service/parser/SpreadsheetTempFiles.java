package com.sairo.be.domain.migration.service.parser;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class SpreadsheetTempFiles {

  static final long MIN_FREE_BYTES = 2L * 1024 * 1024 * 1024;

  private static final String PREFIX = "sairo-import-";
  private static final Pattern NAME = Pattern.compile(PREFIX + "(\\d+)-\\d+\\.(?:part|strings)");
  private static final long PROCESS = ProcessHandle.current().pid();

  private SpreadsheetTempFiles() {}

  public static void deleteLeftovers() {
    deleteLeftovers(
        Path.of(System.getProperty("java.io.tmpdir")),
        process -> process != PROCESS && ProcessHandle.of(process).isPresent());
  }

  public static Path create(String suffix) throws IOException {
    return Files.createTempFile(PREFIX + PROCESS + "-", suffix);
  }

  public static void requireFree(Path file, long needed) throws IOException {
    if (Files.getFileStore(file).getUsableSpace() < MIN_FREE_BYTES + needed) {
      throw new IOException("임시 파일을 둘 디스크 여유가 모자랍니다.");
    }
  }

  public static void delete(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException | RuntimeException exception) {
      warn(exception);
    }
  }

  static int deleteLeftovers(Path directory, LongPredicate running) {
    int deleted = 0;
    try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, PREFIX + "*")) {
      for (Path file : files) {
        if (deleteLeftover(file, running)) {
          deleted++;
        }
      }
    } catch (IOException | RuntimeException exception) {
      warn(exception);
    }
    if (deleted > 0) {
      log.info("앞선 실행이 남긴 가져오기 임시 파일을 지웠습니다. count={}", deleted);
    }
    return deleted;
  }

  private static boolean deleteLeftover(Path file, LongPredicate running) {
    try {
      Matcher name = NAME.matcher(file.getFileName().toString());
      return name.matches()
          && !running.test(Long.parseLong(name.group(1)))
          && Files.deleteIfExists(file);
    } catch (IOException | RuntimeException exception) {
      warn(exception);
      return false;
    }
  }

  private static void warn(Exception exception) {
    log.warn("남은 가져오기 임시 파일을 지우지 못했습니다. failureType={}", exception.getClass().getSimpleName());
  }
}
