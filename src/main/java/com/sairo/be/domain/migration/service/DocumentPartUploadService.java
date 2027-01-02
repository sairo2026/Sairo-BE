package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.Part;
import com.sairo.be.domain.migration.repository.PartUploadRepository;
import com.sairo.be.domain.migration.repository.PartUploadRepository.DocumentUpload;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.PartUploads;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Profile("!migrate")
@Service
public class DocumentPartUploadService implements PartUploads {

  private static final int MAX_OPEN_PER_USER = 10;
  private static final int RETRY_SECONDS = 2;
  private static final Set<Kind> MEMBER_DOCUMENTS =
      EnumSet.of(Kind.CONTRACT_DOCUMENT, Kind.REGISTRATION_EVIDENCE, Kind.SUPPORT_ATTACHMENT);
  private static final int ASSEMBLING_PER_OWNER = 1;
  private static final RateLimitRule PARTS =
      RateLimitRule.of("document-upload-part", 120, Duration.ofMinutes(1));

  private final PartUploadRepository documents;
  private final ImportUploadRepository uploads;
  private final ImportUploadSplitter splitter;
  private final ObjectStorage storage;
  private final PendingFileCleaner cleaner;
  private final AdvisoryLock advisoryLock;
  private final RequestRateLimiter limits;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final boolean documentsEnabled;
  private final boolean photosEnabled;
  private final boolean attachmentsEnabled;
  private final UploadCapacity receiving;
  private final UploadCapacity assembling;

  public DocumentPartUploadService(
      PartUploadRepository documents,
      ImportUploadRepository uploads,
      ImportUploadSplitter splitter,
      ObjectStorage storage,
      PendingFiles pendingFiles,
      AdvisoryLock advisoryLock,
      RequestRateLimiter limits,
      TransactionTemplate transaction,
      Clock clock,
      @Value("${sairo.document-part-upload-enabled:false}") boolean documentsEnabled,
      @Value("${sairo.property-photo-part-upload-enabled:false}") boolean photosEnabled,
      @Value("${sairo.support-attachment-part-upload-enabled:false}") boolean attachmentsEnabled,
      @Value("${sairo.part-upload-receive-slots:8}") int receiveSlots,
      @Value("${sairo.part-upload-receive-slots-per-office:3}") int receiveSlotsPerOffice,
      @Value("${sairo.part-upload-assembly-megabytes:60}") int assemblyMegabytes) {
    this.documents = documents;
    this.uploads = uploads;
    this.splitter = splitter;
    this.storage = storage;
    this.cleaner = new PendingFileCleaner(pendingFiles, storage);
    this.advisoryLock = advisoryLock;
    this.limits = limits;
    this.transaction = transaction;
    this.clock = clock;
    this.documentsEnabled = documentsEnabled;
    this.photosEnabled = photosEnabled;
    this.attachmentsEnabled = attachmentsEnabled;
    this.receiving = new UploadCapacity(receiveSlots, receiveSlotsPerOffice);
    this.assembling = new UploadCapacity(assemblyMegabytes * 1024L * 1024L, ASSEMBLING_PER_OWNER);
  }

  @Override
  public Limit limit(Kind kind) {
    boolean enabled = enabled(kind);
    return new Limit(
        enabled,
        enabled ? kind.maxMegabytes() * 1024L * 1024L : SINGLE_REQUEST_MAX_BYTES,
        kind.extensions().stream().sorted().toList());
  }

