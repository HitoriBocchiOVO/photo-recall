package com.ysj.photorecall.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 信封契约的单元测试：不启动 Spring 上下文，不需要数据库。
 *
 * <p>为什么先只测这个：前端的成败判断完全依赖 {@code code}，这个契约一旦漂移，
 * 所有页面都会静默出错，比任何业务逻辑都值得先钉住。</p>
 */
class ApiResponseTest {

    @Test
    @DisplayName("成功信封：code=0, msg=ok")
    void okEnvelope() {
        ApiResponse<String> resp = ApiResponse.ok("data");
        assertThat(resp.code()).isZero();
        assertThat(resp.msg()).isEqualTo("ok");
        assertThat(resp.data()).isEqualTo("data");
    }

    @Test
    @DisplayName("失败信封：沿用错误码表的 code 与默认文案")
    void failEnvelope() {
        ApiResponse<Void> resp = ApiResponse.fail(ErrorCode.NOT_IMPLEMENTED);
        assertThat(resp.code()).isEqualTo(5000);
        assertThat(resp.msg()).isEqualTo("接口尚未实现");
        assertThat(resp.data()).isNull();
    }

    @Test
    @DisplayName("错误码不可重复：避免前端按 code 分支时撞车")
    void codesAreUnique() {
        long distinct = java.util.Arrays.stream(ErrorCode.values())
                .map(ErrorCode::getCode)
                .distinct()
                .count();
        assertThat(distinct).isEqualTo(ErrorCode.values().length);
    }
}
