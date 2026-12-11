package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.AnalysisReport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkflowConfluenceServiceTest {

    private static final long HOUR = 3_600_000L;

    private EmailNotificationService emailService;
    private AppProperties props;
    private AtomicLong clock;
    private WorkflowConfluenceService service;

    @BeforeEach
    void setUp() {
        emailService = mock(EmailNotificationService.class);
        props = new AppProperties();
        props.getFourHourAlert().getMail().setEnabled(true);
        // 2026-12-10 08:15 Beijing = 2026-12-10 00:15 UTC
        clock = new AtomicLong(1_796_861_700_000L);
        service = new WorkflowConfluenceService(emailService, props, clock::get);
        when(emailService.sendHtmlEmail(anyString(), anyString(), anyString(), anyList(), anyInt()))
                .thenReturn(new EmailNotificationService.SendOutcome(true, "已发送"));
    }

    @Test
    void recordsDailyWatchlistAndFormatsConfluenceTagWithExpiration() {
        AnalysisReport accum = AnalysisReport.builder()
                .analysisType(WorkflowConfluenceService.SOURCE_ACCUMULATION)
                .coins(List.of(AnalysisReport.CoinAnalysis.builder()
                        .symbol("SKYAIUSDT").currentPrice(0.046).score(88).detail("盯盘点火>0.045").build()))
                .build();
        AnalysisReport oiDiv = AnalysisReport.builder()
                .analysisType(WorkflowConfluenceService.SOURCE_OI_LONG)
                .coins(List.of(
                        AnalysisReport.CoinAnalysis.builder().symbol("SKYAIUSDT").side("long").detail("偏多").build(),
                        AnalysisReport.CoinAnalysis.builder().symbol("SHORTUSDT").side("short").detail("偏空").build()))
                .build();

        service.recordDailyReport(accum);
        service.recordDailyReport(oiDiv);
        service.recordRetailShortSymbols(Set.of("SKYAIUSDT"));

        assertThat(service.formatLatentConfluenceTag("SKYAIUSDT"))
                .isEqualTo("🔥S级共振:底部吸筹+持仓背离+空头拥挤");
        // 偏空持仓背离不应进做多潜伏池
        assertThat(service.formatLatentConfluenceTag("SHORTUSDT")).isEmpty();

        // 73 小时后过期
        clock.addAndGet(73 * HOUR);
        assertThat(service.formatLatentConfluenceTag("SKYAIUSDT")).isEmpty();
    }

    @Test
    void notifiesSTierConfluenceImmediatelyAndDeduplicatesWithin12Hours() {
        SetupScanService.SetupMatch hit = new SetupScanService.SetupMatch(
                "ZETAUSDT", 0.076, 0.12, 0, 15.0, 0, 0.071, 0.068, 0.095, 2.3,
                0.15, 0, 0, -0.0001, 15_000_000, clock.get(), 1,
                "[🔥S级共振:底部吸筹+空头拥挤] 1h +12.0% · 量 15x");
        Map<String, SetupScanService.ScanResult> scanResults = Map.of(
                SetupScanService.TYPE_VOLUME_SPIKE,
                new SetupScanService.ScanResult(clock.get(), SetupScanService.TYPE_VOLUME_SPIKE, 500, 1, List.of(hit)));

        // 首次触发 -> 立即发信
        assertThat(service.notifySetupConfluenceIfAny(scanResults).success()).isTrue();
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(emailService, times(1)).sendHtmlEmail(
                subject.capture(), html.capture(), eq("S级共振告警"), eq(List.of("ZETAUSDT")), eq(1));
        assertThat(subject.getValue()).contains("🔥S级共振点火告警").contains("1 个");
        assertThat(html.getValue()).contains("ZETAUSDT").contains("放量突破").contains("底部吸筹+空头拥挤");

        // 6 小时后同一币再次触发 -> 12h 内防重跳过
        clock.addAndGet(6 * HOUR);
        assertThat(service.notifySetupConfluenceIfAny(scanResults).success()).isFalse();
        verify(emailService, times(1)).sendHtmlEmail(anyString(), anyString(), anyString(), anyList(), anyInt());

        // 13 小时后再次触发 -> 允许重新告警
        clock.addAndGet(7 * HOUR);
        assertThat(service.notifySetupConfluenceIfAny(scanResults).success()).isTrue();
        verify(emailService, times(2)).sendHtmlEmail(anyString(), anyString(), anyString(), anyList(), anyInt());
    }

    @Test
    void sendsDailyMorningDigestOncePerBeijingDay() {
        AnalysisReport accum = AnalysisReport.builder()
                .analysisType("底部吸筹")
                .coins(List.of(AnalysisReport.CoinAnalysis.builder()
                        .symbol("EVAAUSDT").currentPrice(1.55).score(95).detail("二波缩量坑").build()))
                .build();
        AnalysisReport firstYin = AnalysisReport.builder()
                .analysisType("首阴日")
                .coins(List.of(AnalysisReport.CoinAnalysis.builder()
                        .symbol("TOPPEDUSDT").currentPrice(2.10).score(80).detail("见顶分80").build()))
                .build();
        Map<String, AnalysisReport> reports = Map.of("底部吸筹", accum, "首阴日", firstYin);

        assertThat(service.sendDailyMorningDigest(reports).success()).isTrue();
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(emailService, times(1)).sendHtmlEmail(
                subject.capture(), html.capture(), eq("每日早报"), eq(List.of("EVAAUSDT", "TOPPEDUSDT")), eq(2));
        assertThat(subject.getValue()).contains("每日早报").contains("底部吸筹1").contains("首阴风控1");
        assertThat(html.getValue()).contains("EVAAUSDT").contains("TOPPEDUSDT");

        // 同日重跑不重复发早报
        assertThat(service.sendDailyMorningDigest(reports).success()).isFalse();
        verify(emailService, times(1)).sendHtmlEmail(anyString(), anyString(), anyString(), anyList(), anyInt());

        // 次日允许再次发送
        clock.addAndGet(24 * HOUR);
        assertThat(service.sendDailyMorningDigest(reports).success()).isTrue();
        verify(emailService, times(2)).sendHtmlEmail(anyString(), anyString(), anyString(), anyList(), anyInt());
    }
}
