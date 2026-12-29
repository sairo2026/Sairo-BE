package com.sairo.be.domain.migration.service.parser;

import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;

final class RecordBoundedReader extends FilterReader {

  private final long limit;
  private long sinceRecord;

  RecordBoundedReader(Reader source, long limit) {
    super(source);
    this.limit = limit;
  }

  void recordRead() {
    sinceRecord = 0;
  }

  @Override
  public int read() throws IOException {
    int value = super.read();
    count(value < 0 ? 0 : 1);
    return value;
  }

  @Override
  public int read(char[] buffer, int offset, int length) throws IOException {
    int read = super.read(buffer, offset, length);
    count(Math.max(read, 0));
    return read;
  }

  private void count(int read) {
    sinceRecord += read;
    if (sinceRecord > limit) {
      throw SpreadsheetParser.limitExceeded("content", "파일 내용이 너무 큽니다.");
    }
  }
}
