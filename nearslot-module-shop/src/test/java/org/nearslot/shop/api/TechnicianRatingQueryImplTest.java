package org.nearslot.shop.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.api.TechnicianRatingQuery;
import org.nearslot.shop.entity.Technician;
import org.nearslot.shop.mapper.TechnicianMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 评分快照批量查询测试（BL-REVIEW-02）：null 过滤 / 去重 / 空入参早退 / 字段缺省。
 */
class TechnicianRatingQueryImplTest {

    @Test
    @DisplayName("空/空元素入参 -> 空返回，不触发 mapper")
    void emptyInputShortCircuits() {
        TechnicianMapper mapper = mock(TechnicianMapper.class);
        TechnicianRatingQueryImpl impl = new TechnicianRatingQueryImpl(mapper);
        assertTrue(impl.snapshots(null).isEmpty());
        assertTrue(impl.snapshots(List.of()).isEmpty());
        assertTrue(impl.snapshots(java.util.Arrays.asList((Long) null)).isEmpty());
        verify(mapper, never()).selectList(any());
    }

    @Test
    @DisplayName("批量查询：去重 + nullAvg/count 缺省为 0")
    void batchQueryDedupsAndDefaults() {
        TechnicianMapper mapper = mock(TechnicianMapper.class);
        Technician t1 = new Technician();
        t1.setId(101L);
        t1.setRatingAvg(480);
        t1.setRatingCount(2);
        Technician t2 = new Technician();
        t2.setId(102L);
        // avg/count 均为 null -> 0/0（未评级）
        when(mapper.selectList(any())).thenReturn(List.of(t1, t2));
        TechnicianRatingQueryImpl impl = new TechnicianRatingQueryImpl(mapper);

        List<TechnicianRatingQuery.RatingSnapshot> out =
            impl.snapshots(List.of(101L, 101L, 102L));

        assertEquals(2, out.size(), "入参去重后按 mapper 返回映射");
        var s1 = out.stream().filter(s -> s.technicianId() == 101L).findFirst().orElseThrow();
        assertEquals(480, s1.ratingAvgX100());
        assertEquals(2, s1.ratingCount());
        var s2 = out.stream().filter(s -> s.technicianId() == 102L).findFirst().orElseThrow();
        assertEquals(0, s2.ratingAvgX100(), "null avg 缺省 0");
        assertEquals(0, s2.ratingCount(), "null count 缺省 0（未评级）");
    }
}
