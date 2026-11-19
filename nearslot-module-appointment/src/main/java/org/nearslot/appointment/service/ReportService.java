package org.nearslot.appointment.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.RequiredArgsConstructor;
import org.nearslot.appointment.entity.AppointmentOrder;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;
import org.nearslot.common.enums.OrderStatus;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商家经营数据报表（BL-OPS-01 / FR-14）。
 *
 * 设计：
 * - 纯 SQL 聚合（QueryWrapper selectMaps group by），不在 Java 侧拉全表再算——
 *   聚合下推 DB，避免随订单量线性增长的内存开销；
 * - 角色/店铺过滤由 Controller 层传入 shopId（MERCHANT 只看本店，PLATFORM 可看全量）；
 * - 收入只统计 CONFIRMED/DONE（支付成功口径），REFUNDED 不计入收入但计入退款率语境。
 */
@Service
@RequiredArgsConstructor
public class ReportService {

    private final AppointmentOrderMapper orderMapper;

    /** 经营概览：今日/本周订单数与收入、各状态分布。 */
    public Map<String, Object> summary(Long shopId, boolean allShops) {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate today = LocalDate.now();
        LocalDateTime dayStart = today.atStartOfDay();
        LocalDateTime weekStart = today.minusDays(6).atStartOfDay();

        out.put("todayOrders", countOrders(shopId, allShops, dayStart, null, null));
        out.put("weekOrders", countOrders(shopId, allShops, weekStart, null, null));
        out.put("todayRevenueCent", sumRevenue(shopId, allShops, dayStart, null));
        out.put("weekRevenueCent", sumRevenue(shopId, allShops, weekStart, null));
        out.put("statusDistribution", statusDistribution(shopId, allShops));
        return out;
    }

    /** 近 N 日趋势（按日聚合订单数与收入；日期无数据补零）。 */
    public List<Map<String, Object>> dailyTrend(Long shopId, boolean allShops, int days) {
        int n = Math.max(1, Math.min(days, 30));
        LocalDate today = LocalDate.now();
        LocalDateTime start = today.minusDays(n - 1L).atStartOfDay();
        LocalDateTime end = today.plusDays(1).atStartOfDay();

        QueryWrapper<AppointmentOrder> q = new QueryWrapper<AppointmentOrder>()
            .select("DATE(created_at) AS d", "COUNT(*) AS cnt",
                "COALESCE(SUM(CASE WHEN status IN (2,4) THEN amount_cent ELSE 0 END),0) AS revenue")
            .ge("created_at", start)
            .lt("created_at", end)
            .groupBy("DATE(created_at)");
        if (!allShops && shopId != null) {
            q.eq("shop_id", shopId);
        }
        Map<String, long[]> byDate = new LinkedHashMap<>();
        for (var row : orderMapper.selectMaps(q)) {
            Object d = row.get("d");
            long cnt = ((Number) row.getOrDefault("cnt", 0)).longValue();
            long rev = ((Number) row.getOrDefault("revenue", 0)).longValue();
            byDate.put(String.valueOf(d), new long[]{cnt, rev});
        }
        List<Map<String, Object>> trend = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String date = today.minusDays(n - 1L - i).toString();
            long[] v = byDate.getOrDefault(date, new long[]{0, 0});
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", date);
            m.put("orders", v[0]);
            m.put("revenueCent", v[1]);
            trend.add(m);
        }
        return trend;
    }

    private long countOrders(Long shopId, boolean allShops, LocalDateTime from,
                             LocalDateTime to, Integer status) {
        QueryWrapper<AppointmentOrder> q = new QueryWrapper<>();
        applyRange(q, shopId, allShops, from, to, status);
        Long c = orderMapper.selectCount(q);
        return c == null ? 0 : c;
    }

    private long sumRevenue(Long shopId, boolean allShops, LocalDateTime from, LocalDateTime to) {
        QueryWrapper<AppointmentOrder> q = new QueryWrapper<>();
        applyRange(q, shopId, allShops, from, to, null);
        // 支付成功口径：CONFIRMED(2) + DONE(4)
        q.in("status", OrderStatus.CONFIRMED.getCode(), OrderStatus.DONE.getCode());
        List<Map<String, Object>> rows = orderMapper.selectMaps(
            q.select("COALESCE(SUM(amount_cent),0) AS revenue"));
        if (rows == null || rows.isEmpty()) return 0;
        Number n = (Number) rows.get(0).getOrDefault("revenue", 0);
        return n == null ? 0 : n.longValue();
    }

    /** 各状态订单分布（状态码 -> 条数）。 */
    private Map<String, Long> statusDistribution(Long shopId, boolean allShops) {
        QueryWrapper<AppointmentOrder> q = new QueryWrapper<AppointmentOrder>()
            .select("status", "COUNT(*) AS cnt")
            .groupBy("status");
        if (!allShops && shopId != null) {
            q.eq("shop_id", shopId);
        }
        Map<String, Long> dist = new LinkedHashMap<>();
        for (var row : orderMapper.selectMaps(q)) {
            Number s = (Number) row.get("status");
            Number c = (Number) row.getOrDefault("cnt", 0);
            if (s != null) dist.put(String.valueOf(s.intValue()), c.longValue());
        }
        return dist;
    }

    private void applyRange(QueryWrapper<AppointmentOrder> q, Long shopId, boolean allShops,
                            LocalDateTime from, LocalDateTime to, Integer status) {
        if (!allShops && shopId != null) q.eq("shop_id", shopId);
        if (from != null) q.ge("created_at", from);
        if (to != null) q.lt("created_at", to);
        if (status != null) q.eq("status", status);
    }
}
