package com.sairo.be.demo.storage;

import com.sairo.be.global.port.ObjectStorage;
import java.net.URI;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("demo")
@Primary
@Component
public class DemoObjectStorage implements ObjectStorage {

  private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";

  private record StoredObject(byte[] content, String contentType) {}

  private final Map<String, StoredObject> objects = new ConcurrentHashMap<>();

  @Override
  public void put(String key, byte[] content, String contentType) {
    String type =
        contentType == null || contentType.isBlank()
            ? DEFAULT_CONTENT_TYPE
            : contentType.replaceAll("\\s", "");
    objects.put(key, new StoredObject(content.clone(), type));
  }

  @Override
  public Optional<byte[]> find(String key) {
    return Optional.ofNullable(objects.get(key)).map(stored -> stored.content().clone());
  }

  @Override
  public URI issueDownloadUrl(String key, Duration timeToLive) {
    StoredObject stored =
        objects.computeIfAbsent(
            key, missing -> new StoredObject(DemoPhotoFactory.png(missing), "image/png"));
    return URI.create(
        "data:"
            + stored.contentType()
            + ";base64,"
            + Base64.getEncoder().encodeToString(stored.content()));
  }

  @Override
  public URI issueNoStoreDownloadUrl(String key, Duration timeToLive) {
    return issueDownloadUrl(key, timeToLive);
  }

  @Override
  public void delete(String key) {
    objects.remove(key);
  }

  public boolean contains(String key) {
    return objects.containsKey(key);
  }
}
