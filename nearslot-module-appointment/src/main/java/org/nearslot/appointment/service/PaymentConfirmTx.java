package org.nearslot.appointment.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.appointment.entity.AppointmentOrder;
import org.nearslot.appointment.entity.TimeSlot;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;
import org.nearslot.appointment.mapper.TimeSlotMapper;
import org.nearslot.common.api.PointAccountQuery;
import org.nearslot.common.api.UserLevelUpdater;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.enums.LogType;
import org.nearslot.common.enums.OrderStatus;
import org.nearslot.common.exception.BaseException;
import org.nearslot.framework.id.IdGenerator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 支付成功事务体（BL-ORD-02 / 评审 B-001 同族修复）。
 *
 * **为什么必须单独成 Bean**：原先 {@code PaymentService.doOnPaid} 是 protected，
 * 且由同类的 {@code onPaid} 直接调用——Spring 的 @Transactional 基于代理，
 * 同类自调用不经过代理，事务**完全不生效**。后果：
 *   · 「改订单状态 → 签发核销码 → 记技师榜 → 排提醒」四步中任一步失败，
 *     前面的写入不会回滚，出现「订单已 CONFIRMED 但没有核销码」的断链；
 *   · 与取消路径的 CAS 也无法在同一事务里原子提交。
 * 拆成独立 Bean 后由 {@link PaymentService} 经代理调用，事务真实生效（与
 * {@link HoldPersistence} 的拆法完全一致）。
 *
 * 事务内还做了**状态 CAS**：只有 PENDING 才能转 CONFIRMED（条件更新），
 * 并发/重复回调只会有一个成功，其余返回 IDEMPOTENT —— 不再用 updateById 整体覆盖。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentConfirmTx {

    private final AppointmentOrderMapper orderMapper;
    private final TimeSlotMapper timeSlotMapper;
    private final ReconcileService reconcileService;
    private final TechRankService techRankService;
    private final PrepareReminderService prepareReminderService;
    private final VoucherService voucherService;
    /** 积分账户契约（C-ARCH-01：appointment 不直接依赖 content 模块） */
    private final PointAccountQuery pointAccountQuery;
    /** 会员等级升级契约（C-ARCH-01：appointment 不直接依赖 auth 模块） */
    private final UserLevelUpdater userLevelUpdater;
    private final org.nearslot.appointment.config.AppointmentProperties props;

    /**
     * 在事务内完成 PENDING → CONFIRMED 及其全部副作用。
     *
     * @param order 锁内读到的订单快照（status 必须是 PENDING）
     * @param payNo 网关支付流水号
     * @return 首次确认成功返回 CONFIRMED；若状态已被并发改为非 PENDING 则返回 IDEMPOTENT
     */
    @Transactional(rollbackFor = Exception.class)
    public PaymentService.PayResult confirm(AppointmentOrder order, String payNo) {
        Long orderId = order.getId();

        // 状态 CAS：只有 PENDING 才能转 CONFIRMED。
        // 原先用 updateById 整体覆盖，与 cancel 的 CAS 并发时可能把已取消订单覆盖成已确认。
        int moved = orderMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<AppointmentOrder>()
                .eq("id", orderId)
                .eq("status", OrderStatus.PENDING.getCode())
                .set("status", OrderStatus.CONFIRMED.getCode()));
        if (moved == 0) {
            // 读到的快照是 PENDING，但更新时状态已变（取消/超时回收抢先）：
            // 不能一律按 IDEMPOTENT 应答（否则钱已付却既没确认也没退款）。
            // 重新读取最新状态分流：已取消 → 退款语义；已确认/已完成 → 幂等；其它 → 状态异常。
            AppointmentOrder latest = orderMapper.selectById(orderId);
            int latestStatus = latest == null ? -1 : latest.getStatus();
            if (latestStatus == OrderStatus.CANCELLED.getCode()) {
                // 竞态：本回调拿到锁后、CAS 前订单刚被取消（钱已付但资源已释放）。
                // 在事务内完成 CANCELLED→REFUNDED 的条件迁移并记退款对账，语义与
                // PaymentService 的已取消分支一致；CAS 未命中说明被并发处理，不重复记对账。
                int toRefund = orderMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<AppointmentOrder>()
                        .eq("id", orderId)
                        .eq("status", OrderStatus.CANCELLED.getCode())
                        .set("status", OrderStatus.REFUNDED.getCode()));
                if (toRefund > 0) {
                    reconcileService.writeBestEffort(orderId, LogType.RESTORE, true,
                        0, 0, 0, IdGenerator.nextId(),
                        "paid after cancelled (tx race), refund needed payNo=" + payNo);
                }
                log.warn("支付确认 CAS 失败：订单已取消并转退款 orderId={} payNo={}", orderId, payNo);
                return PaymentService.PayResult.NEED_REFUND;
            }
            if (latestStatus == OrderStatus.CONFIRMED.getCode()
                || latestStatus == OrderStatus.DONE.getCode()) {
                log.info("支付确认 CAS 失败：订单已被并发确认，幂等应答 orderId={} payNo={}", orderId, payNo);
                return PaymentService.PayResult.IDEMPOTENT;
            }
            log.error("支付确认 CAS 失败且订单状态异常 orderId={} payNo={} status={}",
                orderId, payNo, latestStatus);
            throw new BaseException(BaseCode.INTERNAL_ERROR, "订单状态异常: " + latestStatus);
        }

        // 清掉 Hold 过期时间（已支付不再需要超时回收）
        TimeSlot slot = timeSlotMapper.selectById(order.getSlotId());
        if (slot != null) {
            long startTs = slot.getStartsAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            log.info("支付成功 orderId={} payNo={} startTs={}", orderId, payNo, startTs);
        }

        // 不再写 BOOK 对账日志（2026-11-17 审计修复）：库存事实只由 Lua 的 book/rollback 产生。

        // FR-6.1 履约核销：支付成功才签发核销码。
        // order 是更新前读出的快照（status=PENDING），必须显式同步成 CONFIRMED，
        // 否则 issueForOrder 的状态闸会把它当成未确认订单跳过。
        order.setStatus(OrderStatus.CONFIRMED.getCode());
        voucherService.issueForOrder(order);

        // FR-4.3：支付成功才计入热门技师榜（避免取消/超时造成虚高）
        techRankService.recordDeal(order.getShopId(), order.getServiceStaffId(), LocalDate.now());

        // ADR-022：店铺准备提醒（v1 默认 lead=0 不提醒，店铺配置后才生效）
        if (slot != null) {
            prepareReminderService.schedule(orderId, slot.getStartsAt(), resolveLeadTime(order));
        }

        // FR-9.2 / ADR-029：消费送积分（幂等 source=ORDER_EARN + bizId=orderId，
        // 与签到共用 uk_points_once 唯一键，重复回调与延迟队列重投均不会多发）。
        int earned = earnPointsForOrder(order);
        if (earned > 0) {
            log.info("订单消费积分已入账 orderId={} userId={} points={}", orderId, order.getUserId(), earned);
        }

        // FR-1.4 / ADR-029：按累计有效消费（CONFIRMED+DONE）单调升级会员等级
        long totalSpentCent = sumEffectiveSpent(order.getUserId());
        if (totalSpentCent > 0) {
            int level = userLevelUpdater.upgradeBySpent(order.getUserId(), totalSpentCent);
            log.info("会员等级复核 orderId={} userId={} totalSpentCent={} level={}",
                orderId, order.getUserId(), totalSpentCent, level);
        }

        return PaymentService.PayResult.CONFIRMED;
    }

    /**
     * 准备提前量（ADR-022）。v1 无履约项关联表，默认 0（不提醒）；
     * v2 接入 appointment_item 后从履约项 service_item.lead_time_min 读取。
     */
    private int resolveLeadTime(AppointmentOrder order) {
        return 0;
    }

    /** 按配置比例计算消费积分（金额仅取 CONFIRMED 订单快照，负数/零不入账）。 */
    private int earnPointsForOrder(AppointmentOrder order) {
        int perCent = props.getOrderPointsPerCent();
        if (perCent <= 0 || order.getUserId() == null || order.getAmountCent() == null
            || order.getAmountCent() <= 0) return 0;
        int points = Math.min(order.getAmountCent() / perCent, props.getOrderPointsMax());
        if (points <= 0) return 0;
        pointAccountQuery.earnForOrder(order.getUserId(), points,
            "ORDER_EARN", order.getId());
        return points;
    }

    /** 累计已支付有效消费金额（CONFIRMED/DONE；聚合下推 DB，ADR-035）。 */
    private long sumEffectiveSpent(Long userId) {
        if (userId == null) return 0;
        var row = orderMapper.selectMaps(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<AppointmentOrder>()
                .select("COALESCE(SUM(amount_cent),0) AS total")
                .eq("user_id", userId)
                .in("status", OrderStatus.CONFIRMED.getCode(), OrderStatus.DONE.getCode()));
        if (row == null || row.isEmpty()) return 0;
        Object v = row.get(0).get("total");
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
