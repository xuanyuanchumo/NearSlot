package org.nearslot.appointment.api;

import lombok.RequiredArgsConstructor;
import org.nearslot.appointment.service.TechRankService;
import org.nearslot.common.api.TechRankQuery;
import org.nearslot.common.api.TechnicianRatingQuery;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 榜单只读查询实现（写榜在 PaymentService 支付流程，此处不写）。
 *
 * BL-REVIEW-02（FR-12）：此前榜单按成交数单键排序，评分只做展示 —— 有评价能力的
 * 技师在成交数持平时与无评价者无区分度。现按「成交数主排序 + 评分次排序」双键重排：
 *   1. deals 降序（成交仍是硬指标，评价不改变成交事实）；
 *   2. 有评分者按 ratingAvgX100 降序；未评级（count=0）排在有评分者之后、同层保持 deals 序。
 * 评分经 common 契约 {@link TechnicianRatingQuery} 向 shop 查询（C-ARCH-01），
 * 一次批量 IN 查询避免 N+1。
 */
@Service
@RequiredArgsConstructor
public class TechRankQueryImpl implements TechRankQuery {

    private final TechRankService techRankService;
    private final TechnicianRatingQuery ratingQuery;

    @Override
    public List<RankEntry> top(Long shopId, LocalDate date, int limit) {
        LocalDate d = date == null ? LocalDate.now() : date;
        List<Map<String, Object>> rows = techRankService.top(shopId, d, limit);
        List<RankEntry> entries = rows.stream().map(m -> new RankEntry(
            m.get("rank") == null ? 0 : ((Number) m.get("rank")).intValue(),
            m.get("serviceStaffId") == null ? null : Long.valueOf(String.valueOf(m.get("serviceStaffId"))),
            m.get("deals") == null ? 0 : ((Number) m.get("deals")).intValue()
        )).toList();

        // 评分快照一次批量查询（未评级 -> count=0 排后有评分者）；
        // 空榜单早退：无 id 时不触发契约调用（避免无意义 IN 查询）
        if (entries.isEmpty()) return entries;
        List<Long> ids = entries.stream().map(RankEntry::serviceStaffId).filter(java.util.Objects::nonNull).toList();
        if (ids.isEmpty()) return entries;
        Map<Long, TechnicianRatingQuery.RatingSnapshot> ratings = ratingQuery.snapshots(ids).stream()
            .collect(java.util.stream.Collectors.toMap(
                TechnicianRatingQuery.RatingSnapshot::technicianId, s -> s));
        Comparator<RankEntry> byDealsDesc = Comparator.comparingInt(RankEntry::deals).reversed();
        Comparator<RankEntry> byRating = Comparator.comparing((RankEntry e) -> {
            var s = e.serviceStaffId() == null ? null : ratings.get(e.serviceStaffId());
            return s == null || s.ratingCount() == 0 ? Integer.MIN_VALUE : s.ratingAvgX100();
        });
        List<RankEntry> reRanked = entries.stream().sorted(
            byDealsDesc.thenComparing(byRating.reversed())).toList();
        List<RankEntry> out = new java.util.ArrayList<>();
        int rank = 1;
        for (RankEntry e : reRanked) {
            out.add(new RankEntry(rank++, e.serviceStaffId(), e.deals()));
        }
        return out;
    }
}
