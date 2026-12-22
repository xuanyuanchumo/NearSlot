package org.nearslot.appointment.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.appointment.entity.TimeSlot;
import org.nearslot.appointment.event.SlotOpenedEvent;
import org.nearslot.appointment.mapper.TimeSlotMapper;
import org.nearslot.common.api.UserLevelQuery;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.framework.cache.RedisConstants;
import org.nearslot.framework.lock.DistributedLockTemplate;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 候补提升（FR-3.2）。
 *
 * 三个关键设计：
 * 1. **异步**：监听 {@link SlotOpenedEvent}，在独立线程执行，取消端点只做标记+发事件
 *    （research/08 §5：同步提升让取消变慢，且失败重试耦合在关键路径）。
 * 2. **exactly-once**：分布式锁抢占 + 出队即删，多实例消费只提升一次。
 * 3. **等级重校验**（research/09b §1 纠错点）：候选可能是在等级变更前入队的，
 *    提升时必须**重跑**等级校验；不满足则跳过该候选、继续下一位。
 *
 * **2026-11-17 审计修复（Blocker）**：
 * 此前提升只改 Redis 三键、把用户标成 SUCCESS，**既不创建订单也不扣库存**——
 * 用户在「我的预约」里看不到任何东西，余量也没被真正占用（下一个抢约者照样成功），
 * 等于候补功能完全没有闭环。
 * 现改为：提升 = 走与抢约完全相同的内核 {@link SlotBookingCore#book}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PromotionService {

    /** 订阅状态 TTL 由 `nearslot.appointment.subscription-ttl-seconds` 决定。 */

    private final StringRedisTemplate redis;
    private final DistributedLockTemplate lockTemplate;
    private final TimeSlotMapper timeSlotMapper;
    private final UserLevelQuery userLevelQuery;
    private final SlotBookingCore bookingCore;
    /** Hold 超时消息排期（与 AppointmentService 一致：建单成功后必须排期，否则只能依赖低频兜底）。 */
    private final HoldTimeoutTask holdTimeoutTask;
    /** 提升跳过上限外置到 `nearslot.appointment.max-promotion-skip`。 */
    private final org.nearslot.appointment.config.AppointmentProperties props;

    /**
     * 监听余量回流事件并异步提升候补。
     *
     * 用 @EventListener 而非直接调用：取消/超时回收与提升之间不该有编译期依赖，
     * 否则会形成 HoldTimeoutTask ↔ PromotionService ↔ SlotBookingCore 的循环（已实测启动失败）。
     */
    @Async("promotionExecutor")
    @EventListener
    public void onSlotOpened(SlotOpenedEvent event) {
        try {
            Long promoted = promoteNext(event.slotId());
            if (promoted != null) {
                log.info("余量回流：候补已提升 slotId={} userId={}", event.slotId(), promoted);
            }
        } catch (RuntimeException e) {
            log.error("候补提升失败 slotId={}", event.slotId(), e);
        }
    }

    /**
     * 提升队首合格候选（同步执行，供测试与内部调用）。
     * @return 被提升的 userId；无候选或全部不合格返回 null
     */
    public Long promoteNext(long slotId) {
        String lockKey = RedisConstants.LOCK + "promote:" + slotId;
        // waitMillis 必须 >0：并发提升是正常场景，应排队等待而非直接放弃（实测踩坑）
        return lockTemplate.withLock(lockKey, 3_000L, 5_000L, () -> doPromote(slotId));
    }

    private Long doPromote(long slotId) {
        String zsetKey = RedisConstants.SUBSCRIBE_ZSET + slotId;
        String setKey = RedisConstants.SUBSCRIBE_USER + slotId;
        String statusKey = RedisConstants.SUBSCRIBE_STATUS + slotId;

        TimeSlot slot = timeSlotMapper.selectById(slotId);
        if (slot == null) return null;
        int minLevel = slot.getMinLevel() == null ? 0 : slot.getMinLevel();

        int maxSkip = props.getMaxPromotionSkip();
        for (int i = 0; i < maxSkip; i++) {
            Set<String> head = redis.opsForZSet().range(zsetKey, 0, 0);
            if (head == null || head.isEmpty()) return null;
            String userId = head.iterator().next();
            long uid;
            try {
                uid = Long.parseLong(userId);
            } catch (NumberFormatException e) {
                // 脏成员（非数字 userId）会让整次提升抛异常并卡死队列：剔除后继续下一位
                log.warn("候补队列存在非法成员，已剔除 slotId={} member={}", slotId, userId);
                dropCandidate(zsetKey, setKey, statusKey, userId);
                continue;
            }

            // 等级重校验：不满足则跳过该候选（出队但不提升）
            if (minLevel > 0 && userLevelQuery.levelOf(uid) < minLevel) {
                dropCandidate(zsetKey, setKey, statusKey, userId);
                log.info("候补候选等级不足，已跳过 slotId={} userId={} 需 Lv{}", slotId, userId, minLevel);
                continue;
            }

            // 真正的提升：走与抢约完全相同的预扣 + 落单内核
            try {
                Long orderId = bookingCore.book(uid, slotId);
                redis.opsForZSet().remove(zsetKey, userId);
                redis.opsForSet().remove(setKey, userId);
                redis.opsForHash().put(statusKey, userId, String.valueOf(WaitlistService.STATUS_SUCCESS));
                redis.expire(statusKey, props.getSubscriptionTtlSeconds(), TimeUnit.SECONDS);
                // 候补提升产生的订单同样需要 Hold 超时回收（此前遗漏：未支付只能等低频扫描）
                try {
                    org.nearslot.appointment.entity.AppointmentOrder created =
                        new org.nearslot.appointment.entity.AppointmentOrder();
                    created.setId(orderId);
                    holdTimeoutTask.scheduleExpire(created, bookingCore.holdSeconds());
                } catch (RuntimeException scheduleError) {
                    log.error("候补提升后 Hold 排期失败，依赖兜底扫描回收 orderId={} slotId={}",
                        orderId, slotId, scheduleError);
                }
                log.info("候补提升成功并已建单 slotId={} userId={} orderId={}", slotId, userId, orderId);
                return uid;
            } catch (BaseException e) {
                // BL-WAIT-01：区分「终态失败」与「暂时性失败」——
                // 此前一律 dropCandidate，导致 10002（未开始）/10003（已结束）等
                // 暂时性原因也会让候选永久退出候补队列，业务承诺无法兑现。
                int code = e.getCode().getCode();
                if (isTerminalFailure(code)) {
                    // 余量已被抢走 / 一人一时段 / 时段关闭：该候选本轮无望，出队后继续下一位。
                    dropCandidate(zsetKey, setKey, statusKey, userId);
                    log.info("候补候选终态失败，已出队 slotId={} userId={} code={}",
                        slotId, userId, code);
                } else {
                    // 暂时性失败（时间闸未到/已结束、上游存储抖动等）：保留候选在队首，
                    // 本轮停止提升，等下一次余量回流事件或定时补偿再试（TTL 到期自然清理）。
                    log.info("候补候选暂时性失败，保留队列不提升 slotId={} userId={} code={}",
                        slotId, userId, code);
                    break;
                }
            }
        }
        log.warn("候补提升达到最大跳过次数 {}，仍有不合格候选 slotId={}", maxSkip, slotId);
        return null;
    }

    /**
     * 是否属于「该候选确实无望」的终态失败（BL-WAIT-01）。
     *
     * 口径修正（真实 Lua 码表为准）：
     * - 10005 LUA_NO_STOCK（余量被抢光）、10006 LUA_DUPLICATE（一人一时段）、
     *   50103 SLOT_CLOSED（时段已满/已关闭，含技师时间轴冲突）→ 终态，可出队；
     * - 10002 LUA_NOT_STARTED（开抢时间未到）、10003 LUA_ENDED（时段已结束）、
     *   10004 LUA_NO_STOCK_KEY（库存键缺失，可由预热/补偿恢复）→ 暂时性，必须保留候选。
     *
     * 注意：50101/50102 是业务层码，Lua 内核不会返回；旧实现把它们当终态属于错配，
     * 更危险的是把 10002/10003 当终态导致候补被永久踢出。同时，时间闸失败时
     * 本轮必须停止（不能继续提升后续候选），否则会空转到 maxSkip 并误伤队列。
     */
    boolean isTerminalFailure(int code) {
        return code == BaseCode.LUA_NO_STOCK.getCode()
            || code == BaseCode.LUA_DUPLICATE.getCode()
            || code == BaseCode.SLOT_CLOSED.getCode();
    }

    /** 出队并清理三键（被跳过的候选）。 */
    private void dropCandidate(String zsetKey, String setKey, String statusKey, String userId) {
        redis.opsForZSet().remove(zsetKey, userId);
        redis.opsForSet().remove(setKey, userId);
        redis.opsForHash().delete(statusKey, userId);
    }
}
