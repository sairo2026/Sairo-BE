package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ExportAttachmentTest {
  @Test
  void writesInBoundedBlocksAndRejectsTruncationAndExcess() throws IOException {
    var out = new ByteArrayOutputStream();
    byte[] data = {1, 2, 3, 4, 5};
    byte[] buffer = new byte[2];
    var ticks = new AtomicInteger();
    ExportAttachment.copy(new ByteArrayInputStream(data), 5, out, buffer, ticks::incrementAndGet);
    assertThat(out.toByteArray()).isEqualTo(data);
    assertThat(ticks.get()).isEqualTo(3);
    for (long size : new long[] {-1, 4, 6}) {
      assertThatThrownBy(
              () ->
                  ExportAttachment.copy(
                      new ByteArrayInputStream(data), size, out, buffer, ticks::incrementAndGet))
          .isInstanceOf(IOException.class);
    }
  }
}
