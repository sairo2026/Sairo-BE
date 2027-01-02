package com.sairo.be.domain.office.service;

import com.sairo.be.domain.legal.service.LegalNoticeCatalog.LegalNotice;
import com.sairo.be.domain.legal.service.LegalNoticeService;
import com.sairo.be.domain.office.dto.response.OfficeRegistrationEvidenceResponse;
import com.sairo.be.domain.office.entity.EvidenceType;
import com.sairo.be.domain.office.entity.OfficeRegistration;
import com.sairo.be.domain.office.entity.RegistrationStatus;
import com.sairo.be.domain.office.repository.OfficeRegistrationRecordRepository;
import com.sairo.be.domain.office.repository.OfficeRegistrationRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.PartUploads;
import com.sairo.be.global.support.TokenGenerator;
import com.sairo.be.global.support.UploadedFileScan;
import com.sairo.be.global.support.UploadedFileScan.UploadedFile;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Slf4j
@Profile("!migrate")
@Service
public class EvidenceSubmissionService {

  private final OfficeRegistrationRepository registrationRepository;
  private final OfficeRegistrationRecordRepository recordRepository;
  private final EvidenceFileValidator validator;
  private final EvidenceCommitService commitService;
  private final ObjectStorage objectStorage;
  private final TokenGenerator tokenGenerator;
  private final LegalNoticeService legalNoticeService;
  private final PartUploads partUploads;
  private final UploadedFileScan fileScan;

  public EvidenceSubmissionService(
      OfficeRegistrationRepository registrationRepository,
      OfficeRegistrationRecordRepository recordRepository,
      EvidenceFileValidator validator,
      EvidenceCommitService commitService,
      ObjectStorage objectStorage,
      TokenGenerator tokenGenerator,
      LegalNoticeService legalNoticeService,
      PartUploads partUploads,
      UploadedFileScan fileScan) {
    this.registrationRepository = registrationRepository;
    this.recordRepository = recordRepository;
    this.validator = validator;
    this.commitService = commitService;
    this.objectStorage = objectStorage;
    this.tokenGenerator = tokenGenerator;
    this.legalNoticeService = legalNoticeService;
    this.partUploads = partUploads;
    this.fileScan = fileScan;
  }

  public OfficeRegistrationEvidenceResponse submit(
      Long userId,
      Long registrationId,
      List<String> typeNames,
      List<MultipartFile> submittedFiles,
      List<Long> uploadIds,
      String noticeItemCode,
      String noticeVersion,
      String noticeContentHash) {
    boolean parted = uploadIds != null && !uploadIds.isEmpty();
    if (parted) {
      partUploads.requireAssembling(PartUploads.Kind.REGISTRATION_EVIDENCE);
    }
    OfficeRegistration registration = accepting(userId, registrationId);
    LegalNotice legalNotice =
        registration.getStatus() == RegistrationStatus.DRAFT
                || registration.getStatus() == RegistrationStatus.SUPPLEMENT_REQUESTED
            ? legalNoticeService.requireOfficeRegistrationSubmission(
                userId, registrationId, noticeItemCode, noticeVersion, noticeContentHash)
            : null;

    if (parted && submittedFiles != null && !submittedFiles.isEmpty()) {
      throw invalid("uploadId", FieldErrorCode.NOT_ALLOWED, "file과 uploadId 중 하나만 보내야 합니다.");
    }
    if (parted && uploadIds.stream().distinct().count() != uploadIds.size()) {
      throw invalid("uploadId", FieldErrorCode.INVALID_VALUE, "같은 파일을 두 번 보낼 수 없습니다.");
    }
    List<EvidenceType> types = parseTypes(typeNames, parted ? uploadIds : submittedFiles);
    requireComplete(registration, types);
    if (!parted) {
      return store(userId, registrationId, types, submittedFiles, legalNotice);
    }
    PartUploads.Target target = target(userId, registrationId);
    OfficeRegistrationEvidenceResponse response =
        partUploads.assemble(
            target, uploadIds, files -> store(userId, registrationId, types, files, legalNotice));
    uploadIds.forEach(id -> finish(target, id));
    return response;
  }

