package org.nearslot.appointment.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.appointment.config.AppointmentProperties;
import org.nearslot.appointment.entity.AppointmentOrder;
import org.nearslot.common.api.PointAccountQuery;
import org.nearslot.common.api.UserLevelUpdater;
import org.nearslot.appointment.entity.TimeSlot;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;
import org.nearslot.appointment.mapper.TimeSlotMapper;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.enums.LogType;
import org.nearslot.common.enums.OrderStatus;
import org.nearslot.common.exception.BaseException;
import org.nearslot.framework.lock.DistributedLockTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDateTime;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 支付回调幂等与竞态测试（FR-4.2 / BL-ORD-02）。
 *
 * 关键场景：重复回调、已取消后退款、状态异常、CAS 失败。
 * BL-ORD-02：事务体已拆到 {@link PaymentConfirmTx}（独立 Bean 才能让 @Transactional 生效），
 * 本测试用真实 PaymentConfirmTx + mock mapper 验证状态迁移与副作用；
 * 另在 {@link PaymentConfirmTxTest} 中覆盖事务内 CAS 与副作用。
 */
class PaymentServiceTest {

    private AppointmentOrderMapper orderMapper;
    private TimeSlotMapper slotMapper;
    private ReconcileService reconcileService;
    private DistributedLockTemplate lockTemplate;
    private PaymentService paymentService;
    private TechRankService techRankService;
    private PrepareReminderService prepareReminderService;
    private VoucherService voucherService;
    private PointAccountQuery pointAccountQuery;
    private UserLevelUpdater userLevelUpdater;
    private PaymentConfirmTx confirmTx;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        orderMapper = mock(AppointmentOrderMapper.class);
        slotMapper = mock(TimeSlotMapper.class);
        reconcileService = mock(ReconcileService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);

