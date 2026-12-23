package org.nearslot.common.api;

import java.util.List;

/**
 * 技师评分快照查询契约（FR-12 / BL-REVIEW-02）。
 *
 * 为什么放在 common：榜单在 appointment 模块（写榜在支付流程），评分聚合在 shop 模块；
 * appointment 不得依赖 shop（C-ARCH-01），因此「读评分」也抽成契约由 shop 实现。
 *
 * 语义（与 TechnicianRatingUpdaterImpl 的存储约定一致）：
 *   ratingAvgX100 = rating_avg 原值（放大 100 倍的整数，500=5.00）；ratingCount = 评价条数；
 *   count=0（未评级）时 avgX100=0。调用方决定「未评级」的排序语义。
 */
public interface TechnicianRatingQuery {

    /** 批量取评分快照（只含存在的技师；返回顺序不保证）。 */
    List<RatingSnapshot> snapshots(List<Long> technicianIds);

    /** ratingAvgX100：放大 100 倍的均分；ratingCount：评价条数（0=未评级）。 */
    record RatingSnapshot(Long technicianId, int ratingAvgX100, int ratingCount) {}
}