  private OfficeRegistrationEvidenceResponse store(
      Long userId,
      Long registrationId,
      List<EvidenceType> types,
      List<MultipartFile> files,
      LegalNotice legalNotice) {
    Map<EvidenceType, EvidenceFileValidator.ValidatedFile> validated =
        new EnumMap<>(EvidenceType.class);
    for (int i = 0; i < types.size(); i++) {
      validated.put(types.get(i), validator.validate(types.get(i), files.get(i)));
    }
    fileScan.requireClean(
        validated.entrySet().stream()
            .map(
                entry ->
                    new UploadedFile(
                        "evidenceType." + entry.getKey().name(),
                        entry.getValue().contentType(),
                        entry.getValue().content()))
            .toList());

    Map<EvidenceType, String> uploaded = new EnumMap<>(EvidenceType.class);
    AtomicBoolean committing = new AtomicBoolean();
    try {
      validated.forEach(
          (type, file) -> {
            String key =
                "office-registration/%d/%s.%s"
                    .formatted(registrationId, tokenGenerator.randomToken(16), file.extension());
            objectStorage.put(key, file.content(), file.contentType());
            uploaded.put(type, key);
          });
      return commitService.commit(userId, registrationId, uploaded, legalNotice, committing);
    } catch (RuntimeException e) {
      if (committing.get()) {
        log.error(
            "증빙 제출의 커밋 여부를 확인할 수 없어 파일을 남깁니다. registrationId={} failureType={}",
            registrationId,
            e.getClass().getSimpleName());
      } else {
        uploaded.values().forEach(objectStorage::delete);
      }
      throw e;
    }
  }

  private void finish(PartUploads.Target target, long uploadId) {
    try {
      partUploads.finish(target, uploadId);
      partUploads.clearParts(uploadId);
    } catch (RuntimeException e) {
      log.warn(
          "제출한 증빙의 조각을 정리하지 못했습니다. uploadId={} failureType={}",
          uploadId,
          e.getClass().getSimpleName());
    }
  }

  public PartUploads.Progress startUpload(
      Long userId, Long registrationId, PartUploads.Start request) {
    partUploads.requireReceiving(PartUploads.Kind.REGISTRATION_EVIDENCE);
    accepting(userId, registrationId);
    return partUploads.start(target(userId, registrationId), request);
  }

  public PartUploads.Progress uploadProgress(Long userId, Long registrationId, Long uploadId) {
    return partUploads.progress(target(userId, registrationId), uploadId);
  }

  public void uploadPart(
      Long userId, Long registrationId, Long uploadId, int index, InputStream body, long length) {
    partUploads.requireReceiving(PartUploads.Kind.REGISTRATION_EVIDENCE);
    accepting(userId, registrationId);
    partUploads.receive(target(userId, registrationId), uploadId, index, body, length);
  }

  public void cancelUpload(Long userId, Long registrationId, Long uploadId) {
    partUploads.cancel(target(userId, registrationId), uploadId);
  }

  private static PartUploads.Target target(Long userId, Long registrationId) {
    return new PartUploads.Target(
        PartUploads.Kind.REGISTRATION_EVIDENCE, registrationId, userId, null, null);
  }

  private OfficeRegistration accepting(Long userId, Long registrationId) {
    OfficeRegistration registration =
        registrationRepository
            .findById(registrationId)
            .filter(found -> found.getApplicantUserId().equals(userId))
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!registration.acceptsEvidence()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return registration;
  }

  private List<EvidenceType> parseTypes(List<String> typeNames, List<?> files) {
    if (typeNames == null
        || files == null
        || typeNames.isEmpty()
        || typeNames.size() != files.size()) {
      throw invalid("file", FieldErrorCode.INVALID_VALUE, "evidenceType과 파일은 한 쌍씩 보내야 합니다.");
    }
    List<EvidenceType> types = new ArrayList<>();
    Set<EvidenceType> seen = EnumSet.noneOf(EvidenceType.class);
    for (String name : typeNames) {
      EvidenceType type;
      try {
        type = EvidenceType.valueOf(name == null ? "" : name.strip());
      } catch (IllegalArgumentException e) {
        throw invalid("evidenceType", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 증빙 종류입니다.");
      }
      if (!seen.add(type)) {
        throw invalid(
            "evidenceType." + type.name(), FieldErrorCode.INVALID_VALUE, "같은 종류를 두 번 보낼 수 없습니다.");
      }
      types.add(type);
    }
    return types;
  }

  private void requireComplete(OfficeRegistration registration, List<EvidenceType> submitted) {
    Set<EvidenceType> present = EnumSet.noneOf(EvidenceType.class);
    present.addAll(submitted);
    if (registration.getStatus() == RegistrationStatus.SUPPLEMENT_REQUESTED) {
      present.addAll(
          recordRepository
              .evidenceKeys(registration.getId(), registration.getCurrentRevisionNo())
              .keySet());
    }
    List<FieldErrorItem> missing = new ArrayList<>();
    for (EvidenceType required : EvidenceType.requiredFor(registration.getEntityType())) {
      if (!present.contains(required)) {
        missing.add(
            new FieldErrorItem(
                "evidenceType." + required.name(), FieldErrorCode.REQUIRED, "필수 증빙이 빠졌습니다."));
      }
    }
    if (!missing.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, missing);
    }
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
