package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.GeoDtos;
import com.ysj.photorecall.service.GeoService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 逆地理（导入辅助）：客户端定位坐标（gcj02）→ 省/市。
 *
 * <p>失败不抛业务错误，返回空串即可；前端拿到空串就按「未知地点」处理，导入照常进行。</p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class GeoController {

    private final GeoService geoService;

    @GetMapping("/api/geo/regeo")
    public ApiResponse<GeoDtos.PlaceResp> regeo(@RequestAttribute("pr_user_id") long userId,
                                               @RequestParam("lat") double lat,
                                               @RequestParam("lng") double lng) {
        GeoDtos.PlaceResp resp = geoService.reverse(lat, lng);
        log.info("[geo] userId={} lat={} lng={} -> label='{}'", userId, lat, lng, resp.label());
        return ApiResponse.ok(resp);
    }

    /** 兜底：App 定位拿不到时，按客户端出口 IP 猜省市（高德 IP 定位）。 */
    @GetMapping("/api/geo/ip-place")
    public ApiResponse<GeoDtos.PlaceResp> ipPlace(@RequestAttribute("pr_user_id") long userId,
                                                 @RequestHeader(value = "X-Forwarded-For", required = false) String xff,
                                                 @RequestHeader(value = "X-Real-IP", required = false) String realIp,
                                                 HttpServletRequest request) {
        String ip = firstIp(xff);
        if (ip.isBlank()) {
            ip = realIp == null ? "" : realIp.trim();
        }
        if (ip.isBlank()) {
            ip = request.getRemoteAddr();
        }
        GeoDtos.PlaceResp resp = geoService.reverseByIp(ip);
        log.info("[geo] userId={} ip={} -> label='{}'", userId, ip, resp.label());
        return ApiResponse.ok(resp);
    }

    private static String firstIp(String xff) {
        if (xff == null || xff.isBlank()) {
            return "";
        }
        int i = xff.indexOf(',');
        return (i >= 0 ? xff.substring(0, i) : xff).trim();
    }
}
