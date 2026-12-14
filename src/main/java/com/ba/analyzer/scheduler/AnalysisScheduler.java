package com.ba.analyzer.scheduler;

import com.ba.analyzer.analysis.Analyzer;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.report.ReportWriter;
import com.ba.analyzer.service.SymbolService;
import com.ba.analyzer.service.WorkflowConfluenceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

/**
 * 分析调度器 (ba-analysis 专用)。
 *
 * 只做分析, 不拉/不写任何数据 —— 数据由独立的同步服务(ba-sync)写入MySQL, 本服务只读。
 * 两个定时任务:
 * 1. daily-analysis     : 每日运行非日内分析器
 * 2. short-term-analysis: 每5分钟运行日内数据分析器
 * 缓存最新分析结果供Web接口查询; 支持异步执行避免Web阻塞。
 *
 * 币种全集每轮分析前从MySQL刷新(SymbolService → symbols 表, klines 去重兜底)。
 */
@Slf4j
@Component
public class AnalysisScheduler {

    private final SymbolService symbolService;
    private final ReportWriter reportWriter;
    private final List<Analyzer> analyzers;
    private final ExecutorService asyncExecutor;
    private final WorkflowConfluenceService workflowConfluenceService;

    private final Map<String, AnalysisReport> latestReports = new ConcurrentHashMap<>();
    private final Set<String> runningAnalyzers = ConcurrentHashMap.newKeySet();

    private volatile List<String> cachedSymbols = List.of();

    @Autowired
    public AnalysisScheduler(SymbolService symbolService, ReportWriter reportWriter,
                             List<Analyzer> analyzers,
                             @Qualifier("asyncAnalysisExecutor") ExecutorService asyncExecutor,
                             ObjectProvider<WorkflowConfluenceService> workflowConfluenceProvider) {
        this(symbolService, reportWriter, analyzers, asyncExecutor,
                workflowConfluenceProvider == null ? null : workflowConfluenceProvider.getIfAvailable());
    }

    public AnalysisScheduler(SymbolService symbolService, ReportWriter reportWriter,
                             List<Analyzer> analyzers,
                             ExecutorService asyncExecutor) {
        this(symbolService, reportWriter, analyzers, asyncExecutor, (WorkflowConfluenceService) null);
    }

    AnalysisScheduler(SymbolService symbolService, ReportWriter reportWriter,
                      List<Analyzer> analyzers,
                      ExecutorService asyncExecutor,
                      WorkflowConfluenceService workflowConfluenceService) {
        this.symbolService = symbolService;
        this.reportWriter = reportWriter;
        this.analyzers = analyzers;
        this.asyncExecutor = asyncExecutor;
        this.workflowConfluenceService = workflowConfluenceService;
    }

    @Scheduled(cron = "${binance.schedule.daily-analysis}")
    public void runDailyAnalysis() {
        runBatch(false, "daily");
    }

    @Scheduled(cron = "${binance.schedule.short-term-analysis}")
    public void runShortTermAnalysis() {
        runBatch(true, "short-term");
    }

