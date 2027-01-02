package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.port.ObjectStorage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

record PartUploadGate(CountDownLatch arrived, CountDownLatch opened) {

  private static volatile PartUploadGate current;

  static PartUploadGate close(int expected) {
    PartUploadGate gate = new PartUploadGate(new CountDownLatch(expected), new CountDownLatch(1));
    current = gate;
    return gate;
  }

  static void open() {
    PartUploadGate gate = current;
    current = null;
    if (gate != null) {
      gate.opened().countDown();
    }
  }

  private static void pass() {
    PartUploadGate gate = current;
    if (gate == null) {
      return;
    }
    gate.arrived().countDown();
    try {
      assertThat(gate.opened().await(50, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException exception) {
      throw new IllegalStateException(exception);
    }
  }

  record DiskStorage(Path root) implements ObjectStorage {

    private Path path(String key) {
      return root.resolve(key.replace('/', '_'));
    }

    @Override
    public void put(String key, byte[] content, String contentType) {
      pass();
      try {
        Files.write(path(key), content);
      } catch (IOException exception) {
        throw new UncheckedIOException(exception);
      }
    }

    @Override
    public Optional<byte[]> find(String key) {
      try {
        return Files.exists(path(key))
            ? Optional.of(Files.readAllBytes(path(key)))
            : Optional.empty();
      } catch (IOException exception) {
        throw new UncheckedIOException(exception);
      }
    }

    @Override
    public URI issueDownloadUrl(String key, Duration timeToLive) {
      throw new UnsupportedOperationException();
    }

    @Override
    public URI issueNoStoreDownloadUrl(String key, Duration timeToLive) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void delete(String key) {
      try {
        Files.deleteIfExists(path(key));
      } catch (IOException exception) {
        throw new UncheckedIOException(exception);
      }
    }
  }
}
