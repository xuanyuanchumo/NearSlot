package org.nearslot.appointment.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import java.time.LocalDate;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 经营报表服务测试（BL-OPS-01 / FR-14）。
 *
 * 锁死口径：收入只统计 CONFIRMED+DONE（支付成功口径）；
 * trend 缺数据日补零（前端图表不跳轴）；全量/本店过滤语义。
 */
class ReportServiceTest {

    private AppointmentOrderMapper mapper;
    private ReportService service;

    @BeforeEach
    void setUp() {
        mapper = mock(AppointmentOrderMapper.class);
        service = new ReportService(mapper);
    }

    private Map<String, Object> row(Object d, long cnt, long rev) {
        return Map.of("d", d, "cnt", cnt, "revenue", rev);
    }

    @Test
    @DisplayName("dailyTrend: 7 天窗口缺数据日补零（前端图表不跳轴）")
    void trendPadsMissingDays() {
        // DB 只返回「今天」1 天数据，其余 6 天补零
        String today = LocalDate.now().toString();
        when(mapper.selectMaps(any())).thenReturn(List.of(
            row(today, 3L, 15000L)));

        List<Map<String, Object>> trend = service.dailyTrend(1L, false, 7);
        assertEquals(7, trend.size(), "窗口天数固定 7");
        assertEquals(3L, ((Number) trend.get(6).get("orders")).longValue(),
            "今天（最后一天）有数据");
        assertEquals(0L, ((Number) trend.get(0).get("orders")).longValue(),
            "第一天补零");
        assertEquals(15000L, ((Number) trend.get(6).get("revenueCent")).longValue());
    }

    @Test
    @DisplayName("dailyTrend: 收入口径只含 CONFIRMED+DONE（SELECT 列断言）")
    void revenueOnlyPaidStatuses() {
        when(mapper.selectMaps(any())).thenReturn(List.of());
        service.dailyTrend(1L, false, 7);
        var captor = org.mockito.ArgumentCaptor.forClass(QueryWrapper.class);
        verify(mapper).selectMaps(captor.capture());
        // select 列里带 CASE WHEN status IN (2,4)（支付成功口径）与 amount_cent
        String select = captor.getValue().getSqlSelect();
        assertTrue(select != null && select.contains("status IN (2,4)"),
            "聚合应过滤支付成功状态，实际 select=" + select);
        assertTrue(select.contains("amount_cent"), "聚合收入列");
        assertTrue(captor.getValue().getCustomSqlSegment().contains("shop_id"),
            "本店过滤");
    }

    @Test
    @DisplayName("dailyTrend: allShops=true 不加 shop_id 过滤")
    void allShopsSkipsShopFilter() {
        when(mapper.selectMaps(any())).thenReturn(List.of());
        service.dailyTrend(null, true, 7);
        var captor = org.mockito.ArgumentCaptor.forClass(QueryWrapper.class);
        verify(mapper).selectMaps(captor.capture());
        assertFalse(captor.getValue().getCustomSqlSegment().contains("shop_id"),
            "平台视角不加店铺过滤");
    }

