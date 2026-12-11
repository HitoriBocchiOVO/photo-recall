package com.ysj.photorecall.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 本地文件存储实现（骨架默认）。上线走 OSS 时新增 {@code OssObjectStorage} 并改 {@code recall.storage.type}。
 *
 * <p>注意：<b>只存缩略图</b>，原图永不落地（见决策 D-001）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "recall.storage.type", havingValue = "local", matchIfMissing = true)
public class LocalObjectStorage implements ObjectStorageService {

    private final StorageProperties props;

    private Path root() {
        Path p = Paths.get(props.getLocalRoot()).toAbsolutePath().normalize();
        try {
            Files.createDirectories(p);
        } catch (IOException e) {
            throw new IllegalStateException("存储根目录不可创建：" + p, e);
        }
        return p;
    }

    @Override
    public StoredObject put(String key, byte[] data) {
        Path target = resolve(key);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, data);
            return new StoredObject(key, data.length);
        } catch (IOException e) {
            throw new IllegalStateException("写入对象失败：" + key, e);
        }
    }

    @Override
    public byte[] get(String key) {
        Path target = resolve(key);
        if (!Files.exists(target)) {
            return null;
        }
        try {
            return Files.readAllBytes(target);
        } catch (IOException e) {
            throw new IllegalStateException("读取对象失败：" + key, e);
        }
    }

    @Override
    public void delete(String key) {
        try {
            Files.deleteIfExists(resolve(key));
        } catch (IOException e) {
            log.warn("[存储] 删除失败 key={}", key, e);
        }
    }

    /** 防目录穿越：任何 key 解析后必须仍在 root 之内。 */
    private Path resolve(String key) {
        Path root = root();
        Path target = root.resolve(key).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("非法对象键：" + key);
        }
        return target;
    }
}
