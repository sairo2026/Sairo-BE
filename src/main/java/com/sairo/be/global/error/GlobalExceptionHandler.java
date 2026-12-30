package com.sairo.be.global.error;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.support.LockConflicts;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.SecurityEventLog;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.MismatchedInputException;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

  private static final String OBJECT_NOT_IN_PREREQUISITE_STATE = "55000";
  private static final String VISIT_CONTROLLERS = "com.sairo.be.domain.visit.controller";
  private static final int MAX_CAUSE_DEPTH = 32;
  private static final long OUTAGE_RETRY_AFTER_SECONDS = 5;
  private static final java.util.Set<String> NOT_PROCESSED_SQL_STATES =
      java.util.Set.of("08001", "08004", "53300", "57P03");

  @ExceptionHandler(BusinessException.class)
  public ResponseEntity<ErrorResponse> handleBusinessException(
      BusinessException exception, HttpServletRequest request) {
    if (exception.getErrorCode() == ErrorCode.SELF_APPROVAL_FORBIDDEN) {
      SecurityEventLog.of(SecurityEventLog.Type.SELF_APPROVAL_DENIED)
          .route(SecurityEventLog.routeOf(request))
          .log();
    }
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.status(exception.getErrorCode().getStatus());
    Object retryAfter = exception.getDetails().get("retryAfterSeconds");
    if (retryAfter != null && !Boolean.FALSE.equals(exception.getErrorCode().retryable())) {
      builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
    }
    return builder.body(ErrorResponse.of(exception, TraceIds.currentOrNew()));
  }

  @ExceptionHandler(MailDeliveryException.class)
  public ResponseEntity<ErrorResponse> handleMailDelivery(MailDeliveryException exception) {
    log.warn("메일 발송 거절 permanent={} code={}", exception.isPermanent(), exception.code());
    return respond(ErrorCode.EMAIL_DELIVERY_UNAVAILABLE);
  }

  @ExceptionHandler(AuthenticationException.class)
  public ResponseEntity<ErrorResponse> handleAuthentication(AuthenticationException exception) {
    return respond(ErrorCode.UNAUTHENTICATED);
  }

  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<ErrorResponse> handleAccessDenied(AccessDeniedException exception) {
    return respond(ErrorCode.FORBIDDEN);
  }

  @ExceptionHandler(ConstraintViolationException.class)
  public ResponseEntity<ErrorResponse> handleConstraintViolation(
      ConstraintViolationException exception) {
    List<FieldErrorItem> items = new ArrayList<>();
    for (ConstraintViolation<?> violation : exception.getConstraintViolations()) {
      items.add(
          new FieldErrorItem(
              violation.getPropertyPath().toString(),
              FieldErrorCode.INVALID_VALUE,
              violation.getMessage()));
    }
    return respond(BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, items));
  }

  /**
   * DB 규칙(트리거)이 현재 상태를 이유로 거절한 경우(SQLSTATE 55000)는 서버 오류가 아니라 상태 충돌이다. 예: 중지된 특별 발급에 대상 제안을 넣는 경우.
   * 그 밖의 DB 오류는 기존대로 500으로 처리한다.
   */
  @ExceptionHandler(DataAccessException.class)
  public ResponseEntity<ErrorResponse> handleDataAccess(DataAccessException exception) {
    Throwable cause = exception;
    for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cause instanceof SQLException sql
          && OBJECT_NOT_IN_PREREQUISITE_STATE.equals(sql.getSQLState())) {
        log.warn(
            "DB 규칙이 현재 상태를 이유로 거절했다. traceId={} sqlState={}",
            TraceIds.currentOrNew(),
            OBJECT_NOT_IN_PREREQUISITE_STATE);
        return respond(ErrorCode.INVALID_TRANSITION);
      }
      cause = cause.getCause();
    }
    String traceId = TraceIds.currentOrNew();
    if (locksVisitSchedule() && LockConflicts.isLockConflict(exception)) {
      log.warn(
          "방문 잠금이 다른 처리와 겹쳤다. traceId={} sqlState={}", traceId, LogMasking.sqlState(exception));
      return respond(ErrorCode.VERSION_CONFLICT);
    }
    if (isDatabaseUnavailable(exception)) {
      return databaseUnavailable(traceId, exception);
    }
    log.error(
        "DB 처리 실패. traceId={} failureType={} sqlState={}",
        traceId,
        exception.getClass().getSimpleName(),
        LogMasking.sqlState(exception));
    return internalError(traceId);
  }

  @ExceptionHandler(TransactionException.class)
  public ResponseEntity<ErrorResponse> handleTransaction(TransactionException exception) {
    String traceId = TraceIds.currentOrNew();
    if (isDatabaseUnavailable(exception)) {
      return databaseUnavailable(traceId, exception);
    }
    log.error("트랜잭션 처리 실패. traceId={}", traceId, exception);
    return internalError(traceId);
  }

  private ResponseEntity<ErrorResponse> databaseUnavailable(String traceId, Throwable exception) {
    log.error(
        "DB 연결 또는 응답 장애. traceId={} failureType={} sqlState={}",
        traceId,
        exception.getClass().getSimpleName(),
        LogMasking.sqlState(exception));
    if (!isSafeMethod()) {
      return ResponseEntity.status(ErrorCode.SERVICE_UNAVAILABLE.getStatus())
          .body(
              new ErrorResponse(
                  ErrorCode.SERVICE_UNAVAILABLE.name(),
                  isOneTimePath()
                      ? "일시적인 장애로 처리하지 못했습니다. 이 화면을 새로고침하지 말고 처음부터 다시 시작해 주세요."
                      : "일시적인 장애로 처리 결과를 확인하지 못했습니다. 같은 요청을 반복하기 전에 처리 결과를 먼저 확인해 주세요.",
                  traceId,
                  null,
                  List.of(),
                  Map.of()));
    }
    return respond(
        BusinessException.withDetails(
            ErrorCode.SERVICE_UNAVAILABLE,
            Map.of("retryAfterSeconds", OUTAGE_RETRY_AFTER_SECONDS)));
  }

  private static boolean locksVisitSchedule() {
    return org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
            instanceof org.springframework.web.context.request.ServletRequestAttributes attributes
        && attributes.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE)
            instanceof HandlerMethod handler
        && (handler.hasMethodAnnotation(VisitLockConflict.class)
            || handler.getBeanType().getPackageName().equals(VISIT_CONTROLLERS));
  }

  private static boolean isOneTimePath() {
    if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
        instanceof org.springframework.web.context.request.ServletRequestAttributes attributes) {
      String path = attributes.getRequest().getRequestURI();
      return path != null && (path.endsWith("/callback") || path.contains("/raw-access-grants/"));
    }
    return false;
  }

  private static boolean isSafeMethod() {
    if (isOneTimePath()) {
      return false;
    }
    if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
        instanceof org.springframework.web.context.request.ServletRequestAttributes attributes) {
      String method = attributes.getRequest().getMethod();
      return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
    }
    return false;
  }

  static boolean isDatabaseUnavailable(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cause instanceof CannotCreateTransactionException
          || cause instanceof CannotGetJdbcConnectionException
          || cause instanceof SQLTransientConnectionException) {
        return true;
      }
      if (cause instanceof SQLException sql
          && sql.getSQLState() != null
          && NOT_PROCESSED_SQL_STATES.contains(sql.getSQLState())) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ErrorResponse> handleUnexpected(Exception exception) {
    String traceId = TraceIds.currentOrNew();
    log.error("예상하지 못한 오류. traceId={}", traceId, exception);
    return internalError(traceId);
  }

  private ResponseEntity<ErrorResponse> internalError(String traceId) {
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
        .body(
            ErrorResponse.of(
                ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.getMessage(), traceId));
  }

  @Override
  protected ResponseEntity<Object> handleExceptionInternal(
      Exception exception,
      Object body,
      HttpHeaders headers,
      HttpStatusCode statusCode,
      WebRequest request) {
    if (statusCode.value() == HttpStatus.CONTENT_TOO_LARGE.value()
        && request.getDescription(false).startsWith("uri=/api/support-inquiries/")) {
      return ResponseEntity.status(ErrorCode.ATTACHMENT_TOO_LARGE.getStatus())
          .body(
              ErrorResponse.of(
                  ErrorCode.ATTACHMENT_TOO_LARGE,
                  ErrorCode.ATTACHMENT_TOO_LARGE.getMessage(),
                  TraceIds.currentOrNew()));
    }
    if (statusCode.value() == HttpStatus.CONTENT_TOO_LARGE.value()
        && request.getDescription(false).startsWith("uri=/api/contracts/")) {
      return ResponseEntity.status(HttpStatus.BAD_REQUEST)
          .body(
              ErrorResponse.of(
                  BusinessException.withFieldErrors(
                      ErrorCode.INVALID_REQUEST,
                      List.of(
                          new FieldErrorItem(
                              "file", FieldErrorCode.OUT_OF_RANGE, "파일은 20MB까지 올릴 수 있습니다."))),
                  TraceIds.currentOrNew()));
    }
    ErrorCode errorCode = errorCodeFor(statusCode);
    ErrorResponse response =
        ErrorResponse.of(errorCode, errorCode.getMessage(), TraceIds.currentOrNew());
    return ResponseEntity.status(statusCode).headers(headers).body(response);
  }

  @Override
  protected ResponseEntity<Object> handleMethodArgumentNotValid(
      MethodArgumentNotValidException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    List<FieldErrorItem> items = new ArrayList<>();
    for (FieldError fieldError : exception.getBindingResult().getFieldErrors()) {
      items.add(FieldErrorMapper.fromFieldError(fieldError));
    }
    return invalidRequest(items);
  }

  @Override
  protected ResponseEntity<Object> handleHandlerMethodValidationException(
      HandlerMethodValidationException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    List<FieldErrorItem> items = new ArrayList<>();
    exception
        .getParameterValidationResults()
        .forEach(
            result -> {
              String parameter =
                  result.getMethodParameter().getParameterName() == null
                      ? "parameter"
                      : result.getMethodParameter().getParameterName();
              result
                  .getResolvableErrors()
                  .forEach(
                      error ->
                          items.add(
                              FieldErrorMapper.fromResolvable(
                                  parameter, error, result.getArgument())));
            });
    return invalidRequest(items);
  }

  @Override
  protected ResponseEntity<Object> handleHttpMessageNotReadable(
      HttpMessageNotReadableException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    List<FieldErrorItem> items = new ArrayList<>();
    extractFieldError(exception.getCause()).ifPresent(items::add);
    return invalidRequest(items);
  }

  @Override
  protected ResponseEntity<Object> handleMissingServletRequestParameter(
      MissingServletRequestParameterException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    return invalidRequest(
        List.of(
            new FieldErrorItem(
                exception.getParameterName(), FieldErrorCode.REQUIRED, "필수 파라미터입니다.")));
  }

  @Override
  protected ResponseEntity<Object> handleTypeMismatch(
      org.springframework.beans.TypeMismatchException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    String field =
        exception instanceof MethodArgumentTypeMismatchException mismatch
            ? mismatch.getName()
            : exception.getPropertyName();
    return invalidRequest(
        List.of(
            new FieldErrorItem(
                field == null ? "parameter" : field,
                FieldErrorCode.TYPE_MISMATCH,
                "값의 형식이 올바르지 않습니다.")));
  }

  private ResponseEntity<Object> invalidRequest(List<FieldErrorItem> items) {
    BusinessException exception =
        BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, items);
    return ResponseEntity.status(ErrorCode.INVALID_REQUEST.getStatus())
        .body(ErrorResponse.of(exception, TraceIds.currentOrNew()));
  }

  private ResponseEntity<ErrorResponse> respond(ErrorCode errorCode) {
    return respond(new BusinessException(errorCode));
  }

  private ResponseEntity<ErrorResponse> respond(BusinessException exception) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.status(exception.getErrorCode().getStatus());
    Object retryAfter = exception.getDetails().get("retryAfterSeconds");
    if (retryAfter != null && !Boolean.FALSE.equals(exception.getErrorCode().retryable())) {
      builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
    }
    return builder.body(ErrorResponse.of(exception, TraceIds.currentOrNew()));
  }

  private ErrorCode errorCodeFor(HttpStatusCode statusCode) {
    int value = statusCode.value();
    if (value == HttpStatus.NOT_FOUND.value()) {
      return ErrorCode.RESOURCE_NOT_FOUND;
    }
    if (value == HttpStatus.CONTENT_TOO_LARGE.value()) {
      return ErrorCode.FILE_TOO_LARGE;
    }
    if (statusCode.is5xxServerError()) {
      return ErrorCode.INTERNAL_ERROR;
    }
    return ErrorCode.INVALID_REQUEST;
  }

  private Optional<FieldErrorItem> extractFieldError(Throwable cause) {
    if (!(cause instanceof MismatchedInputException mismatchedInputException)) {
      return Optional.empty();
    }
    List<JacksonException.Reference> path = mismatchedInputException.getPath();
    if (path.isEmpty()) {
      return Optional.empty();
    }
    String field = path.get(path.size() - 1).getPropertyName();
    if (field == null) {
      return Optional.empty();
    }
    if (cause instanceof InvalidFormatException invalidFormatException) {
      return Optional.of(
          new FieldErrorItem(
              field,
              FieldErrorCode.NOT_ALLOWED,
              "허용되지 않는 값입니다: " + invalidFormatException.getValue()));
    }
    return Optional.of(
        new FieldErrorItem(field, FieldErrorCode.TYPE_MISMATCH, "요청 형식이 올바르지 않습니다."));
  }
}
