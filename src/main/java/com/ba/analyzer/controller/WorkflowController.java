package com.ba.analyzer.controller;

import com.ba.analyzer.analysis.Analyzer;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.scheduler.AnalysisScheduler;
import com.ba.analyzer.service.EmailLogService;
import com.ba.analyzer.service.EmailNotificationService;
import com.ba.analyzer.service.FourHourRiseAlertService;
import com.ba.analyzer.service.SetupScanService;
import com.ba.analyzer.service.SymbolService;
import com.ba.analyzer.service.WorkflowConfluenceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 跨策略共振工作流总览与一键编排接口。
 *
 * <p>串联「日线潜伏池（底部吸筹 / 持仓背离偏多） + 1h散户空头拥挤」与
 * 「盘中点火器（放量突破 / 高位旗形 / 突破回踩 / 4h连涨）」+ 「首阴日风控」。
 */
@Slf4j
@RestController
@RequestMapping("/api/workflow")
@RequiredArgsConstructor
public class WorkflowController {

    /** 按所需历史日线长度降序排列: 先跑底部吸筹(62天)预热 DataFetchService 缓存, 后两个直接 0ms 内存切片复用。 */
    private static final List<String> DAILY_WORKFLOW_ORDER = List.of("底部吸筹", "首阴日", "持仓背离");

    private final List<Analyzer> analyzers;
    private final SymbolService symbolService;
    private final AnalysisScheduler analysisScheduler;
    private final SetupScanService setupScanService;
    private final FourHourRiseAlertService fourHourRiseAlertService;
    private final WorkflowConfluenceService workflowConfluenceService;
    private final EmailNotificationService emailService;
    private final EmailLogService emailLogService;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile long lastRunAt = 0L;
    private volatile String lastRunStatus = "尚未运行（等待预热或手动触发）";

