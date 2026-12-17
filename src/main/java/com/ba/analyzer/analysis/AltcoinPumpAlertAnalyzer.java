package com.ba.analyzer.analysis;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.model.KlineData;
import com.ba.analyzer.model.OpenInterestData;
import com.ba.analyzer.service.DataFetchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 山寨币暴涨预警分析器 (数据驱动版)
 *
 * 基于SQLite历史数据回测(72个40%+暴涨事件)优化权重:
 * - 吃货比: 最强预测因子(r=+0.239), 60%暴涨前>=1.3
 * - 量能扩张: 第二强因子(r=+0.221), 最后一日放量是关键
 * - 起爆K线: 大实体+高收盘+放量, 区分临界爆发点
 * - OI蓄力: 数据覆盖有限, 降为加分项而非前置条件
 * - 缩量横盘: 仅20-30%暴涨符合此模式, 不做硬性要求
 * - 下影线: 弱相关(r=-0.044), 保留最低权重
 */
@Slf4j
@Component
public class AltcoinPumpAlertAnalyzer extends AbstractKlineAnalyzer {

    public AltcoinPumpAlertAnalyzer(DataFetchService dataFetchService, AppProperties appProperties) {
        super(dataFetchService, appProperties);
    }

    @Override
    public String getName() {
        return "山寨币暴涨预警";
    }

    @Override
    public String getDescription() {
        int minScore = appProperties.getAnalysis().getAltcoinPumpAlert().getMinScore();
        return String.format("数据驱动:吃货比+量能扩张+起爆检测+OI蓄力, 预警评分>=%d的币", minScore);
    }

    @Override
    public boolean isEnabled() {
        return appProperties.getAnalysis().getAltcoinPumpAlert().isEnabled();
    }

    @Override
    protected Map<String, Object> getDefaultParams() {
        var cfg = appProperties.getAnalysis().getAltcoinPumpAlert();
        return createParams("days", cfg.getDays(), "minScore", cfg.getMinScore(),
                "maxPriceDeclinePercent", cfg.getMaxPriceDeclinePercent(),
                "oiConsecutiveDays", cfg.getOiConsecutiveDays(),
                "volumeExpansionRatio", cfg.getVolumeExpansionRatio(),
                "lowPricePercentile", cfg.getLowPricePercentile(),
                "wickBodyRatio", cfg.getWickBodyRatio(),
                "silentBuyerRatio", cfg.getSilentBuyerRatio(),
                "maxDrawdownPercent", cfg.getMaxDrawdownPercent(),
                "minLiquidityUsdt", cfg.getMinLiquidityUsdt());
    }

    @Override
    protected Map<String, Object> resolveParams(Map<String, Object> requestParams) {
        var cfg = appProperties.getAnalysis().getAltcoinPumpAlert();
        return createParams("days", getIntParam(requestParams, "days", cfg.getDays()),
                "minScore", getIntParam(requestParams, "minScore", cfg.getMinScore()),
                "maxPriceDeclinePercent", getDoubleParam(requestParams, "maxPriceDeclinePercent", cfg.getMaxPriceDeclinePercent()),
                "oiConsecutiveDays", getIntParam(requestParams, "oiConsecutiveDays", cfg.getOiConsecutiveDays()),
                "volumeExpansionRatio", getDoubleParam(requestParams, "volumeExpansionRatio", cfg.getVolumeExpansionRatio()),
                "lowPricePercentile", getDoubleParam(requestParams, "lowPricePercentile", cfg.getLowPricePercentile()),
                "wickBodyRatio", getDoubleParam(requestParams, "wickBodyRatio", cfg.getWickBodyRatio()),
                "silentBuyerRatio", getDoubleParam(requestParams, "silentBuyerRatio", cfg.getSilentBuyerRatio()),
                "maxDrawdownPercent", getDoubleParam(requestParams, "maxDrawdownPercent", cfg.getMaxDrawdownPercent()),
                "minLiquidityUsdt", getDoubleParam(requestParams, "minLiquidityUsdt", cfg.getMinLiquidityUsdt()));
    }

