package com.papertrace.business.api;

import com.papertrace.business.service.QuestionApplicationService.QuestionServiceException;
import com.papertrace.business.service.MemberQuotaService.QuotaException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 将输入错误和内部依赖错误转换为不泄露正文的业务响应。 */
@RestControllerAdvice
public class BusinessExceptionHandler {
    /** 返回成员额度错误与可操作的提示。 */
    @ExceptionHandler(QuotaException.class)
    public ResponseEntity<BusinessErrorResponse> quotaFailure(QuotaException error) {
        String message = switch (error.code()) {
            case "member_quota_exceeded" -> "今日该操作额度已用完，将于北京时间零点重置";
            case "request_conflict" -> "该任务编号已用于不同的报告";
            default -> "暂时无法确认成员额度，请稍后重试";
        };
        return ResponseEntity.status(error.status()).body(new BusinessErrorResponse(error.code(), message));
    }

    /** 上传错误只返回安全分类。 */
    @ExceptionHandler(com.papertrace.business.service.UploadService.UploadException.class)
    public ResponseEntity<BusinessErrorResponse> uploadFailure(com.papertrace.business.service.UploadService.UploadException error) {
        return ResponseEntity.status(error.status).body(new BusinessErrorResponse(error.code, "上传未完成，不会自动重试"));
    }

    /** multipart超限或缺少文件均固定失败，不反射原文件名。 */
    @ExceptionHandler({org.springframework.web.multipart.MaxUploadSizeExceededException.class,
            org.springframework.web.multipart.support.MissingServletRequestPartException.class})
    public ResponseEntity<BusinessErrorResponse> invalidUpload(Exception error) {
        return ResponseEntity.status(400).body(new BusinessErrorResponse("invalid_upload", "PDF必须非空且不超过10MB"));
    }

    /** 处理请求字段校验失败。 */
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<BusinessErrorResponse> invalidRequest(Exception error) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new BusinessErrorResponse("invalid_request", "请求字段无效"));
    }

    /** 处理 Python 内部服务不可用或响应结构错误。 */
    @ExceptionHandler(QuestionServiceException.class)
    public ResponseEntity<BusinessErrorResponse> internalService(QuestionServiceException error) {
        return ResponseEntity.status(error.httpStatus())
                .body(new BusinessErrorResponse(error.code(), "请求未完成；不会自动重试，已发送请求可能计费", error.usage()));
    }
}
