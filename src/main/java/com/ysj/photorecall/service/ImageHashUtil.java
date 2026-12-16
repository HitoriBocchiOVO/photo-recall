package com.ysj.photorecall.service;

import com.ysj.photorecall.common.BizException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.imageio.ImageIO;

/**
 * 服务端图片哈希（App 端导入走这里，H5 端仍在客户端算、结果一致）。
 *
 * <p>感知哈希算法必须与前端 {@code src/utils/image.js} 的 {@code boxHash}、
 * 脚本 {@code scripts/prep_test_images.py} 的 {@code box_dhash} 逐位等价：
 * 8 行 × 9 列的整数盒平均灰度网格（灰度 = (299r + 587g + 114b) / 1000 向下取整），
 * 再逐行比较相邻两列 → 64bit → 16 位十六进制。</p>
 */
public final class ImageHashUtil {

    private ImageHashUtil() {
    }

    /** SHA-256 的前 32 位十六进制（与前端 fileHash 同口径）。 */
    public static String sha256Prefix32(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 解码图片 → 64bit 感知哈希（16 位十六进制）。解不出来抛业务异常。 */
    public static String boxHash(byte[] imageBytes) {
        BufferedImage img;
        try {
            img = ImageIO.read(new ByteArrayInputStream(imageBytes));
        } catch (Exception e) {
            img = null;
        }
        if (img == null) {
            throw BizException.param("图片无法解析（只支持 JPG / PNG）");
        }
        int w = img.getWidth();
        int h = img.getHeight();
        if (w <= 0 || h <= 0) {
            throw BizException.param("图片尺寸非法");
        }
        int[][] grid = new int[8][9];
        for (int ry = 0; ry < 8; ry++) {
            int y0 = (ry * h) / 8;
            int y1 = ((ry + 1) * h) / 8;
            for (int rx = 0; rx < 9; rx++) {
                int x0 = (rx * w) / 9;
                int x1 = ((rx + 1) * w) / 9;
                long sum = 0;
                int n = 0;
                for (int y = y0; y < y1; y++) {
                    for (int x = x0; x < x1; x++) {
                        int rgb = img.getRGB(x, y);
                        int r = (rgb >> 16) & 0xFF;
                        int g = (rgb >> 8) & 0xFF;
                        int b = rgb & 0xFF;
                        sum += (long) r * 299 + (long) g * 587 + (long) b * 114;
                        n++;
                    }
                }
                grid[ry][rx] = n > 0 ? (int) (sum / ((long) n * 1000)) : 0;
            }
        }
        StringBuilder out = new StringBuilder(16);
        for (int ry = 0; ry < 8; ry++) {
            for (int rx = 0; rx < 8; rx += 4) {
                int nibble = 0;
                for (int k = 0; k < 4; k++) {
                    if (grid[ry][rx + k] > grid[ry][rx + k + 1]) {
                        nibble += 8 >> k;
                    }
                }
                out.append(Integer.toHexString(nibble));
            }
        }
        return out.toString();
    }
}
