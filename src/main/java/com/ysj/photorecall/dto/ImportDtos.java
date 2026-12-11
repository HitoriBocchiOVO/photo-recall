package com.ysj.photorecall.dto;

import java.util.List;

/**
 * 导入判定的出入参。字段名与 03-API §2 保持一致，前端不用二次映射。
 */
public final class ImportDtos {

    private ImportDtos() {
    }

    /** 单条判定结果。 */
    public record CheckResult(
            int index,
            String verdict,      // NEW / DUP_EXACT / DUP_SIMILAR
            Long dupPhotoId      // 命中重复时给已有照片 id，便于定位
    ) {
    }

    public record CheckResp(int total, int news, int duplicates, List<CheckResult> results) {
    }
}
