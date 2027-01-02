package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.dto.response.PropertyPhotoResponse;
import com.sairo.be.domain.property.service.PropertyPhotoPartUploadService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PartUploads;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/properties/{propertyId}/photo-uploads")
@Tag(name = "PROPERTY")
public class PropertyPhotoPartUploadController {

  public record PhotoRegistration(String description, Integer sortOrder) {}

  private final PropertyPhotoPartUploadService uploads;

  public PropertyPhotoPartUploadController(PropertyPhotoPartUploadService uploads) {
    this.uploads = uploads;
  }

  @Operation(
      summary = "매물 사진 나눠 올리기 시작",
      description = "같은 사람이 같은 사진으로 다시 부르면 진행 중인 올리기를 돌려준다. 1시간 동안 조각이 오지 않으면 받은 조각을 지운다.")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public PartUploads.Progress start(
      @PathVariable long propertyId,
      @RequestBody PartUploads.Start request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return uploads.start(principal, propertyId, request);
  }

  @Operation(summary = "매물 사진 조각 하나 보내기", description = "0부터 시작하며 같은 조각을 다시 보내도 된다.")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @PutMapping(
      path = "/{uploadId}/parts/{index}",
      consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void receive(
      @PathVariable long propertyId,
      @PathVariable long uploadId,
      @PathVariable int index,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpServletRequest request) {
    try {
      uploads.receive(
          principal,
          propertyId,
          uploadId,
          index,
          request.getInputStream(),
          request.getContentLengthLong());
    } catch (IOException e) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
  }

  @Operation(summary = "매물 사진 나눠 올리기 상태")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @GetMapping("/{uploadId}")
  public PartUploads.Progress progress(
      @PathVariable long propertyId,
      @PathVariable long uploadId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return uploads.progress(principal, propertyId, uploadId);
  }

  @Operation(summary = "매물 사진 나눠 올리기 취소", description = "등록한 사진은 지우지 않는다.")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @DeleteMapping("/{uploadId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void cancel(
      @PathVariable long propertyId,
      @PathVariable long uploadId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    uploads.cancel(principal, propertyId, uploadId);
  }

  @Operation(
      summary = "나눠 올린 매물 사진 등록",
      description = "응답을 받지 못했으면 24시간 안에 다시 부른다. 새 사진을 만들지 않고 이미 등록한 사진을 돌려준다.")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @PostMapping("/{uploadId}/complete")
  @ResponseStatus(HttpStatus.CREATED)
  public PropertyPhotoResponse complete(
      @PathVariable long propertyId,
      @PathVariable long uploadId,
      @RequestBody PhotoRegistration request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return uploads.complete(
        principal, propertyId, uploadId, request.description(), request.sortOrder());
  }
}
