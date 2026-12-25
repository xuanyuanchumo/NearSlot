package org.nearslot.shop.api;

import lombok.RequiredArgsConstructor;
import org.nearslot.common.api.ServiceItemPriceQuery;
import org.nearslot.shop.entity.ServiceItem;
import org.nearslot.shop.mapper.ServiceItemMapper;
import org.springframework.stereotype.Service;

/** 服务项价格契约实现（由 shop 模块持有 service_item 表所有权）。 */
@Service
@RequiredArgsConstructor
public class ServiceItemPriceQueryImpl implements ServiceItemPriceQuery {

    private final ServiceItemMapper serviceItemMapper;

    @Override
    public int priceCentOf(Long serviceItemId) {
        if (serviceItemId == null) return 0;
        ServiceItem item = serviceItemMapper.selectById(serviceItemId);
        return item == null || item.getPriceCent() == null ? 0 : item.getPriceCent();
    }
}
