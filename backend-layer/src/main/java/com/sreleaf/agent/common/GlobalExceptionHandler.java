package com.sreleaf.agent.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sreleaf.agent.ratelimit.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ObjectMapper objectMapper;

    public GlobalExceptionHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Result<Void>> handleBusinessException(BusinessException ex,
                                                                HttpServletRequest request,
                                                                HttpServletResponse response) throws IOException {
        HttpStatus status = HttpStatus.resolve(ex.getCode());
        if (status == null || !status.isError()) {
            status = HttpStatus.BAD_REQUEST;
        }
        return respondError(status, ex.getCode(), ex.getMessage(), request, response);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Result<Void>> handleIllegalArgumentException(IllegalArgumentException ex,
                                                                       HttpServletRequest request,
                                                                       HttpServletResponse response) throws IOException {
        return respondError(HttpStatus.BAD_REQUEST, HttpStatus.BAD_REQUEST.value(), ex.getMessage(), request, response);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<Result<Void>> handleBadRequestException(Exception ex,
                                                                  HttpServletRequest request,
                                                                  HttpServletResponse response) throws IOException {
        return respondError(HttpStatus.BAD_REQUEST, HttpStatus.BAD_REQUEST.value(), "请求参数格式错误或缺少必要参数", request, response);
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<Result<Void>> handleDuplicateKeyException(DuplicateKeyException ex,
                                                                    HttpServletRequest request,
                                                                    HttpServletResponse response) throws IOException {
        logger.warn("Duplicate key conflict: {}", ex.getMessage());
        return respondError(HttpStatus.CONFLICT, HttpStatus.CONFLICT.value(), "数据已存在，请勿重复提交", request, response);
    }

    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<Result<Void>> handleRateLimitExceeded(RateLimitExceededException ex,
                                                                HttpServletRequest request,
                                                                HttpServletResponse response) throws IOException {
        logger.warn("Rate limit exceeded: dimension={}, retryAfterMs={}, currentRpm={}, currentTpm={}",
                ex.getDimension(), ex.getRetryAfterMs(), ex.getCurrentRpm(), ex.getCurrentTpm());
        Map<String, String> extraHeaders = Map.of(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()));
        return respondError(
                HttpStatus.TOO_MANY_REQUESTS,
                HttpStatus.TOO_MANY_REQUESTS.value(),
                ex.getMessage(),
                request,
                response,
                extraHeaders
        );
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException ex,
                                                                    HttpServletRequest request,
                                                                    HttpServletResponse response) throws IOException {
        return respondError(HttpStatus.PAYLOAD_TOO_LARGE, HttpStatus.PAYLOAD_TOO_LARGE.value(),
                "上传文件大小超出限制（最大支持 20MB）", request, response);
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleAsyncRequestNotUsable(AsyncRequestNotUsableException ex) {
        logger.debug("SSE client disconnected before response completed: {}", ex.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnexpectedException(Exception ex,
                                                                  HttpServletRequest request,
                                                                  HttpServletResponse response) throws IOException {
        logger.error("Unhandled server exception", ex);
        return respondError(HttpStatus.INTERNAL_SERVER_ERROR, HttpStatus.INTERNAL_SERVER_ERROR.value(), "服务器内部错误，请稍后重试", request, response);
    }

    private ResponseEntity<Result<Void>> respondError(HttpStatus status,
                                                      int code,
                                                      String message,
                                                      HttpServletRequest request,
                                                      HttpServletResponse response) throws IOException {
        return respondError(status, code, message, request, response, Map.of());
    }

    private ResponseEntity<Result<Void>> respondError(HttpStatus status,
                                                      int code,
                                                      String message,
                                                      HttpServletRequest request,
                                                      HttpServletResponse response,
                                                      Map<String, String> extraHeaders) throws IOException {
        request.removeAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE);
        Result<Void> body = Result.fail(code, message);

        String accept = request.getHeader(HttpHeaders.ACCEPT);
        boolean acceptsJson = accept == null || accept.isBlank()
                || accept.contains(MediaType.ALL_VALUE)
                || accept.contains(MediaType.APPLICATION_JSON_VALUE);

        if (!acceptsJson) {
            if (!response.isCommitted()) {
                response.setStatus(status.value());
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                extraHeaders.forEach(response::setHeader);
                response.getWriter().write(objectMapper.writeValueAsString(body));
                response.getWriter().flush();
            }
            return null;
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        extraHeaders.forEach(builder::header);
        return builder.body(body);
    }
}
