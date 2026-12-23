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
 * 用户（匿名设备 + 可选账号，SPEC 2026-12-23 §0 第 1 条）。
 *
 * <p>身份模型：一行 pr_user = 一个用户。匿名用户只有 {@code device_id}；
 * 注册是<b>就地升级</b>当前匿名行（补 {@code username / password_hash}，同一个 id），
 * 所以照片的 {@code user_id} 一张都不用迁移。登出时账号行 {@code device_id} 置 NULL
 * （{@link #detachDevice}），之后同一个 deviceId 再 {@code device/register} 会建新的匿名用户。</p>
 *
 * <p>读写列清单统一走 {@link #COLS}：加列时这里改一处、{@link #MAPPER} 补一列，
 * 漏列会立刻暴露成「字段读出来是 null」。</p>
 */
@Repository
@RequiredArgsConstructor
public class UserDao {

    private final JdbcTemplate jdbc;

    /** 所有 SELECT 共用的列清单（顺序与 {@link #MAPPER} 一一对应）。 */
    private static final String COLS =
            "id, device_id, username, password_hash, nickname, phone, phone_verified, avatar_key, token_epoch";

    private static final RowMapper<UserRow> MAPPER = (rs, i) -> new UserRow(
            rs.getLong("id"),
            rs.getString("device_id"),
            rs.getString("username"),
            rs.getString("password_hash"),
            rs.getString("nickname"),
            rs.getString("phone"),
            rs.getInt("phone_verified"),
            rs.getString("avatar_key"),
            rs.getInt("token_epoch"));

    /* ---------------- 匿名设备（首版口径不变） ---------------- */

    public Optional<UserRow> findByDeviceId(String deviceId) {
        List<UserRow> rows = jdbc.query(
                "SELECT " + COLS + " FROM pr_user WHERE device_id = ?", MAPPER, deviceId);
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

    /* ---------------- 账号：查找 ---------------- */

    /** 按用户名查（库默认大小写不敏感排序规则 → 天然大小写不敏感，与唯一索引同口径）。 */
    public Optional<UserRow> findByUsername(String username) {
        List<UserRow> rows = jdbc.query(
                "SELECT " + COLS + " FROM pr_user WHERE username = ?", MAPPER, username);
        return rows.stream().findFirst();
    }

    /** 按绑定手机号查（登录第二顺位 / 手机号唯一性校验）。 */
    public Optional<UserRow> findByPhone(String phone) {
        List<UserRow> rows = jdbc.query(
                "SELECT " + COLS + " FROM pr_user WHERE phone = ?", MAPPER, phone);
        return rows.stream().findFirst();
    }

    public Optional<UserRow> findById(long id) {
        List<UserRow> rows = jdbc.query(
                "SELECT " + COLS + " FROM pr_user WHERE id = ?", MAPPER, id);
        return rows.stream().findFirst();
    }

    /**
     * 取令牌纪元（鉴权拦截器每个请求调用一次）。
     *
     * @return token_epoch；<b>用户不存在返回 null</b>（调用方据此 4010，不能当 0 处理）
     */
    public Integer findTokenEpoch(long userId) {
        List<Integer> rows = jdbc.query(
                "SELECT token_epoch FROM pr_user WHERE id = ?",
                (rs, i) -> rs.getInt("token_epoch"), userId);
        return rows.stream().findFirst().orElse(null);
    }

    /* ---------------- 账号：写入 ---------------- */

    /** 注册：把当前匿名行就地升级为账号（同一个 id，照片 user_id 不变）。 */
    public void updateAccount(long id, String username, String passwordHash) {
        jdbc.update("UPDATE pr_user SET username = ?, password_hash = ? WHERE id = ?",
                username, passwordHash, id);
    }

    /**
     * 改密码：{@code password_hash} 与 {@code token_epoch + 1} 在<b>同一条 SQL</b> 里完成
     * —— 两条 SQL 中间失败会留下"密码改了但旧令牌还能用"的窗口。
     */
    public void updatePassword(long id, String passwordHash) {
        jdbc.update("UPDATE pr_user SET password_hash = ?, token_epoch = token_epoch + 1 WHERE id = ?",
                passwordHash, id);
    }

    public void updateNickname(long id, String nickname) {
        jdbc.update("UPDATE pr_user SET nickname = ? WHERE id = ?", nickname, id);
    }

    /** 绑定 / 换绑手机号：本期无验证码，{@code phone_verified} 恒置 0。 */
    public void updatePhone(long id, String phone) {
        jdbc.update("UPDATE pr_user SET phone = ?, phone_verified = 0 WHERE id = ?", phone, id);
    }

    public void updateAvatarKey(long id, String avatarKey) {
        jdbc.update("UPDATE pr_user SET avatar_key = ? WHERE id = ?", avatarKey, id);
    }

    /**
     * 解绑设备（登出时用）：置 {@code device_id = NULL}。
     *
     * <p>不这么做的话，前端清掉 token 后 {@code device/register} 会用同一个 deviceId
     * 查回这个账号行、又签发账号令牌 —— 退出登录等于无效（SPEC 2026-12-23 §0 第 5 条）。</p>
     */
    public void detachDevice(long userId) {
        jdbc.update("UPDATE pr_user SET device_id = NULL WHERE id = ?", userId);
    }

    /**
     * 用户行。
     *
     * <p>{@code passwordHash} 只用于登录 / 改密码时校验，<b>任何响应与日志都不得输出它</b>。</p>
     */
    public record UserRow(
            long id,
            String deviceId,
            String username,
            String passwordHash,
            String nickname,
            String phone,
            int phoneVerified,
            String avatarKey,
            int tokenEpoch) {
    }
}