  @Override
  public void requireReceiving(Kind kind) {
    if (!enabled(kind)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  @Override
  public void requireAssembling(Kind kind) {
    if (!enabled(kind)) {
      throw ImportRequestParser.invalid(
          "uploadId", FieldErrorCode.NOT_ALLOWED, "지금은 나눠 올릴 수 없습니다. 파일을 한 번에 올려 주세요.");
    }
  }

  @Override
  @Transactional
  public Progress start(Target target, Start request) {
    requireReceiving(target.kind());
    String extension = extension(request.fileName());
    if (!target.kind().extensions().contains(extension)) {
      throw ImportRequestParser.invalid(
          "fileName", FieldErrorCode.NOT_ALLOWED, "올릴 수 없는 파일 형식입니다.");
    }
    int megabytes = target.kind().maxMegabytes();
    if (request.size() == null
        || request.size() <= 0
        || request.size() > megabytes * 1024L * 1024L) {
      throw ImportRequestParser.invalid(
          "size", FieldErrorCode.OUT_OF_RANGE, "파일은 1바이트 이상 " + megabytes + "MB 이하여야 합니다.");
    }
    long size = request.size();
    String sha256 = request.sha256();
    if (sha256 == null || !ImportLargeUploadService.SHA256.matcher(sha256).matches()) {
      throw ImportRequestParser.invalid(
          "sha256", FieldErrorCode.INVALID_FORMAT, "소문자 64자리 16진수여야 합니다.");
    }
    advisoryLock.lockForTransaction("document-upload:" + uploader(target));
    Instant aliveSince = aliveSince(target);
    Optional<DocumentUpload> resumable = documents.findResumable(target, size, sha256, aliveSince);
    if (resumable.isPresent()) {
      return view(target, resumable.get());
    }
    if (documents.countOpen(countedWith(target.kind()), target.userId(), aliveSince)
        >= MAX_OPEN_PER_USER) {
      throw new BusinessException(ErrorCode.RATE_LIMITED);
    }
    long id = insert(target, "file." + extension, size, sha256);
    return view(target, own(target, id, false));
  }

  private long insert(Target target, String fileName, long size, String sha256) {
    int partBytes = ImportLargeUploadPolicy.PART_BYTES;
    int partCount = (int) ((size + partBytes - 1) / partBytes);
    return target.kind() == Kind.OPERATOR_SUPPORT_ATTACHMENT
        ? documents.insertOperatorAttachment(
            target, fileName, size, sha256, partBytes, partCount, clock.instant())
        : documents.insert(target, fileName, size, sha256, partBytes, partCount, clock.instant());
  }

  @Override
  @Transactional(readOnly = true)
  public Progress progress(Target target, long uploadId) {
    requireReceiving(target.kind());
    return view(target, own(target, uploadId, false));
  }

  @Override
  public void receive(Target target, long uploadId, int index, InputStream body, long length) {
    requireReceiving(target.kind());
    limits.hit(PARTS, uploader(target));
    DocumentUpload upload = uploading(target, uploadId, false);
    if (index < 0 || index >= upload.partCount()) {
      throw ImportRequestParser.invalid("index", FieldErrorCode.OUT_OF_RANGE, "조각 번호가 범위를 벗어났습니다.");
    }
    String owner = owner(target);
    if (!receiving.tryAcquire(owner, 1)) {
      throw BusinessException.rateLimited(RETRY_SECONDS);
    }
    try {
      store(target, uploadId, index, body, length, upload.sizeOf(index));
    } finally {
      receiving.release(owner, 1);
    }
  }

  private void store(
      Target target, long uploadId, int index, InputStream body, long length, int expected) {
    byte[] content = ImportLargeUploadService.read(body, length, expected);
    String sha256 = HmacSupport.sha256Hex(content);
    if (alreadyReceived(uploadId, index, sha256)) {
      return;
    }
    String key =
        target.kind().keyPrefix()
            + target.subjectId()
            + "/uploads/"
            + uploadId
            + "/"
            + UUID.randomUUID();
    cleaner.storeUploadPart(
        uploadId,
        key,
        content,
        transaction,
        () -> {
          uploading(target, uploadId, true);
          if (alreadyReceived(uploadId, index, sha256)) {
            return false;
          }
          Part part = new Part(index, key, sha256);
          if (target.kind() == Kind.OPERATOR_SUPPORT_ATTACHMENT) {
            uploads.insertOperatorAttachmentPart(uploadId, part, clock.instant());
          } else {
            uploads.insertPart(uploadId, part, clock.instant());
          }
          return true;
        });
  }

  @Override
  public void cancel(Target target, long uploadId) {
    requireReceiving(target.kind());
    transaction.executeWithoutResult(
        status -> {
          if ("COMPLETED".equals(own(target, uploadId, true).status())) {
            throw new BusinessException(ErrorCode.INVALID_TRANSITION);
          }
          documents.cancel(uploadId, clock.instant());
        });
    clearParts(uploadId);
  }

  @Override
  @Transactional(readOnly = true)
  public MultipartFile read(Target target, long uploadId) {
    requireAssembling(target.kind());
    return assembled(uploading(target, uploadId, false));
  }

  @Override
  public <T> T assemble(
      Target target, List<Long> uploadIds, Function<List<MultipartFile>, T> work) {
    requireAssembling(target.kind());
    List<DocumentUpload> found =
        uploadIds.stream().map(id -> uploading(target, id, false)).toList();
    long bytes = found.stream().mapToLong(DocumentUpload::size).sum();
    String owner = owner(target);
    if (!assembling.tryAcquire(owner, bytes)) {
      throw BusinessException.rateLimited(RETRY_SECONDS);
    }
    try {
      return work.apply(found.stream().map(this::assembled).toList());
    } finally {
      assembling.release(owner, bytes);
    }
  }

  private MultipartFile assembled(DocumentUpload upload) {
    List<Part> parts = uploads.parts(upload.id());
    if (parts.size() != upload.partCount()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    byte[] content = new byte[(int) upload.size()];
    for (Part part : parts) {
      copy(part, content, part.partNo() * upload.partBytes(), upload.sizeOf(part.partNo()));
    }
    if (!HmacSupport.sha256Hex(content).equals(upload.sha256())) {
      throw mismatched();
    }
    return new AssembledFile(upload.fileName(), content);
  }

  private void copy(Part part, byte[] content, int offset, int size) {
    boolean found;
    try {
      found =
          storage.readContent(
              part.objectKey(),
              (input, length) -> {
                if (length != size) {
                  throw mismatched();
                }
                if (input.readNBytes(content, offset, size) != size) {
                  throw new EOFException("저장된 조각이 알려진 크기보다 짧습니다.");
                }
              });
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    if (!found) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static BusinessException mismatched() {
    return ImportRequestParser.invalid(
        "uploadId", FieldErrorCode.INVALID_VALUE, "받은 파일이 보낸 파일과 다릅니다. 다시 올려 주세요.");
  }

  @Override
  @Transactional
  public void finish(Target target, long uploadId) {
    uploading(target, uploadId, true);
    documents.complete(uploadId, clock.instant());
  }

  @Override
  public void clearParts(long uploadId) {
    splitter.clearParts(uploadId);
  }

  private boolean enabled(Kind kind) {
    return switch (kind) {
      case CONTRACT_DOCUMENT, REGISTRATION_EVIDENCE -> documentsEnabled;
      case PROPERTY_PHOTO -> photosEnabled;
      case SUPPORT_ATTACHMENT, OPERATOR_SUPPORT_ATTACHMENT -> attachmentsEnabled;
    };
  }

  private static Set<Kind> countedWith(Kind kind) {
    return kind == Kind.PROPERTY_PHOTO || kind == Kind.OPERATOR_SUPPORT_ATTACHMENT
        ? EnumSet.of(kind)
        : MEMBER_DOCUMENTS;
  }

  private static String uploader(Target target) {
    return target.kind() == Kind.OPERATOR_SUPPORT_ATTACHMENT
        ? "operator:" + target.userId()
        : String.valueOf(target.userId());
  }

  private static String owner(Target target) {
    return target.officeId() == null ? "user:" + uploader(target) : "office:" + target.officeId();
  }

  private DocumentUpload own(Target target, long uploadId, boolean lock) {
    return documents
        .find(target, uploadId, lock)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private DocumentUpload uploading(Target target, long uploadId, boolean lock) {
    DocumentUpload upload = own(target, uploadId, lock);
    if (!alive(target, upload)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return upload;
  }

  private Instant aliveSince(Target target) {
    return clock.instant().minus(target.kind().idleLimit());
  }

  private boolean alive(Target target, DocumentUpload upload) {
    return upload.uploading() && !upload.updatedAt().isBefore(aliveSince(target));
  }

  private boolean alreadyReceived(long uploadId, int index, String sha256) {
    return ImportLargeUploadService.alreadyReceived(uploads.parts(uploadId), index, sha256);
  }

  private Progress view(Target target, DocumentUpload upload) {
    boolean alive = alive(target, upload);
    return new Progress(
        upload.id(),
        upload.uploading() && !alive ? "CANCELLED" : upload.status(),
        upload.size(),
        upload.partBytes(),
        upload.partCount(),
        uploads.parts(upload.id()).stream().map(Part::partNo).toList(),
        alive
            ? TimeRules.toDisplayOffset(upload.updatedAt().plus(target.kind().idleLimit()))
            : null);
  }

  private static String extension(String fileName) {
    int dot = fileName == null ? -1 : fileName.lastIndexOf('.');
    return dot < 0 ? "" : fileName.substring(dot + 1).strip().toLowerCase(Locale.ROOT);
  }

  private record AssembledFile(String fileName, byte[] content) implements MultipartFile {

    @Override
    public String getName() {
      return "file";
    }

    @Override
    public String getOriginalFilename() {
      return fileName;
    }

    @Override
    public String getContentType() {
      return null;
    }

    @Override
    public boolean isEmpty() {
      return content.length == 0;
    }

    @Override
    public long getSize() {
      return content.length;
    }

    @Override
    public byte[] getBytes() {
      return content;
    }

    @Override
    public InputStream getInputStream() {
      return new ByteArrayInputStream(content);
    }

    @Override
    public void transferTo(File destination) throws IOException {
      Files.write(destination.toPath(), content);
    }
  }
}
