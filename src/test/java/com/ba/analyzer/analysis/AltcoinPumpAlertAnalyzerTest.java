package com.ba.analyzer.analysis;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.model.KlineData;
import com.ba.analyzer.service.DataFetchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@ExtendWith(MockitoExtension.class)
class AltcoinPumpAlertAnalyzerTest {

    @Mock
    private DataFetchService dataFetchService;

    @Mock
    private AppProperties appProperties;

    private AltcoinPumpAlertAnalyzer analyzer;

    @BeforeEach
    void setUp() {
        analyzer = new AltcoinPumpAlertAnalyzer(dataFetchService, appProperties);
    }

    private static KlineData k(double open, double high, double low, double close, double vol) {
        KlineData kd = new KlineData();
        kd.setOpen(String.valueOf(open));
        kd.setHigh(String.valueOf(high));
        kd.setLow(String.valueOf(low));
        kd.setClose(String.valueOf(close));
        kd.setQuoteAssetVolume(String.valueOf(vol));
        return kd;
    }

    private static Map<String, Object> params() {
        Map<String, Object> p = new HashMap<>();
        p.put("days", 7);
        p.put("minScore", 0);
        p.put("maxPriceDeclinePercent", 15.0);
        p.put("oiConsecutiveDays", 3);
        p.put("volumeExpansionRatio", 1.5);
        p.put("lowPricePercentile", 35.0);
        p.put("wickBodyRatio", 1.5);
        p.put("silentBuyerRatio", 1.3);
        p.put("maxDrawdownPercent", 25.0);
        return p;
    }

    /**
     * 当日盘中插针到 2.00 后收在 1.40: 旧实现用「含当日的窗口最高价」算回撤,
     * 得到 (2.00-1.40)/2.00 = 30% > 25%, 把自己淘汰。回撤应只看前期高点。
     */
    @Test
    void intradaySpikeOnSignalDayIsNotCountedAsDrawdown() {
        List<KlineData> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) list.add(k(1.00, 1.02, 0.98, 1.00, 1000));
        list.add(k(1.00, 2.00, 0.99, 1.40, 5000));

        List<AnalysisReport.CoinAnalysis> r = analyzer.doAnalyze(Map.of("XUSDT", list), params());

        assertEquals(1, r.size(), "当日插针不应被回撤门槛淘汰");
    }

    /** 前期高点 2.00、现价 1.45, 真实回撤 27.5%: 门槛必须继续拦下。 */
    @Test
    void drawdownFromEarlierHighIsStillFiltered() {
        List<KlineData> list = new ArrayList<>();
        list.add(k(1.40, 1.45, 1.38, 1.40, 1000));
        list.add(k(1.40, 2.00, 1.39, 1.42, 3000));
        for (int i = 0; i < 4; i++) list.add(k(1.42, 1.46, 1.40, 1.42, 1000));
        list.add(k(1.42, 1.48, 1.40, 1.45, 1000));

        List<AnalysisReport.CoinAnalysis> r = analyzer.doAnalyze(Map.of("XUSDT", list), params());

        assertEquals(0, r.size(), "从前期高点回落 27.5% 仍应被淘汰");
    }

    @Test
    void ignoresStaleOiWhenComputingOiScore() {
        long dayMs = 86_400_000L;
        long latestCloseTime = 1_700_000_000_000L;
        List<KlineData> list = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            KlineData kd = k(1.00, 1.02, 0.98, 1.00, 1000);
            kd.setCloseTime(latestCloseTime - (6 - i) * dayMs);
            list.add(kd);
        }

        // 构造滞后 5 天的旧 OI 数据 (原本会给 +15 分 OI 分)
        List<com.ba.analyzer.model.OpenInterestData> staleOi = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            com.ba.analyzer.model.OpenInterestData d = new com.ba.analyzer.model.OpenInterestData();
            d.setSumOpenInterest(String.valueOf(100 + i * 10));
            d.setTimestamp(latestCloseTime - (12 - i) * dayMs);
            staleOi.add(d);
        }
        org.mockito.Mockito.when(dataFetchService.fetchOpenInterestHistoryBatch(
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(Map.of("XUSDT", staleOi));

        List<AnalysisReport.CoinAnalysis> r = analyzer.doAnalyze(Map.of("XUSDT", list), params());
        assertEquals(1, r.size());
        org.junit.jupiter.api.Assertions.assertTrue(
                r.get(0).getDetail().contains("O0"),
                "滞后超过 1.5 天的旧 OI 不应计入 OI 蓄力分: " + r.get(0).getDetail());
    }

    @Test
    void decouplesPreBreakoutAccumulationFromLatestPumpBarAndUsesTakerBuy() {
        // 1) 前 6 天全部阴跌(无吃货)，第 7 天单根大阳线爆量：吃货比只看蓄力前 6 天，应得 S0 而非被当根大阳线拉成满分追高
        List<KlineData> chaseList = new ArrayList<>();
        for (int i = 0; i < 6; i++) chaseList.add(k(1.05, 1.06, 0.99, 1.00, 1_000_000));
        chaseList.add(k(1.00, 1.35, 0.99, 1.32, 20_000_000));

        List<AnalysisReport.CoinAnalysis> chase = analyzer.doAnalyze(Map.of("CHASEUSDT", chaseList), params());
        assertEquals(1, chase.size());
        org.junit.jupiter.api.Assertions.assertTrue(chase.get(0).getDetail().contains("S0"),
                "前6天阴跌不应因最后1根大阳线伪造高吃货分: " + chase.get(0).getDetail());

        // 2) 前 6 天虽然收小阴/平盘，但 taker_buy_quote 占比高达 75%（真实盘口暗中吃货）-> 应拿满 S30 分
        List<KlineData> stealthList = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            KlineData kd = k(1.01, 1.02, 0.99, 1.00, 3_000_000);
            kd.setTakerBuyQuoteAssetVolume("2250000"); // 75% 主动买盘 -> buy/sell = 3.0 > 2.5
            stealthList.add(kd);
        }
        KlineData trig = k(1.00, 1.12, 0.99, 1.10, 9_000_000);
        trig.setTakerBuyQuoteAssetVolume("6000000");
        stealthList.add(trig);

        Map<String, Object> strictParams = params();
        strictParams.put("minLiquidityUsdt", 2_000_000.0);
        List<AnalysisReport.CoinAnalysis> stealth = analyzer.doAnalyze(Map.of("STEALTHUSDT", stealthList), strictParams);
        assertEquals(1, stealth.size());
        org.junit.jupiter.api.Assertions.assertTrue(stealth.get(0).getDetail().contains("S30"),
                "蓄力期高 taker_buy_quote 主动买盘应识别为满分吃货: " + stealth.get(0).getDetail());
        org.junit.jupiter.api.Assertions.assertTrue(stealth.get(0).getDetail().contains("分位"),
                stealth.get(0).getDetail());
    }
}
