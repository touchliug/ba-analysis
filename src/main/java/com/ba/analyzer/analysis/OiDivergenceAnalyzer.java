package com.ba.analyzer.analysis;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.AnalysisReport;
import com.ba.analyzer.model.KlineData;
import com.ba.analyzer.model.OpenInterestData;
import com.ba.analyzer.service.DataFetchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 持仓背离 —— 合并原"持仓量连增"与"价涨仓增"。
 *
 * 窗口内持仓量(币本位, 不受价格涨跌影响)明显增加, 而价格涨跌幅有限 = 有资金在建仓但价格还没反映。
 * 方向按价格判断: 价稳/升 → 偏多(多头建仓); 价跌 → 偏空(空头建仓)。
 * 资金费率作为拥挤度参考: 偏多且费率>0.05% 标 [多头拥挤], 偏空且费率<-0.05% 标 [空头拥挤]。
 *
 * 日线OI点时间戳为 UTC 00:00, 即前一日收盘时刻的快照, 与已收盘日K对齐: 取 days+1 个点覆盖 days 个区间。
 */
@Slf4j
@Component
public class OiDivergenceAnalyzer extends AbstractKlineAnalyzer {

    private static final double CROWDED_FUNDING = 0.0005;
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("MM-dd");

    public OiDivergenceAnalyzer(DataFetchService dataFetchService, AppProperties appProperties) {
        super(dataFetchService, appProperties);
    }

    @Override
    public String getName() {
        return "持仓背离";
    }

    @Override
    public String getDescription() {
        return buildDescription(getDefaultParams());
    }

    @Override
    public boolean isEnabled() {
        return appProperties.getAnalysis().getOiDivergence().isEnabled();
    }

    @Override
    protected Map<String, Object> getDefaultParams() {
        var c = appProperties.getAnalysis().getOiDivergence();
        return createParams("days", c.getDays(),
                "minOiRisePercent", c.getMinOiRisePercent(),
                "minOiUpDays", c.getMinOiUpDays(),
                "minPriceChangePercent", c.getMinPriceChangePercent(),
                "maxPriceChangePercent", c.getMaxPriceChangePercent(),
                "maxSingleDayOiShare", c.getMaxSingleDayOiShare(),
                "minLiquidityUsdt", c.getMinLiquidityUsdt());
    }

    @Override
    protected Map<String, Object> resolveParams(Map<String, Object> requestParams) {
        var c = appProperties.getAnalysis().getOiDivergence();
        return createParams("days", getIntParam(requestParams, "days", c.getDays()),
                "minOiRisePercent", getDoubleParam(requestParams, "minOiRisePercent", c.getMinOiRisePercent()),
                "minOiUpDays", getIntParam(requestParams, "minOiUpDays", c.getMinOiUpDays()),
                "minPriceChangePercent", getDoubleParam(requestParams, "minPriceChangePercent", c.getMinPriceChangePercent()),
                "maxPriceChangePercent", getDoubleParam(requestParams, "maxPriceChangePercent", c.getMaxPriceChangePercent()),
                "maxSingleDayOiShare", getDoubleParam(requestParams, "maxSingleDayOiShare", c.getMaxSingleDayOiShare()),
                "minLiquidityUsdt", getDoubleParam(requestParams, "minLiquidityUsdt", c.getMinLiquidityUsdt()));
    }

    @Override
    public Map<String, Object> getParamSpec() {
        var c = appProperties.getAnalysis().getOiDivergence();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("days", Analyzer.param("int", "统计天数", c.getDays()));
        s.put("minOiRisePercent", Analyzer.param("double", "持仓量总增幅下限%(币本位)", c.getMinOiRisePercent()));
        s.put("minOiUpDays", Analyzer.param("int", "持仓量上涨的最少天数", c.getMinOiUpDays()));
        s.put("minPriceChangePercent", Analyzer.param("double", "价格变化下限%(收盘对收盘)", c.getMinPriceChangePercent()));
        s.put("maxPriceChangePercent", Analyzer.param("double", "价格变化上限%", c.getMaxPriceChangePercent()));
        s.put("maxSingleDayOiShare", Analyzer.param("double", "单日增仓占比上限(0-1, 0关闭)", c.getMaxSingleDayOiShare()));
        s.put("minLiquidityUsdt", Analyzer.param("double", "日均成交额下限(USDT, 0关闭)", c.getMinLiquidityUsdt()));
        return s;
    }

