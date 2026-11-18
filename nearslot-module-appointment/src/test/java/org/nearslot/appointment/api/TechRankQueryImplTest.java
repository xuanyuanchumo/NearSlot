package org.nearslot.appointment.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.appointment.service.TechRankService;
import org.nearslot.common.api.TechRankQuery;
import org.nearslot.common.api.TechnicianRatingQuery;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 榜单重排测试（BL-REVIEW-02 / FR-12）。
 *
 * 语义：成交数主排序（降序）；有评分者按均分降序次排序；未评级排在有评分者之后、
 * 同层保持成交序。评价必须真实影响榜单次序（backlog BL-REVIEW-02 的验收核心）。
 */
class TechRankQueryImplTest {

    private TechRankService rankService;
    private TechnicianRatingQuery ratingQuery;
    private TechRankQueryImpl query;

    @BeforeEach
    void setUp() {
        rankService = mock(TechRankService.class);
        ratingQuery = mock(TechnicianRatingQuery.class);
        query = new TechRankQueryImpl(rankService, ratingQuery);
    }

    private void mockRank(Object... idDealPairs) {
        var rows = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < idDealPairs.length; i += 2) {
            rows.add(Map.of("rank", rows.size() + 1,
                "serviceStaffId", String.valueOf(idDealPairs[i]),
                "deals", ((Number) idDealPairs[i + 1]).intValue()));
        }
        when(rankService.top(anyLong(), any(LocalDate.class), anyInt())).thenReturn(rows);
    }

    private void mockRatings(Object... idAvgCountTriples) {
        var snaps = new java.util.ArrayList<TechnicianRatingQuery.RatingSnapshot>();
        for (int i = 0; i < idAvgCountTriples.length; i += 3) {
            snaps.add(new TechnicianRatingQuery.RatingSnapshot(
                ((Number) idAvgCountTriples[i]).longValue(),
                ((Number) idAvgCountTriples[i + 1]).intValue(),
                ((Number) idAvgCountTriples[i + 2]).intValue()));
        }
        when(ratingQuery.snapshots(anyList())).thenReturn(snaps);
    }

    @Test
    @DisplayName("BL-REVIEW-02：同成交数下，高评分技师排在低评分技师之前")
    void sameDeals_higherRatingRanksFirst() {
        // 原始序（按 Redis 返回序）：A(3 单) B(2 单,4.8 分) C(2 单,4.2 分)
        mockRank(101L, 3, 102L, 2, 103L, 2);
        mockRatings(102L, 480, 2, 103L, 420, 3);

        List<TechRankQuery.RankEntry> out = query.top(1L, LocalDate.now(), 10);

        assertEquals(3, out.size());
        assertEquals(101L, out.get(0).serviceStaffId(), "成交数最高者第一");
        assertEquals(102L, out.get(1).serviceStaffId(), "同成交数下 4.8 分应排在 4.2 分前");
        assertEquals(103L, out.get(2).serviceStaffId());
        // rank 重排为 1..3
        assertEquals(1, out.get(0).rank());
        assertEquals(2, out.get(1).rank());
        assertEquals(3, out.get(2).rank());
    }

    @Test
    @DisplayName("成交数仍是主键：低成交但高评分不越过更高成交者")
    void dealsRemainPrimaryOverRating() {
        // A 5 单 3.0 分 vs B 2 单 5.0 分：A 仍在前
        mockRank(201L, 5, 202L, 2);
        mockRatings(201L, 300, 4, 202L, 500, 6);

        List<TechRankQuery.RankEntry> out = query.top(1L, LocalDate.now(), 10);
        assertEquals(201L, out.get(0).serviceStaffId(), "成交数主排序不被评分推翻");
        assertEquals(202L, out.get(1).serviceStaffId());
    }

    @Test
    @DisplayName("未评级技师排在有评分技师之后（同成交数层内）")
    void unratedRankedAfterRated() {
        // B/C 同 2 单：B 未评级(count=0)，C 有 4.0 分 -> C 在前
        mockRank(301L, 3, 302L, 2, 303L, 2);
        mockRatings(303L, 400, 1);

        List<TechRankQuery.RankEntry> out = query.top(1L, LocalDate.now(), 10);
        assertEquals(301L, out.get(0).serviceStaffId());
        assertEquals(303L, out.get(1).serviceStaffId(), "有评分者排在未评级者前");
        assertEquals(302L, out.get(2).serviceStaffId(), "未评级者垫底（同层内）");
    }

    @Test
    @DisplayName("榜单为空 -> 空返回；评分契约绝不以非空列表调用（不触发 IN 查询）")
    void emptyRankNoRatingCall() {
        mockRank();
        List<TechRankQuery.RankEntry> out = query.top(1L, LocalDate.now(), 10);
        assertTrue(out.isEmpty());
        // 语义断言：空榜单时实现早退，评分契约未以任何非空列表被调用。
        // 实现当前会把空 ids 传进来（早退在其内部），因此这里断言「零调用」即为契约目标 ——
        // 若未来实现提前优化，此断言依然成立；出现带 id 的调用则会红。
        verifyNoInteractions(ratingQuery);
    }
}