    /** 服务启动就绪后后台异步预热一次完整工作流，避免重启后潜伏池空窗。 */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpOnReady() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(3000L);
                runWorkflowInternal(false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.warn("workflow warm-up failed: {}", e.getMessage());
            }
        }, "workflow-warmup");
        t.setDaemon(true);
        t.start();
    }

    @GetMapping("/dashboard")
    public ResponseEntity<Map<String, Object>> dashboard() {
        List<WorkflowConfluenceService.WatchlistItem> accum =
                workflowConfluenceService.getPoolSnapshot(WorkflowConfluenceService.SOURCE_ACCUMULATION);
        List<WorkflowConfluenceService.WatchlistItem> oiLong =
                workflowConfluenceService.getPoolSnapshot(WorkflowConfluenceService.SOURCE_OI_LONG);
        List<WorkflowConfluenceService.WatchlistItem> retailShort =
                workflowConfluenceService.getPoolSnapshot(WorkflowConfluenceService.SOURCE_RETAIL_SHORT);

        List<Map<String, Object>> confluenceHits = collectConfluenceHits();

        AnalysisReport firstYinReport = analysisScheduler.getLatestReports().get("首阴日");
        List<AnalysisReport.CoinAnalysis> firstYinCoins =
                firstYinReport != null && firstYinReport.getCoins() != null
                        ? firstYinReport.getCoins() : List.of();

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("running", running.get());
        status.put("lastRunAt", lastRunAt);
        status.put("lastRunStatus", lastRunStatus);
        status.put("lastDigestDate", workflowConfluenceService.getLastDigestDate());
        status.put("lastAlertSentAt", workflowConfluenceService.getLastAlertSentAt());
        status.put("mailConfigured", emailService.isConfigured());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("confluenceHits", confluenceHits);
        body.put("watchlist", Map.of(
                "accumulation", accum,
                "oiLong", oiLong,
                "retailShort", retailShort));
        body.put("firstYin", firstYinCoins);
        return ResponseEntity.ok(body);
    }

    @PostMapping("/run")
    public ResponseEntity<Map<String, Object>> runNow() {
        if (!running.compareAndSet(false, true)) {
            return ResponseEntity.ok(Map.of("started", false, "message", "工作流正在执行中，请稍候刷新"));
        }
        Thread t = new Thread(() -> {
            try {
                executeWorkflow(true);
            } finally {
                running.set(false);
            }
        }, "workflow-manual-run");
        t.setDaemon(true);
        t.start();
        return ResponseEntity.ok(Map.of("started", true, "message", "已触发完整工作流（约 15~30 秒完成）"));
    }

    @PostMapping("/send-digest")
    public ResponseEntity<Map<String, Object>> sendMorningDigest() {
        EmailNotificationService.SendOutcome outcome =
                workflowConfluenceService.sendManualMorningDigest(analysisScheduler.getLatestReports());
        return ResponseEntity.status(outcome.success() ? 200 : 400)
                .body(Map.of("success", outcome.success(), "message", outcome.message()));
    }

    @GetMapping("/email-logs")
    public ResponseEntity<List<EmailLogService.LogSummary>> emailLogs(
            @RequestParam(required = false) String scene,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "50") int limit) {
        return ResponseEntity.ok(emailLogService.list(scene, keyword, limit));
    }

    @GetMapping("/email-logs/{batchNo}")
    public ResponseEntity<EmailLogService.LogDetail> emailLogDetail(@PathVariable String batchNo) {
        EmailLogService.LogDetail detail = emailLogService.detail(batchNo);
        return detail == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(detail);
    }

    private void runWorkflowInternal(boolean notifyConfluence) {
        if (!running.compareAndSet(false, true)) return;
        try {
            executeWorkflow(notifyConfluence);
        } finally {
            running.set(false);
        }
    }

    private void executeWorkflow(boolean notifyConfluence) {
        long t0 = System.currentTimeMillis();
        lastRunStatus = "执行中：刷新日线潜伏池…";
        try {
            List<String> symbols = symbolService.getSymbolNames();
            if (symbols == null || symbols.isEmpty()) {
                lastRunStatus = "未读到合约列表（ba-sync 可能尚未同步）";
                return;
            }
            Map<String, Analyzer> byName = new LinkedHashMap<>();
            for (Analyzer a : analyzers) byName.put(a.getName(), a);
            for (String targetName : DAILY_WORKFLOW_ORDER) {
                Analyzer analyzer = byName.get(targetName);
                if (analyzer == null) continue;
                try {
                    analysisScheduler.runAnalyzerSync(analyzer, symbols);
                } catch (Exception e) {
                    log.warn("workflow analyzer {} failed: {}", analyzer.getName(), e.getMessage());
                }
            }

            lastRunStatus = "执行中：运行启动扫描（4大捕捉器）…";
            Map<String, SetupScanService.ScanResult> setupRes = setupScanService.scanAll();
            if (notifyConfluence) {
                var bottomSurges = setupScanService.getLastSuddenSurgeCandidates();
                workflowConfluenceService.notifySetupConfluenceIfAny(setupRes, bottomSurges);
                workflowConfluenceService.notifySuddenSurgeIfAny(setupRes, bottomSurges);
            }

            lastRunStatus = "执行中：刷新 4h 连涨共振…";
            fourHourRiseAlertService.scan(fourHourRiseAlertService.configuredPeriods());

            lastRunAt = System.currentTimeMillis();
            long elapsed = (lastRunAt - t0) / 1000;
            lastRunStatus = String.format("已完成（耗时 %ds）", elapsed);
            log.info("workflow completed in {}s", elapsed);
        } catch (Exception e) {
            lastRunStatus = "执行异常: " + e.getMessage();
            log.error("workflow execution failed", e);
        }
    }

    private List<Map<String, Object>> collectConfluenceHits() {
        List<Map<String, Object>> hits = new ArrayList<>();
        collectFromSetup(SetupScanService.TYPE_VOLUME_SPIKE, "放量突破", hits);
        collectFromSetup(SetupScanService.TYPE_FLAG_BREAKOUT, "高位旗形", hits);
        collectFromSetup(SetupScanService.TYPE_PULLBACK_CONFIRM, "突破回踩", hits);

        FourHourRiseAlertService.ScanResult fhr =
                fourHourRiseAlertService.peekCached(fourHourRiseAlertService.configuredPeriods());
        if (fhr != null && fhr.matches() != null) {
            for (FourHourRiseAlertService.Match m : fhr.matches()) {
                if (m.confluenceTag() == null || m.confluenceTag().isEmpty()) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("symbol", m.symbol());
                row.put("triggerType", "4h连涨(" + m.periods() + "根)");
                row.put("confluenceTag", m.confluenceTag());
                row.put("price", m.price());
                row.put("changePercent", m.windowChangePercent());
                row.put("detail", String.format("相对BTC %+.2f%% · 量比 %.1fx · 连阳%d根",
                        m.excessOverBtcPercent() * 100, m.lastBarVolumeRatio(), m.streak()));
                hits.add(row);
            }
        }
        return hits;
    }

    private void collectFromSetup(String type, String label, List<Map<String, Object>> out) {
        SetupScanService.ScanResult r = setupScanService.peekCached(type);
        if (r == null || r.matches() == null) return;
        for (SetupScanService.SetupMatch m : r.matches()) {
            if (m.note() == null || !m.note().startsWith("[🔥")) continue;
            int endIdx = m.note().indexOf(']');
            String tag = endIdx > 1 ? m.note().substring(1, endIdx) : "🔥S级共振";
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("symbol", m.symbol());
            row.put("triggerType", label);
            row.put("confluenceTag", tag);
            row.put("price", m.price());
            row.put("changePercent", m.changePercent());
            row.put("detail", m.note());
            out.add(row);
        }
    }
}
