package org.nearslot.shop.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.context.UserHolder;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.framework.bloom.BloomFilterHandler;
import org.nearslot.framework.cache.CacheManager;
import org.nearslot.framework.mq.CacheInvalidationPublisher;
import org.nearslot.shop.entity.ServiceItem;
import org.nearslot.shop.entity.Shop;
import org.nearslot.shop.entity.Technician;
import org.nearslot.shop.mapper.ServiceItemMapper;
import org.nearslot.shop.mapper.ShopMapper;
import org.nearslot.shop.mapper.TechnicianMapper;
import org.nearslot.shop.mapper.TechnicianSkillMapper;

import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 服务商查询单测（FR-2.1/2.3）。
 *
 * 重点锁住 2026-11-17 修正的两点：
 * 1. 布隆过滤器**不再作为业务正确性判定**：未命中仍要回源 DB，
 *    否则多实例部署时 A 实例新建的店在 B 实例恒 404；
 * 2. 分页改走 MyBatis-Plus Page，不再手拼 LIMIT。
 */
class ShopServiceTest {

    private static final Long SHOP_ID = 5001L;

    private ShopMapper shopMapper;
    private CacheManager cacheManager;
    private BloomFilterHandler bloomFilter;
    private ShopService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        shopMapper = mock(ShopMapper.class);
        bloomFilter = mock(BloomFilterHandler.class);
        cacheManager = mock(CacheManager.class);
        service = new ShopService(shopMapper, cacheManager, bloomFilter,
            mock(org.springframework.data.redis.core.StringRedisTemplate.class),
            mock(TechnicianMapper.class),
            new org.nearslot.shop.config.ShopProperties());
    }

    private Shop shop(long id) {
        Shop s = new Shop();
        s.setId(id);
        s.setName("静心养生馆");
        s.setTypeId(1L);
        return s;
    }

    @Test
    @DisplayName("queryById: 缓存命中 -> 返回实体")
    @SuppressWarnings("unchecked")
    void queryByIdCacheHit() {
        when(cacheManager.get(anyString(), any(), any(Function.class), anyLong()))
            .thenReturn(shop(SHOP_ID));

        assertEquals(SHOP_ID, service.queryById(SHOP_ID).getId());
    }

    @Test
    @DisplayName("queryById: 布隆未命中但 DB 有 -> 仍返回（布隆不得决定业务正确性）")
    @SuppressWarnings("unchecked")
    void queryByIdBloomMissStillReturns() {
        when(bloomFilter.mightContain("shop", String.valueOf(SHOP_ID))).thenReturn(false);
        when(cacheManager.get(anyString(), any(), any(Function.class), anyLong()))
            .thenReturn(shop(SHOP_ID));

        // 关键回归：B 实例没预热到该店时，不能误判 404
        assertEquals(SHOP_ID, service.queryById(SHOP_ID).getId());
        // 命中真实数据后应回写布隆（增量自愈）
        verify(bloomFilter).put("shop", String.valueOf(SHOP_ID));
    }

    @Test
    @DisplayName("queryById: DB 也没有 -> 40401")
    @SuppressWarnings("unchecked")
    void queryByIdNotFound() {
        when(bloomFilter.mightContain(anyString(), anyString())).thenReturn(false);
        when(cacheManager.get(anyString(), any(), any(Function.class), anyLong()))
            .thenReturn(null);

        BaseException ex = assertThrows(BaseException.class, () -> service.queryById(SHOP_ID));

        assertEquals(BaseCode.NOT_FOUND, ex.getCode());
    }

    @Test
    @DisplayName("queryById: L1/L2 未命中时 loader 回源 DB 并回写布隆（BL-PERF-01 附近批量读穿共用该 key）")
    @SuppressWarnings("unchecked")
    void queryByIdLoaderGoesToDb() {
        when(bloomFilter.mightContain(anyString(), anyString())).thenReturn(false);
        when(cacheManager.get(anyString(), any(), any(Function.class), anyLong()))
            .thenAnswer(inv -> ((Function<String, Shop>) inv.getArgument(2)).apply(inv.getArgument(0)));
        when(shopMapper.selectById(SHOP_ID)).thenReturn(shop(SHOP_ID));

        assertEquals(SHOP_ID, service.queryById(SHOP_ID).getId());
        verify(shopMapper).selectById(SHOP_ID);
        verify(bloomFilter).put("shop", String.valueOf(SHOP_ID));
    }

    @Test
    @DisplayName("addGeo/removeGeo: 建店写 GEO、删店清 GEO（BL-PERF-01 外部索引同生命周期）")
    @SuppressWarnings("unchecked")
    void addAndRemoveGeo() {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var geo = mock(org.springframework.data.redis.core.GeoOperations.class);
        when(redis.opsForGeo()).thenReturn(geo);
        var s = new ShopService(shopMapper, cacheManager, bloomFilter, redis,
            mock(TechnicianMapper.class), new org.nearslot.shop.config.ShopProperties());

        s.addGeo(SHOP_ID, 120.15, 30.28);
        s.removeGeo(SHOP_ID);
        s.removeGeo(null);

        verify(geo).add(anyString(), any(org.springframework.data.geo.Point.class), eq(String.valueOf(SHOP_ID)));
        verify(geo, times(1)).remove(anyString(), eq(String.valueOf(SHOP_ID)));
    }

    @Test
    @DisplayName("page: 走 MP Page，返回统一 PageResult 结构")
    void pageUsesMpPagination() {
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Shop> p =
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 10);
        p.setRecords(List.of(shop(1L), shop(2L)));
        p.setTotal(2);
        when(shopMapper.selectPage(any(), any())).thenReturn(p);

        var res = service.page(1, 10, null);

        assertEquals(2, res.items().size());
        assertEquals(2, res.total());
        assertEquals(1, res.page());
        // 关键：必须走 selectPage（由分页插件生成 count+limit），不能手拼 SQL
        verify(shopMapper).selectPage(any(), any());
        verify(shopMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("page: size 超上限被钳制到 50（防大页拖垮 DB）")
    void pageClampsSize() {
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Shop> p =
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 50);
        p.setRecords(List.of());
        when(shopMapper.selectPage(any(), any())).thenReturn(p);

        service.page(1, 100000, null);   // 超出上限 -> 被 ShopProperties.maxPageSize 钳制

        verify(shopMapper).selectPage(argThat(page ->
            ((com.baomidou.mybatisplus.extension.plugins.pagination.Page<?>) page).getSize() == 50),
            any());
    }

    @Test
    @DisplayName("searchNearby: 多店批量读穿（BL-PERF-01）：只发 1 次 selectBatchIds，不再 N+1 selectById")
    @SuppressWarnings("unchecked")
    void searchNearbyBatchesShopLookup() {
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var props = new org.nearslot.shop.config.ShopProperties();
        var geoService = new ShopService(shopMapper, cacheManager, bloomFilter, redis,
            mock(TechnicianMapper.class), props);
        // 版本探测 + GEO 返回 3 个 member
        when(redis.execute(any(org.springframework.data.redis.core.RedisCallback.class))).thenAnswer(inv -> {
            java.util.Properties p = new java.util.Properties();
            p.setProperty("redis_version", "7.2.4");
            return p;
        });
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList(), any(Object[].class)))
            .thenReturn(List.of("5001", "5002", "5003"));
        // getAll 直通 batchLoader（验证只做一次批量回源，且保持 GEO 距离顺序）
        when(cacheManager.getAll(anyCollection(), eq(Shop.class), any(), anyLong())).thenAnswer(inv -> {
            java.util.Collection<String> keys = inv.getArgument(0);
            java.util.function.Function<java.util.Collection<String>, java.util.Map<String, Shop>> loader = inv.getArgument(2);
            java.util.Map<String, Shop> out = new java.util.HashMap<>();
            java.util.List<Long> missingIds = new java.util.ArrayList<>();
            for (String key : keys) missingIds.add(Long.valueOf(key.substring(key.lastIndexOf(':') + 1)));
            when(shopMapper.selectBatchIds(missingIds)).thenReturn(List.of(shop(5003L), shop(5001L), shop(5002L)));
            out.putAll(loader.apply(keys));
            return out;
        });

        var shops = geoService.searchNearby(120.15, 30.28, 5.0);

        assertEquals(List.of(5001L, 5002L, 5003L), shops.stream().map(Shop::getId).toList(),
            "输出必须保持 GEO 距离顺序");
        verify(shopMapper, times(1)).selectBatchIds(anyCollection());
        verify(shopMapper, never()).selectById(any());
        verify(cacheManager, times(1)).getAll(anyCollection(), eq(Shop.class), any(), anyLong());
    }
}
