package org.nearslot.content.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.content.entity.PointsLog;
import org.nearslot.content.entity.UserPoints;
import org.nearslot.content.mapper.PointsLogMapper;
import org.nearslot.content.mapper.UserPointsMapper;
import org.springframework.dao.DuplicateKeyException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 积分账户单测（FR-9 / ADR-029）。
 *
 * 铁律：只改余额不记流水的一律不允许；
 * 唯一键 (user_id, source, biz_id) 保证同一业务只入账一次。
 */
class PointServiceTest {

    private UserPointsMapper pointsMapper;
    private PointsLogMapper logMapper;
    private PointService service;

    @BeforeEach
    void setUp() {
        pointsMapper = mock(UserPointsMapper.class);
        logMapper = mock(PointsLogMapper.class);
        service = new PointService(pointsMapper, logMapper);
    }

    private UserPoints account(int balance) {
        UserPoints p = new UserPoints();
        p.setUserId(1001L);
        p.setBalance(balance);
        p.setTotalEarned(balance);
        return p;
    }

    @Test
    @DisplayName("addPoints: 正常入账 -> 行锁串行化后基于锁内余额计算并写流水")
    void addPointsWorks() {
        when(logMapper.selectByBizForUpdate(any(), any(), any())).thenReturn(null);
        when(pointsMapper.lockByUserId(1001L)).thenReturn(account(10));

        int bal = service.addPoints(1001L, 5, "SIGN", 20261117L, "签到");

        assertEquals(15, bal);
        verify(logMapper).insert(argThat((PointsLog l) ->
            l.getChangeAmount() == 5 && l.getBalanceAfter() == 15 && "SIGN".equals(l.getSource())));
        verify(pointsMapper).update(isNull(), any());
    }

    @Test
    @DisplayName("addPoints: 账本一致性——FOR UPDATE 锁内读到的余额才是当前权威余额")
    void addPointsLedgerUsesReadBackBalance() {
        when(logMapper.selectByBizForUpdate(any(), any(), any())).thenReturn(null);
        // 锁内读到最新余额 20（前序事务已提交入账），本次 +5 = 25
        when(pointsMapper.lockByUserId(1001L)).thenReturn(account(20));

        int bal = service.addPoints(1001L, 5, "SIGN", 20261117L, "签到");

        assertEquals(25, bal, "返回的必须是加 X 锁后读到的最新余额 + 本次增量");
        verify(logMapper).insert(argThat((PointsLog l) -> l.getBalanceAfter() == 25));
    }

    @Test
    @DisplayName("addPoints: 幂等预检命中（同 source+bizId 已有流水）-> 返回当前余额，不自增不写流水")
    void addPointsIdempotent() {
        when(logMapper.selectByBizForUpdate(any(), any(), any())).thenReturn(new PointsLog());
        when(pointsMapper.lockByUserId(1001L)).thenReturn(account(10));

        int bal = service.addPoints(1001L, 5, "SIGN", 20261117L, "签到");

        assertEquals(10, bal, "重复入账不得改变余额");
        verify(pointsMapper, never()).update(any(), any());
        verify(logMapper, never()).insert(any(PointsLog.class));
    }

    @Test
    @DisplayName("addPoints: 极端兜底唯一键冲突 -> 异常上抛触发事务回滚（余额自增一并回滚）")
    void addPointsConcurrentDuplicateRollsBack() {
        when(logMapper.selectByBizForUpdate(any(), any(), any())).thenReturn(null);
        when(pointsMapper.lockByUserId(1001L)).thenReturn(account(10));
        when(logMapper.insert(any(PointsLog.class)))
            .thenThrow(new DuplicateKeyException("uk_points_once"));

        assertThrows(DuplicateKeyException.class,
            () -> service.addPoints(1001L, 5, "SIGN", 20261117L, "签到"),
            "唯一键冲突必须上抛触发事务回滚（否则余额已自增而流水未落库）");
    }

    @Test
    @DisplayName("addPoints: 数量非正 -> 40001")
    void addPointsRejectsNonPositive() {
        BaseException ex = assertThrows(BaseException.class,
            () -> service.addPoints(1001L, 0, "SIGN", 1L, ""));
        assertEquals(BaseCode.BAD_REQUEST, ex.getCode());
    }

