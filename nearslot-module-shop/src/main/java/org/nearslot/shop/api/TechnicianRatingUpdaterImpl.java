package org.nearslot.shop.api;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.common.api.TechnicianRatingUpdater;
import org.nearslot.shop.entity.Technician;
import org.nearslot.shop.mapper.TechnicianMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 技师评分聚合实现（FR-12）。
 *
 * **为什么不能写成一条 UPDATE 自引用**：
 * MySQL 单表 UPDATE 的赋值从左到右生效，后者读到的是**已被改写的新值**。
 * 若写
 *   SET rating_avg = f(rating_avg, rating_count), rating_count = rating_count + 1
 * 第二个赋值用的是新 count；反过来先加 count，公式又会用新 count —— 两种顺序都错。
 *
 * 因此这里用 `SELECT ... FOR UPDATE` 行锁 + Java 侧算好再写：
 * · 并发评价同一技师时串行化，不会丢更新；
 * · 公式只有一处（本类），可被单测直接断言。
 *
 * rating_avg 存**放大 100 倍**的整数（500 = 5.00），避免浮点累积误差。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TechnicianRatingUpdaterImpl implements TechnicianRatingUpdater {

    private static final int SCALE = 100;
    /** 评分区间 1..5（放大 100 倍）——领域不变式，不随运营调参变化。 */
    private static final int MIN_AVG = SCALE * 1;
    private static final int MAX_AVG = SCALE * 5;

    private final TechnicianMapper technicianMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void applyRating(Long technicianId, int score) {
        if (technicianId == null) return;
        // 评分领域不变式：1..5。越界值若写入会让均值永久漂移（调用方已校验，这里做聚合层最后防线）
        if (score < 1 || score > 5) {
            throw new org.nearslot.common.exception.BaseException(
                org.nearslot.common.enums.BaseCode.BAD_REQUEST, "评分必须在 1~5 之间");
        }
        Technician t = lock(technicianId);
        if (t == null) {
            // BL-REVIEW-06：技师不存在属于数据不一致——评价已落库但评分无处可写。
            // 此前直接 return 导致「评价成功但技师评分永久丢失」且无补偿。
            // 现抛异常让 ReviewService.create 的事务整体回滚（评价不留脏数据）。
            log.error("技师不存在，评分聚合失败并回滚评价 technicianId={}", technicianId);
            throw new org.nearslot.common.exception.BaseException(
                org.nearslot.common.enums.BaseCode.INTERNAL_ERROR, "技师不存在，评分失败");
        }
        int oldCount = t.getRatingCount() == null ? 0 : t.getRatingCount();
        long oldAvg = t.getRatingAvg() == null ? 0 : t.getRatingAvg();
        int newCount = oldCount + 1;
        // 增量均值：新均分 = (旧均分*旧数 + 本次*100) / 新数
        long newAvg = Math.round((oldAvg * oldCount + (long) score * SCALE) / (double) newCount);
        write(technicianId, clamp((int) newAvg), newCount);
        log.info("评分入账 technicianId={} score={} {}->{} count {}->{}",
            technicianId, score, oldAvg, newAvg, oldCount, newCount);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void revertRating(Long technicianId, int score) {
        if (technicianId == null) return;
        if (score < 1 || score > 5) {
            throw new org.nearslot.common.exception.BaseException(
                org.nearslot.common.enums.BaseCode.BAD_REQUEST, "评分必须在 1~5 之间");
        }
        Technician t = lock(technicianId);
        if (t == null) {
            // BL-REVIEW-06：撤评时技师不存在说明数据不一致（评价仍有效而技师已被删）。
            // 记 ERROR 供对账，不阻断用户撤回自己的评价。
            log.error("评分撤销时技师不存在 technicianId={} score={}", technicianId, score);
            return;
        }
        int oldCount = t.getRatingCount() == null ? 0 : t.getRatingCount();
        if (oldCount <= 0) {
            // BL-REVIEW-06：计数已为 0 仍收到撤评，说明聚合数据已被破坏；
            // 不能静默吞掉——记录 ERROR 供对账/人工核对（不阻断用户删除评价）。
            log.error("评分撤销时计数已为 0，聚合数据异常 technicianId={} score={}", technicianId, score);
            return;
        }
        long oldAvg = t.getRatingAvg() == null ? 0 : t.getRatingAvg();
        int newCount = oldCount - 1;
        // 撤到 0 条 -> 0 表示“未评级”。原先回落 500(5.00) 会把只有差评的技师
        // 在撤回后“抬成满分”，属于误导性展示（评审 MAJOR-1）。
        // 修正：只要撤评后仍有评价，均值就不能低于 1 分下限（历史只有 1 分评价被撤回后
        // 若残留低均值，clamp 到 [1,5] 会把它误抬成 1.00）；若均值降到下限以下，
        // 说明聚合计数与真实评价不一致，记 ERROR 并以 clamp 结果落库供对账发现。
        int newAvg = newCount == 0 ? 0
            : (int) Math.round((oldAvg * oldCount - (long) score * SCALE) / (double) newCount);
        if (newCount > 0 && (newAvg < MIN_AVG || newAvg > MAX_AVG)) {
            log.error("评分撤销后均值越界（聚合可能不一致）technicianId={} score={} oldAvg={} oldCount={} rawNewAvg={}",
                technicianId, score, oldAvg, oldCount, newAvg);
        }
        // 舍入累积会让均值漂出 [1.00,5.00]（评审实测 5,5,1 撤 1 分算出 501），必须钳制
        write(technicianId, newCount == 0 ? 0 : clamp(newAvg), newCount);
        log.info("评分撤销 technicianId={} score={} {}->{} count {}->{}",
            technicianId, score, oldAvg, newAvg, oldCount, newCount);
    }

    /** 钳制到 [1.00, 5.00]（放大 100 倍后的整数区间）。 */
    private int clamp(int avg) {
        return Math.max(MIN_AVG, Math.min(MAX_AVG, avg));
    }

    /** 行锁读取（并发评价串行化的关键）。 */
    private Technician lock(Long technicianId) {
        // 字符串列名而非 lambda：lambda 依赖 TableInfo 缓存，纯单测下不可用
        return technicianMapper.selectOne(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<Technician>()
                .eq("id", technicianId)
                .last("FOR UPDATE"));
    }

    private void write(Long technicianId, int ratingAvg, int ratingCount) {
        // 条件写：行锁读取后若记录被删除，影响行数必须为 0 而不是静默成功
        int affected = technicianMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<Technician>()
                .eq("id", technicianId)
                .set("rating_avg", ratingAvg)
                .set("rating_count", ratingCount));
        if (affected == 0) {
            log.error("评分聚合写入影响 0 行 technicianId={} avg={} count={}",
                technicianId, ratingAvg, ratingCount);
            throw new org.nearslot.common.exception.BaseException(
                org.nearslot.common.enums.BaseCode.INTERNAL_ERROR, "评分聚合写入失败，请稍后重试");
        }
    }
}
