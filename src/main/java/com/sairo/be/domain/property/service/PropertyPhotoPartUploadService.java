package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.PropertyPhotoResponse;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PartUploads;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.IdempotentRequests;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class PropertyPhotoPartUploadService {

  private static final String OPERATION = "property-photo-part-upload";
  private static final String COMPLETED = "COMPLETED";
  private static final Set<ErrorCode> SETTLED =
      Set.of(ErrorCode.INVALID_TRANSITION, ErrorCode.INVALID_REQUEST);
  private static final int MAX_ASSEMBLING = 2;
  private static final int RETRY_SECONDS = 2;

  private final PartUploads uploads;
  private final PropertyPhotoService photos;
  private final IdempotentRequests idempotency;
  private final ObjectMapper mapper;
  private final Semaphore assembling = new Semaphore(MAX_ASSEMBLING);

  public PropertyPhotoPartUploadService(
      PartUploads uploads,
      PropertyPhotoService photos,
      IdempotentRequests idempotency,
      ObjectMapper mapper) {
    this.uploads = uploads;
    this.photos = photos;
    this.idempotency = idempotency;
    this.mapper = mapper;
  }

  public PartUploads.Progress start(
      StaffPrincipal principal, long propertyId, PartUploads.Start request) {
    uploads.requireReceiving(PartUploads.Kind.PROPERTY_PHOTO);
    photos.checkPartAccess(principal, propertyId);
    return uploads.start(target(principal, propertyId), request);
  }

  public PartUploads.Progress progress(StaffPrincipal principal, long propertyId, long uploadId) {
    return uploads.progress(target(principal, propertyId), uploadId);
  }

  public void receive(
      StaffPrincipal principal,
      long propertyId,
      long uploadId,
      int index,
      InputStream body,
      long length) {
    uploads.requireReceiving(PartUploads.Kind.PROPERTY_PHOTO);
    photos.checkPartAccess(principal, propertyId);
    uploads.receive(target(principal, propertyId), uploadId, index, body, length);
  }

  public void cancel(StaffPrincipal principal, long propertyId, long uploadId) {
    uploads.cancel(target(principal, propertyId), uploadId);
  }

  public PropertyPhotoResponse complete(
      StaffPrincipal principal,
      long propertyId,
      long uploadId,
      String description,
      Integer sortOrder) {
    uploads.requireReceiving(PartUploads.Kind.PROPERTY_PHOTO);
    PartUploads.Target target = target(principal, propertyId);
    if (completed(target, uploadId)) {
      return save(principal, target, uploadId, null, description, sortOrder);
    }
    if (!assembling.tryAcquire()) {
      throw BusinessException.rateLimited(RETRY_SECONDS);
    }
    try {
      byte[] original = uploads.read(target, uploadId).getBytes();
      return save(principal, target, uploadId, original, description, sortOrder);
    } catch (BusinessException failure) {
      if (SETTLED.contains(failure.getErrorCode()) && completed(target, uploadId)) {
        return save(principal, target, uploadId, null, description, sortOrder);
      }
      throw failure;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      assembling.release();
    }
  }

  private boolean completed(PartUploads.Target target, long uploadId) {
    return COMPLETED.equals(uploads.progress(target, uploadId).status());
  }

  private PropertyPhotoResponse save(
      StaffPrincipal principal,
      PartUploads.Target target,
      long uploadId,
      byte[] original,
      String description,
      Integer sortOrder) {
    JsonNode identity =
        mapper.createObjectNode().put("propertyId", target.subjectId()).put("uploadId", uploadId);
    PropertyPhotoResponse response =
        photos.finishUpload(
            principal,
            target.subjectId(),
            original,
            description,
            sortOrder,
            save ->
                idempotency.execute(
                    principal,
                    OPERATION,
                    String.valueOf(uploadId),
                    identity,
                    Long.class,
                    () -> register(target, uploadId, save)));
    if (original != null) {
      uploads.clearParts(uploadId);
    }
    return response;
  }

  private long register(PartUploads.Target target, long uploadId, Supplier<Long> save) {
    long photoId = save.get();
    uploads.finish(target, uploadId);
    return photoId;
  }

  private static PartUploads.Target target(StaffPrincipal principal, long propertyId) {
    return new PartUploads.Target(
        PartUploads.Kind.PROPERTY_PHOTO,
        propertyId,
        principal.userId(),
        principal.officeId(),
        principal.membershipId());
  }
}
