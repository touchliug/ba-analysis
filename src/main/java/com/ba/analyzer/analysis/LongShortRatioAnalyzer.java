package com.ba.analyzer.analysis;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.model.LongShortRatioData;
import com.ba.analyzer.service.DataFetchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多空比异动分析器。
 *
 * 信号 = 大户持仓多空比(TOP_POSITION)抬升 + taker主动买盘占优(TAKER>阈值)
 *        + 与散户账户多空比(GLOBAL_ACCOUNT)背离(大户进、散户退)。
 * 默认关闭(由配置开启), requiresIntradayData=true, 随 short-term 批次每5分钟运行。
 * LSR 数据缺失时优雅跳过对应 symbol, 不报错。
 */
@Slf4j
@Component
public class LongShortRatioAnalyzer implements Analyzer {

    private final DataFetchService dataFetchService;
    private final AppProperties appProperties;

    public LongShortRatioAnalyzer(DataFetchService dataFetchService, AppProperties appProperties) {
        this.dataFetchService = dataFetchService;
        this.appProperties = appProperties;
    }

    @Override
    public String getName() {
        return "多空比异动";
    }

    @Override
    public String getDescription() {
        var cfg = appProperties.getAnalysis().getLongShortRatio();
        return String.format("大户持仓多空比抬升+taker买盘占优+与散户背离, 评分≥%d (period=%s, lookback=%d)",
                cfg.getMinScore(), cfg.getPeriod(), cfg.getLookback());
    }

    @Override
    public boolean isEnabled() {
        return appProperties.getAnalysis().getLongShortRatio().isEnabled();
    }

    @Override
    public boolean requiresIntradayData() {
        return true;
    }

    @Override
    public Map<String, Object> getParamSpec() {
        var c = appProperties.getAnalysis().getLongShortRatio();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("period", Analyzer.selectParam("LSR统计周期", c.getPeriod(), List.of("1h", "4h", "1d")));
        s.put("lookback", Analyzer.param("int", "与多少根之前比较", c.getLookback()));
        s.put("minScore", Analyzer.param("int", "最低评分(0-100)", c.getMinScore()));
        s.put("takerBullishMin", Analyzer.param("double", "taker买卖比买盘占优阈值", c.getTakerBullishMin()));
        s.put("takerAvgBars", Analyzer.param("int", "taker平滑均值根数", c.getTakerAvgBars()));
        s.put("takerSaturationSpan", Analyzer.param("double", "taker满分饱和跨度(如0.5表示高出阈值0.5即满分)", c.getTakerSaturationSpan()));
        return s;
    }

    @Override
    public AnalysisReport analyze(List<String> symbols) {
        return doAnalyze(symbols, null, "config");
    }

    @Override
    public AnalysisReport analyze(List<String> symbols, Map<String, Object> requestParams) {
        return doAnalyze(symbols, requestParams, "request");
    }

