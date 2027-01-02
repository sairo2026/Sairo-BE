package com.sairo.be.domain.support.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.support.dto.response.SupportInquiryAttachmentResponse;
import com.sairo.be.domain.support.entity.ScanStatus;
import com.sairo.be.domain.support.entity.SupportInquiry;
import com.sairo.be.domain.support.entity.SupportInquiryAttachment;
import com.sairo.be.domain.support.mapper.SupportInquiryMapper;
import com.sairo.be.domain.support.repository.SupportInquiryAttachmentRepository;
import com.sairo.be.domain.support.repository.SupportInquiryMessageRepository;
import com.sairo.be.domain.support.repository.SupportInquiryRepository;
import com.sairo.be.domain.support.service.SupportAttachmentParts.Stored;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.PartUploads;
import com.sairo.be.global.security.StaffPrincipal;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Profile("!migrate")
@Service
public class SupportAttachmentService {

  public record Download(String fileName, String mediaType, byte[] content) {}

  private final SupportInquiryRepository inquiryRepository;
  private final SupportInquiryMessageRepository messageRepository;
  private final SupportInquiryAttachmentRepository attachmentRepository;
  private final ObjectStorage objectStorage;
  private final AttachmentScanDispatcher scanDispatcher;
  private final PartUploads partUploads;
  private final SupportAttachmentParts parts;
  private final Clock clock;

  public SupportAttachmentService(
      SupportInquiryRepository inquiryRepository,
      SupportInquiryMessageRepository messageRepository,
      SupportInquiryAttachmentRepository attachmentRepository,
      ObjectStorage objectStorage,
      AttachmentScanDispatcher scanDispatcher,
      PartUploads partUploads,
      SupportAttachmentParts parts,
      Clock clock) {
    this.inquiryRepository = inquiryRepository;
    this.messageRepository = messageRepository;
    this.attachmentRepository = attachmentRepository;
    this.objectStorage = objectStorage;
    this.scanDispatcher = scanDispatcher;
    this.partUploads = partUploads;
    this.parts = parts;
    this.clock = clock;
  }

  @Transactional
  public SupportInquiryAttachmentResponse upload(
      StaffPrincipal principal, Long inquiryId, MultipartFile file, String messageIdInput) {
    SupportInquiry inquiry = lockOwn(principal, inquiryId);
    if (file == null || file.isEmpty()) {
      throw CustomerInput.invalid("file", FieldErrorCode.REQUIRED, "파일이 필요합니다.");
    }
    Long messageId = requesterMessage(inquiryId, principal.userId(), messageIdInput);
    String fileName = AttachmentRules.fileName(file.getOriginalFilename());
    String mediaType = AttachmentRules.mediaTypeFor(fileName, file.getContentType());
    if (file.getSize() > AttachmentRules.MAX_BYTES) {
      throw new BusinessException(ErrorCode.ATTACHMENT_TOO_LARGE);
    }
    requireRoom(inquiryId);
    byte[] content = read(file);
    AttachmentRules.requireSignatureMatches(mediaType, content);

    String key =
        "support-inquiries/"
            + inquiryId
            + "/"
            + UUID.randomUUID()
            + AttachmentRules.extension(fileName);
    objectStorage.put(key, content, mediaType);
    try {
      return register(
          principal,
          new Place(inquiry, messageId),
          new Stored(key, fileName, mediaType, content.length));
    } catch (RuntimeException e) {
      objectStorage.delete(key);
      throw e;
    }
  }

  private record Place(SupportInquiry inquiry, Long messageId) {}

  public SupportInquiryAttachmentResponse uploadParts(
      StaffPrincipal principal,
      Long inquiryId,
      MultipartFile file,
      String messageIdInput,
      long uploadId,
      String originalName) {
    partUploads.requireAssembling(PartUploads.Kind.SUPPORT_ATTACHMENT);
    requireOwn(principal, inquiryId);
    String fileName = SupportAttachmentParts.submittedName(file, originalName);
    String mediaType = AttachmentRules.mediaTypeFor(fileName, null);
    return parts.submit(
        target(principal, inquiryId),
        uploadId,
        fileName,
        mediaType,
        content -> AttachmentRules.requireSignatureMatches(mediaType, content),
        () -> lockPlace(principal, inquiryId, messageIdInput),
        (place, stored) -> register(principal, place, stored));
  }

  public PartUploads.Progress startUpload(
      StaffPrincipal principal, Long inquiryId, PartUploads.Start request) {
    partUploads.requireReceiving(PartUploads.Kind.SUPPORT_ATTACHMENT);
    requireOwn(principal, inquiryId);
    return partUploads.start(target(principal, inquiryId), request);
  }

