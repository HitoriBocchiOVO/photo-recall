package com.ysj.photorecall.common;

/**
 * 业务异常。Controller 里只管抛，统一由 {@link GlobalExceptionHandler} 转成信封。
 *
 * <p>约定：任何"用户能看懂的原因"都用它抛，不要返回 null 让调用方猜。</p>
 */
public class BizException extends RuntimeException {

    private final ErrorCode errorCode;

    public BizException(ErrorCode errorCode) {
        super(errorCode.getMsg());
        this.errorCode = errorCode;
    }

    public BizException(ErrorCode errorCode, String detail) {
        super(detail == null || detail.isBlank() ? errorCode.getMsg() : detail);
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public static BizException param(String detail) {
        return new BizException(ErrorCode.PARAM_INVALID, detail);
    }

    public static BizException notImplemented() {
        return new BizException(ErrorCode.NOT_IMPLEMENTED);
    }
}
