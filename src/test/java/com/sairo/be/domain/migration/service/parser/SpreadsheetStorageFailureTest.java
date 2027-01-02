package com.sairo.be.domain.migration.service.parser;

import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SpreadsheetStorageFailureTest {

  private static final SheetRows IGNORED =
      new SheetRows() {
        @Override
        public void start(String sheetName) {}

        @Override
        public void row(int rowNumber, List<String> cells) {}

        @Override
        public void end() {}
      };

  @TempDir private Path directory;

  private static byte[] workbook() {
    return xlsx(sheets("고객", List.of(row("고객번호", "성명"), row("C-1", "가람"))));
  }

  private static void assertUnsupported(ThrowingCallable reading) {
    assertThatThrownBy(reading)
        .isInstanceOfSatisfying(
            BusinessException.class,
            failure ->
                assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.UNSUPPORTED_FILE_TYPE));
  }

  @ParameterizedTest
  @ValueSource(strings = {"고객.csv", "고객.xlsx"})
  void 파일을_열지_못한_것은_파일이_잘못된_것이_아니다(String name) {
    Path missing = directory.resolve("missing");

    assertThatThrownBy(() -> SpreadsheetParser.stream(missing, name, IGNORED))
        .isInstanceOf(SpreadsheetTempFile.Failure.class);
  }

  @Test
  void 시트를_읽다_저장_장치가_끊기면_다시_할_수_있는_오류로_끝난다() throws Exception {
    Path file = Files.write(directory.resolve("a.xlsx"), workbook());
    SheetRows interrupting =
        new SheetRows() {
          @Override
          public void start(String sheetName) {
            Thread.currentThread().interrupt();
          }

          @Override
          public void row(int rowNumber, List<String> cells) {}

          @Override
          public void end() {}
        };
    try {
      assertThatThrownBy(() -> SpreadsheetParser.stream(file, "a.xlsx", interrupting))
          .isInstanceOf(SpreadsheetTempFile.Failure.class);
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void 공유_문자열_임시_파일을_닫지_못하면_다시_할_수_있는_오류로_끝난다() throws Exception {
    Path path = Files.createFile(directory.resolve("a.strings"));
    SpooledSharedStrings strings = new SpooledSharedStrings(path, new FailingToClose());

    assertThatThrownBy(strings::close).isInstanceOf(SpreadsheetTempFile.Failure.class);
  }

  @Test
  void 글자_집합을_보다_읽지_못해도_파일을_닫는다() {
    SpreadsheetTempFile.Failure storage =
        new SpreadsheetTempFile.Failure(new IOException("합성 저장 장치 오류"));
    AtomicBoolean closed = new AtomicBoolean();
    InputStream failing =
        new InputStream() {
          @Override
          public int read() {
            throw storage;
          }

          @Override
          public void close() throws IOException {
            closed.set(true);
            throw new IOException("합성 닫기 오류");
          }
        };

    assertThatThrownBy(() -> CsvSheetReader.bounded(failing, StandardCharsets.UTF_8))
        .isSameAs(storage);
    assertThat(closed).isTrue();
  }

  @Test
  void 정리에_실패해도_처음_거절한_까닭을_남긴다() {
    IllegalStateException rejected = new IllegalStateException();

    SpreadsheetTempFile.closeAfter(
        rejected,
        () -> {
          throw new IOException("합성 닫기 오류");
        });

    assertThat(rejected.getSuppressed()).hasSize(1);
  }

  @Test
  void 깨진_엑셀은_지금처럼_거절한다() throws Exception {
    byte[] content = workbook();
    byte[] damaged = content.clone();
    Arrays.fill(damaged, 60, 200, (byte) 0x55);
    for (byte[] broken : List.of(Arrays.copyOf(content, content.length / 2), damaged)) {
      Path file = Files.write(directory.resolve("broken.xlsx"), broken);
      assertUnsupported(() -> SpreadsheetParser.stream(file, "broken.xlsx", IGNORED));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"고객번호,성명\nC-1,\"가람\"나래\n", "고객번호,성명\nC-1,\"가람\n"})
  void 따옴표가_맞지_않는_CSV는_지금처럼_거절한다(String text) throws Exception {
    byte[] content = text.getBytes(StandardCharsets.UTF_8);
    Path file = Files.write(directory.resolve("quote.csv"), content);

    assertUnsupported(() -> SpreadsheetParser.parse(content, "quote.csv", "고객"));
    assertUnsupported(() -> SpreadsheetParser.stream(file, "quote.csv", IGNORED));
  }

  private static final class FailingToClose extends FileChannel {

    @Override
    protected void implCloseChannel() throws IOException {
      throw new IOException("합성 저장 장치 오류");
    }

    @Override
    public int read(ByteBuffer target) {
      return -1;
    }

    @Override
    public long read(ByteBuffer[] targets, int offset, int length) {
      return -1;
    }

    @Override
    public int read(ByteBuffer target, long position) {
      return -1;
    }

    @Override
    public int write(ByteBuffer source) {
      return 0;
    }

    @Override
    public long write(ByteBuffer[] sources, int offset, int length) {
      return 0;
    }

    @Override
    public int write(ByteBuffer source, long position) {
      return 0;
    }

    @Override
    public long position() {
      return 0;
    }

    @Override
    public FileChannel position(long position) {
      return this;
    }

    @Override
    public long size() {
      return 0;
    }

    @Override
    public FileChannel truncate(long size) {
      return this;
    }

    @Override
    public void force(boolean metadata) {}

    @Override
    public long transferTo(long position, long count, WritableByteChannel target) {
      return 0;
    }

    @Override
    public long transferFrom(ReadableByteChannel source, long position, long count) {
      return 0;
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }
  }
}
