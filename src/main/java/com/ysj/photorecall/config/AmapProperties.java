package com.ysj.photorecall.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 高德 Web 服务配置（逆地理编码用）。
 *
 * <p>只在导入时把一个定位坐标换成「省/市」，一次导入最多调一次，配额用量极小。
 * key 允许用环境变量 {@code AMAP_KEY} 覆盖；为空时地理解析整体跳过（不报错）。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "recall.amap")
public class AmapProperties {

    /** 高德 Web 服务 Key（服务平台 = Web服务） */
    private String key = "";

    /** 逆地理编码接口地址 */
    private String regeoUrl = "https://restapi.amap.com/v3/geocode/regeo";

    /** 调用超时（毫秒）：拿不到地点不能卡住导入 */
    private int timeoutMs = 3000;
}
