package org.nearslot.shop.api;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.RequiredArgsConstructor;
import org.nearslot.common.api.TechnicianRatingQuery;
import org.nearslot.shop.entity.Technician;
import org.nearslot.shop.mapper.TechnicianMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 技师评分快照查询实现（FR-12 / BL-REVIEW-02）。
 *
 * 只读批量查询：榜单重排（TechRankQueryImpl）按 deals 主排序后需要技师评分做次序修正，
 * 这里一次性 IN 查询避免 N+1。字符串列名而非 lambda：与 TechnicianRatingUpdaterImpl
 * 同理由——lambda 依赖 TableInfo 缓存，纯单测下不可用。
 */
@Service
@RequiredArgsConstructor
public class TechnicianRatingQueryImpl implements TechnicianRatingQuery {

    private final TechnicianMapper technicianMapper;

    @Override
    public List<RatingSnapshot> snapshots(List<Long> technicianIds) {
        List<RatingSnapshot> out = new ArrayList<>();
        if (technicianIds == null || technicianIds.isEmpty()) return out;
        List<Long> distinct = technicianIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) return out;
        List<Technician> rows = technicianMapper.selectList(
            new QueryWrapper<Technician>()
                .select("id", "rating_avg", "rating_count")
                .in("id", distinct));
        for (Technician t : rows) {
            int avg = t.getRatingAvg() == null ? 0 : t.getRatingAvg();
            int count = t.getRatingCount() == null ? 0 : t.getRatingCount();
            out.add(new RatingSnapshot(t.getId(), avg, count));
        }
        return out;
    }
}