    @Override
    public Map<String, Object> getParamSpec() {
        var c = appProperties.getAnalysis().getAltcoinPumpAlert();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("days", Analyzer.param("int", "分析周期(天, 截至最近收盘)", c.getDays()));
        s.put("minScore", Analyzer.param("int", "最低预警评分", c.getMinScore()));
        s.put("maxPriceDeclinePercent", Analyzer.param("double", "最大价格跌幅%(防接飞刀)", c.getMaxPriceDeclinePercent()));
        s.put("oiConsecutiveDays", Analyzer.param("int", "OI连续上涨最少天数", c.getOiConsecutiveDays()));
        s.put("volumeExpansionRatio", Analyzer.param("double", "量能扩张倍数阈值", c.getVolumeExpansionRatio()));
        s.put("lowPricePercentile", Analyzer.param("double", "低价分位数阈值", c.getLowPricePercentile()));
        s.put("wickBodyRatio", Analyzer.param("double", "下影线/实体最小倍数", c.getWickBodyRatio()));
        s.put("silentBuyerRatio", Analyzer.param("double", "吃货比(蓄力期主动买/主动卖或阳量/阴量)阈值", c.getSilentBuyerRatio()));
        s.put("maxDrawdownPercent", Analyzer.param("double", "窗口最大回撤上限%", c.getMaxDrawdownPercent()));
        s.put("minLiquidityUsdt", Analyzer.param("double", "日均成交额下限(USDT, 0=不过滤)", c.getMinLiquidityUsdt()));
        return s;
    }

    @Override
    protected void sortResults(List<AnalysisReport.CoinAnalysis> matched) {
        matched.sort(Comparator.comparingInt((AnalysisReport.CoinAnalysis c) ->
                c.getScore() != null ? c.getScore() : 0).reversed());
    }

    @Override
    protected String buildDescription(Map<String, Object> params) {
        return String.format("数据驱动:吃货比+量能扩张+起爆检测+OI蓄力, 预警评分>=%d的币",
                (int) params.get("minScore"));
    }

    @Override
    protected List<AnalysisReport.CoinAnalysis> doAnalyze(
            Map<String, List<KlineData>> klineMap, Map<String, Object> params) {
        int days = (int) params.get("days");
        List<String> symbols = new ArrayList<>(klineMap.keySet());
        Map<String, List<OpenInterestData>> oiHistoryMap =
                dataFetchService.fetchOpenInterestHistoryBatch(symbols, days + 1);
        return doAnalyzeWithOi(klineMap, oiHistoryMap, params);
    }

