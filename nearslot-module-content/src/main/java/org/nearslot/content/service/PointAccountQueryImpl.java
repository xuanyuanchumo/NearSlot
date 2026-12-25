package org.nearslot.content.service;

import lombok.RequiredArgsConstructor;
import org.nearslot.common.api.PointAccountQuery;
import org.springframework.stereotype.Service;

/** 积分账户跨模块契约实现（C-ARCH-01：由 content 持有 user_points 表所有权）。 */
@Service
@RequiredArgsConstructor
public class PointAccountQueryImpl implements PointAccountQuery {

    private final PointService pointService;

    @Override
    public int balanceOf(Long userId) {
        return pointService.balanceOf(userId);
    }

    @Override
    public int earnForOrder(Long userId, int amount, String source, Long bizId) {
        return pointService.addPoints(userId, amount, source, bizId, "订单积分：" + source);
    }
}