  public PartUploads.Progress uploadProgress(
      StaffPrincipal principal, Long inquiryId, Long uploadId) {
    return partUploads.progress(target(principal, inquiryId), uploadId);
  }

  public void uploadPart(
      StaffPrincipal principal,
      Long inquiryId,
      Long uploadId,
      int index,
      InputStream body,
      long length) {
    partUploads.requireReceiving(PartUploads.Kind.SUPPORT_ATTACHMENT);
    requireOwn(principal, inquiryId);
    partUploads.receive(target(principal, inquiryId), uploadId, index, body, length);
  }

  public void cancelUpload(StaffPrincipal principal, Long inquiryId, Long uploadId) {
    partUploads.cancel(target(principal, inquiryId), uploadId);
  }

  private static PartUploads.Target target(StaffPrincipal principal, Long inquiryId) {
    return new PartUploads.Target(
        PartUploads.Kind.SUPPORT_ATTACHMENT, inquiryId, principal.userId(), null, null);
  }

  private void requireOwn(StaffPrincipal principal, Long inquiryId) {
    inquiryRepository
        .findByIdAndRequesterUserId(inquiryId, principal.userId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private SupportInquiry lockOwn(StaffPrincipal principal, Long inquiryId) {
    return inquiryRepository
        .findForUpdateByRequester(inquiryId, principal.userId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private Place lockPlace(StaffPrincipal principal, Long inquiryId, String messageIdInput) {
    SupportInquiry inquiry = lockOwn(principal, inquiryId);
    Long messageId = requesterMessage(inquiryId, principal.userId(), messageIdInput);
    requireRoom(inquiryId);
    return new Place(inquiry, messageId);
  }

  private void requireRoom(Long inquiryId) {
    if (attachmentRepository.countByInquiryIdAndUploadedByUserIdIsNotNull(inquiryId)
        >= AttachmentRules.MAX_PER_INQUIRY) {
      throw new BusinessException(ErrorCode.ATTACHMENT_LIMIT_EXCEEDED);
    }
  }

  private SupportInquiryAttachmentResponse register(
      StaffPrincipal principal, Place place, Stored stored) {
    Instant now = clock.instant();
    SupportInquiryAttachment saved =
        attachmentRepository.saveAndFlush(
            SupportInquiryAttachment.uploadedByRequester(
                place.inquiry().getId(),
                place.messageId(),
                principal.userId(),
                stored.objectKey(),
                stored.fileName(),
                stored.mediaType(),
                stored.size(),
                now));
    place.inquiry().requesterAdded(now);
    inquiryRepository.saveAndFlush(place.inquiry());
    scanDispatcher.dispatch(saved.getId());
    return SupportInquiryMapper.toAttachment(saved);
  }

  @Transactional(readOnly = true)
  public Download download(StaffPrincipal principal, Long inquiryId, Long attachmentId) {
    inquiryRepository
        .findByIdAndRequesterUserId(inquiryId, principal.userId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    SupportInquiryAttachment attachment =
        attachmentRepository
            .findVisibleToRequesterById(inquiryId, attachmentId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (attachment.getScanStatus() == ScanStatus.REJECTED) {
      throw new BusinessException(ErrorCode.ATTACHMENT_REJECTED);
    }
    if (attachment.getScanStatus() != ScanStatus.CLEAN) {
      throw new BusinessException(ErrorCode.ATTACHMENT_NOT_READY);
    }
    byte[] content =
        objectStorage
            .find(attachment.getObjectKey())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return new Download(attachment.getFileName(), attachment.getMediaType(), content);
  }

  private Long requesterMessage(Long inquiryId, Long userId, String messageIdInput) {
    if (messageIdInput == null || messageIdInput.isBlank()) {
      return null;
    }
    long messageId;
    try {
      messageId = Long.parseLong(messageIdInput.strip());
    } catch (NumberFormatException e) {
      throw CustomerInput.invalid("messageId", FieldErrorCode.TYPE_MISMATCH, "정수여야 합니다.");
    }
    return messageRepository
        .findRequesterMessage(messageId, inquiryId, userId)
        .map(message -> message.getId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static byte[] read(MultipartFile file) {
    try {
      return file.getBytes();
    } catch (IOException e) {
      throw CustomerInput.invalid("file", FieldErrorCode.INVALID_FORMAT, "파일을 읽을 수 없습니다.");
    }
  }
}