    private List<AnalysisReport.CoinAnalysis> doAnalyzeWithOi(
            Map<String, List<KlineData>> klineMap,
            Map<String, List<OpenInterestData>> oiHistoryMap,
            Map<String, Object> params) {
        int days = Math.max(1, (int) params.get("days"));
        int minScore = (int) params.get("minScore");
        double maxPriceDeclinePercent = (double) params.get("maxPriceDeclinePercent");
        int oiConsecutiveDays = (int) params.get("oiConsecutiveDays");
        double volumeExpansionRatio = (double) params.get("volumeExpansionRatio");
        double lowPricePercentile = (double) params.get("lowPricePercentile");
        double wickBodyRatio = (double) params.get("wickBodyRatio");
        double silentBuyerRatioThreshold = (double) params.get("silentBuyerRatio");
        double maxDrawdownPercent = (double) params.get("maxDrawdownPercent");
        double minLiquidityUsdt = getDoubleParam(params, "minLiquidityUsdt", 0.0);

        List<AnalysisReport.CoinAnalysis> matched = new ArrayList<>();

        for (Map.Entry<String, List<KlineData>> entry : klineMap.entrySet()) {
            String symbol = entry.getKey();
            List<KlineData> klines = entry.getValue();
            if (klines.size() < days) continue;

            // === Gate 0: 流动性门槛 ===
            if (minLiquidityUsdt > 0) {
                int liqFrom = Math.max(0, klines.size() - 20);
                double avgLiq = klines.subList(liqFrom, klines.size()).stream()
                        .mapToDouble(KlineData::getQuoteVolume).average().orElse(0);
                if (avgLiq < minLiquidityUsdt) continue;
            }

            List<KlineData> recentKlines = klines.subList(klines.size() - days, klines.size());
            double startPrice = recentKlines.get(0).getOpenPrice();
            double endPrice = recentKlines.get(recentKlines.size() - 1).getClosePrice();
            if (startPrice <= 0) continue;

            // === Gate 1: Price decline filter (only limit downside, trend continuation is valid) ===
            double priceChange = ((endPrice - startPrice) / startPrice) * 100;
            if (priceChange < -maxPriceDeclinePercent) continue;

            // === Gate 2: Drawdown filter (not in free-fall) ===
            // 基准取「窗口内除当日外」的最高价: 当日盘中插针不算回撤
            // (旧实现含当日最高价, 大涨日/长上影会把自己算成回撤而淘汰)
            double priorHigh = recentKlines.subList(0, recentKlines.size() - 1).stream()
                    .mapToDouble(KlineData::getHighPrice).max().orElse(startPrice);
            double drawdown = priorHigh > 0 ? Math.max(0, (priorHigh - endPrice) / priorHigh * 100) : 0;
            if (drawdown > maxDrawdownPercent) continue;

            List<KlineData> historicalKlines = klines.subList(0, klines.size() - days);

            // Pre-compute commonly used values: 蓄力期与最新起爆根严格解耦，避免单根已暴涨大阳线自拉吃货比变成事后追高
            KlineData latest = recentKlines.get(recentKlines.size() - 1);
            List<KlineData> accumKlines = recentKlines.size() > 1
                    ? recentKlines.subList(0, recentKlines.size() - 1) : recentKlines;
            double priorAvgVol = accumKlines.stream().mapToDouble(KlineData::getQuoteVolume).average().orElse(0);
            double volExpansion = priorAvgVol > 0 ? latest.getQuoteVolume() / priorAvgVol : 1.0;
            SilentBuyerResult silentRes = calcSilentBuyerRatio(accumKlines);
            double silentRatio = silentRes.ratio;

            // ========================
            // S — 吃货比 (0-30): 按口径自适应分档（taker_buy_quote 真实主动买卖比分布远窄于阴阳线成交额比）
            // ========================
            int sScore;
            if (silentRes.usedTakerFlow) {
                if (silentRatio >= 1.20) sScore = 30;
                else if (silentRatio >= 1.12) sScore = 25;
                else if (silentRatio >= 1.05) sScore = 20;
                else if (silentRatio >= 1.00) sScore = 10;
                else sScore = 0;
            } else {
                double tier30 = Math.max(2.5, silentBuyerRatioThreshold * 1.9);
                double tier25 = Math.max(2.0, silentBuyerRatioThreshold * 1.5);
                if (silentRatio > tier30) sScore = 30;
                else if (silentRatio >= tier25) sScore = 25;
                else if (silentRatio >= silentBuyerRatioThreshold) sScore = 20;
                else if (silentRatio >= 1.0 && silentBuyerRatioThreshold <= 1.0) sScore = 10;
                else if (silentRatio >= 1.0) sScore = 10;
                else sScore = 0;
            }

            // ========================
            // V — 量能扩张 (0-25): 仅对收阳放量加分，避免放量暴跌阴线拿满量能分
            // ========================
            boolean latestBullish = latest.getClosePrice() > latest.getOpenPrice();
            int vScore;
            if (!latestBullish) {
                vScore = 0;
            } else if (volExpansion >= Math.max(3.0, volumeExpansionRatio * 2.0)) {
                vScore = 25;
            } else if (volExpansion >= Math.max(2.0, volumeExpansionRatio * 1.3)) {
                vScore = 20;
            } else if (volExpansion >= volumeExpansionRatio) {
                vScore = 15;
            } else if (volExpansion >= 1.2) {
                vScore = 8;
            } else {
                vScore = 0;
            }

            // ========================
            // B — 起爆K线 (0-20): 必须收阳，大实体+高收盘+放量 = 临界爆发
            // ========================
            double latestRange = latest.getHighPrice() - latest.getLowPrice();
            double latestBody = Math.abs(latest.getClosePrice() - latest.getOpenPrice());
            double latestClosePos = latestRange > 0
                    ? (latest.getClosePrice() - latest.getLowPrice()) / latestRange : 0;
            double bodyRatio = latestRange > 0 ? latestBody / latestRange : 0;

            int bScore;
            if (!latestBullish) bScore = 0;
            else if (bodyRatio >= 0.5 && latestClosePos >= 0.7 && volExpansion >= 2.0) bScore = 20;
            else if (bodyRatio >= 0.5 && latestClosePos >= 0.6) bScore = 12;
            else if (bodyRatio >= 0.4 && latestClosePos >= 0.5) bScore = 6;
            else bScore = 0;

            // ========================
            // O — OI蓄力 (0-15): 加分项, 数据覆盖有限
            // ========================
            List<OpenInterestData> oiHistory = alignFreshOi(oiHistoryMap.get(symbol), latest.getCloseTime());
            int oScore = calcOiScore(oiHistory, oiConsecutiveDays);

            // ========================
            // P — 价格位置 (0-10): 低位有更多上涨空间
            // ========================
            int pScore = calcPositionScore(historicalKlines, endPrice, lowPricePercentile);

            // ========================
            // W — 下影承接 (0-5): 弱相关, 保留最低权重
            // ========================
            int wickCount = countWicks(recentKlines, wickBodyRatio);
            int wScore = wickCount >= 3 ? 5 : wickCount >= 1 ? 3 : 0;

            int totalScore = Math.min(100, sScore + vScore + bScore + oScore + pScore + wScore);
            if (totalScore < minScore) continue;

            // Collect detail data
            double oiChange = 0;
            int oiConsecutive = 0;
            if (oiHistory != null && oiHistory.size() >= 2) {
                double firstOi = oiHistory.get(0).getOpenInterestValue();
                double lastOi = oiHistory.get(oiHistory.size() - 1).getOpenInterestValue();
                if (firstOi > 0) oiChange = ((lastOi - firstOi) / firstOi) * 100;
                oiConsecutive = countOiConsecutiveRise(oiHistory);
            }

            String pattern = priceChange > 5 ? "趋势延续" : priceChange < -3 ? "超跌反弹" : "蓄力突破";
            double pricePercentile = calcClosePercentile(historicalKlines, endPrice);

            matched.add(AnalysisReport.CoinAnalysis.builder()
                    .symbol(symbol)
                    .currentPrice(endPrice)
                    .changePercent(priceChange)
                    .score(totalScore)
                    .side("long")
                    .detail(String.format(
                            "预警%d S%d V%d B%d O%d P%d W%d | %s 吃货%.2f 放量%.1fx 起爆[实体%.0f%% 收盘%.0f%%] OI%+.1f%%连增%d天 分位%.0f%% 涨跌%+.1f%% 针%d 回撤%.1f%%",
                            totalScore, sScore, vScore, bScore, oScore, pScore, wScore,
                            pattern, silentRatio, volExpansion,
                            bodyRatio * 100, latestClosePos * 100,
                            oiChange, oiConsecutive, pricePercentile, priceChange, wickCount, drawdown))
                    .build());
        }
        return matched;
    }