    private AnalysisReport doAnalyze(List<String> symbols, Map<String, Object> requestParams, String source) {
        var cfg = appProperties.getAnalysis().getLongShortRatio();
        String rawPeriod = (requestParams != null && requestParams.get("period") != null
                && !requestParams.get("period").toString().isBlank())
                ? requestParams.get("period").toString().trim()
                : cfg.getPeriod();
        String period = normalizePeriod(rawPeriod);
        int lookback = Math.max(1, getIntParam(requestParams, "lookback", cfg.getLookback()));
        int minScore = getIntParam(requestParams, "minScore", cfg.getMinScore());
        double takerBullishMin = getDoubleParam(requestParams, "takerBullishMin", cfg.getTakerBullishMin());
        int takerAvgBars = Math.max(1, getIntParam(requestParams, "takerAvgBars", cfg.getTakerAvgBars()));
        double takerSaturationSpan = Math.max(0.05,
                getDoubleParam(requestParams, "takerSaturationSpan", cfg.getTakerSaturationSpan()));
        int limit = lookback + 1;
        long now = System.currentTimeMillis();
        long maxStaleMs = "1d".equalsIgnoreCase(period) ? 2 * 86_400_000L : 6 * 3_600_000L;

        Map<String, List<LongShortRatioData>> topPos =
                dataFetchService.getLongShortRatioBatch(symbols, "TOP_POSITION", period, limit);
        Map<String, List<LongShortRatioData>> global =
                dataFetchService.getLongShortRatioBatch(symbols, "GLOBAL_ACCOUNT", period, limit);
        Map<String, List<LongShortRatioData>> taker =
                dataFetchService.getLongShortRatioBatch(symbols, "TAKER", period, takerAvgBars);
        String klineInterval = "1d".equalsIgnoreCase(period) ? "1d" : "1h";
        Map<String, List<com.ba.analyzer.model.KlineData>> priceMap =
                dataFetchService.fetchKlines(symbols, klineInterval, 2);
        if (priceMap == null) priceMap = Map.of();

        List<AnalysisReport.CoinAnalysis> matched = new ArrayList<>();
        for (String symbol : symbols) {
            List<LongShortRatioData> tp = topPos.get(symbol);
            List<LongShortRatioData> tk = taker.get(symbol);
            if (tp == null || tp.size() < lookback + 1) {
                log.debug("skip {}: TOP_POSITION series insufficient ({} < {})",
                        symbol, tp == null ? 0 : tp.size(), lookback + 1);
                continue;
            }
            if (tk == null || tk.isEmpty()) {
                log.debug("skip {}: TAKER data missing", symbol);
                continue;
            }

            long tpTs = tp.get(tp.size() - 1).getTimestamp();
            long tkTs = tk.get(tk.size() - 1).getTimestamp();
            if ((tpTs > 0 && now - tpTs > maxStaleMs) || (tkTs > 0 && now - tkTs > maxStaleMs)) {
                log.debug("skip {}: stale LSR data (tpTs={}, tkTs={})", symbol, tpTs, tkTs);
                continue;
            }

            double agoTP = tp.get(0).getRatioValue();
            double latestTP = tp.get(tp.size() - 1).getRatioValue();
            double tpChangePct = agoTP > 0 ? (latestTP - agoTP) / agoTP * 100 : 0;

            int tkFrom = Math.max(0, tk.size() - takerAvgBars);
            double tkSum = 0;
            int tkCount = 0;
            for (int i = tkFrom; i < tk.size(); i++) {
                tkSum += tk.get(i).getRatioValue();
                tkCount++;
            }
            double avgTaker = tkCount > 0 ? tkSum / tkCount : 0;

            double gaChangePct = 0;
            List<LongShortRatioData> ga = global.get(symbol);
            if (ga != null && ga.size() >= lookback + 1) {
                long gaTs = ga.get(ga.size() - 1).getTimestamp();
                if (gaTs <= 0 || now - gaTs <= maxStaleMs) {
                    double agoGA = ga.get(0).getRatioValue();
                    double latestGA = ga.get(ga.size() - 1).getRatioValue();
                    gaChangePct = agoGA > 0 ? (latestGA - agoGA) / agoGA * 100 : 0;
                }
            }

            double tpHit = clamp01(tpChangePct / 10.0);
            // 取多根 TAKER 均值并采用贴合 1h 实盘分布的饱和跨度(默认 0.5 -> taker=1.5 满分)
            double takerHit = clamp01((avgTaker - takerBullishMin) / takerSaturationSpan);
            double divHit = (tpChangePct > 0 && gaChangePct < 0)
                    ? clamp01((tpChangePct - gaChangePct) / 20.0) : 0;

            int score = (int) Math.min(100, Math.round(
                    tpHit * cfg.getTopPositionWeight()
                            + takerHit * cfg.getTakerWeight()
                            + divHit * cfg.getDivergenceWeight()));
            if (score < minScore) continue;

            String side = (tpChangePct > 0 && avgTaker >= takerBullishMin) ? "long" : "watch";

            double currentPrice = 0;
            List<com.ba.analyzer.model.KlineData> klines = priceMap.get(symbol);
            if (klines != null && !klines.isEmpty()) {
                currentPrice = klines.get(klines.size() - 1).getClosePrice();
            }

            Map<String, Object> breakdown = new LinkedHashMap<>();
            breakdown.put("topPosition", (int) Math.round(tpHit * cfg.getTopPositionWeight()));
            breakdown.put("taker", (int) Math.round(takerHit * cfg.getTakerWeight()));
            breakdown.put("divergence", (int) Math.round(divHit * cfg.getDivergenceWeight()));

            matched.add(AnalysisReport.CoinAnalysis.builder()
                    .symbol(symbol)
                    .currentPrice(currentPrice)
                    .changePercent(tpChangePct)
                    .score(score)
                    .side(side)
                    .scoreBreakdown(breakdown)
                    .detail(String.format(
                            "多空比异动%d分 大户持仓%.2f(%+.1f%%) taker均%.2f 散户%+.1f%%",
                            score, latestTP, tpChangePct, avgTaker, gaChangePct))
                    .build());
        }

        matched.sort(Comparator.comparing(
                (AnalysisReport.CoinAnalysis c) -> c.getScore() == null ? 0 : c.getScore(),
                Comparator.reverseOrder()));

        Map<String, Object> used = new LinkedHashMap<>();
        used.put("period", period);
        used.put("lookback", lookback);
        used.put("minScore", minScore);
        used.put("takerBullishMin", takerBullishMin);
        used.put("takerAvgBars", takerAvgBars);
        used.put("takerSaturationSpan", takerSaturationSpan);
        used.put("source", source);

        String desc = String.format("大户持仓多空比抬升+taker买盘占优+与散户背离, 评分≥%d (period=%s, lookback=%d)",
                minScore, period, lookback);

        return AnalysisReport.builder()
                .analysisType(getName())
                .analysisTime(LocalDateTime.now())
                .description(desc)
                .coins(matched)
                .totalAnalyzed(symbols.size())
                .matchedCount(matched.size())
                .usedParams(used)
                .build();
    }

    private static String normalizePeriod(String raw) {
        if (raw == null) return "1h";
        String p = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (p) {
            case "1h", "4h", "1d" -> p;
            default -> "1h";
        };
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1.0, v));
    }
}
