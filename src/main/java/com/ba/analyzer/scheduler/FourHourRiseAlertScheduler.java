package com.ba.analyzer.scheduler;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.service.FourHourRiseAlertService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每 4 小时（00:05 / 04:05 / 08:05 / 12:05 / 16:05 / 20:05）定时扫描 4h K 线连续上涨并触发邮件告警。
 *
 * <p>比 ba-sync 的 :01 4h 同步晚 4 分钟，确保最新已收盘的 4h K 线已入库。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FourHourRiseAlertScheduler {

    private final FourHourRiseAlertService fourHourRiseAlertService;
    private final AppProperties appProperties;

    @Scheduled(cron = "${binance.schedule.four-hour-alert:0 5 0/4 * * ?}")
    public void runFourHourAlert() {
        if (!appProperties.getFourHourAlert().isEnabled()) return;
        try {
            FourHourRiseAlertService.ScanResult r = fourHourRiseAlertService.runScheduledScanAndAlert();
            log.info("four-hour-rise scheduled scan done: periods={} matched={} mailStatus={}",
                    r.periods(), r.matchedCount(), r.mailStatus().statusText());
        } catch (Exception e) {
            log.error("four-hour-rise scheduled scan failed, keeping previous snapshot", e);
        }
    }
}
