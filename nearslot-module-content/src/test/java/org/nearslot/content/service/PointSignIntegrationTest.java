package org.nearslot.content.service;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.*;
import org.nearslot.content.config.ContentProperties;
import org.nearslot.content.entity.PointsLog;
import org.nearslot.content.mapper.PointsLogMapper;
import org.nearslot.content.mapper.UserPointsMapper;
import org.nearslot.framework.cache.RedisConstants;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 积分账本与签到闭环真实 MySQL + Redis 集成测试（BL-POINT-02）。
 *
 * 与 mock 单测不同，这里用真实 DataSource + MyBatis-Plus + DataSourceTransactionManager +
 * RedisTemplate 运行，验证：
 *   A. 多笔不同 bizId 并发入账：账户余额 == 各笔入账之和，且所有流水 balance_after 均大于 0 且不重复自增回退；
 *   B. 同一 (source, bizId) 并发入账 8 次：只有 1 笔生效，其余幂等忽略或触发回滚，绝不超发；
 *   C. 签到：首次签到发分并置 Redis 位；重复签到不重复发分；
 *   D. 签到积分入账遇到数据库异常（mock PointService 抛错）时补偿清除 Redis 签到位，用户可立即重试成功。
 *
 * 未配置 -Dnearslot.test.mysql.url / nearslot.test.redis.host 时自动跳过（CI 无中间件不误红）。
 */
@Tag("integration")
class PointSignIntegrationTest {

    private static AnnotationConfigApplicationContext ctx;
    private static PointService pointService;
    private static SignService signService;
    private static StringRedisTemplate redis;
    private static HikariDataSource ds;

    /** 测试专用用户 ID 段，避免污染种子用户 1001/1002。 */
    private static final long U1 = 987654001L;
    private static final long U2 = 987654002L;

    @Configuration
    @EnableTransactionManagement
    static class ItConfig {
        @Bean
        DataSource dataSource() {
            HikariDataSource h = new HikariDataSource();
            h.setJdbcUrl(prop("nearslot.test.mysql.url", "NEARSLOT_TEST_MYSQL_URL", ""));
            h.setUsername(prop("nearslot.test.mysql.user", "NEARSLOT_TEST_MYSQL_USER", "root"));
            h.setPassword(prop("nearslot.test.mysql.password", "NEARSLOT_TEST_MYSQL_PASSWORD", ""));
            h.setMaximumPoolSize(10);
            ds = h;
            return h;
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource ds) throws Exception {
            MybatisSqlSessionFactoryBean b = new MybatisSqlSessionFactoryBean();
            b.setDataSource(ds);
            return b.getObject();
        }

        @Bean
        DataSourceTransactionManager transactionManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }

        @Bean
        org.mybatis.spring.mapper.MapperFactoryBean<UserPointsMapper> userPointsMapper(SqlSessionFactory sf) {
            org.mybatis.spring.mapper.MapperFactoryBean<UserPointsMapper> f =
                new org.mybatis.spring.mapper.MapperFactoryBean<>(UserPointsMapper.class);
            f.setSqlSessionFactory(sf);
            return f;
        }

        @Bean
        org.mybatis.spring.mapper.MapperFactoryBean<PointsLogMapper> pointsLogMapper(SqlSessionFactory sf) {
            org.mybatis.spring.mapper.MapperFactoryBean<PointsLogMapper> f =
                new org.mybatis.spring.mapper.MapperFactoryBean<>(PointsLogMapper.class);
            f.setSqlSessionFactory(sf);
            return f;
        }

        @Bean
        LettuceConnectionFactory redisConnectionFactory() {
            String host = prop("nearslot.test.redis.host", "NEARSLOT_TEST_REDIS_HOST", "127.0.0.1");
            int port = Integer.parseInt(prop("nearslot.test.redis.port", "NEARSLOT_TEST_REDIS_PORT", "46379"));
            RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
            String pwd = prop("nearslot.test.redis.password", "NEARSLOT_TEST_REDIS_PASSWORD", "");
            if (!pwd.isBlank()) cfg.setPassword(pwd);
            return new LettuceConnectionFactory(cfg);
        }

