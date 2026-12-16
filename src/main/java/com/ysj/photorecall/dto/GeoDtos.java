package com.ysj.photorecall.dto;

/** 地理相关 DTO。 */
public final class GeoDtos {

    private GeoDtos() {
    }

    /**
     * 逆地理结果（只到省/市，不要街道/区县）。
     *
     * @param label    展示用短名：直辖市「上海」；其余「广东·广州」
     * @param province 高德原文（如「广东省」）
     * @param city     高德原文（如「广州市」；直辖市为空串）
     */
    public record PlaceResp(String label, String province, String city) {
    }
}
