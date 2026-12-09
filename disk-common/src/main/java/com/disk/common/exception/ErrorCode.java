package com.disk.common.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

@Getter
public enum ErrorCode {
    BAD_REQUEST(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "请求参数不合法"),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "未登录或令牌无效"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "FORBIDDEN", "无权访问该资源"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "NOT_FOUND", "资源不存在"),
    CONFLICT(HttpStatus.CONFLICT, "CONFLICT", "资源冲突"),
    PRECONDITION_FAILED(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED", "文件版本已变更，请刷新后重试"),
    PAYLOAD_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "内容大小超过限制"),
    PRECONDITION_REQUIRED(HttpStatus.PRECONDITION_REQUIRED, "PRECONDITION_REQUIRED", "缺少 If-Match 版本前置条件"),
    QUOTA_EXCEEDED(HttpStatus.INSUFFICIENT_STORAGE, "QUOTA_EXCEEDED", "存储配额不足"),
    TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", "并发请求超限，请稍后重试"),
    STORAGE_ERROR(HttpStatus.BAD_GATEWAY, "STORAGE_ERROR", "底层对象存储服务异常"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "服务器内部错误");

    private final HttpStatus httpStatus;
    private final String code;
    private final String defaultMessage;

    ErrorCode(HttpStatus httpStatus, String code, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.code = code;
        this.defaultMessage = defaultMessage;
    }
}