    // ========================
    // OI scoring (0-15): bonus, not a gate
    // ========================
    private List<OpenInterestData> alignFreshOi(List<OpenInterestData> oiHistory, long latestCloseTime) {
        if (oiHistory == null || oiHistory.size() < 2) return null;
        long oiTs = oiHistory.get(oiHistory.size() - 1).getTimestamp();
        if (oiTs > 0 && latestCloseTime > 0 && Math.abs(oiTs - latestCloseTime) > DAY_MS / 2) {
            return null;
        }
        return oiHistory;
    }

    private int calcOiScore(List<OpenInterestData> oiHistory, int oiConsecutiveDays) {
        if (oiHistory == null || oiHistory.size() < 2) return 0;
        double firstOi = oiHistory.get(0).getOpenInterestValue();
        double lastOi = oiHistory.get(oiHistory.size() - 1).getOpenInterestValue();
        if (firstOi <= 0) return 0;

        double oiTotalChange = ((lastOi - firstOi) / firstOi) * 100;
        int oiConsecutiveCount = countOiConsecutiveRise(oiHistory);

        int score = 0;
        if (oiConsecutiveCount >= oiConsecutiveDays && oiTotalChange >= 10) score = 15;
        else if (oiConsecutiveCount >= 2 && oiTotalChange >= 5) score = 10;
        else if (oiTotalChange >= 3) score = 5;
        return score;
    }

