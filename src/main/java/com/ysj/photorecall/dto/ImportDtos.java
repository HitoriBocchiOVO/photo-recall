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

    /**
     * App 端导入结果：客户端只上传压缩后的缩略图，哈希/判定/落库都在服务端完成。
     *
     * @param verdict     NEW / DUP_EXACT / DUP_SIMILAR
     * @param photoId     verdict=NEW 时的新照片 id
     * @param dupPhotoId  命中重复时的已有照片 id
     * @param thumbSize   verdict=NEW 时落库的缩略图字节数
     */
    public record AppUploadResp(String verdict, Long photoId, Long dupPhotoId, Integer thumbSize) {
    }
}
