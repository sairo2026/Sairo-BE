package com.sairo.be.global.port.prod;

import com.sairo.be.global.port.ObjectStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@TestConfiguration(proxyBeanMethods = false)
public class SignedObjectStorageConfiguration {
  private static final String BUCKET = "synthetic";
  private static final String CONFIG =
      """
      {"identities": [
        {"name": "writer",
         "credentials": [{"accessKey": "synthetic-writer", "secretKey": "synthetic-writer-key"}],
         "actions": ["Admin", "Read", "List", "Tagging", "Write"]},
        {"name": "reader",
         "credentials": [{"accessKey": "synthetic-reader", "secretKey": "synthetic-reader-key"}],
         "actions": ["Read:synthetic"]}
      ]}
      """;

  private static ObjectStorage shared;

  @Bean
  @Primary
  ObjectStorage signedObjectStorage() {
    return storage();
  }

  static synchronized ObjectStorage storage() {
    if (shared == null) {
      GenericContainer<?> server =
          new GenericContainer<>(
                  DockerImageName.parse(
                      "chrislusf/seaweedfs@sha256:f26673b1a6c7545d8b68f70513ebe07b71d2c5d1173357039e5b679bcb5ea168"))
              .withCopyToContainer(Transferable.of(CONFIG, 0644), "/etc/seaweedfs/s3.json")
              .withCommand("server", "-ip.bind=0.0.0.0", "-s3", "-s3.config=/etc/seaweedfs/s3.json")
              .withExposedPorts(8333)
              .waitingFor(Wait.forHttp("/status").forPort(8333).forStatusCode(200));
      server.start();
      URI endpoint = URI.create("http://" + server.getHost() + ":" + server.getMappedPort(8333));
      S3Client client =
          S3Client.builder()
              .endpointOverride(endpoint)
              .region(Region.AP_NORTHEAST_2)
              .forcePathStyle(true)
              .credentialsProvider(credentials("synthetic-writer"))
              .build();
      S3Presigner presigner =
          S3Presigner.builder()
              .endpointOverride(endpoint)
              .region(Region.AP_NORTHEAST_2)
              .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
              .credentialsProvider(credentials("synthetic-reader"))
              .build();
      ObjectStorage storage = new S3ObjectStorage(client, presigner, BUCKET);
      awaitWritable(client, storage);
      shared = storage;
    }
    return shared;
  }

  private static StaticCredentialsProvider credentials(String name) {
    return StaticCredentialsProvider.create(AwsBasicCredentials.create(name, name + "-key"));
  }

  private static void awaitWritable(S3Client client, ObjectStorage storage) {
    SdkException last = null;
    for (int attempt = 0; attempt < 30; attempt++) {
      try {
        if (client.listBuckets().buckets().stream().noneMatch(b -> b.name().equals(BUCKET))) {
          client.createBucket(request -> request.bucket(BUCKET));
        }
        storage.put("ready", new byte[] {1}, "application/octet-stream");
        return;
      } catch (SdkException e) {
        last = e;
        pause();
      }
    }
    throw last;
  }

  private static void pause() {
    try {
      Thread.sleep(1_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  public static HttpResponse<byte[]> open(String link) throws Exception {
    try (HttpClient http = HttpClient.newHttpClient()) {
      return http.send(
          HttpRequest.newBuilder(URI.create(link)).timeout(Duration.ofSeconds(30)).build(),
          HttpResponse.BodyHandlers.ofByteArray());
    }
  }

  public static Set<String> zipEntries(byte[] archive) throws IOException {
    Set<String> names = new LinkedHashSet<>();
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        zip.readAllBytes();
        names.add(entry.getName());
      }
    }
    return names;
  }
}