    @Test
    @DisplayName("summary: 数字来自聚合（today/week/revenue/statusDistribution）")
    void summaryNumbers() {
        when(mapper.selectMaps(any())).thenAnswer(inv -> {
            QueryWrapper<?> w = inv.getArgument(0);
            String seg = w.getCustomSqlSegment();
            if (seg.contains("GROUP BY status")) {
                return List.of(
                    Map.of("status", 4, "cnt", 3L),
                    Map.of("status", 3, "cnt", 2L));
            }
            // BL-PERF-01：今日/本周 4 项指标合并为一条条件聚合 SQL
            return List.of(Map.of("today_orders", 5L, "week_orders", 9L,
                "today_revenue", 8000L, "week_revenue", 25000L));
        });

        Map<String, Object> out = service.summary(1L, false);
        assertEquals(5L, ((Number) out.get("todayOrders")).longValue());
        assertEquals(9L, ((Number) out.get("weekOrders")).longValue());
        assertEquals(8000L, ((Number) out.get("todayRevenueCent")).longValue());
        assertEquals(25000L, ((Number) out.get("weekRevenueCent")).longValue());
        var dist = (Map<?, ?>) out.get("statusDistribution");
        assertEquals(3L, ((Number) dist.get("4")).longValue());
        // BL-PERF-01：summary 只执行 2 次聚合查询（窗口条件聚合 + 状态分布），不再 5 次扫描
        verify(mapper, times(2)).selectMaps(any());
        verify(mapper, never()).selectCount(any());
        // 条件聚合里收入口径仍只含 CONFIRMED+DONE
        var captor = org.mockito.ArgumentCaptor.forClass(QueryWrapper.class);
        verify(mapper, times(2)).selectMaps(captor.capture());
        String windowSql = String.valueOf(captor.getAllValues().get(0).getSqlSelect());
        assertTrue(windowSql.contains("status IN (2,4)"), "收入口径必须只含 2,4，实际=" + windowSql);
        assertTrue(windowSql.contains("today_revenue"), "今日收入列");
        assertTrue(windowSql.contains("week_revenue"), "本周收入列");
    }

    @Test
    @DisplayName("BL-OPS-03：statusDistribution 必须限定近 7 日窗口（与订单/收入口径一致）")
    void statusDistributionIsWindowed() {
        when(mapper.selectCount(any())).thenReturn(0L);
        when(mapper.selectMaps(any())).thenReturn(List.of());
        service.summary(1L, false);
        var captor = org.mockito.ArgumentCaptor.forClass(QueryWrapper.class);
        verify(mapper, atLeastOnce()).selectMaps(captor.capture());
        // select("status", "COUNT(*) AS cnt") 被 MyBatis-Plus 以占位符形式写入 sqlSelect，
        // 真实 SQL 由 customSqlSegment（WHERE/GROUP BY）决定：groupBy("status") 必出现。
        var statusQuery = captor.getAllValues().stream()
            .filter(w -> w.getSqlSelect() != null && w.getSqlSelect().contains("AS cnt"))
            .findFirst().orElseThrow();
        String seg = statusQuery.getCustomSqlSegment();
        assertTrue(seg.contains("GROUP BY status"), "必须是按状态聚合，实际：" + seg);
        assertTrue(seg.contains("created_at"), "状态分布必须带时间范围条件，实际：" + seg);
        assertTrue(seg.contains("shop_id"), "商家视角必须带店铺过滤");
    }

    @Test
    @DisplayName("BL-OPS-03 + BL-PERF-01：summary 仅 2 次聚合；订单数全状态、收入仅 2/4、状态分布带窗口")
    void summaryUsesTwoAggregatesWithUnifiedWindow() {
        when(mapper.selectMaps(any())).thenReturn(List.of());
        service.summary(null, true);
        var captor = org.mockito.ArgumentCaptor.forClass(QueryWrapper.class);
        verify(mapper, times(2)).selectMaps(captor.capture());
        verify(mapper, never()).selectCount(any());
        // 1) 窗口条件聚合：订单数（全状态 COUNT/SUM CASE 1）+ 收入（status IN (2,4)）
        var windowQuery = captor.getAllValues().get(0);
        String windowSql = windowQuery.getSqlSelect();
        assertTrue(windowSql.contains("COUNT(*) AS week_orders"),
            "订单数统计全状态下单量，不得按 status 过滤，实际=" + windowSql);
        assertTrue(windowSql.contains("status IN (2,4)"), "收入口径必须只含 2/4，实际=" + windowSql);
        assertFalse(windowQuery.getCustomSqlSegment().contains("shop_id"), "平台视角不加店铺过滤");
        // 2) 状态分布：限定近 7 日窗口 + 按 status 分组
        var statusQuery = captor.getAllValues().get(1);
        String seg = statusQuery.getCustomSqlSegment();
        assertTrue(seg.contains("GROUP BY status"), "状态分布按状态分组，实际=" + seg);
        assertTrue(seg.contains("created_at"), "状态分布带时间窗口条件，实际=" + seg);
    }
}
