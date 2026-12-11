package com.ysj.photorecall.common;

/**
 * 统一响应信封：{"code":0,"msg":"ok","data":{...}}。
 *
 * <p>前端只按 {@code code} 判成败，不看 HTTP 状态码 —— 与 cargo-insight 的约定保持一致，
 * 避免"HTTP 200 但业务失败"被当成成功。</p>
 */
public record ApiResponse<T>(int code, String msg, T data) {

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(0, "ok", data);
    }

    public static ApiResponse<Void> ok() {
        return new ApiResponse<>(0, "ok", null);
    }

    public static <T> ApiResponse<T> fail(ErrorCode errorCode) {
        return new ApiResponse<>(errorCode.getCode(), errorCode.getMsg(), null);
    }

    public static <T> ApiResponse<T> fail(int code, String msg) {
        return new ApiResponse<>(code, msg, null);
    }
}
