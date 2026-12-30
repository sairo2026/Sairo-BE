package com.sairo.be.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class FakeGoogle implements AutoCloseable {

  public static final String SHEET = "application/vnd.google-apps.spreadsheet";

  public record Answer(int status, byte[] body, String location) {
    public static Answer json(int status, String body) {
      return new Answer(status, body.getBytes(StandardCharsets.UTF_8), null);
    }

    public static Answer error(int status, String reason) {
      return json(
          status,
          "{\"error\":{\"code\":"
              + status
              + ",\"message\":\"private detail\",\"errors\":[{\"reason\":\""
              + reason
              + "\"}]}}");
    }
  }

  public record Call(String method, String path, String query, String authorization, String body) {}

  @FunctionalInterface
  public interface Hook {
    void run() throws Exception;
  }

  private final HttpServer server;
  private final ExecutorService threads = Executors.newCachedThreadPool();
  private final List<Call> calls = new CopyOnWriteArrayList<>();
  private volatile Answer metadata;
  private volatile Answer export;
  private volatile Answer revoke;
  private volatile Hook beforeExport;
  private volatile Hook beforeRevoke;

  public FakeGoogle() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.createContext("/", this::handle);
    server.setExecutor(threads);
    server.start();
    reset();
  }

  public void reset() {
    calls.clear();
    metadata("고객 명단", SHEET, false);
    export = new Answer(200, new byte[0], null);
    revoke = Answer.json(200, "{}");
    beforeExport = () -> {};
    beforeRevoke = () -> {};
  }

  public String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  public void metadata(String name, String mimeType, boolean trashed) {
    metadata =
        Answer.json(
            200,
            "{\"name\":\""
                + name
                + "\",\"mimeType\":\""
                + mimeType
                + "\",\"trashed\":"
                + trashed
                + "}");
  }

  public void metadata(Answer answer) {
    metadata = answer;
  }

  public void export(byte[] content) {
    export = new Answer(200, content, null);
  }

  public void export(Answer answer) {
    export = answer;
  }

  public void revoke(Answer answer) {
    revoke = answer;
  }

  public void beforeExport(Hook hook) {
    beforeExport = hook;
  }

  public void beforeRevoke(Hook hook) {
    beforeRevoke = hook;
  }

  public List<Call> calls() {
    return List.copyOf(calls);
  }

  public long revoked() {
    return calls.stream().filter(call -> call.path().equals("/revoke")).count();
  }

  public long read() {
    return calls.size() - revoked();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      String path = exchange.getRequestURI().getPath();
      calls.add(
          new Call(
              exchange.getRequestMethod(),
              path,
              exchange.getRequestURI().getQuery(),
              exchange.getRequestHeaders().getFirst("Authorization"),
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
      Answer answer = metadata;
      if (path.equals("/revoke")) {
        beforeRevoke.run();
        answer = revoke;
      }
      if (path.endsWith("/export")) {
        beforeExport.run();
        answer = export;
      }
      if (answer.location() != null) {
        exchange.getResponseHeaders().add("Location", answer.location());
      }
      exchange.sendResponseHeaders(
          answer.status(), answer.body().length == 0 ? -1 : answer.body().length);
      if (answer.body().length > 0) {
        exchange.getResponseBody().write(answer.body());
      }
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException(e);
    }
  }

  @Override
  public void close() {
    server.stop(0);
    threads.shutdownNow();
  }
}