    private int countOiConsecutiveRise(List<OpenInterestData> oiHistory) {
        int count = 0;
        for (int i = oiHistory.size() - 1; i >= 1; i--) {
            if (oiHistory.get(i).getOpenInterestValue() > oiHistory.get(i - 1).getOpenInterestValue()) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }

    // ========================
    // Position score (0-10): reduced weight
    // ========================
    private int calcPositionScore(List<KlineData> historicalKlines, double currentPrice, double lowPricePercentile) {
        if (historicalKlines.isEmpty()) return 5;
        List<Double> historicalCloses = historicalKlines.stream()
                .map(KlineData::getClosePrice).sorted().toList();
        int index = (int) (historicalCloses.size() * lowPricePercentile / 100);
        double threshold = historicalCloses.get(Math.min(index, historicalCloses.size() - 1));
        if (threshold <= 0) return 5;

        double ratio = currentPrice / threshold;
        if (ratio <= 1.0) return 10;
        if (ratio <= 1.10) return 7;
        if (ratio <= 1.25) return 4;
        return 0;
    }

    // ========================
    // Wick count
    // ========================
    private int countWicks(List<KlineData> klines, double wickBodyRatio) {
        int count = 0;
        for (KlineData k : klines) {
            double lowerWick = Math.min(k.getOpenPrice(), k.getClosePrice()) - k.getLowPrice();
            double body = Math.abs(k.getClosePrice() - k.getOpenPrice());
            if ((body > 0 && lowerWick > body * wickBodyRatio) || (body == 0 && lowerWick > 0)) count++;
        }
        return count;
    }

    private double calcClosePercentile(List<KlineData> historicalKlines, double currentPrice) {
        if (historicalKlines.isEmpty()) return 50.0;
        long leCount = historicalKlines.stream()
                .filter(k -> k.getClosePrice() <= currentPrice)
                .count();
        return leCount * 100.0 / historicalKlines.size();
    }

    private record SilentBuyerResult(double ratio, boolean usedTakerFlow) {
    }

    // ========================
    // Silent buyer ratio (优先采用 taker_buy_quote 真实主动买盘流向，兼容无该字段时的阴阳量回退)
    // ========================
    private SilentBuyerResult calcSilentBuyerRatio(List<KlineData> klines) {
        double takerBuySum = 0, takerSellSum = 0;
        double candleBuySum = 0, candleSellSum = 0;
        int takerBars = 0;
        for (KlineData k : klines) {
            double qv = k.getQuoteVolume();
            if (qv <= 0) continue;
            double takerBuy = parseDoubleSafe(k.getTakerBuyQuoteAssetVolume());
            if (takerBuy > 0 && takerBuy <= qv) {
                takerBuySum += takerBuy;
                takerSellSum += Math.max(0, qv - takerBuy);
                takerBars++;
            }
            if (k.getClosePrice() > k.getOpenPrice()) {
                candleBuySum += qv;
            } else if (k.getClosePrice() < k.getOpenPrice()) {
                candleSellSum += qv;
            } else {
                candleBuySum += qv * 0.5;
                candleSellSum += qv * 0.5;
            }
        }
        if (takerBars > 0 && (takerBuySum > 0 || takerSellSum > 0)) {
            double ratio = takerSellSum > 0 ? takerBuySum / takerSellSum : 10.0;
            return new SilentBuyerResult(ratio, true);
        }
        double ratio = candleSellSum > 0 ? candleBuySum / candleSellSum : (candleBuySum > 0 ? 10.0 : 0);
        return new SilentBuyerResult(ratio, false);
    }

    private static double parseDoubleSafe(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
