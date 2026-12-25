package org.nearslot.common.api;

/**
 * 积分账户跨模块契约（C-ARCH-01：appointment 不直接依赖 content 模块）。
 *
 * 由 content 模块实现，appointment 在支付成功（消费入账）与退款（积分返还）
 * 时经 Spring 注入调用，打通「签到积分 ↔ 订单消费 ↔ 会员等级」闭环（ADR-029 / FR-9.2）。
 */
public interface PointAccountQuery {

    /** 查询当前可用积分；账户不存在返回 0。 */
    int balanceOf(Long userId);

    /**
     * 消费入账/退款返还（幂等：同一 source+bizId 仅入账一次）。
     *
     * @param userId 用户 ID
     * @param amount 积分变动（正数，必须 > 0）
     * @param source 业务来源（如 "ORDER_EARN" / "ORDER_REFUND"）
     * @param bizId  业务唯一标识（订单 ID）
     * @return 入账后余额
     */
    int earnForOrder(Long userId, int amount, String source, Long bizId);
}
