package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.KlineData;
import com.ba.analyzer.model.LongShortRatioData;
import com.ba.analyzer.model.OpenInterestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 启动扫描四个捕捉器。
 *
 * <p>重点锁住：只用已收盘 K 线、流动性门槛、形态边界（旗形振幅 / 回踩深度 / 不破启动前收盘）、
 * 以及「一次加载服务四个 type」的缓存语义。
 */
class SetupScanServiceTest {

    private static final long H = 3_600_000L;
    private static final long D = 86_400_000L;

    private DataFetchService dataFetch;
    private SymbolService symbols;
    private AppProperties props;
    private SetupScanService service;
    private long now;

    @BeforeEach
    void setUp() {
        dataFetch = mock(DataFetchService.class);
        symbols = mock(SymbolService.class);
        props = new AppProperties();
        service = new SetupScanService(dataFetch, symbols, props, 5_000L, System::currentTimeMillis);
        when(symbols.getSymbolNames()).thenReturn(List.of("AAAUSDT"));
        when(dataFetch.getLastFundingRates()).thenReturn(Map.of("AAAUSDT", 0.0002));
        now = (System.currentTimeMillis() / H) * H;   // 当前整点，最后一根已收盘 = now - H
    }

    // ======================== 构造工具 ========================

    private static KlineData bar(long openTime, double open, double high, double low,
                                 double close, double quoteVol) {
        KlineData k = new KlineData();
        k.setOpenTime(openTime);
        k.setCloseTime(openTime + H - 1);
        k.setOpen(String.valueOf(open));
        k.setHigh(String.valueOf(high));
        k.setLow(String.valueOf(low));
        k.setClose(String.valueOf(close));
        k.setQuoteAssetVolume(String.valueOf(quoteVol));
        return k;
    }

    /** n 根平价 1h 线，最后一根 openTime = lastOpen。 */
    private static List<KlineData> flatBars(long lastOpen, int n, double price, double vol) {
        List<KlineData> list = new ArrayList<>();
        for (int i = n - 1; i >= 0; i--) {
            list.add(bar(lastOpen - i * H, price, price, price, price, vol));
        }
        return list;
    }

    private static KlineData daily(long openTime, double high, double low, double close) {
        KlineData k = new KlineData();
        k.setOpenTime(openTime);
        k.setCloseTime(openTime + D - 1);
        k.setOpen(String.valueOf(close));
        k.setHigh(String.valueOf(high));
        k.setLow(String.valueOf(low));
        k.setClose(String.valueOf(close));
        k.setQuoteAssetVolume("1000000");
        return k;
    }

    private List<KlineData> flatDaily(int n, double high, double low, double close) {
        List<KlineData> list = new ArrayList<>();
        for (int i = n - 1; i >= 0; i--) {
            list.add(daily(now - 2 * D - i * D, high, low, close));
        }
        return list;
    }

    private static OpenInterestData oi(long ts, double coin) {
        OpenInterestData o = new OpenInterestData();
        o.setTimestamp(ts);
        o.setSumOpenInterest(String.valueOf(coin));
        o.setSumOpenInterestValue(String.valueOf(coin * 2));
        return o;
    }

    private static LongShortRatioData lsr(String type, long ts, double ratio) {
        LongShortRatioData r = new LongShortRatioData();
        r.setSymbol("AAAUSDT");
        r.setRatioType(type);
        r.setPeriod("1h");
        r.setTimestamp(ts);
        r.setLongShortRatio(String.valueOf(ratio));
        return r;
    }

    private void stub(List<KlineData> h1, List<KlineData> d1) {
        when(dataFetch.fetchKlines(anyList(), eq("1h"), anyInt())).thenReturn(Map.of("AAAUSDT", h1));
        when(dataFetch.fetchKlines(anyList(), eq("1d"), anyInt())).thenReturn(Map.of("AAAUSDT", d1));
    }

    // ======================== 1. 放量突破 ========================

    @Test
    void volumeSpikeMatchesIgnitionBar() {
        List<KlineData> h1 = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        h1.add(bar(now - H, 1.0, 2.0, 0.9, 1.9, 50_000_000));
        stub(h1, flatDaily(20, 1.5, 1.0, 1.2));

        SetupScanService.ScanResult r = service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE);

