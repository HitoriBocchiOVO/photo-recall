package com.ysj.photorecall.config;

/**
 * 对象存储窄接口：只做"写一个对象 / 取一个对象 / 删除"，不暴露 SDK 细节。
 *
 * <p>为什么先抽这一层：本项目的成本模型完全建立在"只存缩略图 + 冷热分层"上，
 * 换存储（本地 → OSS → 低频层）是大概率事件，不能让它渗进业务代码。</p>
 */
public interface ObjectStorageService {

    /**
     * 写入对象。
     *
     * @param key  对象键，形如 {@code u/{userId}/{yyyyMM}/{fileHash}.jpg}
     * @param data 内容
     * @return 实际写入的字节数与 key
     */
    StoredObject put(String key, byte[] data);

    /** 读取对象；不存在返回 null。 */
    byte[] get(String key);

    /** 删除对象；不存在不报错（幂等）。 */
    void delete(String key);

    /** 写入结果。 */
    record StoredObject(String key, long size) {
    }
}
