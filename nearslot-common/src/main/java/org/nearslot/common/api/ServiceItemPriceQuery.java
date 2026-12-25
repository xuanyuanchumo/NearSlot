package org.nearslot.common.api;

/** 服务项价格查询（跨模块契约，C-ARCH-01：appointment 不直接依赖 shop 模块）。 */
public interface ServiceItemPriceQuery {

    /** 查询服务项单价（分）；不存在返回 0。 */
    int priceCentOf(Long serviceItemId);
}