        assertThat(r.matchedCount()).isEqualTo(1);
        SetupScanService.SetupMatch m = r.matches().get(0);
        assertThat(m.symbol()).isEqualTo("AAAUSDT");
        assertThat(m.changePercent()).isCloseTo(0.9, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.volumeRatio()).isCloseTo(50.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(m.breakoutPrice()).isCloseTo(1.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.riskReward()).isGreaterThan(0);
    }

    @Test
    void volumeSpikeRejectsLowVolume() {
        List<KlineData> h1 = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        h1.add(bar(now - H, 1.0, 2.0, 0.9, 1.9, 5_000_000));   // 只有 5 倍
        stub(h1, flatDaily(20, 1.5, 1.0, 1.2));

        assertThat(service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE).matchedCount()).isZero();
    }

    @Test
    void volumeSpikeRejectsWithoutBreakout() {
        List<KlineData> h1 = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        h1.add(bar(now - H, 1.0, 1.45, 0.9, 1.4, 50_000_000));   // 收 1.4 < 20 日高 1.5
        stub(h1, flatDaily(20, 1.5, 1.0, 1.2));

        assertThat(service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE).matchedCount()).isZero();
    }

    // ======================== 2. 高位旗形 ========================

    @Test
    void flagBreakoutMatches() {
        List<KlineData> h1 = new ArrayList<>();
        for (int i = 19; i >= 11; i--) h1.add(bar(now - H - i * H, 3.0, 3.0, 3.0, 3.0, 1_000_000));
        for (int i = 10; i >= 1; i--) h1.add(bar(now - H - i * H, 3.05, 3.2, 3.0, 3.05, 1_000_000));
        h1.add(bar(now - H, 3.1, 3.35, 3.05, 3.3, 2_000_000));

        List<KlineData> d1 = flatDaily(32, 2.1, 1.9, 2.0);
        d1.set(1, daily(now - 2 * D - 30 * D, 0.6, 0.4, 0.5));   // 30 日前的基准收盘
        stub(h1, d1);

        SetupScanService.ScanResult r = service.scanAll().get(SetupScanService.TYPE_FLAG_BREAKOUT);

        assertThat(r.matchedCount()).isEqualTo(1);
        SetupScanService.SetupMatch m = r.matches().get(0);
        assertThat(m.breakoutPrice()).isCloseTo(3.2, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.stopPrice()).isCloseTo(3.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.priorGainPercent()).isGreaterThan(1.0);
        assertThat(m.riskReward()).isGreaterThan(1.0);
    }

    @Test
    void flagBreakoutRejectsWideRange() {
        List<KlineData> h1 = new ArrayList<>();
        for (int i = 19; i >= 11; i--) h1.add(bar(now - H - i * H, 3.0, 3.0, 3.0, 3.0, 1_000_000));
        // 旗形振幅 20%（3.0 ~ 3.6），超过 8% 上限
        for (int i = 10; i >= 1; i--) h1.add(bar(now - H - i * H, 3.05, 3.6, 3.0, 3.05, 1_000_000));
        h1.add(bar(now - H, 3.1, 3.7, 3.05, 3.65, 2_000_000));

        List<KlineData> d1 = flatDaily(32, 2.1, 1.9, 2.0);
        d1.set(1, daily(now - 2 * D - 30 * D, 0.6, 0.4, 0.5));
        stub(h1, d1);

        assertThat(service.scanAll().get(SetupScanService.TYPE_FLAG_BREAKOUT).matchedCount()).isZero();
    }

    // ======================== 3. 突破回踩 ========================

    /** 44 根横盘 → 脉冲 +90% / 40 倍量 → 回踩 63.8% 缩量 → 放量收阳确认。 */
    private List<KlineData> pullbackShape() {
        long spikeT = now - 6 * H;
        List<KlineData> h1 = flatBars(now - 7 * H, 44, 1.0, 1_000_000);
        h1.add(bar(spikeT, 1.0, 2.0, 0.95, 1.9, 40_000_000));
        h1.add(bar(spikeT + H, 1.9, 1.95, 1.7, 1.75, 20_000_000));
        h1.add(bar(spikeT + 2 * H, 1.75, 1.8, 1.5, 1.55, 10_000_000));
        h1.add(bar(spikeT + 3 * H, 1.55, 1.6, 1.4, 1.45, 8_000_000));
        h1.add(bar(spikeT + 4 * H, 1.45, 1.5, 1.35, 1.4, 7_000_000));
        h1.add(bar(now - H, 1.4, 1.55, 1.33, 1.52, 12_000_000));   // 确认根
        return h1;
    }

    @Test
    void pullbackConfirmMatchesAfterDeepRetrace() {
        stub(pullbackShape(), flatDaily(20, 2.0, 1.0, 1.2));

        SetupScanService.ScanResult r = service.scanAll().get(SetupScanService.TYPE_PULLBACK_CONFIRM);

        assertThat(r.matchedCount()).isEqualTo(1);
        SetupScanService.SetupMatch m = r.matches().get(0);
        assertThat(m.stopPrice()).isCloseTo(1.33, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.targetPrice()).isCloseTo(2.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.rangePercent()).isBetween(0.382, 0.786);
        assertThat(m.riskReward()).isGreaterThan(2.0);
    }

    @Test
    void pullbackRejectsWhenItBreaksPreSpikeClose() {
        List<KlineData> h1 = pullbackShape();
        int i = h1.size() - 2;                                     // 回踩深处插一根跌破启动前收盘
        h1.set(i, bar(h1.get(i).getOpenTime(), 1.55, 1.6, 0.8, 0.9, 7_000_000));
        stub(h1, flatDaily(20, 2.0, 1.0, 1.2));

        assertThat(service.scanAll().get(SetupScanService.TYPE_PULLBACK_CONFIRM).matchedCount()).isZero();
    }

    @Test
    void pullbackRejectsWhenRetraceTooShallow() {
        long spikeT = now - 6 * H;
        List<KlineData> h1 = flatBars(now - 7 * H, 44, 1.0, 1_000_000);
        h1.add(bar(spikeT, 1.0, 2.0, 0.95, 1.9, 40_000_000));
        for (int k = 1; k <= 4; k++) h1.add(bar(spikeT + k * H, 1.9, 1.9, 1.85, 1.88, 5_000_000));
        h1.add(bar(now - H, 1.88, 1.95, 1.85, 1.93, 6_000_000));   // 只回踩 5%
        stub(h1, flatDaily(20, 2.0, 1.0, 1.2));

        assertThat(service.scanAll().get(SetupScanService.TYPE_PULLBACK_CONFIRM).matchedCount()).isZero();
    }

    // ======================== 4. 散户空头拥挤 ========================

    private void stubRetail(List<LongShortRatioData> retail, List<LongShortRatioData> top,
                            List<OpenInterestData> oiList) {
        stub(flatBars(now - H, 25, 2.0, 1_000_000), flatDaily(20, 2.2, 1.8, 2.0));
        when(dataFetch.getLongShortRatioBatch(anyList(), eq("GLOBAL_ACCOUNT"), anyString(), anyInt()))
                .thenReturn(Map.of("AAAUSDT", retail));
        when(dataFetch.getLongShortRatioBatch(anyList(), eq("TOP_POSITION"), anyString(), anyInt()))
                .thenReturn(Map.of("AAAUSDT", top));
        when(dataFetch.fetchOpenInterestHistoryBatch(anyList(), eq("1h"), anyInt()))
                .thenReturn(Map.of("AAAUSDT", oiList));
    }

    private List<LongShortRatioData> topRising() {
        List<LongShortRatioData> top = new ArrayList<>();
        for (int i = 9; i >= 0; i--) {
            top.add(lsr("TOP_POSITION", now - H - i * H, i > 5 ? 1.40 : 1.50));
        }
        return top;
    }

    private List<OpenInterestData> flatOi() {
        List<OpenInterestData> oiList = new ArrayList<>();
        for (int i = 29; i >= 0; i--) oiList.add(oi(now - H - i * H, 1_000));
        return oiList;
    }

    @Test
    void retailShortMatchesCrowdedShortsWithRisingTopPosition() {
        List<LongShortRatioData> retail = List.of(
                lsr("GLOBAL_ACCOUNT", now - 4 * H, 0.50),
                lsr("GLOBAL_ACCOUNT", now - 3 * H, 0.47),
                lsr("GLOBAL_ACCOUNT", now - 2 * H, 0.45),
                lsr("GLOBAL_ACCOUNT", now - H, 0.44));
        stubRetail(retail, topRising(), flatOi());

        SetupScanService.ScanResult r = service.scanAll().get(SetupScanService.TYPE_RETAIL_SHORT);

        assertThat(r.matchedCount()).isEqualTo(1);
        SetupScanService.SetupMatch m = r.matches().get(0);
        assertThat(m.retailRatio()).isCloseTo(0.44, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.topPositionRatio()).isCloseTo(1.50, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.fundingRate()).isCloseTo(0.0002, org.assertj.core.data.Offset.offset(1e-12));
    }

    @Test
    void retailShortRejectsWhenRetailNotCrowded() {
        List<LongShortRatioData> retail = List.of(lsr("GLOBAL_ACCOUNT", now - H, 0.90));
        stubRetail(retail, topRising(), flatOi());

        assertThat(service.scanAll().get(SetupScanService.TYPE_RETAIL_SHORT).matchedCount()).isZero();
    }

    @Test
    void retailShortRejectsWhenTopPositionFalling() {
        List<LongShortRatioData> retail = List.of(lsr("GLOBAL_ACCOUNT", now - H, 0.40));
        List<LongShortRatioData> top = new ArrayList<>();
        for (int i = 9; i >= 0; i--) {
            top.add(lsr("TOP_POSITION", now - H - i * H, i > 5 ? 1.60 : 1.35));
        }
        stubRetail(retail, top, flatOi());

        assertThat(service.scanAll().get(SetupScanService.TYPE_RETAIL_SHORT).matchedCount()).isZero();
    }

    // ======================== 公共门槛 ========================

    @Test
    void skipsIlliquidSymbols() {
        List<KlineData> h1 = flatBars(now - 2 * H, 24, 1.0, 10_000);       // 24h 只有 24 万
        h1.add(bar(now - H, 1.0, 2.0, 0.9, 1.9, 500_000));
        stub(h1, flatDaily(20, 1.5, 1.0, 1.2));

        Map<String, SetupScanService.ScanResult> r = service.scanAll();
        for (SetupScanService.ScanResult s : r.values()) {
            assertThat(s.matchedCount()).isZero();
        }
    }

    @Test
    void skipsStaleSymbols() {
        List<KlineData> h1 = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            h1.add(bar(now - 6 * H - i * H, 1.0, 1.0, 1.0, 1.0, 5_000_000));   // 六小时前就断了
        }
        stub(h1, flatDaily(20, 1.5, 1.0, 1.2));

        assertThat(service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE).matchedCount()).isZero();
    }

    @Test
    void ignoresUnclosedBar() {
        List<KlineData> h1 = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        KlineData open = bar(now, 1.0, 2.0, 0.9, 1.9, 50_000_000);
        open.setCloseTime(now + H - 1);                                   // 未收盘
        h1.add(open);
        stub(h1, flatDaily(20, 1.5, 1.0, 1.2));

        assertThat(service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE).matchedCount()).isZero();
    }

    @Test
    void scanAllReturnsAllFourSlots() {
        stub(flatBars(now - H, 25, 1.0, 5_000_000), flatDaily(20, 1.5, 1.0, 1.2));

        Map<String, SetupScanService.ScanResult> r = service.scanAll();

        assertThat(r).containsKeys(SetupScanService.TYPE_VOLUME_SPIKE,
                SetupScanService.TYPE_FLAG_BREAKOUT,
                SetupScanService.TYPE_PULLBACK_CONFIRM,
                SetupScanService.TYPE_RETAIL_SHORT);
        assertThat(r.get(SetupScanService.TYPE_VOLUME_SPIKE).totalSymbols()).isEqualTo(1);
    }

    // ======================== 缓存 / type ========================

    @Test
    void returnsCacheWhenNotRefreshing() {
        stub(flatBars(now - H, 25, 1.0, 5_000_000), flatDaily(20, 1.5, 1.0, 1.2));

        service.getLatest(SetupScanService.TYPE_VOLUME_SPIKE, false);
        service.getLatest(SetupScanService.TYPE_VOLUME_SPIKE, false);

        verify(dataFetch, times(1)).fetchKlines(anyList(), eq("1h"), anyInt());
    }

    @Test
    void refreshForcesRescan() {
        stub(flatBars(now - H, 25, 1.0, 5_000_000), flatDaily(20, 1.5, 1.0, 1.2));

        service.getLatest(SetupScanService.TYPE_VOLUME_SPIKE, true);
        service.getLatest(SetupScanService.TYPE_VOLUME_SPIKE, true);

        verify(dataFetch, times(2)).fetchKlines(anyList(), eq("1h"), anyInt());
    }

    @Test
    void allTypesShareOneLoad() {
        stub(flatBars(now - H, 25, 1.0, 5_000_000), flatDaily(20, 1.5, 1.0, 1.2));

        service.getLatest(SetupScanService.TYPE_VOLUME_SPIKE, true);
        service.getLatest(SetupScanService.TYPE_FLAG_BREAKOUT, false);
        service.getLatest(SetupScanService.TYPE_RETAIL_SHORT, false);

        verify(dataFetch, times(1)).fetchKlines(anyList(), eq("1h"), anyInt());
    }

    @Test
    void normalizesAndRejectsUnknownType() {
        assertThat(SetupScanService.normalizeType(null)).isEqualTo(SetupScanService.TYPE_VOLUME_SPIKE);
        assertThat(SetupScanService.normalizeType(" FLAG-BREAKOUT "))
                .isEqualTo(SetupScanService.TYPE_FLAG_BREAKOUT);
        assertThatThrownBy(() -> SetupScanService.normalizeType("nope"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void springCanInstantiateTheService() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withBean(DataFetchService.class, () -> mock(DataFetchService.class))
                .withBean(SymbolService.class, () -> mock(SymbolService.class))
                .withBean(AppProperties.class, AppProperties::new)
                .withBean(SetupScanService.class)
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void volumeSpikeRejectsLongUpperWickAndKeepsPositiveRiskRewardOnTightBox() {
        // 1) 冲高 +80% 但被砸回仅涨 +10%（收盘落在振幅 16% 处 < 0.55），属于诱多长上影，应拒绝
        List<KlineData> wickBars = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        wickBars.add(bar(now - H, 1.0, 1.80, 0.95, 1.09, 20_000_000));
        stub(wickBars, flatDaily(20, 1.05, 0.95, 1.0));
        assertThat(service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE).matchedCount()).isZero();

        // 2) 极窄 20 日箱体 (0.95~1.05, 箱高仅 0.10)，点火 1h 直接拉至 1.28 (> 1.05+0.10=1.15)：盈亏比仍必须 > 0
        List<KlineData> strongBars = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        strongBars.add(bar(now - H, 1.0, 1.30, 0.99, 1.28, 20_000_000));
        stub(strongBars, flatDaily(20, 1.05, 0.95, 1.0));
        SetupScanService.ScanResult ok = service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE);
        assertThat(ok.matchedCount()).isEqualTo(1);
        assertThat(ok.matches().get(0).riskReward()).isGreaterThan(0);
        assertThat(ok.matches().get(0).note()).contains("追高谨慎");
    }

    @Test
    void flagBreakoutRejectsMidCrashConsolidationFarBelow30dPeak() {
        // 30 日前 0.5 -> 中途曾拉到 6.0 -> 腰斩跌回 3.0~3.15 横盘（距峰值 6.0 已回撤 50% > 20%），不应判为高位旗形
        List<KlineData> h1 = new ArrayList<>();
        for (int i = 19; i >= 11; i--) h1.add(bar(now - H - i * H, 3.0, 3.0, 3.0, 3.0, 1_000_000));
        for (int i = 10; i >= 1; i--) h1.add(bar(now - H - i * H, 3.05, 3.15, 3.0, 3.05, 1_000_000));
        h1.add(bar(now - H, 3.1, 3.30, 3.05, 3.25, 2_000_000));

        List<KlineData> d1 = flatDaily(32, 3.1, 2.9, 3.0);
        d1.set(1, daily(now - 2 * D - 30 * D, 0.6, 0.4, 0.5));
        d1.set(15, daily(now - 2 * D - 16 * D, 6.0, 4.5, 5.2)); // 16 天前见顶 6.0
        stub(h1, d1);

        assertThat(service.scanAll().get(SetupScanService.TYPE_FLAG_BREAKOUT).matchedCount()).isZero();
    }

    @Test
    void pullbackConfirmUsesMultiBarWaveHighInsteadOfFirstSpikeBarOnly() {
        // 第 1 根脉冲涨到 2.0，第 2 根继续拉升见顶 3.0，随后暴跌到 1.30（相对真波段 0.95->3.0 已深跌 82.9% > 78.6%）
        long spikeT = now - 6 * H;
        List<KlineData> h1 = flatBars(now - 7 * H, 44, 1.0, 1_000_000);
        h1.add(bar(spikeT, 1.0, 2.0, 0.95, 1.9, 40_000_000));
        h1.add(bar(spikeT + H, 1.9, 3.0, 1.85, 2.8, 15_000_000)); // 延续冲高至 3.0
        h1.add(bar(spikeT + 2 * H, 2.8, 2.8, 1.8, 1.9, 8_000_000));
        h1.add(bar(spikeT + 3 * H, 1.9, 1.9, 1.4, 1.45, 7_000_000));
        h1.add(bar(spikeT + 4 * H, 1.45, 1.5, 1.30, 1.35, 6_000_000));
        h1.add(bar(now - H, 1.35, 1.55, 1.32, 1.52, 10_000_000));
        stub(h1, flatDaily(20, 3.0, 1.0, 1.5));

        assertThat(service.scanAll().get(SetupScanService.TYPE_PULLBACK_CONFIRM).matchedCount()).isZero();
    }

    @Test
    void retailShortRejectsWaterfallDowntrend() {
        // 24h 内从 2.0 单边阴跌至 1.75 (-12.5% < -8%)，即使散户做空且大户比被动抬升也不应入选观察名单
        List<KlineData> falling = new ArrayList<>();
        for (int i = 24; i >= 0; i--) {
            double p = 1.75 + (2.0 - 1.75) * (i / 24.0);
            falling.add(bar(now - H - i * H, p, p * 1.01, p * 0.99, p, 1_000_000));
        }
        stub(falling, flatDaily(20, 2.2, 1.7, 1.8));
        when(dataFetch.getLongShortRatioBatch(anyList(), eq("GLOBAL_ACCOUNT"), anyString(), anyInt()))
                .thenReturn(Map.of("AAAUSDT", List.of(lsr("GLOBAL_ACCOUNT", now - H, 0.44))));
        when(dataFetch.getLongShortRatioBatch(anyList(), eq("TOP_POSITION"), anyString(), anyInt()))
                .thenReturn(Map.of("AAAUSDT", topRising()));
        when(dataFetch.fetchOpenInterestHistoryBatch(anyList(), eq("1h"), anyInt()))
                .thenReturn(Map.of("AAAUSDT", flatOi()));

        assertThat(service.scanAll().get(SetupScanService.TYPE_RETAIL_SHORT).matchedCount()).isZero();
    }

    @Test
    void volumeSpikeRejectsFarAboveBreakoutAndWeakTakerBuyRatio() {
        // 1) 开盘 2.0 早已大幅远离 20 日高 1.5 (+33% > 15% 上限)，属于加速末端追高，应拒绝
        List<KlineData> chase = flatBars(now - 2 * H, 24, 1.8, 1_000_000);
        chase.add(bar(now - H, 2.0, 2.3, 1.98, 2.25, 20_000_000));
        stub(chase, flatDaily(20, 1.5, 1.0, 1.2));
        assertThat(service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE).matchedCount()).isZero();

        // 2) 主动买盘占比仅 30% (< 50%)，属于拉高对倒出货假放量，应拒绝
        List<KlineData> fakeVol = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        KlineData trig = bar(now - H, 1.0, 1.8, 0.98, 1.75, 20_000_000);
        trig.setTakerBuyQuoteAssetVolume("6000000"); // 30%
        fakeVol.add(trig);
        stub(fakeVol, flatDaily(20, 1.5, 1.0, 1.2));
        assertThat(service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE).matchedCount()).isZero();
    }

    @Test
    void flagBreakoutUsesSwingLowPriorGainAndEnforcesFlagVolumeContraction() {
        // 30 天前收盘 3.0，中途第 15 天砸到 1.0，随后暴涨至 3.2 走高位旗形（相对波段低点 1.0 已涨 +230%）
        List<KlineData> h1 = new ArrayList<>();
        // 旗杆 10 根高量 5_000_000，旗形 10 根缩量 1_000_000 (0.2x <= 0.7x)
        for (int i = 19; i >= 11; i--) h1.add(bar(now - H - i * H, 3.0, 3.0, 3.0, 3.0, 5_000_000));
        for (int i = 10; i >= 1; i--) h1.add(bar(now - H - i * H, 3.05, 3.2, 3.0, 3.05, 1_000_000));
        h1.add(bar(now - H, 3.1, 3.35, 3.05, 3.3, 2_000_000));

        List<KlineData> d1 = flatDaily(32, 3.1, 2.9, 3.0);
        d1.set(15, daily(now - 2 * D - 16 * D, 1.2, 0.95, 1.0)); // 中途挖坑最低收盘 1.0
        stub(h1, d1);

        props.getSetupScan().getFlagBreakout().setMaxFlagToPoleVolumeRatio(0.7);
        SetupScanService.ScanResult ok = service.scanAll().get(SetupScanService.TYPE_FLAG_BREAKOUT);
        assertThat(ok.matchedCount()).isEqualTo(1);
        assertThat(ok.matches().get(0).priorGainPercent()).isGreaterThan(2.0);

        // 若旗形放量与旗杆持平 (1.0x > 0.7x)，应被缩量整理条件过滤（新建 K 线避免 KlineData 解析缓存）
        List<KlineData> noisyH1 = new ArrayList<>();
        for (int i = 19; i >= 11; i--) noisyH1.add(bar(now - H - i * H, 3.0, 3.0, 3.0, 3.0, 5_000_000));
        for (int i = 10; i >= 1; i--) noisyH1.add(bar(now - H - i * H, 3.05, 3.2, 3.0, 3.05, 5_000_000));
        noisyH1.add(bar(now - H, 3.1, 3.35, 3.05, 3.3, 9_000_000));
        stub(noisyH1, d1);
        assertThat(service.scanAll().get(SetupScanService.TYPE_FLAG_BREAKOUT).matchedCount()).isZero();
    }

    @Test
    void pullbackConfirmSupportsMultiBarImpulseAndRejectsWeakConfirmWick() {
        props.getSetupScan().getPullbackConfirm().setMinSpikeChangePercent(20.0);
        props.getSetupScan().getPullbackConfirm().setMinSpikeVolumeMultiple(10.0);
        props.getSetupScan().getPullbackConfirm().setMaxSpikeBars(3);

        // 2 根连续 1h 阳线合计涨 +30% (1.0 -> 1.15 -> 1.30), 均量 15x -> 缩量回踩至 1.12 -> 放量阳线确认
        long spikeT = now - 7 * H;
        List<KlineData> h1 = flatBars(now - 8 * H, 44, 1.0, 1_000_000);
        h1.add(bar(spikeT, 1.0, 1.16, 0.99, 1.15, 15_000_000));
        h1.add(bar(spikeT + H, 1.15, 1.32, 1.14, 1.30, 15_000_000));
        h1.add(bar(spikeT + 2 * H, 1.30, 1.30, 1.20, 1.22, 5_000_000));
        h1.add(bar(spikeT + 3 * H, 1.22, 1.23, 1.15, 1.16, 4_000_000));
        h1.add(bar(spikeT + 4 * H, 1.16, 1.18, 1.12, 1.14, 3_000_000));
        h1.add(bar(spikeT + 5 * H, 1.14, 1.15, 1.12, 1.13, 3_000_000));
        h1.add(bar(now - H, 1.13, 1.20, 1.12, 1.19, 6_000_000)); // 实体强收阳，rr = (1.32-1.19)/(1.19-1.12) = 1.85
        stub(h1, flatDaily(20, 1.32, 1.0, 1.15));

        SetupScanService.ScanResult ok = service.scanAll().get(SetupScanService.TYPE_PULLBACK_CONFIRM);
        assertThat(ok.matchedCount()).isEqualTo(1);

        // 若确认根变成冲高回落长上影 (closePos = 0.2 < 0.55)，应拒绝
        h1.set(h1.size() - 1, bar(now - H, 1.13, 1.31, 1.12, 1.16, 6_000_000));
        assertThat(service.scanAll().get(SetupScanService.TYPE_PULLBACK_CONFIRM).matchedCount()).isZero();
    }

    @Test
    void retailShortRejectsMissingOiAndTagsConfluenceWithVolumeSpike() {
        // 1) OI 缺失时不得静默按 0% 放行
        List<LongShortRatioData> retail = List.of(lsr("GLOBAL_ACCOUNT", now - H, 0.40));
        stubRetail(retail, topRising(), List.of());
        assertThat(service.scanAll().get(SetupScanService.TYPE_RETAIL_SHORT).matchedCount()).isZero();

        // 2) 同时命中 volume-spike 与 retail-short 时，应自动打上 [🔥共振:空头拥挤] 标签
        List<KlineData> spikeH1 = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        spikeH1.add(bar(now - H, 1.0, 1.75, 0.99, 1.70, 20_000_000));
        stub(spikeH1, flatDaily(20, 1.5, 1.0, 1.2));
        when(dataFetch.getLongShortRatioBatch(anyList(), eq("GLOBAL_ACCOUNT"), anyString(), anyInt()))
                .thenReturn(Map.of("AAAUSDT", retail));
        when(dataFetch.getLongShortRatioBatch(anyList(), eq("TOP_POSITION"), anyString(), anyInt()))
                .thenReturn(Map.of("AAAUSDT", topRising()));
        when(dataFetch.fetchOpenInterestHistoryBatch(anyList(), eq("1h"), anyInt()))
                .thenReturn(Map.of("AAAUSDT", flatOi()));

        Map<String, SetupScanService.ScanResult> res = service.scanAll();
        assertThat(res.get(SetupScanService.TYPE_RETAIL_SHORT).matchedCount()).isEqualTo(1);
        assertThat(res.get(SetupScanService.TYPE_VOLUME_SPIKE).matchedCount()).isEqualTo(1);
        assertThat(res.get(SetupScanService.TYPE_VOLUME_SPIKE).matches().get(0).note())
                .startsWith("[🔥共振:空头拥挤]");
        assertThat(service.getCachedMatchedSymbols(SetupScanService.TYPE_VOLUME_SPIKE)).contains("AAAUSDT");
    }

    @Test
    void addsBtcCrashWarningAndSupportsLockFreePeekCached() {
        assertThat(service.peekCached(SetupScanService.TYPE_VOLUME_SPIKE)).isNull();
        verify(dataFetch, times(0)).fetchKlines(anyList(), anyString(), anyInt());

        when(symbols.getSymbolNames()).thenReturn(List.of("BTCUSDT", "AAAUSDT"));
        List<KlineData> btcH1 = flatBars(now - 2 * H, 24, 50_000, 10_000_000);
        btcH1.add(bar(now - H, 50_000, 50_100, 48_000, 48_200, 80_000_000)); // -3.6% 急跌
        List<KlineData> aaaH1 = flatBars(now - 2 * H, 24, 1.0, 1_000_000);
        aaaH1.add(bar(now - H, 1.0, 1.75, 0.99, 1.70, 20_000_000));
        when(dataFetch.fetchKlines(anyList(), eq("1h"), anyInt()))
                .thenReturn(Map.of("BTCUSDT", btcH1, "AAAUSDT", aaaH1));
        when(dataFetch.fetchKlines(anyList(), eq("1d"), anyInt()))
                .thenReturn(Map.of("BTCUSDT", flatDaily(20, 52_000, 48_000, 50_000),
                        "AAAUSDT", flatDaily(20, 1.5, 1.0, 1.2)));

        SetupScanService.ScanResult res = service.scanAll().get(SetupScanService.TYPE_VOLUME_SPIKE);
        assertThat(res.matchedCount()).isEqualTo(1);
        assertThat(res.matches().get(0).note()).contains("⚠️大盘急跌慎追");
        assertThat(service.peekCached(SetupScanService.TYPE_VOLUME_SPIKE)).isNotNull();
    }
}
