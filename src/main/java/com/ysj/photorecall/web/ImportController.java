package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.common.BizException;
import com.ysj.photorecall.dto.ImportDtos;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.ImportService;
import com.ysj.photorecall.service.PhotoService;
import com.ysj.photorecall.web.dto.ImportCheckReq;
import jakarta.validation.Valid;
import java.io.IOException;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 导入与上传（契约见 03-API §2）。
 *
 * <p>顺序不能反：<b>先 /import/check 判定去重，命中的一个字节都不上传</b>。</p>
 *
 * <p>MVP 阶段上传走单次直传 {@code POST /api/upload/one}（缩略图只有 100~200KB，
 * 分片是给弱网与大批量准备的，等阶段 2 再上）。</p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class ImportController {

    private final ImportService importService;
    private final PhotoService photoService;

    /** 批量判定：NEW / DUP_EXACT / DUP_SIMILAR。 */
    @PostMapping("/api/import/check")
    public ApiResponse<ImportDtos.CheckResp> check(@RequestAttribute("pr_user_id") long userId,
                                                   @Valid @RequestBody ImportCheckReq req) {
        return ApiResponse.ok(importService.check(userId, req));
    }

    /**
     * 单张直传（multipart）。
     *
     * <p>参数：file（缩略图字节）+ fileHash(32hex) + pHash(16hex) + shotDay(yyyy-MM-dd)
     * + width + height + devModel? + city? + filterId? + filterVersion? + filterStrength?</p>
     *
     * <p>{@code filterId / filterVersion / filterStrength} 是冲印风格（可选，SPEC 2026-12-22）：
     * 不传 / 传空 = 原片（三列 NULL）；传了就得合法（白名单 + version 1..255 + strength 0..100，
     * strength 缺省 100），否则 4001 且<b>不落存储也不落库</b>。
     * 滤镜<b>不参与去重</b>：同一张图带不同滤镜再传仍是重复。</p>
     */
    @PostMapping("/api/upload/one")
    public ApiResponse<PhotoDtos.UploadResp> uploadOne(
            @RequestAttribute("pr_user_id") long userId,
            @RequestParam("file") MultipartFile file,
            @RequestParam("fileHash") String fileHash,
            @RequestParam("pHash") String pHash,
            @RequestParam("shotDay") String shotDay,
            @RequestParam(value = "width", required = false, defaultValue = "0") int width,
            @RequestParam(value = "height", required = false, defaultValue = "0") int height,
            @RequestParam(value = "devModel", required = false) String devModel,
            @RequestParam(value = "city", required = false) String city,
            @RequestParam(value = "filterId", required = false) String filterId,
            @RequestParam(value = "filterVersion", required = false) String filterVersion,
            @RequestParam(value = "filterStrength", required = false) String filterStrength) throws IOException {
        LocalDate day;
        try {
            day = LocalDate.parse(shotDay);
        } catch (Exception e) {
            throw BizException.param("shotDay 格式必须是 yyyy-MM-dd");
        }
        // filterId 为空 = 原片，此时 filterVersion / filterStrength 忽略（前端传空串也走这里）
        boolean origin = filterId == null || filterId.isBlank();
        Integer version = origin ? null : PhotoService.parseFilterVersion(filterVersion);
        Integer strength = origin ? null : PhotoService.parseFilterStrength(filterStrength);
        return ApiResponse.ok(photoService.saveThumb(userId, fileHash.toLowerCase(), pHash.toLowerCase(),
                day, file.getBytes(), width, height, devModel, city, filterId, version, strength));
    }

    /**
     * App 端导入：客户端用原生压缩（plus.zip.compressImage）只传缩略图，
     * 服务端算 SHA-256 / 感知哈希、去重并落库。
     * 返回 verdict = NEW / DUP_EXACT / DUP_SIMILAR（重复也返回 code=0，前端按 verdict 计数）。
     */
    @PostMapping("/api/import/app-upload")
    public ApiResponse<ImportDtos.AppUploadResp> appUpload(
            @RequestAttribute("pr_user_id") long userId,
            @RequestParam("file") MultipartFile file,
            @RequestParam("shotDay") String shotDay,
            @RequestParam(value = "width", required = false, defaultValue = "0") int width,
            @RequestParam(value = "height", required = false, defaultValue = "0") int height,
            @RequestParam(value = "devModel", required = false) String devModel,
            @RequestParam(value = "city", required = false) String city,
            @RequestParam(value = "locErr", required = false) String locErr,
            @RequestParam(value = "filterId", required = false) String filterId,
            @RequestParam(value = "filterVersion", required = false) String filterVersion,
            @RequestParam(value = "filterStrength", required = false) String filterStrength) throws IOException {
        LocalDate day;
        try {
            day = LocalDate.parse(shotDay);
        } catch (Exception e) {
            throw BizException.param("shotDay 格式必须是 yyyy-MM-dd");
        }
        if (locErr != null && !locErr.isBlank()) {
            log.info("[App导入] userId={} 定位备注: {}", userId,
                    locErr.length() > 180 ? locErr.substring(0, 180) : locErr);
        }
        // filterId 为空 = 原片，此时 filterVersion / filterStrength 忽略
        boolean origin = filterId == null || filterId.isBlank();
        Integer version = origin ? null : PhotoService.parseFilterVersion(filterVersion);
        Integer strength = origin ? null : PhotoService.parseFilterStrength(filterStrength);
        return ApiResponse.ok(photoService.appUpload(userId, file.getBytes(), day, width, height, devModel, city,
                filterId, version, strength));
    }

    /* ---------------- 分片上传：阶段 2 才做，先明确拒绝而不是静默 404 ---------------- */

    @PostMapping("/api/upload/session")
    public ApiResponse<Void> createSession() {
        throw new BizException(com.ysj.photorecall.common.ErrorCode.NOT_IMPLEMENTED,
                "分片上传在阶段 2 实现，当前请用 /api/upload/one");
    }

    @PostMapping("/api/upload/complete")
    public ApiResponse<Void> complete() {
        throw new BizException(com.ysj.photorecall.common.ErrorCode.NOT_IMPLEMENTED,
                "分片上传在阶段 2 实现，当前请用 /api/upload/one");
    }
}
