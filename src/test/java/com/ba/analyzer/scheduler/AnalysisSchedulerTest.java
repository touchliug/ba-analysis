package com.ba.analyzer.scheduler;

import com.ba.analyzer.analysis.Analyzer;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.report.ReportWriter;
import com.ba.analyzer.service.SymbolService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AnalysisSchedulerTest {

    @Mock
    private SymbolService symbolService;
    @Mock
    private ReportWriter reportWriter;
    @Mock
    private Analyzer analyzer;

    private ExecutorService executor;
    private AnalysisScheduler scheduler;

    @BeforeEach
    void setUp() {
        executor = Executors.newSingleThreadExecutor();
        scheduler = new AnalysisScheduler(symbolService, reportWriter, List.of(analyzer), executor);
        when(analyzer.analyze(anyList())).thenReturn(AnalysisReport.builder()
                .analysisType("test")
                .analysisTime(LocalDateTime.now())
                .coins(List.of())
                .build());
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    void refreshesSymbolsOnEveryManualRun() throws Exception {
        when(symbolService.getSymbolNames())
                .thenReturn(List.of("BTCUSDT"))
                .thenReturn(List.of("BTCUSDT", "ETHUSDT"));

        org.junit.jupiter.api.Assertions.assertTrue(scheduler.tryRunAsync("test", analyzer));
        verify(symbolService, timeout(2000).times(1)).getSymbolNames();
        // 等待第一次异步任务执行完毕释放运行标记后，再次手动运行应重新拉取最新币种列表
        long deadline = System.currentTimeMillis() + 2000;
        while (scheduler.isRunning("test") && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }

        org.junit.jupiter.api.Assertions.assertTrue(scheduler.tryRunAsync("test", analyzer));
        verify(symbolService, timeout(2000).times(2)).getSymbolNames();
    }

    @Test
    void tryRunAsyncMarksRunningBeforeWorkerStartsAndRejectsDuplicate() throws Exception {
        java.util.concurrent.CountDownLatch blockWorker = new java.util.concurrent.CountDownLatch(1);
        when(symbolService.getSymbolNames()).thenAnswer(inv -> {
            blockWorker.await(2, java.util.concurrent.TimeUnit.SECONDS);
            return List.of("BTCUSDT");
        });

        org.junit.jupiter.api.Assertions.assertTrue(scheduler.tryRunAsync("dup", analyzer));
        // 提交返回瞬间（即使工作线程尚未开始执行）即已处于 running 状态
        org.junit.jupiter.api.Assertions.assertTrue(scheduler.isRunning("dup"));
        org.junit.jupiter.api.Assertions.assertFalse(scheduler.tryRunAsync("dup", analyzer),
                "同名分析器运行期间不应重复提交");

        blockWorker.countDown();
        verify(analyzer, timeout(2000).times(1)).analyze(anyList());
    }
}
