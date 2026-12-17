package com.ba.analyzer.scheduler;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.service.SetupScanService;
import com.ba.analyzer.service.WorkflowConfluenceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 每小时预热「启动扫描」四个缓存槽，并在出现 🔥S级共振（潜伏池 + 点火器）时触发即时邮件告警。
 *
 * <p>放在整点后 12 分钟：ba-sync 在 :05 把上一小时 1h K 线与 OI 入库，hourly-scan 在 :10 跑，
 * 这里紧接在 :12 跑完启动扫描并触发 🔥S级共振告警，避免等到 :40 错失最佳启动窗口。
 * 扫描失败不动上一次快照，页面继续读旧结果。
 */
@Slf4j
@Component
public class SetupScanScheduler {

    private final SetupScanService setupScanService;
    private final AppProperties appProperties;
    private final WorkflowConfluenceService workflowConfluenceService;

    @Autowired
    public SetupScanScheduler(SetupScanService setupScanService,
                              AppProperties appProperties,
                              ObjectProvider<WorkflowConfluenceService> workflowConfluenceProvider) {
        this(setupScanService, appProperties,
                workflowConfluenceProvider == null ? null : workflowConfluenceProvider.getIfAvailable());
    }

    public SetupScanScheduler(SetupScanService setupScanService, AppProperties appProperties) {
        this(setupScanService, appProperties, (WorkflowConfluenceService) null);
    }

    SetupScanScheduler(SetupScanService setupScanService, AppProperties appProperties,
                       WorkflowConfluenceService workflowConfluenceService) {
        this.setupScanService = setupScanService;
        this.appProperties = appProperties;
        this.workflowConfluenceService = workflowConfluenceService;
    }

    @Scheduled(cron = "${binance.schedule.setup-scan:0 12 * * * ?}")
    public void runSetupScan() {
        if (!appProperties.getSetupScan().isEnabled()) return;
        try {
            Map<String, SetupScanService.ScanResult> r = setupScanService.scanAll();
            log.info("setup-scan scheduled done: spike={} flag={} pullback={} retailShort={}",
                    count(r, SetupScanService.TYPE_VOLUME_SPIKE),
                    count(r, SetupScanService.TYPE_FLAG_BREAKOUT),
                    count(r, SetupScanService.TYPE_PULLBACK_CONFIRM),
                    count(r, SetupScanService.TYPE_RETAIL_SHORT));
            if (workflowConfluenceService != null) {
                var bottomSurges = setupScanService.getLastSuddenSurgeCandidates();
                workflowConfluenceService.notifySetupConfluenceIfAny(r, bottomSurges);
                workflowConfluenceService.notifySuddenSurgeIfAny(r, bottomSurges);
            }
        } catch (Exception e) {
            log.error("setup-scan scheduled scan failed, keeping previous snapshot", e);
        }
    }

    private static int count(Map<String, SetupScanService.ScanResult> r, String type) {
        SetupScanService.ScanResult s = r.get(type);
        return s == null ? 0 : s.matchedCount();
    }
}
