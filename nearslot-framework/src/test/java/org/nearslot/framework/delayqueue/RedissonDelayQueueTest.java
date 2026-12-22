package org.nearslot.framework.delayqueue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RDelayedQueue;
import org.redisson.api.RMapCache;
import org.redisson.api.RedissonClient;

import java.util.HashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 延迟队列单测（ADR-016：Redisson RDelayedQueue）。
 * 重点覆盖：投递单位、消费循环、<b>消费异常不阻塞后续消息</b>、中断退出与守护线程契约。
 * 消费线程通过 mock 的 take() + CountDownLatch 精确控制，不使用 sleep 轮询。
 */
class RedissonDelayQueueTest {

    private RedissonClient redisson;
    private RBlockingQueue<Object> blocking;
    private RDelayedQueue<Object> delayed;
    private RMapCache<String, Integer> attempts;
    private RedissonDelayQueue queue;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisson = mock(RedissonClient.class);
        blocking = mock(RBlockingQueue.class);
        delayed = mock(RDelayedQueue.class);
        attempts = mock(RMapCache.class);
        // BL-MQ-01：重试计数已改为 Redis RMapCache；测试用内存 Map 模拟其读写语义
        Map<String, Integer> attemptStore = new java.util.concurrent.ConcurrentHashMap<>();
        when(attempts.compute(anyString(), any(java.time.Duration.class), any(java.util.function.BiFunction.class)))
            .thenAnswer(inv -> {
                String k = inv.getArgument(0);
                @SuppressWarnings("unchecked")
                java.util.function.BiFunction<String, Integer, Integer> fn = inv.getArgument(2);
                synchronized (attemptStore) {
                    Integer next = fn.apply(k, attemptStore.get(k));
                    if (next == null) attemptStore.remove(k); else attemptStore.put(k, next);
                    return next;
                }
            });
        doAnswer(inv -> { attemptStore.remove(inv.getArgument(0)); return null; })
            .when(attempts).remove(anyString());
        when(redisson.<String, Integer>getMapCache(anyString())).thenReturn(attempts);
        // 重投次数/退避基数走属性默认值（与改造前一致），测试聚焦队列语义
        queue = new RedissonDelayQueue(redisson,
            new org.nearslot.framework.config.properties.FrameworkProperties());
    }

    /** 绑定队列名到 mock，并清掉 stubbing 期间记录的调用。 */
    private void stubQueue(String queueName) {
        when(redisson.getBlockingQueue(queueName)).thenReturn(blocking);
        when(redisson.getDelayedQueue(blocking)).thenReturn(delayed);
        clearInvocations(redisson, blocking, delayed, attempts);
    }

    private static Thread findThread(String name) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (name.equals(t.getName())) return t;
            }
            Thread.sleep(10);
        }
        return null;
    }

    @Test
    @DisplayName("offer -> 以秒为单位投递，且延迟队列挂在对应阻塞队列上")
    void offerUsesSecondsAndBindsToBlockingQueue() {
        stubQueue("order-delay");

        queue.offer("order-delay", "payload", 30);

        verify(redisson).getBlockingQueue("order-delay");
        verify(redisson).getDelayedQueue(blocking);
        verify(delayed).offer("payload", 30L, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("offer: Redis 异常原样抛出，不静默吞掉（调用方需补偿）")
    void offerPropagatesRedisFailure() {
        stubQueue("q");
        doThrow(new IllegalStateException("redis down"))
            .when(delayed).offer("p", 5L, TimeUnit.SECONDS);

        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> queue.offer("q", "p", 5));

        assertEquals("redis down", e.getMessage());
    }

    @Test
    @DisplayName("startConsumer -> 守护线程按顺序消费并持续循环")
    void consumerProcessesAndLoops() throws Exception {
        stubQueue("q-consumer");
        LinkedBlockingQueue<Object> feed = new LinkedBlockingQueue<>();
        CountDownLatch stop = new CountDownLatch(1);
        CountDownLatch handled = new CountDownLatch(2);
        List<Object> seen = Collections.synchronizedList(new ArrayList<>());
        when(blocking.take()).thenAnswer(inv -> {
            Object next = feed.poll();
            if (next != null) return next;
            stop.await();
            throw new InterruptedException("测试收尾");
        });
        feed.add("a");
        feed.add("b");

        queue.startConsumer("q-consumer", p -> {
            seen.add(p);
            handled.countDown();
        });

        assertTrue(handled.await(3, TimeUnit.SECONDS), "两条消息都应被消费");
        assertEquals(List.of("a", "b"), seen, "单线程顺序消费，顺序必须与入队一致");
        Thread worker = findThread("delay-queue-q-consumer");
        assertNotNull(worker, "线程名约定为 delay-queue-<queueName>");
        assertTrue(worker.isDaemon(), "消费线程必须是守护线程，否则会阻止 JVM 退出");

        stop.countDown();
        worker.join(3000);
        assertFalse(worker.isAlive());
    }

    @Test
    @DisplayName("消费异常不阻塞：handler 抛 RuntimeException 后仍继续消费后续消息")
    void consumerSurvivesHandlerException() throws Exception {
        stubQueue("q-error");
        LinkedBlockingQueue<Object> feed = new LinkedBlockingQueue<>();
        CountDownLatch stop = new CountDownLatch(1);
        CountDownLatch handled = new CountDownLatch(2);
        List<Object> seen = Collections.synchronizedList(new ArrayList<>());
        when(blocking.take()).thenAnswer(inv -> {
            Object next = feed.poll();
            if (next != null) return next;
            stop.await();
            throw new InterruptedException("测试收尾");
        });
        feed.add("bad");
        feed.add("good");

        queue.startConsumer("q-error", p -> {
            seen.add(p);
            handled.countDown();
            if ("bad".equals(p)) throw new IllegalStateException("下游失败");
        });

        assertTrue(handled.await(3, TimeUnit.SECONDS), "异常消息之后的消息仍必须被消费");
        assertEquals(List.of("bad", "good"), seen, "消费异常不得中断消费循环");
        Thread worker = findThread("delay-queue-q-error");
        assertNotNull(worker);
        assertTrue(worker.isAlive(), "业务异常不应杀死消费线程（依赖业务幂等与对账补偿）");

        stop.countDown();
        worker.join(3000);
    }

    @Test
    @DisplayName("take 被中断 -> 恢复中断位并退出循环")
    void consumerStopsOnInterrupt() throws Exception {
        stubQueue("q-interrupt");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger handled = new AtomicInteger();
        when(blocking.take()).thenAnswer(inv -> {
            entered.countDown();
            release.await();
            throw new InterruptedException("模拟中断");
        });
        clearInvocations(blocking);

        queue.startConsumer("q-interrupt", p -> handled.incrementAndGet());

        assertTrue(entered.await(3, TimeUnit.SECONDS), "消费线程应进入 take()");
        Thread worker = findThread("delay-queue-q-interrupt");
        assertNotNull(worker);

        release.countDown();
        worker.join(3000);

        assertFalse(worker.isAlive(), "被中断后消费线程必须退出循环");
        assertTrue(worker.isInterrupted(), "退出前必须恢复中断位（不吞中断信号）");
        assertEquals(0, handled.get());
        verify(blocking, times(1)).take();
    }

    @Test
    @DisplayName("BL-MQ-01：重试计数跨实例共享，第 4 次失败进死信（不再各实例从 1 计数）")
    void retryCounterIsSharedAcrossInstances() {
        stubQueue("q-dlq");
        @SuppressWarnings("unchecked")
        RBlockingQueue<Object> dlq = mock(RBlockingQueue.class);
        when(redisson.getBlockingQueue("q-dlq:dlq")).thenReturn(dlq);

        // 两个「实例」共用同一 Redis 计数表（mock 内部按 queueName 共享 store）
        RedissonDelayQueue instanceA = new RedissonDelayQueue(redisson,
            new org.nearslot.framework.config.properties.FrameworkProperties());
        RedissonDelayQueue instanceB = new RedissonDelayQueue(redisson,
            new org.nearslot.framework.config.properties.FrameworkProperties());
        var cause = new IllegalStateException("downstream fail");

        // maxRedeliver 默认 3：第 1-3 次退避重投（各实例交替），第 4 次进入 DLQ
        instanceA.handleFailure("q-dlq", "payload", cause);
        instanceB.handleFailure("q-dlq", "payload", cause);
        instanceA.handleFailure("q-dlq", "payload", cause);
        instanceB.handleFailure("q-dlq", "payload", cause);

        verify(dlq).offer("payload");
        verify(delayed, times(3)).offer(eq("payload"), anyLong(), eq(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("BL-MQ-01：计数存储失败时仍退回退避重投，不静默丢消息")
    void counterFailureStillReoffers() {
        stubQueue("q-counter-fail");
        when(attempts.compute(anyString(), any(java.time.Duration.class), any(java.util.function.BiFunction.class)))
            .thenThrow(new IllegalStateException("redis down"));
        queue.handleFailure("q-counter-fail", "payload", new IllegalStateException("boom"));
        verify(delayed).offer(eq("payload"), eq(10L), eq(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("BL-MQ-01：死信写入失败时不抛异常且保留计数（不 remove）")
    void dlqFailureKeepsCounter() {
        stubQueue("q-dlq-fail");
        @SuppressWarnings("unchecked")
        RBlockingQueue<Object> dlq = mock(RBlockingQueue.class);
        when(redisson.getBlockingQueue("q-dlq-fail:dlq")).thenReturn(dlq);
        when(dlq.offer(any())).thenThrow(new IllegalStateException("redis down"));
        var props = new org.nearslot.framework.config.properties.FrameworkProperties();
        props.setDelayMaxRedeliver(0);
        RedissonDelayQueue q = new RedissonDelayQueue(redisson, props);
        assertDoesNotThrow(() -> q.handleFailure("q-dlq-fail", "payload", new IllegalStateException("boom")));
        verify(attempts, never()).remove(anyString());
        verify(delayed, never()).offer(any(), anyLong(), any(TimeUnit.class));
    }
}