    @Override
    protected Map<String, List<KlineData>> fetchData(List<String> symbols, Map<String, Object> params) {
        // 窗口 days 根 + 窗口前基准根 + 当前未收盘根
        return dataFetchService.fetchDailyKlines(symbols, (int) params.get("days") + 2);
    }

    @Override
    protected String buildDescription(Map<String, Object> params) {
        double maxShare = (double) params.get("maxSingleDayOiShare");
        String shareDesc = maxShare > 0
                ? String.format(", 单日增仓占比≤%.0f%%", maxShare * 100)
                : "";
        return String.format("%d天内持仓量增≥%.0f%%(≥%d天增)%s, 价格变化%.0f%%~%.0f%%: 价稳/升偏多, 价跌偏空",
                (int) params.get("days"), (double) params.get("minOiRisePercent"), (int) params.get("minOiUpDays"),
                shareDesc,
                (double) params.get("minPriceChangePercent"), (double) params.get("maxPriceChangePercent"));
    }

    @Override
    protected List<AnalysisReport.CoinAnalysis> doAnalyze(
            Map<String, List<KlineData>> klineMap, Map<String, Object> params) {
        int days = Math.max(1, (int) params.get("days"));
        double minOiRise = (double) params.get("minOiRisePercent");
        int minOiUpDays = (int) params.get("minOiUpDays");
        double minPriceChange = (double) params.get("minPriceChangePercent");
        double maxPriceChange = (double) params.get("maxPriceChangePercent");
        double minLiquidityUsdt = getDoubleParam(params, "minLiquidityUsdt", 0.0);

        List<String> symbols = new ArrayList<>(klineMap.keySet());
        Map<String, List<OpenInterestData>> oiMap = dataFetchService.fetchOpenInterestHistoryBatch(symbols, days + 1);
        Map<String, Double> funding = dataFetchService.getLastFundingRates();
        List<AnalysisReport.CoinAnalysis> matched = new ArrayList<>();

        for (Map.Entry<String, List<KlineData>> entry : klineMap.entrySet()) {
            String symbol = entry.getKey();
            List<KlineData> klines = entry.getValue();
            if (klines.size() < days + 1) continue;

            if (minLiquidityUsdt > 0) {
                double avgVol = klines.subList(klines.size() - days, klines.size()).stream()
                        .mapToDouble(KlineData::getQuoteVolume).average().orElse(0);
                if (avgVol < minLiquidityUsdt) continue;
            }
            KlineData last = klines.get(klines.size() - 1);
            double basePrice = klines.get(klines.size() - 1 - days).getClosePrice();
            if (basePrice <= 0) continue;
            double priceChange = (last.getClosePrice() / basePrice - 1) * 100;
            if (priceChange < minPriceChange || priceChange > maxPriceChange) continue;

            List<OpenInterestData> oi = oiMap.get(symbol);
            if (oi == null || oi.size() < days + 1) continue;
            oi = oi.subList(oi.size() - days - 1, oi.size());
            // OI 与K线错位超过12小时(某一侧同步滞后1天)则跳过
            long oiTs = oi.get(oi.size() - 1).getTimestamp();
            if (oiTs > 0 && last.getCloseTime() > 0 && Math.abs(oiTs - last.getCloseTime()) > DAY_MS / 2) continue;

            double oiFirst = oi.get(0).getOpenInterestValue();
            double oiLast = oi.get(oi.size() - 1).getOpenInterestValue();
            if (oiFirst <= 0) continue;
            double oiChange = (oiLast / oiFirst - 1) * 100;
            if (oiChange < minOiRise) continue;

            int upDays = 0;
            for (int i = 1; i < oi.size(); i++) {
                if (oi.get(i).getOpenInterestValue() > oi.get(i - 1).getOpenInterestValue()) upDays++;
            }
            if (upDays < minOiUpDays) continue;

            // 单日跳变过滤: 增幅若集中在某一天(爆仓/对锁/一次性建仓), 不算持续建仓。
            double maxSingleDayShare = (double) params.get("maxSingleDayOiShare");
            double maxDayShare = maxSingleDayIncreaseShare(oi);
            if (maxSingleDayShare > 0 && maxDayShare > maxSingleDayShare) continue;

            // 结合窗口内 taker_buy_quote 主动买盘占比辨别"缓跌被动/主动吸筹"与"真偏空建仓"
            double totalQuote = 0;
            double totalTakerBuy = 0;
            for (int i = klines.size() - days; i < klines.size(); i++) {
                KlineData bar = klines.get(i);
                double qv = bar.getQuoteVolume();
                double tb = parseDoubleSafe(bar.getTakerBuyQuoteAssetVolume());
                if (qv > 0 && tb > 0 && tb <= qv) {
                    totalQuote += qv;
                    totalTakerBuy += tb;
                }
            }
            boolean hasTakerFlow = totalQuote > 0 && totalTakerBuy > 0 && totalTakerBuy <= totalQuote;
            double takerBuyRatio = hasTakerFlow ? totalTakerBuy / totalQuote : 0;

            String side;
            String sideLabel;
            if (priceChange >= 0) {
                if (hasTakerFlow && takerBuyRatio < 0.46) {
                    side = "watch";
                    sideLabel = "分歧观察";
                } else {
                    side = "long";
                    sideLabel = "偏多";
                }
            } else if (hasTakerFlow && takerBuyRatio >= 0.52) {
                // 价格微跌但主动买盘显著占优: 庄家压盘吃货/逆势吸筹
                side = "long";
                sideLabel = "偏多·逆势吸筹";
            } else if (hasTakerFlow && takerBuyRatio >= 0.49 && priceChange >= -3.0) {
                side = "watch";
                sideLabel = "分歧观察";
            } else {
                side = "short";
                sideLabel = "偏空";
            }

            Double rate = funding.get(symbol);
            String crowded = "";
            if (rate != null) {
                if ("long".equals(side) && rate > CROWDED_FUNDING) crowded = "[多头拥挤]";
                else if ("short".equals(side) && rate < -CROWDED_FUNDING) crowded = "[空头拥挤]";
            }

            String flowNote = hasTakerFlow ? String.format(" 主动买%.0f%%", takerBuyRatio * 100) : "";

            matched.add(AnalysisReport.CoinAnalysis.builder()
                    .symbol(symbol)
                    .currentPrice(last.getClosePrice())
                    .changePercent(oiChange)
                    .side(side)
                    .detail(String.format("[%s]%s %d天持仓%+.1f%%(%d/%d天增,单日最大占%.0f%%) 价格%+.2f%%%s 费率%s | 截至%s收盘",
                            sideLabel, crowded, days, oiChange, upDays, days, maxDayShare * 100, priceChange,
                            flowNote,
                            rate == null ? "-" : String.format("%+.4f%%", rate * 100),
                            Instant.ofEpochMilli(last.getOpenTime()).atOffset(ZoneOffset.ofHours(8)).format(DATE_FMT)))
                    .build());
        }
        return matched;
    }

    private static double parseDoubleSafe(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 最大单日增仓占全部增仓日合计的比例(0-1)。全为减仓时返回 1, 由调用方与阈值比较时自然过滤。
     */
    static double maxSingleDayIncreaseShare(List<OpenInterestData> oi) {
        double totalUp = 0;
        double maxUp = 0;
        for (int i = 1; i < oi.size(); i++) {
            double delta = oi.get(i).getOpenInterestValue() - oi.get(i - 1).getOpenInterestValue();
            if (delta > 0) {
                totalUp += delta;
                if (delta > maxUp) maxUp = delta;
            }
        }
        return totalUp > 0 ? maxUp / totalUp : 1.0;
    }
}
