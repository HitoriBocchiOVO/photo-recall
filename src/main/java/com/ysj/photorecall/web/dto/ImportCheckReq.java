package com.ysj.photorecall.web.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 导入判定入参：客户端只提交<b>元数据</b>，不传图。
 *
 * <p>一批最多 200 条（见 03-API §2，超限返回 4003）。</p>
 */
public record ImportCheckReq(
        @NotEmpty(message = "不能为空")
        @Size(max = 200, message = "单次最多 200 条")
        @Valid
        List<ImportItem> items
) {

    /**
     * 单张照片的元数据。
     *
     * @param fileHash 文件 MD5（精确去重）
     * @param pHash    64bit 感知哈希 hex（连拍/截图去重）
     * @param shotTime 拍摄时间（本地时间，已按 EXIF 时区归一）
     * @param tzOffset EXIF 时区偏移（分钟），无 EXIF 时由客户端按设备时区填
     */
    public record ImportItem(
            String fileHash,
            String pHash,
            String shotTime,
            Integer tzOffset,
            Integer width,
            Integer height,
            String devModel,
            String city
    ) {
    }
}
