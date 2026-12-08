package com.ba.analyzer.controller;

import com.ba.analyzer.analysis.Analyzer;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.scheduler.AnalysisScheduler;
import com.ba.analyzer.service.SymbolService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AnalysisControllerTest {

    @Test
    void concurrentRunAnalysisAllowsOnlyOneExecutionWithinRateLimitWindow() throws Exception {
        Analyzer analyzer = mock(Analyzer.class);
        when(analyzer.getName()).thenReturn("首阴日");

        AnalysisScheduler scheduler = mock(AnalysisScheduler.class);
        when(scheduler.isRunning("首阴日")).thenReturn(false);
        when(scheduler.tryRunAsync(eq("首阴日"), eq(analyzer))).thenReturn(true);

        SymbolService symbolService = mock(SymbolService.class);
        AnalysisController controller = new AnalysisController(List.of(analyzer), scheduler, symbolService);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<Map<String, Object>>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return controller.runAnalysis("首阴日");
                }));
            }
            ready.await();
            start.countDown();

            AtomicInteger startedCount = new AtomicInteger();
            AtomicInteger rateLimitedCount = new AtomicInteger();
            for (Future<ResponseEntity<Map<String, Object>>> f : futures) {
                ResponseEntity<Map<String, Object>> resp = f.get();
                if (resp.getStatusCode().value() == 200 && "started".equals(resp.getBody().get("status"))) {
                    startedCount.incrementAndGet();
                } else if (resp.getStatusCode().value() == 429) {
                    rateLimitedCount.incrementAndGet();
                }
            }

            assertEquals(1, startedCount.get(), "并发请求下 10s 窗口内只能放行 1 次异步启动");
            assertEquals(threads - 1, rateLimitedCount.get(), "其余并发请求应全部被原子限流拦截");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentSyncAnalysisAllowsOnlyOneExecutionWithinRateLimitWindow() throws Exception {
        Analyzer analyzer = mock(Analyzer.class);
        when(analyzer.getName()).thenReturn("首阴日");
        when(analyzer.analyze(anyList(), any())).thenReturn(AnalysisReport.builder()
                .analysisType("首阴日")
                .analysisTime(LocalDateTime.now())
                .coins(List.of())
                .build());

        AnalysisScheduler scheduler = mock(AnalysisScheduler.class);
        when(scheduler.getLatestReports()).thenReturn(new ConcurrentHashMap<>());

        SymbolService symbolService = mock(SymbolService.class);
        when(symbolService.getSymbolNames()).thenReturn(List.of("BTCUSDT"));

        AnalysisController controller = new AnalysisController(List.of(analyzer), scheduler, symbolService);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<AnalysisReport>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return controller.syncAnalysis("首阴日", Map.of(), Map.of());
                }));
            }
            ready.await();
            start.countDown();

            int okCount = 0;
            int limitedCount = 0;
            for (Future<ResponseEntity<AnalysisReport>> f : futures) {
                int code = f.get().getStatusCode().value();
                if (code == 200) okCount++;
                else if (code == 429) limitedCount++;
            }

            assertEquals(1, okCount, "并发同步请求下 10s 窗口内只能放行 1 次");
            assertEquals(threads - 1, limitedCount, "其余并发同步请求应全部返回 429");
        } finally {
            pool.shutdownNow();
        }
    }
}
