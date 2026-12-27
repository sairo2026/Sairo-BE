package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.dto.response.PropertyPhotoResponse;
import com.sairo.be.domain.property.service.PropertyPhotoUploadService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@RestController
@RequestMapping("/api/properties/{propertyId}/photos/uploads")
@Tag(name = "PROPERTY")
public class PropertyPhotoUploadController {
  private static final int MAX_METADATA = 8192;
  private final PropertyPhotoUploadService uploads;
  private final ObjectMapper mapper;

  public PropertyPhotoUploadController(PropertyPhotoUploadService uploads, ObjectMapper mapper) {
    this.uploads = uploads;
    this.mapper = mapper;
  }

  @Operation(
      summary = "매물 사진 조각 전송",
      description =
          "4,000,001~10,485,760바이트 원본을 3MiB씩 0부터 순서대로 보낸다. 같은 사진은 동일한 소문자 UUID v4 키를 쓴다. 첫 조각부터"
              + " 180초 안에 완료한다.",
      requestBody =
          @RequestBody(
              required = true,
              content =
                  @Content(
                      mediaType = "application/octet-stream",
                      schema = @Schema(type = "string", format = "binary"))))
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @PostMapping(path = "/parts/{index}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void part(
      @PathVariable long propertyId,
      @PathVariable int index,
      @RequestParam int size,
      @RequestHeader(IdempotentRequests.HEADER) String key,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpServletRequest request) {
    String session = session(request);
    try {
      uploads.part(
          principal,
          propertyId,
          session,
          key,
          index,
          size,
          request.getInputStream(),
          request.getContentLengthLong());
    } catch (IOException e) {
      uploads.cancel(principal, propertyId, session, key);
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
  }

  public record PhotoCompletion(int size, String sha256, String description, Integer sortOrder) {}

  @Operation(
      summary = "매물 사진 원본 검증 및 등록",
      description =
          "sha256은 원본의 소문자 64자리 16진수다. 응답 유실 시 동일 세션·키·내용으로 24시간 이내에 다시 요청하면 기존 사진을 조회한다.",
      requestBody =
          @RequestBody(
              required = true,
              content =
                  @Content(
                      mediaType = "application/json",
                      schema = @Schema(implementation = PhotoCompletion.class))))
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @PostMapping(path = "/complete", consumes = MediaType.APPLICATION_JSON_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  public PropertyPhotoResponse complete(
      @PathVariable long propertyId,
      @RequestHeader(IdempotentRequests.HEADER) String key,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpServletRequest request) {
    String session = session(request);
    JsonNode body;
    try {
      byte[] bytes = request.getInputStream().readNBytes(MAX_METADATA + 1);
      body = bytes.length > MAX_METADATA ? null : mapper.readTree(bytes);
    } catch (IOException | JacksonException e) {
      uploads.cancel(principal, propertyId, session, key);
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return uploads.complete(principal, propertyId, session, key, body);
  }

  @Operation(summary = "매물 사진의 미완료 전송 취소", description = "확정된 사진은 삭제하지 않는다.")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @PostMapping("/cancel")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void cancel(
      @PathVariable long propertyId,
      @RequestHeader(IdempotentRequests.HEADER) String key,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpServletRequest request) {
    uploads.cancel(principal, propertyId, session(request), key);
  }

  private static String session(HttpServletRequest request) {
    var session = request.getSession(false);
    if (session == null) {
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    }
    return session.getId();
  }
}
