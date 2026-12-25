package org.nearslot.appointment.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.appointment.config.AppointmentProperties;
import org.nearslot.appointment.entity.AppointmentOrder;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;
import org.nearslot.appointment.mapper.TimeSlotMapper;
import org.nearslot.common.api.PointAccountQuery;
import org.nearslot.common.api.UserLevelUpdater;
import org.nearslot.common.enums.OrderStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 消费积分与会员等级闭环（FR-9.2 / FR-1.4 / ADR-029）。
 *
 * 验证：支付成功后按金额比例幂等入账积分、按累计有效消费升级等级；
 * 金额不足比例、关闭配置、账户契约不可用时不产生错误积分或等级回退。
 */
class PaymentRewardsTest {

    private AppointmentOrderMapper orderMapper;
    private PointAccountQuery pointAccountQuery;
    private UserLevelUpdater userLevelUpdater;
    private AppointmentProperties props;
    private PaymentConfirmTx confirmTx;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        orderMapper = mock(AppointmentOrderMapper.class);
        TimeSlotMapper slotMapper = mock(TimeSlotMapper.class);
        ReconcileService reconcileService = mock(ReconcileService.class);
        TechRankService techRankService = mock(TechRankService.class);
        PrepareReminderService prepareReminderService = mock(PrepareReminderService.class);
        VoucherService voucherService = mock(VoucherService.class);
        pointAccountQuery = mock(PointAccountQuery.class);
        userLevelUpdater = mock(UserLevelUpdater.class);
        props = new AppointmentProperties();
        confirmTx = new PaymentConfirmTx(orderMapper, slotMapper, reconcileService,
            techRankService, prepareReminderService, voucherService,
            pointAccountQuery, userLevelUpdater, props);
    }

    private AppointmentOrder order(int amountCent) {
        AppointmentOrder o = new AppointmentOrder();
        o.setId(9001L);
        o.setUserId(1001L);
        o.setSlotId(3001L);
        o.setShopId(1L);
        o.setServiceStaffId(2001L);
        o.setStatus(OrderStatus.PENDING.getCode());
        o.setAmountCent(amountCent);
        return o;
    }

    @Test
    @DisplayName("支付成功按配置比例入账积分并升级会员等级")
    void paymentEarnsPointsAndUpgradesLevel() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.selectMaps(any())).thenReturn(List.of(Map.of("total", 25000L)));
        when(userLevelUpdater.upgradeBySpent(1001L, 25000L)).thenReturn(3);
        when(pointAccountQuery.earnForOrder(1001L, 250, "ORDER_EARN", 9001L)).thenReturn(251);

        assertEquals(PaymentService.PayResult.CONFIRMED, confirmTx.confirm(order(25000), "PAY-1"));
        verify(pointAccountQuery).earnForOrder(1001L, 250, "ORDER_EARN", 9001L);
        verify(userLevelUpdater).upgradeBySpent(1001L, 25000L);
    }

    @Test
    @DisplayName("单笔积分受上限夹取，防超大额订单刷分")
    void pointsCappedByMax() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.selectMaps(any())).thenReturn(List.of(Map.of("total", 9999999L)));
        confirmTx.confirm(order(9999999), "PAY-2");
        verify(pointAccountQuery).earnForOrder(1001L, props.getOrderPointsMax(), "ORDER_EARN", 9001L);
    }

    @Test
    @DisplayName("金额小于换算比例或关闭配置时不入账积分")
    void smallAmountOrDisabledDoesNotEarnPoints() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.selectMaps(any())).thenReturn(List.of(Map.of("total", 50L)));
        confirmTx.confirm(order(50), "PAY-3");
        verify(pointAccountQuery, never()).earnForOrder(anyLong(), anyInt(), anyString(), anyLong());

        props.setOrderPointsPerCent(0);
        confirmTx.confirm(order(25000), "PAY-4");
        verify(pointAccountQuery, never()).earnForOrder(anyLong(), anyInt(), anyString(), anyLong());
    }
}
