package com.ysj.photorecall.dto;

import java.util.List;

/**
 * 家庭共享相册的返回体（契约见 SPEC 2026-12-23b §0.3）。
 *
 * <p>项目开了 {@code spring.jackson.default-property-inclusion: non_null}，
 * 所以 {@code null} 字段在 JSON 里<b>自然省略</b>（不是 {@code null}）——
 * 「未加入家庭时只有 {@code inFamily:false}」、「空相册不给 cover 字段」都靠这个。</p>
 *
 * <p>注意：{@code boolean} 是基本类型，non_null 不会省略它 —— 所以
 * {@code inFamily} / {@code isMe} 一定会出现，这正是前端判空需要的。</p>
 */
public final class FamilyDtos {

    private FamilyDtos() {
    }

    /**
     * {@code GET /api/family/me}、{@code POST /api/family/create|join|leave} 的 data。
     *
     * <p>未加入：{@code {"inFamily": false}}（其余字段全 null → 省略）。
     * 已加入：{@code inFamily=true} + familyId / name / role / inviteCode / memberCount / members。</p>
     *
     * @param inFamily    是否已加入某个家庭
     * @param familyId    家庭 id
     * @param name        家庭名（创建时自动 = {OWNER 昵称}的家，不可改）
     * @param role        我在这个家庭里的角色：{@code OWNER} / {@code VIEWER}
     * @param inviteCode  当前邀请码（8 位；<b>所有家庭成员都能看到</b>，只有 OWNER 能轮换）
     * @param memberCount 成员数（含 OWNER）
     * @param members     成员列表：OWNER 在前，其余按加入时间（member 行 id）升序
     */
    public record FamilyInfo(
            boolean inFamily,
            Long familyId,
            String name,
            String role,
            String inviteCode,
            Integer memberCount,
            List<FamilyMember> members
    ) {

        /** 未加入家庭：只有 {@code inFamily:false}，其余字段省略。 */
        public static FamilyInfo notInFamily() {
            return new FamilyInfo(false, null, null, null, null, null, null);
        }
    }

    /**
     * 家庭成员。
     *
     * @param userId 成员 user id
     * @param name   展示名 = {@code nickname}（空白取 {@code username}，再空取 {@code 用户{id}}）
     * @param role   {@code OWNER} / {@code VIEWER}
     * @param isMe   是不是「我」（前端标「我」用）
     */
    public record FamilyMember(long userId, String name, String role, boolean isMe) {
    }

    /**
     * 共享相册摘要（{@code GET /api/album/list} 的元素、{@code POST /api/album} 的 data）。
     *
     * @param id            相册 id
     * @param name          相册名（1-20 字）
     * @param createdBy     创建者 user id
     * @param createdByName 创建者展示名（规则同上）
     * @param photoCount    相册里「还活着」的照片张数（{@code deleted=0 AND dup_of IS NULL}）
     * @param coverPhotoId  封面照片 id = 相册内 {@code shot_day DESC, id DESC} 第一张；
     *                      <b>空相册为 null → 字段省略</b>（所以类型是 Long 而不是 long）
     * @param coverFilterId      封面那张的滤镜 id，NULL=原片 → 字段省略
     * @param coverFilterVersion 封面那张的滤镜版本，NULL=原片 → 字段省略
     * @param coverFilterStrength 封面那张的滤镜强度 0..100（规则同 {@link PhotoDtos.PlaceSummary}：
     *                           原片省略；存量 NULL → 100）
     */
    public record AlbumSummary(
            long id,
            String name,
            long createdBy,
            String createdByName,
            int photoCount,
            Long coverPhotoId,
            String coverFilterId,
            Integer coverFilterVersion,
            Integer coverFilterStrength
    ) {
    }

    /** 相册列表：排序 {@code id DESC}（新建在前）；空 → {@code {"albums":[]}}。 */
    public record AlbumListResp(List<AlbumSummary> albums) {
    }

    /** {@code POST /api/family/invite/rotate} 的 data：轮换后的新邀请码。 */
    public record InviteResp(String inviteCode) {
    }

    /**
     * {@code POST /api/album/{id}/photos} 的 data。
     *
     * @param added   这次新加进相册的张数
     * @param skipped 已经在相册里、被幂等跳过的张数
     */
    public record AddPhotosResp(int added, int skipped) {
    }
}