        // 用直通锁替代真实 Redisson，聚焦业务逻辑
        lockTemplate = mock(DistributedLockTemplate.class);
        when(lockTemplate.withLock(any(), anyLong(), anyLong(), any()))
            .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(3)).get());

        techRankService = mock(TechRankService.class);
        prepareReminderService = mock(PrepareReminderService.class);
        // 核销码服务（FR-6.1）：支付成功即签发，测试里用 mock 聚焦支付状态机
        voucherService = mock(VoucherService.class);
        pointAccountQuery = mock(PointAccountQuery.class);
        userLevelUpdater = mock(UserLevelUpdater.class);
        confirmTx = new PaymentConfirmTx(orderMapper, slotMapper, reconcileService,
            techRankService, prepareReminderService, voucherService,
            pointAccountQuery, userLevelUpdater, new AppointmentProperties());
        paymentService = new PaymentService(orderMapper, reconcileService, lockTemplate, confirmTx);
    }

    private AppointmentOrder order(int status) {
        AppointmentOrder o = new AppointmentOrder();
        o.setId(1001L);
        o.setUserId(2001L);
        o.setSlotId(3001L);
        o.setShopId(5001L);
        o.setServiceStaffId(4001L);
        o.setStatus(status);
        return o;
    }

    private TimeSlot slot() {
        TimeSlot s = new TimeSlot();
        s.setId(3001L);
        s.setStartsAt(LocalDateTime.now().plusDays(1));
        s.setEndsAt(LocalDateTime.now().plusDays(1).plusHours(1));
        return s;
    }

    @Test
    @DisplayName("PENDING 订单首次支付 -> CONFIRMED（CAS 条件更新）")
    void firstPayment_confirms() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.PENDING.getCode()));
        when(slotMapper.selectById(3001L)).thenReturn(slot());
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(PaymentService.PayResult.CONFIRMED, paymentService.onPaid(1001L, "PAY001"));
        verify(orderMapper).update(isNull(), any());
        // 不再用 updateById 整体覆盖
        verify(orderMapper, never()).updateById(any(AppointmentOrder.class));
    }

    /**
     * 回归（2026-11-17 实测缺陷）：签发核销码时传给 VoucherService 的订单必须已是 CONFIRMED。
     */
    @Test
    @DisplayName("首次支付 -> 传给核销服务的订单状态必须是 CONFIRMED")
    void firstPayment_issuesVoucherWithConfirmedStatus() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.PENDING.getCode()));
        when(slotMapper.selectById(3001L)).thenReturn(slot());
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        paymentService.onPaid(1001L, "PAY001");

        verify(voucherService).issueForOrder(org.mockito.ArgumentMatchers
            .<AppointmentOrder>argThat(o -> o.getStatus() == OrderStatus.CONFIRMED.getCode()
                && o.getId().equals(1001L)));
    }

    @Test
    @DisplayName("重复回调 -> IDEMPOTENT，不重复处理")
    void duplicateCallback_isIdempotent() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.CONFIRMED.getCode()));

        assertEquals(PaymentService.PayResult.IDEMPOTENT, paymentService.onPaid(1001L, "PAY001"));
        verify(orderMapper, never()).updateById(org.mockito.ArgumentMatchers.<AppointmentOrder>any());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("已完成订单重复回调 -> IDEMPOTENT")
    void doneOrderCallback_isIdempotent() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.DONE.getCode()));
        assertEquals(PaymentService.PayResult.IDEMPOTENT, paymentService.onPaid(1001L, "PAY001"));
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("已退款订单重复回调 -> NEED_REFUND（幂等，不再改状态）")
    void refundedOrderCallback_isIdempotent() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.REFUNDED.getCode()));
        assertEquals(PaymentService.PayResult.NEED_REFUND, paymentService.onPaid(1001L, "PAY001"));
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("已取消订单收到支付 -> NEED_REFUND（防超卖，CAS 置 REFUNDED）")
    void paidAfterCancelled_needsRefund() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.CANCELLED.getCode()));
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(PaymentService.PayResult.NEED_REFUND, paymentService.onPaid(1001L, "PAY002"));
        verify(orderMapper).update(isNull(), any());
        verify(reconcileService).writeBestEffort(eq(1001L), eq(LogType.RESTORE), eq(true),
            eq(0), eq(0), eq(0), anyLong(), contains("refund needed"));
    }

    @Test
    @DisplayName("已取消订单：CAS 未命中（状态已被并发修改）-> 仍返回 NEED_REFUND 但不重复记对账")
    void paidAfterCancelled_casMissSkipsReconcile() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.CANCELLED.getCode()));
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        assertEquals(PaymentService.PayResult.NEED_REFUND, paymentService.onPaid(1001L, "PAY002"));
        verify(reconcileService, never()).writeBestEffort(anyLong(), any(), anyBoolean(),
            anyInt(), anyInt(), anyInt(), anyLong(), anyString());
    }

    @Test
    @DisplayName("订单不存在 -> 抛 NOT_FOUND")
    void orderNotFound_throws() {
        when(orderMapper.selectById(9999L)).thenReturn(null);
        assertThrows(RuntimeException.class, () -> paymentService.onPaid(9999L, "PAY003"));
    }

    @Test
    @DisplayName("抢锁失败（withLock 返回 null）-> 42902 IDEMPOTENT_HIT，不返回 500")
    void lockConflict_throwsIdempotentHit() {
        // doReturn 避免触发 setUp 中 thenAnswer 的既有桩（参数为 null 时会 NPE）
        doReturn(null).when(lockTemplate).withLock(any(), anyLong(), anyLong(), any());

        BaseException ex = assertThrows(BaseException.class,
            () -> paymentService.onPaid(1001L, "PAY004"));
        assertEquals(BaseCode.IDEMPOTENT_HIT, ex.getCode());
    }

    @Test
    @DisplayName("PENDING 但 CAS 未命中且已被并发确认 -> IDEMPOTENT，不签发核销码")
    void pendingButCasMiss_isIdempotent() {
        AppointmentOrder pending = order(OrderStatus.PENDING.getCode());
        AppointmentOrder confirmed = order(OrderStatus.CONFIRMED.getCode());
        when(orderMapper.selectById(1001L)).thenReturn(pending, confirmed);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        assertEquals(PaymentService.PayResult.IDEMPOTENT, paymentService.onPaid(1001L, "PAY005"));
        verify(voucherService, never()).issueForOrder(any());
        verify(techRankService, never()).recordDeal(anyLong(), any(), any());
    }

    @Test
    @DisplayName("PENDING 但 CAS 未命中且订单已被并发取消 -> NEED_REFUND 并记退款对账（钱已付不能静默幂等）")
    void pendingButCasMissCancelled_needsRefund() {
        AppointmentOrder pending = order(OrderStatus.PENDING.getCode());
        AppointmentOrder cancelled = order(OrderStatus.CANCELLED.getCode());
        when(orderMapper.selectById(1001L)).thenReturn(pending, cancelled);
        // 第一次 update 是 CONFIRMED CAS（0 行），第二次是 CANCELLED→REFUNDED（1 行）
        when(orderMapper.update(isNull(), any())).thenReturn(0, 1);

        assertEquals(PaymentService.PayResult.NEED_REFUND, paymentService.onPaid(1001L, "PAY008"));
        verify(voucherService, never()).issueForOrder(any());
        verify(reconcileService).writeBestEffort(eq(1001L), eq(LogType.RESTORE), eq(true),
            eq(0), eq(0), eq(0), anyLong(), contains("refund needed"));
    }

    @Test
    @DisplayName("PENDING 但 CAS 未命中且状态异常（订单消失）-> 抛 50001，不伪装成幂等成功")
    void pendingButCasMissUnknownStatus_throws() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.PENDING.getCode()), (AppointmentOrder) null);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        BaseException ex = assertThrows(BaseException.class, () -> paymentService.onPaid(1001L, "PAY009"));
        assertEquals(BaseCode.INTERNAL_ERROR, ex.getCode());
    }

    @Test
    @DisplayName("首次支付 -> 记录技师榜 + 排提醒（副作用齐全）")
    void firstPayment_recordsRankAndSchedulesReminder() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.PENDING.getCode()));
        TimeSlot s = slot();
        when(slotMapper.selectById(3001L)).thenReturn(s);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals(PaymentService.PayResult.CONFIRMED, paymentService.onPaid(1001L, "PAY006"));

        verify(techRankService).recordDeal(eq(5001L), eq(4001L), any());
        verify(prepareReminderService).schedule(eq(1001L), eq(s.getStartsAt()), anyInt());
    }

    @Test
    @DisplayName("副作用抛异常 -> 异常向上传播（事务 Bean 负责回滚，不再吞掉）")
    void sideEffectFailurePropagates() {
        when(orderMapper.selectById(1001L)).thenReturn(order(OrderStatus.PENDING.getCode()));
        when(slotMapper.selectById(3001L)).thenReturn(slot());
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        doThrow(new IllegalStateException("voucher insert failed"))
            .when(voucherService).issueForOrder(any());

        assertThrows(IllegalStateException.class, () -> paymentService.onPaid(1001L, "PAY007"));
    }

    @Test
    @DisplayName("事务体必须是独立 Spring Bean（@Transactional 才会被代理）")
    void confirmTxIsSpringComponent() {
        assertNotNull(PaymentConfirmTx.class.getAnnotation(org.springframework.stereotype.Component.class));
        var m = assertDoesNotThrow(() -> PaymentConfirmTx.class.getMethod("confirm",
            AppointmentOrder.class, String.class));
        assertNotNull(m.getAnnotation(org.springframework.transaction.annotation.Transactional.class));
    }
}