        @Bean
        StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory cf) {
            return new StringRedisTemplate(cf);
        }

        @Bean
        PointService pointService(UserPointsMapper up, PointsLogMapper pl) {
            return new PointService(up, pl);
        }

        @Bean
        SignService signService(StringRedisTemplate r, PointService p) {
            return new SignService(r, p, new ContentProperties());
        }
    }

    @BeforeAll
    static void setUp() {
        String url = prop("nearslot.test.mysql.url", "NEARSLOT_TEST_MYSQL_URL", "");
        String redisHost = prop("nearslot.test.redis.host", "NEARSLOT_TEST_REDIS_HOST", "");
        Assumptions.assumeTrue(!url.isBlank() && !redisHost.isBlank(),
            "未配置 nearslot.test.mysql.url / nearslot.test.redis.host，跳过集成测试");
        ctx = new AnnotationConfigApplicationContext(ItConfig.class);
        pointService = ctx.getBean(PointService.class);
        signService = ctx.getBean(SignService.class);
        redis = ctx.getBean(StringRedisTemplate.class);
        cleanDb();
        cleanRedis();
    }

    /** 系统属性优先，环境变量兜底（Windows mvn.cmd 会截断 URL 中的 &）。 */
    private static String prop(String sysKey, String envKey, String def) {
        String v = System.getProperty(sysKey);
        if (v != null && !v.isBlank()) return v;
        String e = System.getenv(envKey);
        return e == null || e.isBlank() ? def : e;
    }

    @AfterEach
    void cleanEach() {
        cleanDb();
        cleanRedis();
    }

    @AfterAll
    static void tearDown() {
        cleanDb();
        cleanRedis();
        if (ctx != null) ctx.close();
        if (ds != null) ds.close();
    }

    private static void cleanDb() {
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            st.execute("DELETE FROM points_log WHERE user_id IN (" + U1 + "," + U2 + ")");
            st.execute("DELETE FROM user_points WHERE user_id IN (" + U1 + "," + U2 + ")");
        } catch (Exception ignored) {
            // 连接尚未初始化时忽略
        }
    }

    private static void cleanRedis() {
        if (redis == null) return;
        String month = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        redis.delete(List.of(
            RedisConstants.PREFIX + "sign:" + U1 + ":" + month,
            RedisConstants.PREFIX + "sign:" + U2 + ":" + month));
    }

    @Test
    @DisplayName("并发不同业务入账：账户余额精确等于总和，流水 balance_after 非空且无负数")
    void concurrentAddPointsLedgerConsistent() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final long bizId = 2026120000L + i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return pointService.addPoints(U1, 10, "SIGN", bizId, "并发测试");
            }));
        }
        ready.await();
        go.countDown();
        int sumReturned = 0;
        for (Future<Integer> f : futures) sumReturned += f.get();
        pool.shutdown();

        int balance = pointService.balanceOf(U1);
        assertEquals(80, balance, "8 笔各 10 分全部入账，账户余额应为 80");
        assertEquals(Integer.valueOf(80),
            futures.stream().map(f -> {
                try { return f.get(); } catch (Exception e) { throw new RuntimeException(e); }
            }).max(Integer::compareTo).orElse(0),
            "并发返回的最大余额应为 80");

        var logs = ctx.getBean(PointsLogMapper.class).selectList(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<PointsLog>()
                .eq("user_id", U1).orderByAsc("balance_after"));
        assertEquals(8, logs.size());
        // 每笔 balance_after 严格递增 10..80（无并发覆盖）
        for (int i = 0; i < logs.size(); i++) {
            assertEquals((i + 1) * 10, logs.get(i).getBalanceAfter(),
                "第 " + i + " 条流水 balance_after 应与原子累加一致");
        }
    }

    @Test
    @DisplayName("同一 bizId 并发 8 次入账：只发一次积分，绝不超发")
    void concurrentDuplicateAddPointsOnlyOnce() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                try {
                    pointService.addPoints(U2, 20, "SIGN", 20261224L, "幂等并发");
                    return true;
                } catch (DuplicateKeyException e) {
                    return false; // 唯一键兜底回滚（理论上被 X 锁串行化后预检拦截，不应走到）
                }
            }));
        }
        ready.await();
        go.countDown();
        int successes = 0;
        for (Future<Boolean> f : futures) if (f.get()) successes++;
        pool.shutdown();

        assertEquals(threads, successes, "锁内幂等预检命中应正常返回当前余额，不抛异常");
        assertEquals(20, pointService.balanceOf(U2), "同一 bizId 并发 8 次只能入账一次（20 分）");
        Long cnt = ctx.getBean(PointsLogMapper.class).selectCount(
            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<PointsLog>()
                .eq("user_id", U2).eq("source", "SIGN").eq("biz_id", 20261224L));
        assertEquals(1L, cnt, "流水表同一业务只能有 1 行");
    }

    @Test
    @DisplayName("签到闭环：首次发分置位，重复签到幂等，故障后补偿清位可重试")
    @SuppressWarnings("unchecked")
    void signLifecycleAndCompensation() {
        SignService.SignResult first = signService.sign(U1);
        assertTrue(first.fresh());
        int expected = first.points();
        assertTrue(expected >= 1);
        assertEquals(expected, pointService.balanceOf(U1));
        assertTrue(signService.signedToday(U1), "Redis 今日位应为 1");

        SignService.SignResult dup = signService.sign(U1);
        assertFalse(dup.fresh());
        assertEquals(0, dup.points());
        assertEquals(expected, pointService.balanceOf(U1), "重复签到不重复发分");

        // 故障注入：手动清 Redis 位（模拟 Redis 数据丢失/过期），同时让 PointService 抛业务异常
        String key = RedisConstants.PREFIX + "sign:" + U1 + ":"
            + LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        int bit = LocalDate.now().getDayOfMonth() - 1;
        redis.opsForValue().setBit(key, bit, false);
        assertFalse(Boolean.TRUE.equals(redis.opsForValue().getBit(key, bit)));

        // 触发真实唯一键冲突前已由幂等预检拦截：即便流水已存在也不抛错，返回已签到
        // 再通过一个模拟抛 RuntimeException 的代理 PointService 验证补偿脚本清除今日位。
        PointService failing = new PointService(
            ctx.getBean(UserPointsMapper.class), ctx.getBean(PointsLogMapper.class)) {
            @Override
            public int addPoints(Long userId, int amount, String source, Long bizId, String remark) {
                throw new IllegalStateException("injected db failure");
            }
        };
        SignService signWithFailure = new SignService(redis, failing, new ContentProperties());
        assertThrows(IllegalStateException.class, () -> signWithFailure.sign(U1));
        assertFalse(Boolean.TRUE.equals(redis.opsForValue().getBit(key, bit)),
            "入账失败后补偿脚本必须清除今日签到位，让用户可以重试");

        // 故障恢复后重新签到成功（首次积分已发过则按幂等不重复发，但位与状态一致）
        SignService.SignResult retry = signService.sign(U1);
        assertTrue(retry.fresh() || pointService.balanceOf(U1) == expected);
        assertTrue(signService.signedToday(U1));
        assertEquals(expected, pointService.balanceOf(U1));
    }
}