    @Test
    @DisplayName("deductPoints: 余额不足 -> 40001，不写流水")
    void deductInsufficient() {
        // BL-POINT-01：CAS 条件更新返回 0（余额不足），随后读回余额用于报错
        when(pointsMapper.update(isNull(), any())).thenReturn(0);
        when(pointsMapper.selectById(1001L)).thenReturn(account(3));

        BaseException ex = assertThrows(BaseException.class,
            () -> service.deductPoints(1001L, 10, "ORDER", 1L, "抵扣"));

        assertEquals(BaseCode.BAD_REQUEST, ex.getCode());
        verify(logMapper, never()).insert(any(PointsLog.class));
    }

    @Test
    @DisplayName("deductPoints: 余额充足 -> 扣减并记录负流水")
    void deductWorks() {
        when(pointsMapper.update(isNull(), any())).thenReturn(1);
        // CAS 成功后读回更新后的余额（模拟 DB 已扣减）
        when(pointsMapper.selectById(1001L)).thenReturn(account(20));

        int bal = service.deductPoints(1001L, 5, "ORDER", 9001L, "抵扣");

        assertEquals(20, bal, "读回的余额即流水 balance_after");
        verify(logMapper).insert(argThat((PointsLog l) ->
            l.getChangeAmount() == -5 && l.getBalanceAfter() == 20));
    }

    @Test
    @DisplayName("deductPoints: 重复扣减（唯一键冲突）-> 幂等返回原余额")
    void deductIdempotent() {
        when(pointsMapper.update(isNull(), any())).thenReturn(1);
        when(pointsMapper.selectById(1001L)).thenReturn(account(15));
        when(logMapper.insert(any(PointsLog.class)))
            .thenThrow(new DuplicateKeyException("uk_points_once"));

        // BL-POINT-01：重复扣减抛异常触发事务回滚（CAS 扣减与流水一起回滚），不再假幂等
        assertThrows(BaseException.class,
            () -> service.deductPoints(1001L, 5, "ORDER", 9001L, "抵扣"));
        verify(pointsMapper).update(isNull(), any());
    }

    @Test
    @DisplayName("BL-POINT-01：CAS 条件更新必须用 balance >= amount 守卫（防并发透支）")
    void deductUsesCasGuard() {
        when(pointsMapper.update(isNull(), any())).thenReturn(1);
        when(pointsMapper.selectById(1001L)).thenReturn(account(15));

        service.deductPoints(1001L, 5, "ORDER", 9001L, "抵扣");

        var captor = org.mockito.ArgumentCaptor.forClass(
            com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class);
        verify(pointsMapper).update(isNull(), captor.capture());
        String sqlSegment = captor.getValue().getSqlSegment();
        assertTrue(sqlSegment.contains("balance >="),
            "扣减必须带 balance >= amount 的 CAS 守卫，实际：" + sqlSegment);
    }

    @Test
    @DisplayName("deductPoints: 数量非正 -> 40001")
    void deductRejectsNonPositive() {
        BaseException ex = assertThrows(BaseException.class,
            () -> service.deductPoints(1001L, -1, "ORDER", 1L, ""));
        assertEquals(BaseCode.BAD_REQUEST, ex.getCode());
    }

    @Test
    @DisplayName("addPoints: 首次入账自动创建账户（独立事务 INSERT IGNORE 建账，不残留 S 锁）")
    void addCreatesAccount() {
        when(logMapper.selectByBizForUpdate(any(), any(), any())).thenReturn(null);
        when(pointsMapper.lockByUserId(1001L)).thenReturn(account(0));

        service.addPoints(1001L, 5, "SIGN", 1L, "签到");

        verify(pointsMapper).insertIgnoreZero(1001L);
    }

    @Test
    @DisplayName("logs: 分页查询走 MP Page")
    void logsPaged() {
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<PointsLog> p =
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20);
        p.setRecords(java.util.List.of());
        when(logMapper.selectPage(any(), any())).thenReturn(p);

        assertNotNull(service.logs(1001L, 1, 20));
        verify(logMapper).selectPage(any(), any());
    }

    @Test
    @DisplayName("balanceOf: 无账户 -> 0")
    void balanceMissing() {
        when(pointsMapper.selectById(1001L)).thenReturn(null);
        assertEquals(0, service.balanceOf(1001L));
    }
}
