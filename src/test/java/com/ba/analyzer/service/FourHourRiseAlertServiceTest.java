package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.KlineData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FourHourRiseAlertServiceTest {

    private static final long FOUR_HOUR_MS = 4 * 3_600_000L;

    private DataFetchService dataFetch;
    private SymbolService symbols;
    private EmailNotificationService emailService;
    private AppProperties props;
    private AtomicLong clock;
    private FourHourRiseAlertService service;

    @BeforeEach
    void setUp() {
        dataFetch = mock(DataFetchService.class);
        symbols = mock(SymbolService.class);
        emailService = mock(EmailNotificationService.class);
        props = new AppProperties();
        props.getFourHourAlert().setEnabled(true);
        props.getFourHourAlert().setPeriods(2);
        props.getFourHourAlert().getMail().setEnabled(true);
        // 对齐到某个 4h 整点后 5 分钟: 例如第 100 个 4h 窗口 + 5 分钟
        clock = new AtomicLong(100 * FOUR_HOUR_MS + 5 * 60_000L);
        service = new FourHourRiseAlertService(
                dataFetch, symbols, emailService, props, 30_000L, clock::get);
        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT", "ETHUSDT"));
        when(emailService.isConfigured()).thenReturn(true);
    }

    private static KlineData bar(long openTime, double open, double close, double quoteVol) {
        KlineData k = new KlineData();
        k.setOpenTime(openTime);
        k.setCloseTime(openTime + FOUR_HOUR_MS - 1);
        k.setOpen(String.valueOf(open));
        k.setClose(String.valueOf(close));
        k.setQuoteAssetVolume(String.valueOf(quoteVol));
        return k;
    }

    @Test
    void matchesTwoConsecutiveRisingFourHourBarsAndComputesMetrics() {
        long t0 = 100 * FOUR_HOUR_MS; // 当前未收盘 4h 起点
        // BTC: 最近 3 根已收盘都收阳 (streak=3)，倒数第 4 根收阴
        List<KlineData> btc = List.of(
                bar(t0 - 6 * FOUR_HOUR_MS, 100, 95, 1_000_000),
                bar(t0 - 5 * FOUR_HOUR_MS, 95, 98, 1_000_000),
                bar(t0 - 4 * FOUR_HOUR_MS, 98, 90, 2_000_000),   // 阴线
                bar(t0 - 3 * FOUR_HOUR_MS, 90, 100, 3_000_000),  // +11.11% (第1根阳)
                bar(t0 - 2 * FOUR_HOUR_MS, 100, 110, 4_000_000), // +10.00% (倒数第2根)
                bar(t0 - 1 * FOUR_HOUR_MS, 110, 132, 5_000_000)  // +20.00% (最新已收盘)
        );
        // ETH: 仅连续 2 根收阳，但涨幅 +50% 更高，应排在 BTC 前面
        List<KlineData> eth = List.of(
                bar(t0 - 3 * FOUR_HOUR_MS, 10, 8, 500_000),
                bar(t0 - 2 * FOUR_HOUR_MS, 10, 12, 1_000_000),
                bar(t0 - 1 * FOUR_HOUR_MS, 12, 15, 2_000_000)
        );
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt()))
                .thenReturn(Map.of("BTCUSDT", btc, "ETHUSDT", eth));

        FourHourRiseAlertService.ScanResult r = service.scan(2);

        assertThat(r.matchedCount()).isEqualTo(2);
        assertThat(r.matches().get(0).symbol()).isEqualTo("ETHUSDT");
        assertThat(r.matches().get(0).windowChangePercent()).isCloseTo(0.50, within(1e-6));

        FourHourRiseAlertService.Match btcMatch = r.matches().get(1);
        assertThat(btcMatch.symbol()).isEqualTo("BTCUSDT");
        assertThat(btcMatch.price()).isCloseTo(132.0, within(1e-6));
        assertThat(btcMatch.windowChangePercent()).isCloseTo(0.32, within(1e-6)); // 132/100 - 1
        assertThat(btcMatch.prevBarChangePercent()).isCloseTo(0.10, within(1e-6));
        assertThat(btcMatch.lastBarChangePercent()).isCloseTo(0.20, within(1e-6));
        assertThat(btcMatch.streak()).isEqualTo(3);
        assertThat(btcMatch.streakChangePercent()).isCloseTo(132.0 / 90.0 - 1, within(1e-6));
        assertThat(btcMatch.lastBarQuoteVolume()).isCloseTo(5_000_000.0, within(1e-2));
        assertThat(btcMatch.quoteVolume24h()).isCloseTo(16_000_000.0, within(1e-2)); // 6根之和
    }

    @Test
    void ignoresUnclosedCurrentFourHourBar() {
        long t0 = 100 * FOUR_HOUR_MS;
        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT"));
        // 前 2 根已收盘收阳，当前正在走的第 3 根 (t0) 是大阴线且未收盘 (closeTime = t0 + 4h - 1 > clock)
        List<KlineData> btc = List.of(
                bar(t0 - 2 * FOUR_HOUR_MS, 100, 105, 1_000_000),
                bar(t0 - 1 * FOUR_HOUR_MS, 105, 110, 1_000_000),
                bar(t0, 110, 80, 9_000_000)
        );
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt()))
                .thenReturn(Map.of("BTCUSDT", btc));

        FourHourRiseAlertService.ScanResult r = service.scan(2);

        assertThat(r.matchedCount()).isEqualTo(1);
        assertThat(r.matches().get(0).price()).isCloseTo(110.0, within(1e-6));
    }

    @Test
    void rejectsFlatBarAndHandlesZeroOpenGracefully() {
        long t0 = 100 * FOUR_HOUR_MS;
        // BTC: 最新一根平盘 (close == open) -> 不命中
        List<KlineData> btc = List.of(
                bar(t0 - 2 * FOUR_HOUR_MS, 100, 105, 1_000_000),
                bar(t0 - 1 * FOUR_HOUR_MS, 105, 105, 1_000_000)
        );
        // ETH: open=0 的脏数据 -> 不产生 NaN/Infinity
        List<KlineData> eth = List.of(
                bar(t0 - 2 * FOUR_HOUR_MS, 0, 10, 1_000_000),
                bar(t0 - 1 * FOUR_HOUR_MS, 10, 12, 1_000_000)
        );
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt()))
                .thenReturn(Map.of("BTCUSDT", btc, "ETHUSDT", eth));

        FourHourRiseAlertService.ScanResult r = service.scan(2);

        assertThat(r.matchedCount()).isEqualTo(1);
        assertThat(r.matches().get(0).symbol()).isEqualTo("ETHUSDT");
        assertThat(Double.isFinite(r.matches().get(0).windowChangePercent())).isTrue();
    }

    @Test
    void skipsStaleSymbolWhenLatestClosedBarOlderThan8Hours() {
        long t0 = 100 * FOUR_HOUR_MS;
        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT"));
        // 最新一根在 t0 - 4*4h，closeTime 距 clock 超过 8h
        List<KlineData> stale = List.of(
                bar(t0 - 5 * FOUR_HOUR_MS, 100, 105, 1_000_000),
                bar(t0 - 4 * FOUR_HOUR_MS, 105, 110, 1_000_000)
        );
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt()))
                .thenReturn(Map.of("BTCUSDT", stale));

        FourHourRiseAlertService.ScanResult r = service.scan(2);

        assertThat(r.matchedCount()).isZero();
        assertThat(r.skippedStale()).isEqualTo(1);
    }

    @Test
    void invalidatesCacheWhenCrossingFourHourBoundary() {
        long boundary = 100 * FOUR_HOUR_MS;
        // 边界前 5 分钟 (03:55) 先扫一次
        clock.set(boundary - 5 * 60_000L);
        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT"));
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt())).thenReturn(Map.of(
                "BTCUSDT", List.of(
                        bar(boundary - 3 * FOUR_HOUR_MS, 100, 102, 1_000_000),
                        bar(boundary - 2 * FOUR_HOUR_MS, 102, 105, 1_000_000),
                        bar(boundary - 1 * FOUR_HOUR_MS, 105, 110, 1_000_000))
        ));

        service.getLatest(2, false);
        // 同一 4h 窗口内再读 -> 走缓存
        clock.set(boundary - 2 * 60_000L);
        service.getLatest(2, false);
        verify(dataFetch, times(1)).fetchKlines(anyList(), eq("4h"), anyInt());

        // 跨过 4h 整点边界到 boundary + 5 分钟 (04:05): 虽仅过去 7 分钟 (<1h)，但已跨新 4h 窗口，必须重扫
        clock.set(boundary + 5 * 60_000L);
        service.getLatest(2, false);
        verify(dataFetch, times(2)).fetchKlines(anyList(), eq("4h"), anyInt());
    }

    @Test
    void deduplicatesScheduledEmailByWindowEndAndAllowsRetryOnFailure() {
        long t0 = 100 * FOUR_HOUR_MS;
        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT"));
        List<KlineData> btc = new ArrayList<>(List.of(
                bar(t0 - 2 * FOUR_HOUR_MS, 100, 105, 1_000_000),
                bar(t0 - 1 * FOUR_HOUR_MS, 105, 110, 1_000_000)
        ));
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt()))
                .thenReturn(Map.of("BTCUSDT", btc));

        // 1) 首次发信失败 -> lastEmailedWindowEnd 不推进，下次仍可重试
        when(emailService.sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt()))
                .thenReturn(new EmailNotificationService.SendOutcome(false, "发送失败: timeout"));
        service.runScheduledScanAndAlert();
        verify(emailService, times(1)).sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt());

        // 2) 同窗口重试成功 -> lastEmailedWindowEnd 更新
        when(emailService.sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt()))
                .thenReturn(new EmailNotificationService.SendOutcome(true, "已发送"));
        service.runScheduledScanAndAlert();
        verify(emailService, times(2)).sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt());

        // 3) 同窗口第 3 次运行 -> 防重跳过，不再发信
        service.runScheduledScanAndAlert();
        verify(emailService, times(2)).sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt());

        // 4) 下一个 4h 窗口 (t0 收盘，时钟到 t0 + 4h + 5m) -> 再次发信
        btc.add(bar(t0, 110, 120, 2_000_000));
        clock.set(t0 + FOUR_HOUR_MS + 5 * 60_000L);
        service.runScheduledScanAndAlert();
        verify(emailService, times(3)).sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt());
    }

    @Test
    void manualSendEmailValidatesConfigurationAndFormatsHtml() {
        long t0 = 100 * FOUR_HOUR_MS;
        when(symbols.getSymbolNames()).thenReturn(List.of("EVAAUSDT"));
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt())).thenReturn(Map.of(
                "EVAAUSDT", List.of(
                        bar(t0 - 2 * FOUR_HOUR_MS, 10.0, 12.0, 15_000_000),
                        bar(t0 - 1 * FOUR_HOUR_MS, 12.0, 15.0, 25_000_000))
        ));
        when(emailService.sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt()))
                .thenReturn(new EmailNotificationService.SendOutcome(true, "已发送至 1 个收件人"));

        EmailNotificationService.SendOutcome outcome = service.sendManualAlertEmail(2);

        assertThat(outcome.success()).isTrue();
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendFourHourRiseEmail(subject.capture(), html.capture(), eq(List.of("EVAAUSDT")), eq(1));
        assertThat(subject.getValue()).contains("4h K线连涨告警").contains("1 个合约");
        assertThat(html.getValue()).contains("EVAAUSDT").contains("+50.00%").contains("+20.00%").contains("+25.00%");
    }

    @Test
    void reportsConfiguredAndAllowedPeriodRange() {
        props.getFourHourAlert().setPeriods(3);
        long t0 = 100 * FOUR_HOUR_MS;
        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT"));
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt())).thenReturn(Map.of(
                "BTCUSDT", List.of(
                        bar(t0 - 2 * FOUR_HOUR_MS, 100, 105, 1_000_000),
                        bar(t0 - 1 * FOUR_HOUR_MS, 105, 110, 1_000_000))));

        FourHourRiseAlertService.ScanResult r = service.scan(2);

        assertThat(r.periods()).isEqualTo(2);
        assertThat(r.configuredPeriods()).isEqualTo(3);
        assertThat(r.minPeriods()).isEqualTo(2);
        assertThat(r.maxPeriods()).isEqualTo(10);
        assertThat(FourHourRiseAlertService.clampPeriods(12)).isEqualTo(10);
    }

    @Test
    void concurrentScheduledScanAndManualRefreshSerializeAndSendSingleEmail() throws Exception {
        long t0 = 100 * FOUR_HOUR_MS;
        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT"));
        java.util.concurrent.CountDownLatch inScan = new java.util.concurrent.CountDownLatch(1);
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt())).thenAnswer(inv -> {
            inScan.countDown();
            Thread.sleep(200);
            return Map.of("BTCUSDT", List.of(
                    bar(t0 - 2 * FOUR_HOUR_MS, 100, 105, 1_000_000),
                    bar(t0 - 1 * FOUR_HOUR_MS, 105, 110, 1_000_000)));
        });
        when(emailService.sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt()))
                .thenReturn(new EmailNotificationService.SendOutcome(true, "已发送"));

        Thread scheduled1 = new Thread(() -> service.runScheduledScanAndAlert());
        scheduled1.start();
        inScan.await();

        // 并发的手动强制刷新应等待定时扫描的锁并复用结果，同时第二个并发定时触发不会重复发信
        Thread manualRefresh = new Thread(() -> service.getLatest(2, true));
        Thread scheduled2 = new Thread(() -> service.runScheduledScanAndAlert());
        manualRefresh.start();
        scheduled2.start();

        scheduled1.join();
        manualRefresh.join();
        scheduled2.join();

        verify(emailService, times(1)).sendFourHourRiseEmail(anyString(), anyString(), anyList(), anyInt());
    }

    @Test
    void filtersNoiseByLiquidityAndMinWindowChange() {
        long t0 = 100 * FOUR_HOUR_MS;
        when(symbols.getSymbolNames()).thenReturn(List.of("MICROUSDT"));
        // 连收 2 根微阳 (+0.3%) 且 24h 成交额仅 50 万 U
        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt())).thenReturn(Map.of(
                "MICROUSDT", List.of(
                        bar(t0 - 2 * FOUR_HOUR_MS, 100.0, 100.1, 250_000),
                        bar(t0 - 1 * FOUR_HOUR_MS, 100.1, 100.3, 250_000))));

        props.getFourHourAlert().setMinQuoteVolume24h(2_000_000);
        props.getFourHourAlert().setMinWindowChangePercent(2.0);

        assertThat(service.scan(2).matchedCount()).isZero();
    }

    @Test
    void filtersByBtcExcessVolumeRatioClosePosAndTagsConfluence() {
        long t0 = 100 * FOUR_HOUR_MS;
        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT", "WEAKUSDT", "LEADUSDT"));
        // BTC 两根 4h 共涨 +4%
        List<KlineData> btc = List.of(
                bar(t0 - 3 * FOUR_HOUR_MS, 100, 100, 10_000_000),
                bar(t0 - 2 * FOUR_HOUR_MS, 100, 102, 10_000_000),
                bar(t0 - 1 * FOUR_HOUR_MS, 102, 104, 10_000_000));
        // WEAKUSDT 只涨 +4.5% (超额仅 +0.5% < 1.0%) -> 被超额过滤
        List<KlineData> weak = List.of(
                bar(t0 - 3 * FOUR_HOUR_MS, 10, 10, 2_000_000),
                bar(t0 - 2 * FOUR_HOUR_MS, 10, 10.2, 2_000_000),
                bar(t0 - 1 * FOUR_HOUR_MS, 10.2, 10.45, 4_000_000));
        // LEADUSDT 涨 +12% (超额 +8%), 最新 4h 放量 2x, 收盘位置好, 且命中启动扫描共振
        KlineData leadLast = bar(t0 - 1 * FOUR_HOUR_MS, 10.5, 11.2, 4_000_000);
        leadLast.setHigh("11.3");
        leadLast.setLow("10.4");
        List<KlineData> lead = List.of(
                bar(t0 - 3 * FOUR_HOUR_MS, 10, 10, 2_000_000),
                bar(t0 - 2 * FOUR_HOUR_MS, 10, 10.5, 2_000_000),
                leadLast);

        when(dataFetch.fetchKlines(anyList(), eq("4h"), anyInt()))
                .thenReturn(Map.of("BTCUSDT", btc, "WEAKUSDT", weak, "LEADUSDT", lead));

        SetupScanService mockSetup = mock(SetupScanService.class);
        when(mockSetup.getCachedMatchedSymbols(SetupScanService.TYPE_VOLUME_SPIKE))
                .thenReturn(java.util.Set.of("LEADUSDT"));
        when(mockSetup.getCachedMatchedSymbols(SetupScanService.TYPE_FLAG_BREAKOUT)).thenReturn(java.util.Set.of());
        when(mockSetup.getCachedMatchedSymbols(SetupScanService.TYPE_PULLBACK_CONFIRM)).thenReturn(java.util.Set.of());
        when(mockSetup.getCachedMatchedSymbols(SetupScanService.TYPE_RETAIL_SHORT)).thenReturn(java.util.Set.of());

        props.getFourHourAlert().setMinLastBarVolumeRatio(1.3);
        props.getFourHourAlert().setMinLastBarClosePosition(0.5);
        props.getFourHourAlert().setMinExcessOverBtcPercent(1.0);
        FourHourRiseAlertService enhanced = new FourHourRiseAlertService(
                dataFetch, symbols, emailService, props, mockSetup, 30_000L, clock::get);

        FourHourRiseAlertService.ScanResult r = enhanced.scan(2);
        assertThat(r.matchedCount()).isEqualTo(1);
        FourHourRiseAlertService.Match m = r.matches().get(0);
        assertThat(m.symbol()).isEqualTo("LEADUSDT");
        assertThat(m.excessOverBtcPercent()).isCloseTo(0.08, within(1e-6));
        assertThat(m.lastBarVolumeRatio()).isCloseTo(2.0, within(1e-6));
        assertThat(m.confluenceTag()).contains("放量突破");
        assertThat(FourHourRiseAlertService.buildEmailHtml(r)).contains("🔥共振:放量突破").contains("相对BTC超额");
    }
}
