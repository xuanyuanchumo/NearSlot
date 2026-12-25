package org.nearslot.appointment.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.appointment.config.AppointmentProperties;
import org.nearslot.appointment.entity.AppointmentOrder;
import org.nearslot.appointment.entity.TimeSlot;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;
import org.nearslot.common.api.ServiceItemPriceQuery;
import org.nearslot.common.enums.OrderStatus;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Hold 落单金额快照（FR-4.1 / FR-9.2 / ADR-029）。 */
class HoldPersistenceTest {

    private final AppointmentOrderMapper orderMapper = mock(AppointmentOrderMapper.class);
    private final ServiceItemPriceQuery priceQuery = mock(ServiceItemPriceQuery.class);
    private final HoldPersistence service =
        new HoldPersistence(orderMapper, new AppointmentProperties(), priceQuery);

    private TimeSlot slot(Long itemId) {
        TimeSlot s = new TimeSlot();
        s.setId(3001L);
        s.setShopId(1L);
        s.setServiceStaffId(2L);
        s.setServiceItemId(itemId);
        return s;
    }

    @Test
    @DisplayName("落单时按服务项价格快照订单金额（分）")
    void snapshotsServiceItemPrice() {
        when(priceQuery.priceCentOf(99L)).thenReturn(19800);
        service.persistHold(1001L, slot(99L), 9001L);
        ArgumentCaptor<AppointmentOrder> cap = ArgumentCaptor.forClass(AppointmentOrder.class);
        verify(orderMapper).insert(cap.capture());
        assertEquals(19800, cap.getValue().getAmountCent());
        assertEquals(OrderStatus.PENDING.getCode(), cap.getValue().getStatus());
        assertEquals(1001L, cap.getValue().getUserId());
    }

    @Test
    @DisplayName("服务项缺失或价格为空时金额保持 0，不抛异常")
    void fallsBackToZeroWhenPriceAbsent() {
        when(priceQuery.priceCentOf(null)).thenReturn(0);
        service.persistHold(1001L, slot(null), 9002L);
        ArgumentCaptor<AppointmentOrder> cap = ArgumentCaptor.forClass(AppointmentOrder.class);
        verify(orderMapper).insert(cap.capture());
        assertEquals(0, cap.getValue().getAmountCent());
    }
}
