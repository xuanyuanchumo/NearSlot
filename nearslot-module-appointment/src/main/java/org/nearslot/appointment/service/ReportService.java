package org.nearslot.appointment.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.RequiredArgsConstructor;
import org.nearslot.appointment.entity.AppointmentOrder;
import org.nearslot.appointment.mapper.AppointmentOrderMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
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
 *
 * **BL-PERF-01 + BL-OPS-03 合并口径（2026-12-24）**：
 * - 时间窗口统一为 [今天-6 天 00:00, 次日 00:00)（近 7 日），今日与本周指标同源；
 * - 今日/本周订单数（全状态下单量）与支付成功收入合并为**一次条件聚合**（原 4 次扫描 → 1 次）；
 * - statusDistribution 同样限定近 7 日窗口（原全量历史与订单/收入口径不一致）；
 * - 整个 summary 由 5 次聚合扫描降为 2 次。
 */
@Service
@RequiredArgsConstructor
public class ReportService {

    private final AppointmentOrderMapper orderMapper;

    private static final DateTimeFormatter DATETIME_FMT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 经营概览：今日/近 7 日订单数、支付成功收入与近 7 日状态分布。 */
    public Map<String, Object> summary(Long shopId, boolean allShops) {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate today = LocalDate.now();
        LocalDateTime dayStart = today.atStartOfDay();
        LocalDateTime weekStart = today.minusDays(6).atStartOfDay();
        LocalDateTime weekEnd = today.plusDays(1).atStartOfDay();

        // BL-PERF-01：今日/本周订单数与收入合并为一次条件聚合（一条 SQL 同时算出四项）。
        Map<String, Object> window = windowAggregates(shopId, allShops, dayStart, weekStart, weekEnd);
        out.put("todayOrders", window.get("todayOrders"));
        out.put("weekOrders", window.get("weekOrders"));
        out.put("todayRevenueCent", window.get("todayRevenueCent"));
        out.put("weekRevenueCent", window.get("weekRevenueCent"));
        // BL-OPS-03：状态分布限定近 7 日窗口，与订单/收入口径一致。
        out.put("statusDistribution", statusDistribution(shopId, allShops, weekStart, weekEnd));
        return out;
    }

    /**
     * 今日/本周窗口的一次性条件聚合（BL-PERF-01）。
     *
     * 收入口径不变：仅 CONFIRMED(2)+DONE(4) 计入，按 created_at 归属窗口；
     * 订单数统计窗口内全部状态下单量。列名是固定常量，今日边界由服务端固定格式生成，
     * 不拼接任何用户输入。
     */
    private Map<String, Object> windowAggregates(Long shopId, boolean allShops,
                                                 LocalDateTime dayStart, LocalDateTime weekStart,
                                                 LocalDateTime weekEnd) {
        String ds = dayStart.format(DATETIME_FMT);
        String select = "COALESCE(SUM(CASE WHEN created_at >= '" + ds + "' THEN 1 ELSE 0 END),0) AS today_orders, "
            + "COUNT(*) AS week_orders, "
            + "COALESCE(SUM(CASE WHEN created_at >= '" + ds + "' AND status IN (2,4) THEN amount_cent ELSE 0 END),0) AS today_revenue, "
            + "COALESCE(SUM(CASE WHEN status IN (2,4) THEN amount_cent ELSE 0 END),0) AS week_revenue";
        QueryWrapper<AppointmentOrder> q = new QueryWrapper<AppointmentOrder>()
            .select(select)
            .ge("created_at", weekStart)
            .lt("created_at", weekEnd);
        if (!allShops && shopId != null) q.eq("shop_id", shopId);
        List<Map<String, Object>> rows = orderMapper.selectMaps(q);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("todayOrders", 0L);
        out.put("weekOrders", 0L);
        out.put("todayRevenueCent", 0L);
        out.put("weekRevenueCent", 0L);
        if (rows == null || rows.isEmpty() || rows.get(0) == null) return out;
        Map<String, Object> row = rows.get(0);
        out.put("todayOrders", num(row, "today_orders"));
        out.put("weekOrders", num(row, "week_orders"));
        out.put("todayRevenueCent", num(row, "today_revenue"));
        out.put("weekRevenueCent", num(row, "week_revenue"));
        return out;
    }

    private static long num(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v instanceof Number n ? n.longValue() : 0L;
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
        List<Map<String, Object>> rows = orderMapper.selectMaps(q);
        if (rows != null) {
            for (var row : rows) {
                if (row == null) continue;
                Object d = row.get("d");
                long cnt = ((Number) row.getOrDefault("cnt", 0)).longValue();
                long rev = ((Number) row.getOrDefault("revenue", 0)).longValue();
                byDate.put(String.valueOf(d), new long[]{cnt, rev});
            }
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

    /** 各状态订单分布（状态码 -> 条数），限定与订单/收入相同的时间窗口。 */
    private Map<String, Long> statusDistribution(Long shopId, boolean allShops,
                                                 LocalDateTime from, LocalDateTime to) {
        QueryWrapper<AppointmentOrder> q = new QueryWrapper<AppointmentOrder>()
            .select("status", "COUNT(*) AS cnt")
            .groupBy("status");
        applyRange(q, shopId, allShops, from, to);
        Map<String, Long> dist = new LinkedHashMap<>();
        List<Map<String, Object>> rows = orderMapper.selectMaps(q);
        if (rows == null) return dist;
        for (var row : rows) {
            if (row == null) continue;
            Number s = (Number) row.get("status");
            Number c = (Number) row.getOrDefault("cnt", 0);
            if (s != null) dist.put(String.valueOf(s.intValue()), c == null ? 0L : c.longValue());
        }
        return dist;
    }

    private void applyRange(QueryWrapper<AppointmentOrder> q, Long shopId, boolean allShops,
                            LocalDateTime from, LocalDateTime to) {
        if (!allShops && shopId != null) q.eq("shop_id", shopId);
        if (from != null) q.ge("created_at", from);
        if (to != null) q.lt("created_at", to);
    }
}
