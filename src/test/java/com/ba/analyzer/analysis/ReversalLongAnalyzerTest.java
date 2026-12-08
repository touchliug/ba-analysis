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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(MockitoExtension.class)
class ReversalLongAnalyzerTest {

    @Mock
    private DataFetchService dataFetchService;
    @Mock
    private AppProperties appProperties;

    private ReversalLongAnalyzer analyzer;

    @BeforeEach
    void setUp() {
        analyzer = new ReversalLongAnalyzer(dataFetchService, appProperties);
    }

    private Map<String, Object> params() {
        Map<String, Object> p = new java.util.HashMap<>();
        p.put("declineMinDays", 4);
        p.put("declineMinPct", 5.0);
        p.put("declineMaxPct", 40.0);
        p.put("reversalMinPct", 1.0);
        p.put("reversalMaxPct", 20.0);
        p.put("takeProfitPct", 6.0);
        p.put("stopLossPct", 4.0);
        p.put("volumeConfirmRatio", 1.0);
        p.put("qualityMinScore", 0);
        return p;
    }

    /** open,high,low,close,quoteVol → KlineData */
    private KlineData k(double o, double h, double l, double c, double qv) {
        KlineData kd = new KlineData();
        kd.setOpen(String.valueOf(o));
        kd.setHigh(String.valueOf(h));
        kd.setLow(String.valueOf(l));
        kd.setClose(String.valueOf(c));
        kd.setVolume(String.valueOf(qv));
        kd.setQuoteAssetVolume(String.valueOf(qv));
        kd.setOpenTime(System.currentTimeMillis());
        return kd;
    }

    /**
     * 构造连跌后反转的序列。
     * @param highQuality true=高质量(连跌5天、跌幅~6%、反转~1.2%、短下影、收盘下半区);
     *                    false=低质量(连跌5天、跌幅大、反转~3.5%、长下影、收盘上半区)
     */
    private List<KlineData> buildSeries(boolean highQuality) {
        List<KlineData> list = new ArrayList<>();
        // ref day (decline 前一天)
        list.add(k(100, 101, 99, 100, 1000));
        if (highQuality) {
            // 连跌5天累跌~6.5%: 100→98.5→97.2→95.8→94.5→93.5
            double[] closes = {98.5, 97.2, 95.8, 94.5, 93.5};
            double prev = 100;
            for (double c : closes) { list.add(k(prev, prev + 0.3, c - 0.3, c, 1000)); prev = c; }
            // 反转日: 末日收93.5, 温和小阳+1.2%→94.6。
            // 短下影(low 94.3≈body底94.5) + 收盘落在下半区:
            // open 94.5, close 94.6, high 96.0, low 94.3 → range1.7, 下影0.12, 收盘位置0.18
            list.add(k(94.5, 96.0, 94.3, 94.6, 1000));
            list.add(k(94.6, 95.6, 93.6, 94.6, 1000)); // entry day
        } else {
            // 连跌5天累跌~22%: 100→94→88→83→79→78
            double[] closes = {94, 88, 83, 79, 78};
            double prev = 100;
            for (double c : closes) { list.add(k(prev, prev + 0.5, c - 0.5, c, 1000)); prev = c; }
            // 反转日: 末日78, 大涨+3.5%→80.7, 长下影(low 72), 收盘冲到上半区高位
            list.add(k(79, 81, 72, 80.7, 4000));
            list.add(k(80.7, 81.7, 79.7, 80.7, 1000)); // entry day
        }
        return list;
    }

    @Test
    void highQuality_highScore() {
        Map<String, List<KlineData>> klineMap = Map.of("HIGHUSDT", buildSeries(true));
        List<AnalysisReport.CoinAnalysis> r = analyzer.doAnalyze(klineMap, params());
        assertEquals(1, r.size(), "应匹配到反转信号");
        Integer score = r.get(0).getScore();
        assertNotNull(score);
        assertTrue(score >= 70, "连跌5天+小跌幅+温和反转+短下影+低收盘应得高质量分, 实际=" + score);
    }

    @Test
    void lowQuality_lowScore() {
        Map<String, List<KlineData>> klineMap = Map.of("LOWUSDT", buildSeries(false));
        List<AnalysisReport.CoinAnalysis> r = analyzer.doAnalyze(klineMap, params());
        assertEquals(1, r.size());
        Integer score = r.get(0).getScore();
        assertNotNull(score);
        assertTrue(score < 50, "大跌幅+大反转+长下影+高收盘应得低质量分, 实际=" + score);
    }

    @Test
    void minScoreFilter_dropsLowQuality() {
        Map<String, Object> p = params();
        p.put("qualityMinScore", 60);
        Map<String, List<KlineData>> klineMap = Map.of("LOWUSDT", buildSeries(false));
        List<AnalysisReport.CoinAnalysis> r = analyzer.doAnalyze(klineMap, p);
        assertTrue(r.isEmpty(), "低质量信号应被qualityMinScore=60过滤");
    }

    @Test
    void staleData_isFiltered() {
        // 最新K线收盘时间是2天前 → 数据滞后, 应被新鲜度校验过滤
        List<KlineData> series = buildSeries(true);
        long twoDaysAgo = System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000;
        series.get(series.size() - 1).setCloseTime(twoDaysAgo);
        List<AnalysisReport.CoinAnalysis> r =
                analyzer.doAnalyze(Map.of("STALEUSDT", series), params());
        assertTrue(r.isEmpty(), "滞后超过1天的数据应被跳过");
    }

