package com.sairo.be.global.port;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.InputStream;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.springframework.web.multipart.MultipartFile;

public interface PartUploads {

  long SINGLE_REQUEST_MAX_BYTES = 4_000_000;

  enum Kind {
    CONTRACT_DOCUMENT(20, "contracts/", Set.of("pdf", "jpg", "jpeg", "png"), Duration.ofHours(24)),
    REGISTRATION_EVIDENCE(
        10,
        "office-registration/",
        Set.of("pdf", "jpg", "jpeg", "png", "gif", "webp"),
        Duration.ofHours(24)),
    PROPERTY_PHOTO(10, "properties/", Set.of("jpg", "jpeg", "png", "webp"), Duration.ofHours(1)),
    SUPPORT_ATTACHMENT(
        20, "import-batches/", Set.of("pdf", "jpg", "jpeg", "png"), Duration.ofHours(24)),
    OPERATOR_SUPPORT_ATTACHMENT(
        20, "import-batches/", Set.of("pdf", "jpg", "jpeg", "png"), Duration.ofHours(24));

    private final int maxMegabytes;
    private final String keyPrefix;
    private final Set<String> extensions;
    private final Duration idleLimit;

    Kind(int maxMegabytes, String keyPrefix, Set<String> extensions, Duration idleLimit) {
      this.maxMegabytes = maxMegabytes;
      this.keyPrefix = keyPrefix;
      this.extensions = extensions;
      this.idleLimit = idleLimit;
    }

    public int maxMegabytes() {
      return maxMegabytes;
    }

    public String keyPrefix() {
      return keyPrefix;
    }

    public Set<String> extensions() {
      return extensions;
    }

    public Duration idleLimit() {
      return idleLimit;
    }
  }

  @Schema(name = "PartUploadLimit", description = "이 화면에서 지금 올릴 수 있는 파일의 한도")
  record Limit(
      @Schema(description = "나눠 올리기를 쓸 수 있으면 true. false면 파일을 한 번에 올린다") boolean enabled,
      @Schema(description = "파일 하나의 최대 크기(바이트). 나눠 올릴 수 없으면 한 번에 올릴 수 있는 크기다") long maxBytes,
      @Schema(description = "올릴 수 있는 확장자. 소문자이고 점이 없다") List<String> extensions) {}

  record Target(Kind kind, long subjectId, long userId, Long officeId, Long membershipId) {}

  @Schema(name = "PartUploadStart")
  record Start(
      String fileName, Long size, @Schema(description = "파일 전체의 소문자 64자리 SHA-256") String sha256) {}

  @Schema(name = "PartUploadProgress")
  record Progress(
      long uploadId,
      @Schema(allowableValues = {"UPLOADING", "COMPLETED", "CANCELLED"}) String status,
      long size,
      int partBytes,
      int partCount,
      List<Integer> receivedParts,
      @Schema(nullable = true, description = "이때까지 이어서 보내지 않으면 받은 조각을 지운다")
          OffsetDateTime expiresAt) {}

  Limit limit(Kind kind);

  void requireReceiving(Kind kind);

  void requireAssembling(Kind kind);

  Progress start(Target target, Start request);

  Progress progress(Target target, long uploadId);

  void receive(Target target, long uploadId, int index, InputStream body, long length);

  void cancel(Target target, long uploadId);

  MultipartFile read(Target target, long uploadId);

  <T> T assemble(Target target, List<Long> uploadIds, Function<List<MultipartFile>, T> work);

  void finish(Target target, long uploadId);

  void clearParts(long uploadId);
}
