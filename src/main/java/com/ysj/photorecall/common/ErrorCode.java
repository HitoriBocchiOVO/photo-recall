package com.ysj.photorecall.common;

/**
 * 错误码表。与 03-API 接口清单里的错误码逐条对应，改这里就要改文档。
 *
 * <p>分段：4xxx 客户端错误（参数 / 超限 / 鉴权），5xxx 服务端或外部依赖错误。</p>
 */
public enum ErrorCode {

    /** 参数不合法，客户端不该重试。 */
    PARAM_INVALID(4001, "参数不合法"),
    /** 超出单次上限（>200 张 / 分片 >50），提示分批。 */
    LIMIT_EXCEEDED(4003, "超出单次上限"),
    /** deviceToken 失效，需重新 register。 */
    UNAUTHORIZED(4010, "设备令牌无效"),
    /** 对象存储写入失败，保留会话稍后续传。 */
    STORAGE_FAILED(5001, "对象存储写入失败"),
    /** 预计算未就绪且无兜底数据，前端展示空态。 */
    MEMORY_NOT_READY(5002, "今天没有回忆"),
    /** 骨架阶段占位：接口已定义、实现未交付。 */
    NOT_IMPLEMENTED(5000, "接口尚未实现");

    private final int code;
    private final String msg;

    ErrorCode(int code, String msg) {
        this.code = code;
        this.msg = msg;
    }

    public int getCode() {
        return code;
    }

    public String getMsg() {
        return msg;
    }
}
