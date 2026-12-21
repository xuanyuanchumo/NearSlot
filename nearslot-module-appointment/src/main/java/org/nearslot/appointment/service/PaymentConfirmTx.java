package org.nearslot.appointment.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.appointment.entity.AppointmentOrder;
import org.nearslot.appointment.entity.TimeSlot;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;
import org.nearslot.appointment.mapper.TimeSlotMapper;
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
            // 读到的快照是 PENDING，但更新时状态已变（取消/超时回收抢先）：按幂等应答
            log.warn("支付确认 CAS 失败（状态已被并发修改）orderId={} payNo={}", orderId, payNo);
            return PaymentService.PayResult.IDEMPOTENT;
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

        return PaymentService.PayResult.CONFIRMED;
    }

    /**
     * 准备提前量（ADR-022）。v1 无履约项关联表，默认 0（不提醒）；
     * v2 接入 appointment_item 后从履约项 service_item.lead_time_min 读取。
     */
    private int resolveLeadTime(AppointmentOrder order) {
        return 0;
    }
}
