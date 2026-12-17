package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.model.KlineData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IntradaySurgeServiceTest {

    private static final long HOUR_MS = 3_600_000L;
    private static final long MIN_MS = 60_000L;

    private JdbcDataStore dataStore;
    private SymbolService symbolService;
    private EmailNotificationService emailService;
    private AppProperties props;
    private AtomicLong clock;
    private WorkflowConfluenceService confluenceService;
    private IntradaySurgeService service;

    @BeforeEach
    void setUp() {
        dataStore = mock(JdbcDataStore.class);
        symbolService = mock(SymbolService.class);
        emailService = mock(EmailNotificationService.class);
        props = new AppProperties();
        props.getFourHourAlert().getMail().setEnabled(true);
        // 整点后 9 分钟
        long hourStart = 500_000L * HOUR_MS;
        clock = new AtomicLong(hourStart + 9 * MIN_MS);
        confluenceService = new WorkflowConfluenceService(emailService, props, clock::get);
        service = new IntradaySurgeService(dataStore, symbolService, props, confluenceService, clock::get);
        when(emailService.sendHtmlEmail(anyString(), anyString(), anyString(), anyList(), anyInt()))
                .thenReturn(new EmailNotificationService.SendOutcome(true, "已发送"));
    }

    private static KlineData bar(long openTime, double open, double high, double low, double close,
                                 double quoteVol, double takerBuyQuote) {
        KlineData k = new KlineData();
        k.setOpenTime(openTime);
        k.setCloseTime(openTime + HOUR_MS - 1);
        k.setOpen(String.valueOf(open));
        k.setHigh(String.valueOf(high));
        k.setLow(String.valueOf(low));
        k.setClose(String.valueOf(close));
        k.setQuoteAssetVolume(String.valueOf(quoteVol));
        k.setTakerBuyQuoteAssetVolume(String.valueOf(takerBuyQuote));
        return k;
    }

    private List<KlineData> quiet24hPlusLive(long hourStart, double baseVol, KlineData liveBar) {
        List<KlineData> list = new ArrayList<>();
        for (int i = 24; i >= 1; i--) {
            list.add(bar(hourStart - i * HOUR_MS, 1.0, 1.01, 0.99, 1.0, baseVol, baseVol * 0.5));
        }
        list.add(liveBar);
        return list;
    }

    @Test
    void detectsNonLatentIntradaySurgeAndLatentEarlyIgnitionWithDifferentThresholds() {
        long hourStart = 500_000L * HOUR_MS;
        when(symbolService.getSymbolNames()).thenReturn(List.of("SURGEUSDT", "LATENTUSDT", "WICKUSDT"));

        // 写入 72h 潜伏观察池
        confluenceService.recordDailyReport(AnalysisReport.builder()
                .analysisType(WorkflowConfluenceService.SOURCE_ACCUMULATION)
                .coins(List.of(AnalysisReport.CoinAnalysis.builder()
                        .symbol("LATENTUSDT").currentPrice(1.0).score(85).detail("底部吸筹").build()))
                .build());

        // 1) SURGEUSDT: 平时 1h 均量 20 万 U (24h=480万U), 刚走 9 分钟已成交 60 万 U (绝对 3.0x, 折算量速 20x), 涨 +8.5%, 买盘 62%
        KlineData surgeLive = bar(hourStart, 1.0, 1.09, 0.995, 1.085, 600_000, 372_000);
        // 2) LATENTUSDT: 潜伏池币, 9 分钟涨 +4.8%, 成交 35 万 U (平时 20 万 U -> 绝对 1.75x, 量速 11.7x), 买盘 60%
        KlineData latentLive = bar(hourStart, 1.0, 1.05, 0.995, 1.048, 350_000, 210_000);
        // 3) WICKUSDT: 冲高回落长上影 (closePos = 0.3 < 0.65) -> 应被过滤
        KlineData wickLive = bar(hourStart, 1.0, 1.25, 1.0, 1.075, 800_000, 500_000);

        when(dataStore.getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong())).thenReturn(Map.of(
                "SURGEUSDT", quiet24hPlusLive(hourStart, 200_000, surgeLive),
                "LATENTUSDT", quiet24hPlusLive(hourStart, 200_000, latentLive),
                "WICKUSDT", quiet24hPlusLive(hourStart, 200_000, wickLive)
        ));

        List<IntradaySurgeService.SurgeHit> hits = service.scan();
        assertThat(hits).hasSize(2);
        // 潜伏池重点币置顶
        assertThat(hits.get(0).symbol()).isEqualTo("LATENTUSDT");
        assertThat(hits.get(0).latent()).isTrue();
        assertThat(hits.get(0).latentTag()).contains("底部吸筹");
        assertThat(hits.get(1).symbol()).isEqualTo("SURGEUSDT");
        assertThat(hits.get(1).latent()).isFalse();

        // 触发盘中邮件告警，并验证与整点告警共享 12h 冷却不重复发信
        assertThat(confluenceService.notifyIntradayEarlyIgnitionIfAny(hits).success()).isTrue();
        verify(emailService, times(1)).sendHtmlEmail(
                anyString(), anyString(), eq("S级盘中抢跑"), eq(List.of("LATENTUSDT")), eq(1));
        verify(emailService, times(1)).sendHtmlEmail(
                anyString(), anyString(), eq("盘中平地首爆"), eq(List.of("SURGEUSDT")), eq(1));

        // 1 小时后整点 :12 扫描再次命中同一批币 -> 12h 冷却内不重复发邮件
        clock.addAndGet(HOUR_MS);
        SetupScanService.SetupMatch closedSurge = new SetupScanService.SetupMatch(
                "SURGEUSDT", 1.18, 0.18, 0, 20.0, 0, 1.10, 1.0, 1.35, 1.5,
                0, 0, 0, 0, 6_000_000, clock.get(), 1, "1h +18%");
        Map<String, SetupScanService.ScanResult> hourlyRes = Map.of(
                SetupScanService.TYPE_VOLUME_SPIKE,
                new SetupScanService.ScanResult(clock.get(), SetupScanService.TYPE_VOLUME_SPIKE, 500, 1, List.of(closedSurge)));
        assertThat(confluenceService.notifySuddenSurgeIfAny(hourlyRes).success()).isFalse();
    }

    @Test
    void skipsWhenElapsedMinutesBelowThresholdOrTakerBuyTooWeak() {
        long hourStart = 500_000L * HOUR_MS;
        when(symbolService.getSymbolNames()).thenReturn(List.of("EARLYUSDT"));
        // 1) 刚过 2 分钟 (< minElapsedMinutes=3) -> 跳过
        clock.set(hourStart + 2 * MIN_MS);
        KlineData earlyLive = bar(hourStart, 1.0, 1.10, 1.0, 1.09, 600_000, 400_000);
        when(dataStore.getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong())).thenReturn(Map.of(
                "EARLYUSDT", quiet24hPlusLive(hourStart, 200_000, earlyLive)));
        assertThat(service.scan()).isEmpty();

        // 2) 已过 9 分钟但主动买盘仅 40% (< 53%) -> 过滤
        clock.set(hourStart + 9 * MIN_MS);
        KlineData weakTaker = bar(hourStart, 1.0, 1.10, 1.0, 1.09, 600_000, 240_000);
        when(dataStore.getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong())).thenReturn(Map.of(
                "EARLYUSDT", quiet24hPlusLive(hourStart, 200_000, weakTaker)));
        assertThat(service.scan()).isEmpty();
    }
}
