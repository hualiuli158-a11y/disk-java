package com.disk.core.web;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Map<String, Object>> handleBizException(BizException ex) {
        ErrorCode ec = ex.getErrorCode();
        return ResponseEntity.status(ec.getHttpStatus())
                .body(Map.of(
                        "code", ec.getCode(),
                        "msg", ex.getMessage(),
                        "error", ex.getMessage()
                ));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidationException(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(err -> {
                    String def = err.getDefaultMessage();
                    if (def != null && def.chars().anyMatch(ch -> ch > 127)) {
                        return def;
                    }
                    return err.getField() + ": " + def;
                })
                .orElse("请求参数校验失败");
        return ResponseEntity.badRequest()
                .body(Map.of(
                        "code", ErrorCode.BAD_REQUEST.getCode(),
                        "msg", message,
                        "error", message
                ));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex) {
        log.error("Unhandled server exception", ex);
        return ResponseEntity.internalServerError()
                .body(Map.of(
                        "code", ErrorCode.INTERNAL_ERROR.getCode(),
                        "msg", ErrorCode.INTERNAL_ERROR.getDefaultMessage(),
                        "error", ErrorCode.INTERNAL_ERROR.getDefaultMessage()
                ));
    }
}
