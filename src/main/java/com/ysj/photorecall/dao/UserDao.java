package com.ysj.photorecall.dao;

import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 用户（设备即用户）。
 *
 * <p>首版不做注册登录：同一个 deviceId 永远映射到同一 userId，
 * 换手机 = 换用户（这是已知取舍，家庭共享阶段再补绑定）。</p>
 */
@Repository
@RequiredArgsConstructor
public class UserDao {

    private final JdbcTemplate jdbc;

    private static final RowMapper<UserRow> MAPPER = (rs, i) -> new UserRow(
            rs.getLong("id"), rs.getString("device_id"), rs.getString("nickname"));

    public Optional<UserRow> findByDeviceId(String deviceId) {
        List<UserRow> rows = jdbc.query(
                "SELECT id, device_id, nickname FROM pr_user WHERE device_id = ?", MAPPER, deviceId);
        return rows.stream().findFirst();
    }

    public long insert(String deviceId) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO pr_user (device_id, active_flag, last_open) VALUES (?, 1, NOW())",
                    new String[]{"id"});
            ps.setString(1, deviceId);
            return ps;
        }, kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("pr_user 插入失败：拿不到自增 id");
        }
        return key.longValue();
    }

    public void touch(String deviceId) {
        jdbc.update("UPDATE pr_user SET last_open = NOW(), active_flag = 1 WHERE device_id = ?", deviceId);
    }

    /** 心跳只带 userId（令牌里没有 deviceId），按 id 更新活跃时间。 */
    public void touchById(long userId) {
        jdbc.update("UPDATE pr_user SET last_open = NOW(), active_flag = 1 WHERE id = ?", userId);
    }

    public record UserRow(long id, String deviceId, String nickname) {
    }
}
