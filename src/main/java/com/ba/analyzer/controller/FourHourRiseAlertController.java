package com.ba.analyzer.controller;

import com.ba.analyzer.service.EmailNotificationService;
import com.ba.analyzer.service.FourHourRiseAlertService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 4h K 线连涨监控与邮件告警接口（独立页面，不走分析器框架）。
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class FourHourRiseAlertController {

    private final FourHourRiseAlertService fourHourRiseAlertService;

    @GetMapping(value = "/api/market/four-hour-rise", produces = "application/json;charset=UTF-8")
    public ResponseEntity<?> fourHourRise(
            @RequestParam(required = false) Integer periods,
            @RequestParam(defaultValue = "false") boolean refresh) {
        int n = FourHourRiseAlertService.clampPeriods(
                periods != null ? periods : fourHourRiseAlertService.configuredPeriods());
        try {
            return ResponseEntity.ok(fourHourRiseAlertService.getLatest(n, refresh));
        } catch (FourHourRiseAlertService.ScanBusyException e) {
            return ResponseEntity.status(503)
                    .body(Map.of("error", "scan in progress", "periods", n));
        } catch (Exception e) {
            log.error("four-hour-rise scan failed: periods={}", n, e);
            return ResponseEntity.status(500)
                    .body(Map.of("error", "scan failed", "periods", n));
        }
    }

    @PostMapping(value = "/api/market/four-hour-rise/send-mail", produces = "application/json;charset=UTF-8")
    public ResponseEntity<Map<String, Object>> sendMail(
            @RequestParam(required = false) Integer periods) {
        int n = FourHourRiseAlertService.clampPeriods(
                periods != null ? periods : fourHourRiseAlertService.configuredPeriods());
        try {
            EmailNotificationService.SendOutcome outcome =
                    fourHourRiseAlertService.sendManualAlertEmail(n);
            if (outcome.success()) {
                return ResponseEntity.ok(Map.of(
                        "success", true,
                        "message", outcome.message(),
                        "mailStatus", fourHourRiseAlertService.currentMailStatus()));
            }
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "error", outcome.message(),
                    "mailStatus", fourHourRiseAlertService.currentMailStatus()));
        } catch (Exception e) {
            log.error("four-hour-rise manual mail send failed: periods={}", n, e);
            return ResponseEntity.status(500).body(Map.of(
                    "success", false,
                    "error", "发送异常: " + e.getMessage()));
        }
    }
}
