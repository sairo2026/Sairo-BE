package com.sairo.be.domain.support.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.PartUploads;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.PendingFiles.PendingFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Profile("!migrate")
@Service
public class SupportAttachmentParts {

  public record Stored(String objectKey, String fileName, String mediaType, int size) {}

  private final PartUploads uploads;
  private final PendingFileCleaner cleaner;
  private final TransactionTemplate transaction;

  public SupportAttachmentParts(
      PartUploads uploads,
      PendingFiles pendingFiles,
      ObjectStorage storage,
      TransactionTemplate transaction) {
    this.uploads = uploads;
    this.cleaner = new PendingFileCleaner(pendingFiles, storage);
    this.transaction = transaction;
  }

  public static String submittedName(MultipartFile file, String fileName) {
    if (file != null) {
      throw invalid("uploadId", FieldErrorCode.NOT_ALLOWED, "file과 uploadId 중 하나만 보내야 합니다.");
    }
    if (fileName == null || fileName.isBlank()) {
      throw invalid("fileName", FieldErrorCode.REQUIRED, "파일 이름이 필요합니다.");
    }
    return AttachmentRules.fileName(fileName);
  }

  public <P, T> T submit(
      PartUploads.Target target,
      long uploadId,
      String fileName,
      String mediaType,
      Consumer<byte[]> inspect,
      Supplier<P> lock,
      BiFunction<P, Stored, T> register) {
    T response =
        uploads.assemble(
            target,
            List.of(uploadId),
            files -> {
              byte[] content = bytes(files.getFirst());
              inspect.accept(content);
              transaction.executeWithoutResult(status -> lock.get());
              String key =
                  "support-inquiries/"
                      + target.subjectId()
                      + "/"
                      + UUID.randomUUID()
                      + AttachmentRules.extension(fileName);
              AtomicReference<T> saved = new AtomicReference<>();
              cleaner.store(
                  new PendingFile(PendingFiles.Kind.SUPPORT_ATTACHMENT, target.subjectId(), key),
                  content,
                  mediaType,
                  transaction,
                  () -> {
                    saved.set(
                        register.apply(
                            lock.get(), new Stored(key, fileName, mediaType, content.length)));
                    uploads.finish(target, uploadId);
                    return true;
                  });
              return saved.get();
            });
    uploads.clearParts(uploadId);
    return response;
  }

  private static byte[] bytes(MultipartFile file) {
    try {
      return file.getBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
