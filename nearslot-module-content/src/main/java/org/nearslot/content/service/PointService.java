package org.nearslot.content.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.common.page.PageResult;
import org.nearslot.content.entity.PointsLog;
import org.nearslot.content.entity.UserPoints;
import org.nearslot.content.mapper.PointsLogMapper;
import org.nearslot.content.mapper.UserPointsMapper;
import org.nearslot.framework.id.IdGenerator;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 积分账户（FR-9 / ADR-029）。
 *
 * 铁律：**只改余额不记流水的一律不允许**。
 * points_log 用 uk_points_once(user_id, source, biz_id) 保证同一业务只入账一次，
 * 这样即使签到/支付回调被重复触发也不会多发积分（对应支付回调的幂等语义）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PointService {

    private final UserPointsMapper pointsMapper;
    private final PointsLogMapper logMapper;

    /**
     * 增加积分（幂等）。
     *
     * @param bizId 业务唯一标识（签到日期戳 / 订单号），与 source 组成唯一键
     * @return 入账后的余额；重复入账返回当前余额（不重复加）
     */
    @Transactional(rollbackFor = Exception.class)
    public int addPoints(Long userId, int amount, String source, Long bizId, String remark) {
        if (amount <= 0) {
            throw new BaseException(BaseCode.BAD_REQUEST, "积分数量必须为正");
        }
        ensureAccount(userId);
        // 幂等预检：同一业务（source + bizId）已有流水则直接返回当前余额，
        // 不进入自增流程（也避免依赖唯一键异常导致事务被标记 rollback-only）。
        if (bizId != null) {
            Long existing = logMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<PointsLog>()
                    .eq("user_id", userId).eq("source", source).eq("biz_id", bizId));
            if (existing != null && existing > 0) {
                log.info("积分重复入账已忽略 userId={} source={} bizId={}", userId, source, bizId);
                return balanceOf(userId);
            }
        }
        // 审计修复（账本一致性，BL-POINT-01 同构）：原实现先读 current 再算
        // balanceAfter=current+amount 写流水，并发入账时两笔读到同一个 current，
        // 流水 balance_after 与账户实际余额不一致。
        // 现改为：先原子加余额 → 再读回最新余额写流水。
        // 极端并发下唯一键冲突会抛 DuplicateKeyException 并回滚本次余额自增（同一事务内），
        // 不会白送积分。
        int moved = pointsMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<UserPoints>()
                .eq("user_id", userId)
                .setSql("balance = balance + " + amount)
                .setSql("total_earned = total_earned + " + amount));
        UserPoints after = pointsMapper.selectById(userId);
        int balanceAfter = (after == null || after.getBalance() == null) ? 0 : after.getBalance();

        PointsLog entry = new PointsLog();
        entry.setId(IdGenerator.nextId());
        entry.setUserId(userId);
        entry.setChangeAmount(amount);
        entry.setBalanceAfter(balanceAfter);
        entry.setSource(source);
        entry.setBizId(bizId);
        entry.setRemark(remark == null ? "" : remark);
        try {
            logMapper.insert(entry);
        } catch (DuplicateKeyException e) {
            // 幂等重复入账：抛出异常触发 @Transactional 回滚本次余额自增。
            log.info("积分重复入账，回滚本次入账 userId={} source={} bizId={}", userId, source, bizId);
            throw e;
        }
        return balanceAfter;
    }

    /**
     * 扣减积分（校验余额）。
     *
     * @return 扣减后余额
     */
    @Transactional(rollbackFor = Exception.class)
    public int deductPoints(Long userId, int amount, String source, Long bizId, String remark) {
        if (amount <= 0) {
            throw new BaseException(BaseCode.BAD_REQUEST, "积分数量必须为正");
        }
        ensureAccount(userId);
        // BL-POINT-01：先做 CAS 条件更新（WHERE balance >= amount），只有拿到锁且余额充足
        // 的那一笔能成功。修复此前「先读余额→判断→无条件 setSql 扣减」在并发下把余额扣成
        // 负数、流水 balance_after 与账户不一致的资金账本缺陷。
        int moved = pointsMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<UserPoints>()
                .eq("user_id", userId)
                .ge("balance", amount)
                .setSql("balance = balance - " + amount));
        if (moved == 0) {
            // 区分「余额不足」与「账户不存在」：给前端可读的余额信息
            UserPoints acc = pointsMapper.selectById(userId);
            int balance = (acc == null || acc.getBalance() == null) ? 0 : acc.getBalance();
            throw new BaseException(BaseCode.BAD_REQUEST,
                "积分不足：当前 " + balance + "，需要 " + amount);
        }
        // CAS 成功后读回最新余额（同一事务内可见本次更新），写流水保证 balance_after 与账户一致
        UserPoints after = pointsMapper.selectById(userId);
        int balanceAfter = (after == null || after.getBalance() == null) ? 0 : after.getBalance();
        PointsLog entry = new PointsLog();
        entry.setId(IdGenerator.nextId());
        entry.setUserId(userId);
        entry.setChangeAmount(-amount);
        entry.setBalanceAfter(balanceAfter);
        entry.setSource(source);
        entry.setBizId(bizId);
        entry.setRemark(remark == null ? "" : remark);
        try {
            logMapper.insert(entry);
        } catch (DuplicateKeyException e) {
            // 重复扣减（唯一键冲突）：CAS 已扣减，需回滚本次扣减（补偿），否则会重复扣钱。
            // 由于本方法带 @Transactional，抛异常让整笔回滚是最安全的做法。
            throw new BaseException(BaseCode.BAD_REQUEST, "该业务积分已扣减，请勿重复提交");
        }
        return balanceAfter;
    }

    /** 当前余额。 */
    public int balanceOf(Long userId) {
        UserPoints acc = pointsMapper.selectById(userId);
        return acc == null || acc.getBalance() == null ? 0 : acc.getBalance();
    }

    /** 积分流水（分页，可审计）。 */
    public PageResult<PointsLog> logs(Long userId, long page, long size) {
        var q = com.baomidou.mybatisplus.core.toolkit.Wrappers.<PointsLog>lambdaQuery()
            .eq(PointsLog::getUserId, userId)
            .orderByDesc(PointsLog::getId);
        var p = logMapper.selectPage(
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(page, size), q);
        return PageResult.ofPage(
            p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize(), p.getPages());
    }

    private void ensureAccount(Long userId) {
        if (pointsMapper.selectById(userId) != null) return;
        UserPoints acc = new UserPoints();
        acc.setUserId(userId);
        acc.setBalance(0);
        acc.setTotalEarned(0);
        try {
            pointsMapper.insert(acc);
        } catch (DuplicateKeyException ignored) {
            // 并发首次创建：已存在即可
        }
    }
}
