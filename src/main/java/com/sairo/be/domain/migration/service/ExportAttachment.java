package com.sairo.be.domain.migration.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

final class ExportAttachment {
  private ExportAttachment() {}

  static void copy(InputStream input, long length, OutputStream out, byte[] buffer, Runnable tick)
      throws IOException {
    if (length < 0) {
      throw new IOException("첨부 파일의 크기를 확인할 수 없습니다.");
    }
    long remaining = length;
    while (remaining > 0) {
      int n = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
      if (n <= 0) {
        throw new IOException("첨부 내용이 예상보다 짧습니다.");
      }
      out.write(buffer, 0, n);
      remaining -= n;
      tick.run();
    }
    if (input.read() != -1) {
      throw new IOException("첨부 내용이 예상보다 깁니다.");
    }
  }
}