    @Test
    void freshData_passes() {
        // 最新K线为当日未收盘 (closeTime在未来) → 正常通过
        List<KlineData> series = buildSeries(true);
        long futureClose = System.currentTimeMillis() + 60_000;
        series.get(series.size() - 1).setCloseTime(futureClose);
        List<AnalysisReport.CoinAnalysis> r =
                analyzer.doAnalyze(Map.of("FRESHUSDT", series), params());
        assertEquals(1, r.size(), "当日未收盘数据应正常匹配");
    }

    @Test
    void skipsWhenTodayCandleNotSyncedYet() {
        // 最新一根已收盘(1分钟前) = 当日K线还没进库, 入场日不存在 → 跳过, 避免信号整体前移一天
        List<KlineData> series = buildSeries(true);
        series.get(series.size() - 1).setCloseTime(System.currentTimeMillis() - 60_000);
        assertTrue(analyzer.doAnalyze(Map.of("SHIFTUSDT", series), params()).isEmpty());
    }

    @Test
    void sortByScoreDescending() {
        List<AnalysisReport.CoinAnalysis> coins = new ArrayList<>();
        coins.addAll(analyzer.doAnalyze(Map.of("LOWUSDT", buildSeries(false)), params()));
        coins.addAll(analyzer.doAnalyze(Map.of("HIGHUSDT", buildSeries(true)), params()));
        analyzer.sortResults(coins);
        assertEquals(2, coins.size());
        assertTrue(coins.get(0).getScore() >= coins.get(1).getScore(), "应按质量分降序");
        assertEquals("HIGHUSDT", coins.get(0).getSymbol());
    }

    @Test
    void extendsConsecutiveDeclineDaysAndStopsAtPriorUpDay() {
        // 前置一根上涨日 (90 -> 100)，随后连跌 5 天 (100 -> 98.5 -> 97.2 -> 95.8 -> 94.5 -> 93.5，累跌 6.5%)
        // 若只算最后 4 天 (98.5 -> 93.5 = 5.08%) 会低于 declineMinPct=6.0；
        // 若错误把前置上涨日 (90 -> 100) 也算进连跌，则 refPrice 变成 90 (93.5 > 90，跌幅完全失真)。
        List<KlineData> list = new ArrayList<>();
        list.add(k(88, 91, 87, 90, 1000));   // 连跌前第 2 天
        list.add(k(90, 101, 89, 100, 1000)); // 连跌前 1 天（上涨日 90->100，应作为基准峰值）
        double[] closes = {98.5, 97.2, 95.8, 94.5, 93.5};
        double prev = 100;
        for (double c : closes) {
            list.add(k(prev, prev + 0.3, c - 0.3, c, 1000));
            prev = c;
        }
        list.add(k(94.5, 96.0, 94.3, 94.6, 1000)); // 反转日 (+1.18%)
        KlineData entry = k(94.6, 95.6, 93.6, 94.6, 1000);
        entry.setCloseTime(System.currentTimeMillis() + 60_000);
        list.add(entry);

        Map<String, Object> p = params();
        p.put("declineMinDays", 4);
        p.put("declineMinPct", 6.0);
        p.put("declineMaxPct", 10.0);

        List<AnalysisReport.CoinAnalysis> matched = analyzer.doAnalyze(Map.of("EXT5USDT", list), p);
        assertEquals(1, matched.size(), "应向前扩展识别出完整 5 天连跌 (累跌 6.5%)");
        assertTrue(matched.get(0).getDetail().contains("连跌5天累跌6.5%"),
                "应精确停在峰值 100 处而非跨入前置上涨日, 实际=" + matched.get(0).getDetail());
    }

    @Test
    void doesNotCountPriorUpDayAsDeclineDay() {
        // 前置上涨日 (80 -> 100)，随后仅连跌 4 天 (100 -> 98 -> 96 -> 94 -> 92，累跌 8.0%)
        List<KlineData> list = new ArrayList<>();
        list.add(k(78, 81, 77, 80, 1000));
        list.add(k(80, 101, 79, 100, 1000)); // 上涨日 80 -> 100
        double[] closes = {98, 96, 94, 92};
        double prev = 100;
        for (double c : closes) {
            list.add(k(prev, prev + 0.3, c - 0.3, c, 1000));
            prev = c;
        }
        list.add(k(93.0, 94.5, 92.8, 93.2, 1000)); // 反转日 (+1.30%)
        KlineData entry = k(93.2, 94.0, 92.5, 93.2, 1000);
        entry.setCloseTime(System.currentTimeMillis() + 60_000);
        list.add(entry);

        List<AnalysisReport.CoinAnalysis> matched = analyzer.doAnalyze(Map.of("FOURUSDT", list), params());
        assertEquals(1, matched.size());
        assertTrue(matched.get(0).getDetail().contains("连跌4天累跌8.0%"),
                "前置上涨日不应被计入连跌天数, 实际=" + matched.get(0).getDetail());
    }

    @Test
    void filtersIlliquidCoinsAndWarnsOnSystemicMarketWideTriggers() {
        Map<String, Object> strict = params();
        strict.put("minLiquidityUsdt", 2_000_000.0);
        // buildSeries 默认成交额仅 1000 U < 200 万 U 门槛 -> 应被过滤
        assertTrue(analyzer.doAnalyze(Map.of("ZOMBIEUSDT", buildSeries(true)), strict).isEmpty());

        // 同日集中命中 >= 30 个合约时，报告描述应自动追加系统性普跌高相关性风险提示
        List<AnalysisReport.CoinAnalysis> crowd = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            crowd.add(AnalysisReport.CoinAnalysis.builder().symbol("C" + i + "USDT").build());
        }
        AnalysisReport report = analyzer.buildReport(500, crowd, params());
        assertTrue(report.getDescription().contains("[系统性普跌预警"), report.getDescription());
    }
}
