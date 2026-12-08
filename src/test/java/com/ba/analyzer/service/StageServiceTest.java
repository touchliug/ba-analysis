package com.ba.analyzer.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StageServiceTest {

    @Test
    void concurrentColdLoadsOnlyQueryDatabaseOnce() throws Exception {
        BlockingJdbcTemplate jdbc = new BlockingJdbcTemplate();
        StageService service = new StageService(jdbc);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, List<StageService.Day>>> first = pool.submit(service::load);
            Future<Map<String, List<StageService.Day>>> second = pool.submit(service::load);

            assertTrue(jdbc.entered.await(2, TimeUnit.SECONDS), "first load should reach the DB");
            Thread.sleep(200); // give a second, unsynchronized load a chance to also enter
            jdbc.release.countDown();

            assertTrue(first.get(5, TimeUnit.SECONDS).isEmpty());
            assertTrue(second.get(5, TimeUnit.SECONDS).isEmpty());
            assertEquals(1, jdbc.queryForListCalls.get(),
                    "concurrent cold loads must share one DB load");
        } finally {
            pool.shutdownNow();
        }
    }

    /** First call blocks so two unsynchronized loaders can both be observed. */
    private static class BlockingJdbcTemplate extends JdbcTemplate {
        final AtomicInteger queryForListCalls = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public <T> List<T> queryForList(String sql, Class<T> elementType) {
            queryForListCalls.incrementAndGet();
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of();
        }

        @Override
        public void query(String sql, RowCallbackHandler rch, Object... args) {
            // no rows: the test only cares about load coordination
        }
    }

    @Test
    void retZMeasuresDailyReturnNotPriceLevel() {
        StageService service = new StageService(new JdbcTemplate());
        long t0 = 1_700_000_000_000L;

        // 1) 连续 50 天每天温和上涨 +1%（价格处于 90 日高位），但最后一天突然暴跌 -12%：
        // 旧逻辑用 z(close) 会因绝对价格仍高于均值而算出正 z 值误判为“拉升”，修复后单日收益率 z 应显著为负
        java.util.List<StageService.Day> uptrendThenDump = new java.util.ArrayList<>();
        double p = 100.0;
        for (int i = 0; i < 50; i++) {
            p *= (i % 2 == 0 ? 1.012 : 1.008);
            double vol = 10_000_000 * (1.0 + (i % 3) * 0.05);
            double oi = 1000 * (1.0 + (i % 2 == 0 ? 0.01 : -0.005));
            uptrendThenDump.add(new StageService.Day(t0 + i * 86_400_000L, p, p * 1.01, p * 0.99,
                    vol, oi, 0.0001, 1.2, 1.0));
        }
        double dumped = p * 0.88; // 当日大跌 -12% + OI 骤降
        uptrendThenDump.add(new StageService.Day(t0 + 50L * 86_400_000L, dumped, p, dumped,
                30_000_000, 750, 0.0001, 1.2, 1.0));

        StageService.Feat dumpFeat = service.feature(uptrendThenDump, uptrendThenDump.size() - 1, new double[]{0, 0});
        assertTrue(dumpFeat.retZ() < -2.0, "高位大跌当日的收益率 z-score 必须显著为负, 实际=" + dumpFeat.retZ());
        assertEquals("砸盘", service.classify(dumpFeat).stage());

        // 2) 连续 50 天温和阴跌（价格处于低位），最后一天放量增仓暴涨 +15%：收益率 z 应显著为正判为“拉升”而非“砸盘”
        java.util.List<StageService.Day> downtrendThenPump = new java.util.ArrayList<>();
        p = 100.0;
        for (int i = 0; i < 50; i++) {
            p *= (i % 2 == 0 ? 0.992 : 0.996);
            double vol = 10_000_000 * (1.0 + (i % 3) * 0.05);
            double oi = 1000 * (1.0 + (i % 2 == 0 ? 0.01 : -0.005));
            downtrendThenPump.add(new StageService.Day(t0 + i * 86_400_000L, p, p * 1.01, p * 0.99,
                    vol, oi, 0.0001, 1.2, 1.0));
        }
        double pumped = p * 1.15; // 当日暴涨 +15% + 放量增仓
        downtrendThenPump.add(new StageService.Day(t0 + 50L * 86_400_000L, pumped, pumped, p,
                35_000_000, 1300, 0.0001, 1.4, 0.8));

        StageService.Feat pumpFeat = service.feature(downtrendThenPump, downtrendThenPump.size() - 1, new double[]{0, 0});
        assertTrue(pumpFeat.retZ() > 2.0, "低位暴涨当日的收益率 z-score 必须显著为正, 实际=" + pumpFeat.retZ());
        assertEquals("拉升", service.classify(pumpFeat).stage());
    }
}
