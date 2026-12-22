package org.nearslot.framework.delayqueue;

import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RDelayedQueue;
import org.redisson.api.RMapCache;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 延迟队列（ADR-016：Redisson RDelayedQueue，数据落 Redis，进程重启不丢，优于自研 DelayQueue）。
 *
 * 注意：延迟队列不保证 exactly-once，消费端仍需幂等 + 对账兜底。
 *
 * **2026-11-17 审计修复（Major）**：此前 catch(RuntimeException) 是**空块**——
 * 而 blocking.take() 已经把消息移出队列，等于消费失败即消息永久丢失，
 * 既不重投也无死信、连日志都没有。Hold 超时消息一旦丢失，
 * 该订单永远停在 PENDING（余量不回收），线上根本发现不了。
 *
 * 现改为：失败 -> 记 error 日志 -> 带次数计数与退避**重投**（上限 3 次）
 *      -> 超过上限转死信队列（queueName + ":dlq"）留待人工与对账处理。
 */
@Slf4j
@Component
public class RedissonDelayQueue {

    /** 死信队列后缀（拓扑约定，保持常量）。 */
    private static final String DLQ_SUFFIX = ":dlq";
    /** BL-MQ-01：重试计数键前缀（跨实例共享，避免多实例各自从 1 计数导致死信永不触发）。 */
    private static final String ATTEMPT_PREFIX = "nearslot:delay:attempts:";
    /** 计数保留 1 天：覆盖全部退避重试窗口后自动清理，防 key 泄漏。 */
    private static final long ATTEMPT_TTL_SECONDS = 86400L;
    /** take() 失败后的退避毫秒数，防止 Redis 不可用时消费线程空转烧 CPU。 */
    private static final long TAKE_FAILURE_BACKOFF_MS = 500L;

    private final RedissonClient redisson;
    /** 重投次数与退避基数外置到 `nearslot.framework.delay-*`。 */
    private final org.nearslot.framework.config.properties.FrameworkProperties props;

    public RedissonDelayQueue(RedissonClient redisson,
                              org.nearslot.framework.config.properties.FrameworkProperties props) {
        this.redisson = redisson;
        this.props = props;
    }

    public void offer(String queueName, Object payload, long delaySeconds) {
        RBlockingQueue<Object> blocking = redisson.getBlockingQueue(queueName);
        RDelayedQueue<Object> delayed = redisson.getDelayedQueue(blocking);
        delayed.offer(payload, delaySeconds, TimeUnit.SECONDS);
    }

    /** 启动消费线程（幂等仍由业务侧保证；此处只负责「不丢消息」）。 */
    public void startConsumer(String queueName, Consumer<Object> handler) {
        RBlockingQueue<Object> blocking = redisson.getBlockingQueue(queueName);
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                Object payload;
                try {
                    payload = blocking.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException e) {
                    // take() 本身失败（连接抖动等）：消息仍在队列，记录后继续。
                    // BL-MQ-01：必须退避，否则 Redis 持续不可用时形成 100% CPU 空转热循环。
                    log.error("延迟队列取消息失败 queue={}", queueName, e);
                    try {
                        Thread.sleep(TAKE_FAILURE_BACKOFF_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
                try {
                    handler.accept(payload);
                    attemptsOf(queueName).remove(attemptKey(payload));
                } catch (RuntimeException e) {
                    handleFailure(queueName, payload, e);
                }
            }
        }, "delay-queue-" + queueName);
        t.setDaemon(true);
        t.start();
    }

    /**
     * 消费失败：计数 -> 未超限则退避重投；超限转死信。
     *
     * BL-MQ-01：重试计数落 Redis（RMapCache + TTL），多实例共享同一份次数；
     * 计数使用 RMapCache.compute 原子读改写，避免两个实例同时失败时「读-改-写」
     * 互相覆盖导致计数少加、死信延迟。
     *
     * 包级可见：单测直接验证跨实例共享与原子计数语义。
     */
    void handleFailure(String queueName, Object payload, RuntimeException cause) {
        RMapCache<String, Integer> attempts = attemptsOf(queueName);
        String key = attemptKey(payload);
        // 原子读改写（Redisson 4.x RMapCache.compute + TTL）：多实例同时失败时
        // 计数不会因「GET -> +1 -> PUT」竞态而少加，死信阈值判定确定可预期。
        java.util.concurrent.atomic.AtomicInteger computed = new java.util.concurrent.atomic.AtomicInteger();
        try {
            attempts.compute(key, java.time.Duration.ofSeconds(ATTEMPT_TTL_SECONDS), (k, previous) -> {
                int next = previous == null ? 1 : previous + 1;
                computed.set(next);
                return next;
            });
        } catch (RuntimeException e) {
            // 计数存储失败（Redis 抖动）：绝不能静默吞消息——退回一次普通重投，计数下次再累计
            log.error("延迟队列重试计数失败，直接退避重投 queue={} payload={}", queueName, payload, e);
            safeReoffer(queueName, payload, props.getDelayRedeliverBaseSeconds());
            return;
        }
        int attempt = computed.get();
        if (attempt > props.getDelayMaxRedeliver()) {
            // 死信：不再重试，但必须留下可查证据，供对账/人工补偿。
            // 死信写入本身可能因 Redis 抖动失败：先写死信、成功后再清计数；
            // 失败时保留计数（不 remove）并记录，供上层监控/对账发现与补偿，不静默丢失。
            try {
                redisson.getBlockingQueue(queueName + DLQ_SUFFIX).offer(payload);
            } catch (RuntimeException dlqError) {
                log.error("延迟队列死信写入失败，保留计数待补偿 queue={} attempts={} payload={}",
                    queueName, attempt, payload, dlqError);
                return;
            }
            attempts.remove(key);
            log.error("延迟队列消息进入死信 queue={} attempts={} payload={}",
                queueName, attempt - 1, payload, cause);
            return;
        }
        long backoff = props.getDelayRedeliverBaseSeconds() * (1L << (attempt - 1));
        if (!safeReoffer(queueName, payload, backoff)) {
            return;
        }
        log.error("延迟队列消费失败，{}s 后第 {} 次重投 queue={} payload={}",
            backoff, attempt, queueName, payload, cause);
    }

    /** 退避重投；失败时记录且不抛（调用方已在异常路径，避免覆盖原始异常）。 */
    private boolean safeReoffer(String queueName, Object payload, long backoffSeconds) {
        try {
            offer(queueName, payload, backoffSeconds);
            return true;
        } catch (RuntimeException offerError) {
            log.error("延迟队列重投失败 queue={} payload={}", queueName, payload, offerError);
            return false;
        }
    }

    /** 计数键：payload 的稳定字符串形式（同队列内按消息体区分）。 */
    private String attemptKey(Object payload) {
        return String.valueOf(payload);
    }

    /** 重试计数表（跨实例共享）。 */
    private RMapCache<String, Integer> attemptsOf(String queueName) {
        return redisson.getMapCache(ATTEMPT_PREFIX + queueName);
    }
}
