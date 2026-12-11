package com.ysj.photorecall.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 对象存储配置。
 *
 * <p>骨架阶段只实现本地文件存储（{@code type=local}），把"存哪里"抽象成接口，
 * 等真要上 OSS/MinIO 时只加一个实现类，业务代码不动。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "recall.storage")
public class StorageProperties {

    /** local | oss | minio */
    private String type = "local";

    /** 本地存储根目录（type=local 时生效） */
    private String localRoot = "./data/thumbs";

    /** 对外访问前缀，例如 CDN 域名；为空则走 /api/photo/{id}/thumb 中转 */
    private String publicBaseUrl = "";

    /** 单个分片上限（字节），默认 2MB */
    private long maxPartSize = 2 * 1024 * 1024;
}
