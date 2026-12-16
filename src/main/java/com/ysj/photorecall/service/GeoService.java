package com.ysj.photorecall.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ysj.photorecall.config.AmapProperties;
import com.ysj.photorecall.dto.GeoDtos;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 逆地理编码：经纬度 → 省/市（高德 Web 服务 API）。
 *
 * <p>只做一件事：把导入时的定位坐标换成「省·市」这个短名，给 {@code pr_photo.city} 用。
 * 任何失败（没配 key / 网络不通 / 配额用完 / 坐标非法）都返回空结果而不是抛异常 ——
 * 地点只是锦上添花，绝不能卡住导入。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GeoService {

    private static final GeoDtos.PlaceResp EMPTY = new GeoDtos.PlaceResp("", "", "");

    private final AmapProperties props;
    private final ObjectMapper objectMapper;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    /**
     * 经纬度（gcj02）→ 省/市。
     *
     * @param lat 纬度
     * @param lng 经度
     * @return 失败时返回三个空串的 PlaceResp
     */
    public GeoDtos.PlaceResp reverse(double lat, double lng) {
        String key = props.getKey();
        if (key == null || key.isBlank()) {
            return EMPTY;
        }
        if (lat == 0 && lng == 0) {
            return EMPTY;
        }
        try {
            // 高德要求 location=经度,纬度（顺序不能反）
            String url = props.getRegeoUrl()
                    + "?key=" + enc(key)
                    + "&location=" + String.format(Locale.ROOT, "%.6f,%.6f", lng, lat)
                    + "&output=JSON";
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(props.getTimeoutMs()))
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode root = objectMapper.readTree(resp.body());
            if (!"1".equals(root.path("status").asText())) {
                log.warn("[geo] 高德逆地理失败 status={} info={}",
                        root.path("status").asText(), root.path("info").asText());
                return EMPTY;
            }
            JsonNode ac = root.path("regeocode").path("addressComponent");
            String province = text(ac.path("province"));
            String city = text(ac.path("city"));
            return toPlace(province, city);
        } catch (Exception e) {
            log.warn("[geo] 高德逆地理异常：{}", e.toString());
            return EMPTY;
        }
    }

    /**
     * 兜底：按客户端出口 IP 猜省市（高德 IP 定位，同一个 Web 服务 Key）。
     *
     * <p>App 端定位失败（没给权限 / 室内 GPS 没信号 / 系统没有网络定位源）时使用；
     * 移动网络/WiFi 出口 IP 通常能到省或市，精度不如经纬度逆地理，所以只作兜底。
     * 私网 IP（127.x / 10.x / 192.168.x / 172.16-31.x）直接返回空。</p>
     */
    public GeoDtos.PlaceResp reverseByIp(String ip) {
        String key = props.getKey();
        if (key == null || key.isBlank() || ip == null || ip.isBlank() || isPrivateIp(ip)) {
            return EMPTY;
        }
        try {
            String url = "https://restapi.amap.com/v3/ip?key=" + enc(key) + "&ip=" + enc(ip) + "&output=JSON";
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(props.getTimeoutMs()))
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode root = objectMapper.readTree(resp.body());
            if (!"1".equals(root.path("status").asText())) {
                log.warn("[geo] 高德 IP 定位失败 status={} info={}",
                        root.path("status").asText(), root.path("info").asText());
                return EMPTY;
            }
            String province = text(root.path("province"));
            String city = text(root.path("city"));
            return toPlace(province, city);
        } catch (Exception e) {
            log.warn("[geo] 高德 IP 定位异常：{}", e.toString());
            return EMPTY;
        }
    }

    private static boolean isPrivateIp(String ip) {
        return ip.startsWith("127.") || ip.startsWith("10.") || ip.startsWith("192.168.")
                || ip.startsWith("169.254.") || ip.startsWith("::1") || ip.startsWith("fe80:")
                || ip.matches("^172\\.(1[6-9]|2\\d|3[01])\\..*");
    }

    /**
     * 原文（省/市全称）→ 短名。高德在直辖市会把 city 返回成空数组 []，此时只用省。
     */
    static GeoDtos.PlaceResp toPlace(String province, String city) {
        String p = shortProvince(province);
        String c = shortCity(city);
        String label;
        if (p.isBlank()) {
            label = c;
        } else if (c.isBlank() || c.equals(p)) {
            label = p;
        } else {
            label = p + "·" + c;
        }
        return new GeoDtos.PlaceResp(label, province, city);
    }

    /** 「广东省」→「广东」；「内蒙古自治区」→「内蒙古」；「香港特别行政区」→「香港」。 */
    static String shortProvince(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim()
                .replaceAll("(省|市|壮族自治区|回族自治区|维吾尔自治区|自治区|特别行政区)$", "");
    }

    /** 「广州市」→「广州」；「延边朝鲜族自治州」原样保留。 */
    static String shortCity(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replaceAll("市$", "");
    }

    /** 高德对空值返回 [] 而不是 ""，所以数组/对象一律当空。 */
    private static String text(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull() || n.isArray() || n.isObject()) {
            return "";
        }
        return n.asText("").trim();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
