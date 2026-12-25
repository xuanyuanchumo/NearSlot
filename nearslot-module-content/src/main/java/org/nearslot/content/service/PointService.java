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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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
     * 可选事务管理器（Spring 环境自动注入；纯单测手工 new 时为 null 走直接执行兜底）。
     * 用于把「建账户」放进独立的 REQUIRES_NEW 事务先提交，隔离建账期间可能产生的 S 锁。
     */
    private volatile PlatformTransactionManager txManager;

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager txManager) {
        this.txManager = txManager;
    }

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
        // 并发安全与账本一致性（BL-POINT-02，真实 MySQL 并发集成测试驱动修复）：
        // 1) 在独立 REQUIRES_NEW 事务里 INSERT IGNORE 建账并立即提交：
        //    MySQL InnoDB 的 INSERT/INSERT IGNORE 撞已存在唯一键时会持有 S 锁直到事务提交，
        //    若在同一事务内紧接着 SELECT...FOR UPDATE / UPDATE 升 X 锁，多个并发事务会互相
        //    持有 S 锁并等待对方释放 S 锁，造成死锁。内层事务先提交可彻底释放建账 S 锁。
        // 2) 外层事务随后 SELECT ... FOR UPDATE 拿该行 X 锁（唯一加锁顺序，无 S 锁升级）：
        //    同一账户的并发入账在此串行化；持有 X 锁期间读到的余额即当前权威余额。
        // 3) 在拿到 X 锁之后再建立普通查询 ReadView 做幂等预检：
        //    前驱已提交流水全部可见，命中重复业务直接返回当前余额——不写库、不抛异常，
        //    也不会触发 UnexpectedRollbackException。
        ensureAccountCommitted(userId);
        UserPoints locked = pointsMapper.lockByUserId(userId);
        int current = (locked == null || locked.getBalance() == null) ? 0 : locked.getBalance();
        if (bizId != null) {
            // 必须用 FOR UPDATE 当前读：REPEATABLE READ 下普通 SELECT 会沿用事务早先建立的
            // 快照 ReadView，看不到「排队等锁期间前序事务刚提交的流水」，导致误判未入账又去 INSERT。
            PointsLog existing = logMapper.selectByBizForUpdate(userId, source, bizId);
            if (existing != null) {
                log.info("积分重复入账已忽略 userId={} source={} bizId={}", userId, source, bizId);
                return current;
            }
        }
        int balanceAfter = current + amount;
        pointsMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<UserPoints>()
                .eq("user_id", userId)
                .setSql("balance = balance + " + amount)
                .setSql("total_earned = total_earned + " + amount));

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
            // 极端兜底（跨库/绕过行锁写入）：上抛回滚整个事务，保证余额与流水一致回滚。
            log.warn("积分入账唯一键冲突兜底回滚 userId={} source={} bizId={}", userId, source, bizId);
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

    private void ensureAccountCommitted(Long userId) {
        if (txManager != null) {
            TransactionTemplate t = new TransactionTemplate(txManager);
            t.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            t.execute(s -> {
                pointsMapper.insertIgnoreZero(userId);
                return null;
            });
        } else {
            pointsMapper.insertIgnoreZero(userId);
        }
    }

    private void ensureAccount(Long userId) {
        ensureAccountCommitted(userId);
    }
}
