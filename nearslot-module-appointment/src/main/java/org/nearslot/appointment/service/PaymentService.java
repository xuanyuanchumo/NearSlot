package org.nearslot.appointment.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.appointment.entity.AppointmentOrder;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.enums.LogType;
import org.nearslot.common.enums.OrderStatus;
import org.nearslot.common.exception.BaseException;
import org.nearslot.framework.cache.RedisConstants;
import org.nearslot.framework.id.IdGenerator;
import org.nearslot.framework.lock.DistributedLockTemplate;
import org.springframework.stereotype.Service;

/**
 * 支付回调（FR-4.2）。
 *
 * **幂等**：同一笔订单重复回调只生效一次 —— 用订单状态机做幂等，
 * 只有 PENDING 才能转 CONFIRMED，其余状态直接返回成功（幂等应答），
 * 避免支付网关重试导致重复入账。
 *
 * **与 Hold 超时的竞态**（research/08 §4 特色分支）：
 * 支付回调与 Hold 超时可能同时到达，用分布式锁串行化，
 * 锁内重新读取状态再判定 —— 谁先拿到锁谁生效，另一方看到状态已变则放弃。
 *
 * **订单已取消但支付成功**：说明用户在被超时回收后又完成支付，
 * 此时必须**退款**而非强行确认（否则会超卖）。此分支记录 RESTORE 对账日志并返回需退款。
 *
 * BL-ORD-02（2026-12-20）：事务体已下沉到独立 Bean {@link PaymentConfirmTx}。
 * 原先 doOnPaid 为 protected 同类自调用，@Transactional 不生效；且状态迁移用 updateById
 * 非 CAS。现在：锁内判定状态 → 事务 Bean 内做 PENDING→CONFIRMED 的条件更新及全部副作用。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    private static final String PAY_LOCK = RedisConstants.LOCK + "pay:";

    private final AppointmentOrderMapper orderMapper;
    private final ReconcileService reconcileService;
    private final DistributedLockTemplate lockTemplate;
    /** 事务体（独立 Bean，经 Spring 代理调用，@Transactional 才真正生效）。 */
    private final PaymentConfirmTx confirmTx;

    /**
     * 支付成功回调。
     *
     * @param orderId 订单号
     * @param payNo   支付流水号（网关侧）
     * @return 处理结果
     */
    public PayResult onPaid(Long orderId, String payNo) {
        PayResult r = lockTemplate.withLock(PAY_LOCK + orderId, 3_000L, 10_000L,
            () -> doOnPaid(orderId, payNo));
        // 缺陷修复（2026-11-17 审计，Major）：抢锁失败时 withLock 返回 null，
        // 此前直接 r.name() 触发 NPE -> HTTP 500（钱已付、订单没更新、调用方还收到 500）。
        // 正确语义：抢锁失败 = 同订单回调正在处理中，属于可重试的并发冲突，
        // 用 42902（重复提交）语义返回，让网关按重试策略重投；绝不返回 500，也绝不静默成功。
        if (r == null) {
            log.warn("支付回调并发冲突：未取得订单锁 orderId={} payNo={}", orderId, payNo);
            throw new BaseException(BaseCode.IDEMPOTENT_HIT, "支付回调正在处理中，请稍后重试");
        }
        return r;
    }

    private PayResult doOnPaid(Long orderId, String payNo) {
        AppointmentOrder order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new BaseException(BaseCode.NOT_FOUND, "订单不存在");
        }

        // 幂等：已是终态直接应答成功，不重复处理
        int st = order.getStatus();
        // 幂等终态集合必须覆盖所有终态：已确认 / 已完成 / 已退款 / 已取消。
        if (st == OrderStatus.CONFIRMED.getCode() || st == OrderStatus.DONE.getCode()) {
            log.info("重复支付回调，幂等应答 orderId={} payNo={}", orderId, payNo);
            return PayResult.IDEMPOTENT;
        }
        if (st == OrderStatus.REFUNDED.getCode()) {
            log.warn("已退款订单再次收到支付回调，幂等应答（无需重复退款）orderId={} payNo={}", orderId, payNo);
            return PayResult.NEED_REFUND;
        }

        // 已取消（Hold 超时已回收）：钱已收但资源已释放 → 必须退款
        if (st == OrderStatus.CANCELLED.getCode()) {
            log.error("订单已取消但收到支付，需退款 orderId={} payNo={}", orderId, payNo);
            // 状态 CAS：只有仍是 CANCELLED 才置 REFUNDED，避免与其它路径互相覆盖
            int moved = orderMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<AppointmentOrder>()
                    .eq("id", orderId)
                    .eq("status", OrderStatus.CANCELLED.getCode())
                    .set("status", OrderStatus.REFUNDED.getCode()));
            if (moved > 0) {
                reconcileService.writeBestEffort(orderId, LogType.RESTORE, true,
                    0, 0, 0, IdGenerator.nextId(), "paid after cancelled, refund needed payNo=" + payNo);
            } else {
                log.warn("取消转退款 CAS 未命中（状态已被并发修改）orderId={}", orderId);
            }
            return PayResult.NEED_REFUND;
        }

        if (st != OrderStatus.PENDING.getCode()) {
            throw new BaseException(BaseCode.INTERNAL_ERROR, "订单状态异常: " + st);
        }

        // 正常路径：交给独立事务 Bean 完成 CAS + 核销码 + 技师榜 + 提醒（失败整体回滚）
        return confirmTx.confirm(order, payNo);
    }

    /** 支付回调结果。 */
    public enum PayResult {
        /** 首次支付成功，订单转 CONFIRMED。 */
        CONFIRMED,
        /** 重复回调，幂等应答。 */
        IDEMPOTENT,
        /** 订单已取消但收到支付，需退款。 */
        NEED_REFUND
    }
}
