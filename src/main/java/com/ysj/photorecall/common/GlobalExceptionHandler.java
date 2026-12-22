package com.ysj.photorecall.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/**
 * 全局异常处理：把异常统一转成 {@code {code,msg,data}} 信封。
 *
 * <p>HTTP 状态码统一 200，成败只看 {@code code} —— 前端不写两套判断逻辑。</p>
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BizException.class)
    public ApiResponse<Void> handleBiz(BizException e) {
        log.warn("[业务异常] code={} msg={}", e.getErrorCode().getCode(), e.getMessage());
        return ApiResponse.fail(e.getErrorCode().getCode(), e.getMessage());
    }

    /** @Valid 校验失败：取第一条字段错误信息，不要把整个堆栈丢给前端。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ApiResponse<Void> handleValid(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .orElse(ErrorCode.PARAM_INVALID.getMsg());
        return ApiResponse.fail(ErrorCode.PARAM_INVALID.getCode(), msg);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ApiResponse<Void> handleUploadSize(MaxUploadSizeExceededException e) {
        return ApiResponse.fail(ErrorCode.LIMIT_EXCEEDED.getCode(), "分片体积超出上限");
    }

    /**
     * 请求体读不出来：坏 JSON、非对象 JSON（如 {@code []}）、空 body 但参数必填等。
     *
     * <p>口径与 {@link #handleValid} 一致（4001 参数不合法）而不是落到下面的 5000：
     * 这是客户端把 body 写错了，不是服务端异常（CR MINOR-4）。</p>
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ApiResponse<Void> handleNotReadable(HttpMessageNotReadableException e) {
        return ApiResponse.fail(ErrorCode.PARAM_INVALID.getCode(), "请求体格式不正确");
    }

    /**
     * Content-Type 不是 JSON（例如 {@code text/plain}）：同属「客户端没按接口约定发请求」，
     * 统一 4001，同样不落到 5000（CR MINOR-4）。
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ApiResponse<Void> handleMediaType(HttpMediaTypeNotSupportedException e) {
        return ApiResponse.fail(ErrorCode.PARAM_INVALID.getCode(), "请求体格式不正确，请使用 application/json");
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.OK)
    public ApiResponse<Void> handleOthers(Exception e) {
        // 未预期异常只记日志、不回细节：避免把内部实现暴露给客户端
        log.error("[未预期异常]", e);
        return ApiResponse.fail(5000, "服务异常，请稍后再试");
    }
}
