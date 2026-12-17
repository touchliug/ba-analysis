package com.ba.analyzer.scheduler;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.service.IntradaySurgeService;
import com.ba.analyzer.service.WorkflowConfluenceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 盘中 3 分钟抢跑监控调度器。
 *
 * <p>紧跟 {@code ba-sync} 每 3 分钟（{@code 0 *&#47;3 * * * ?}）刷新的未收盘 1h K 线，
 * 错开 30 秒在 {@code 30 *&#47;3 * * * ?} 扫描，将平地放量与潜伏池点火的发现延迟从 20~69 分钟压至 3~5 分钟。
 */
@Slf4j
@Component
public class IntradaySurgeScheduler {

    private final IntradaySurgeService intradaySurgeService;
    private final AppProperties appProperties;
    private final WorkflowConfluenceService workflowConfluenceService;

    @Autowired
    public IntradaySurgeScheduler(IntradaySurgeService intradaySurgeService,
                                  AppProperties appProperties,
                                  ObjectProvider<WorkflowConfluenceService> workflowConfluenceProvider) {
        this(intradaySurgeService, appProperties,
                workflowConfluenceProvider == null ? null : workflowConfluenceProvider.getIfAvailable());
    }

    IntradaySurgeScheduler(IntradaySurgeService intradaySurgeService,
                           AppProperties appProperties,
                           WorkflowConfluenceService workflowConfluenceService) {
        this.intradaySurgeService = intradaySurgeService;
        this.appProperties = appProperties;
        this.workflowConfluenceService = workflowConfluenceService;
    }

    @Scheduled(cron = "${binance.schedule.intraday-surge:30 */3 * * * ?}")
    public void runIntradaySurgeScan() {
        if (appProperties.getIntradaySurge() == null || !appProperties.getIntradaySurge().isEnabled()) {
            return;
        }
        try {
            List<IntradaySurgeService.SurgeHit> hits = intradaySurgeService.scan();
            if (!hits.isEmpty() && workflowConfluenceService != null) {
                workflowConfluenceService.notifyIntradayEarlyIgnitionIfAny(hits);
            }
        } catch (Exception e) {
            log.error("intraday-surge scheduled scan failed", e);
        }
    }
}
