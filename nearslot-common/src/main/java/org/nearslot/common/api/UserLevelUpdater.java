package org.nearslot.common.api;

/**
 * 会员等级升级跨模块契约（C-ARCH-01；FR-1.4 / ADR-029）。
 *
 * 由 auth 模块实现，只做「按累计消费金额单调升级」，
 * 保证等级只升不降（条件更新 WHERE level < ?），并发安全。
 */
public interface UserLevelUpdater {

    /**
     * 根据累计消费金额（分）计算并升级会员等级（1..10）。
     *
     * @param userId         用户 ID
     * @param totalSpentCent 订单累计消费金额（分）
     * @return 升级后的等级
     */
    int upgradeBySpent(Long userId, long totalSpentCent);
}