    /** 批次内无启用分析器时直接返回: 不查库刷新币种、不打逐分析器的跳过日志 (当前默认全禁用, 避免空转)。 */
    private void runBatch(boolean intraday, String batchName) {
        List<Analyzer> enabled = analyzers.stream()
                .filter(a -> a.requiresIntradayData() == intraday)
                .filter(Analyzer::isEnabled)
                .sorted(java.util.Comparator.comparingInt((Analyzer a) -> "底部吸筹".equals(a.getName()) ? 0
                        : "低位插针".equals(a.getName()) ? 1 : 2))
                .toList();
        if (enabled.isEmpty()) {
            log.debug("No enabled {} analyzers, skipping batch", batchName);
            return;
        }
        log.info("=== Scheduled: Running {} analysis ({} analyzers) ===", batchName, enabled.size());
        List<String> symbols = getSymbols();
        Map<String, AnalysisReport> batchReports = new LinkedHashMap<>();
        for (Analyzer analyzer : enabled) {
            String name = analyzer.getName();
            if (!runningAnalyzers.add(name)) {
                log.info("Analyzer {} is already running, skipping scheduled batch run", name);
                continue;
            }
            try {
                log.info("Running analyzer: {}", name);
                AnalysisReport report = analyzer.analyze(symbols);
                reportWriter.writeReport(report);
                latestReports.put(report.getAnalysisType(), report);
                batchReports.put(report.getAnalysisType(), report);
                if (workflowConfluenceService != null) {
                    workflowConfluenceService.recordDailyReport(report);
                }
                log.info("Analyzer {} completed: {} matched", name, report.getMatchedCount());
            } catch (Exception e) {
                log.error("Analyzer {} failed", name, e);
            } finally {
                runningAnalyzers.remove(name);
            }
        }
        if (!intraday && workflowConfluenceService != null && !batchReports.isEmpty()) {
            try {
                workflowConfluenceService.sendDailyMorningDigest(batchReports);
            } catch (Exception e) {
                log.error("Failed to send daily morning digest email", e);
            }
        }
    }

    /**
     * 同步运行指定分析器（与定时批次共享 {@link #runningAnalyzers} 互斥保护），
     * 写报告、更新缓存并写入共振观察池。若同名分析器正在运行中则直接跳过返回 null。
     */
    public AnalysisReport runAnalyzerSync(Analyzer analyzer, List<String> symbols) {
        String name = analyzer.getName();
        if (!runningAnalyzers.add(name)) {
            log.info("Analyzer {} is already running, skipping sync workflow run", name);
            return latestReports.get(name);
        }
        try {
            AnalysisReport report = analyzer.analyze(symbols);
            reportWriter.writeReport(report);
            latestReports.put(report.getAnalysisType(), report);
            if (workflowConfluenceService != null) {
                workflowConfluenceService.recordDailyReport(report);
            }
            return report;
        } finally {
            runningAnalyzers.remove(name);
        }
    }

    public boolean isRunning(String name) {
        return runningAnalyzers.contains(name);
    }

    /**
     * 提交前原子抢占运行标记，防止并发请求穿透 {@link #isRunning(String)} 重复提交同一分析器。
     *
     * @return true 表示成功提交异步任务；false 表示同名分析器已在运行中
     */
    public boolean tryRunAsync(String name, Analyzer analyzer) {
        if (!runningAnalyzers.add(name)) {
            return false;
        }
        boolean submitted = false;
        try {
            asyncExecutor.submit(() -> {
                try {
                    log.info("Async run started: {}", name);
                    List<String> symbols = getSymbols();
                    AnalysisReport report = analyzer.analyze(symbols);
                    reportWriter.writeReport(report);
                    latestReports.put(report.getAnalysisType(), report);
                    if (workflowConfluenceService != null) {
                        workflowConfluenceService.recordDailyReport(report);
                    }
                    log.info("Async run completed: {}, matched: {}", name, report.getMatchedCount());
                } catch (Exception e) {
                    log.error("Async run failed: {}", name, e);
                } finally {
                    runningAnalyzers.remove(name);
                }
            });
            submitted = true;
            return true;
        } finally {
            if (!submitted) {
                runningAnalyzers.remove(name);
            }
        }
    }

    public void runAsync(String name, Analyzer analyzer) {
        tryRunAsync(name, analyzer);
    }

    public Map<String, AnalysisReport> getLatestReports() {
        return latestReports;
    }

    /**
     * 每次分析前从MySQL重新拉取币种全集(同步服务可能新增/下架了合约)。
     * 读不到时保留上一次的非空结果, 避免同步服务短暂异常把分析范围清空。
     */
    private List<String> getSymbols() {
        List<String> symbols = symbolService.getSymbolNames();
        if (!symbols.isEmpty()) cachedSymbols = symbols;
        return cachedSymbols;
    }
}
