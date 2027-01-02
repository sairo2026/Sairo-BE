package com.sairo.be.domain.migration.service.parser;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;

final class SpreadsheetTempFile implements SeekableByteChannel {

  static final class Failure extends UncheckedIOException {
    @Serial private static final long serialVersionUID = 1L;

    Failure(IOException cause) {
      super(cause);
    }
  }

  private final SeekableByteChannel file;

  private SpreadsheetTempFile(SeekableByteChannel file) {
    this.file = file;
  }

  static SpreadsheetTempFile open(Path path) {
    try {
      return new SpreadsheetTempFile(Files.newByteChannel(path));
    } catch (IOException failure) {
      throw new Failure(failure);
    }
  }

  static InputStream input(Path path) {
    return Channels.newInputStream(open(path));
  }

  static void closeAfter(Exception failure, Closeable resource) {
    try {
      resource.close();
    } catch (IOException | RuntimeException closing) {
      failure.addSuppressed(closing);
    }
  }

  @Override
  public int read(ByteBuffer target) {
    try {
      return file.read(target);
    } catch (IOException failure) {
      throw new Failure(failure);
    }
  }

  @Override
  public int write(ByteBuffer source) {
    throw new NonWritableChannelException();
  }

  @Override
  public long position() {
    try {
      return file.position();
    } catch (IOException failure) {
      throw new Failure(failure);
    }
  }

  @Override
  public SeekableByteChannel position(long position) {
    try {
      file.position(position);
      return this;
    } catch (IOException failure) {
      throw new Failure(failure);
    }
  }

  @Override
  public long size() {
    try {
      return file.size();
    } catch (IOException failure) {
      throw new Failure(failure);
    }
  }

  @Override
  public SeekableByteChannel truncate(long size) {
    throw new NonWritableChannelException();
  }

  @Override
  public boolean isOpen() {
    return file.isOpen();
  }

  @Override
  public void close() {
    try {
      file.close();
    } catch (IOException failure) {
      throw new Failure(failure);
    }
  }
}
