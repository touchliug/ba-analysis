package com.ba.analyzer.service;

import com.ba.analyzer.model.KlineData;
import com.ba.analyzer.model.LongShortRatioData;
import com.ba.analyzer.model.OpenInterestData;
import com.ba.analyzer.model.PremiumIndexData;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据读取服务 (ba-analysis 专用) —— 只从MySQL读, 绝不访问币安。
 *
 * 数据的拉取与写入由独立的同步服务(ba-sync)负责; 本服务读到什么就分析什么,
 * 读不到(同步服务尚未跑/数据缺失)则返回空, 由调用方自行处理。
 * 分析器现仅消费日线级数据 (日K/日线OI) 与多空比; 5m 日内链路已随
 * 短期急涨/综合评分分析器一并移除。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataFetchService {

    private final JdbcDataStore dataStore;

    private static final long DAY_MS = 86_400_000L;
    private static final long HOUR_MS = 3_600_000L;
    /** 批量 K 线 / OI 缓存有效期 3 分钟: 既覆盖日线批内复用, 也让 :10 hourly-scan 与 :12 setup-scan 复用 1h 数据。 */
    private static final long KLINE_CACHE_TTL_MS = 180_000L;
    private static final long OI_CACHE_TTL_MS = 180_000L;

    /**
     * 按周期缓存最近一次批量 K 线查询。各分析器请求的根数不同, 缓存住"取过的最大根数",
     * 小请求直接切片复用; 1d / 4h / 1h 各自一份, 互不覆盖。
     */
    private record CachedKlines(long at, int fetchedLimit, List<String> symbols,
                                Map<String, List<KlineData>> data) {}

    private record CachedOi(long at, int fetchedLimit, List<String> symbols,
                            Map<String, List<OpenInterestData>> data) {}

    private final Map<String, CachedKlines> klineCaches = new ConcurrentHashMap<>();
    private final Map<String, Object> klineLocks = new ConcurrentHashMap<>();
    private final Map<String, CachedOi> oiCaches = new ConcurrentHashMap<>();
    private final Map<String, Object> oiLocks = new ConcurrentHashMap<>();

    public Map<String, List<KlineData>> fetchDailyKlines(List<String> symbols, int days) {
        return fetchKlines(symbols, "1d", days);
    }

    /** 按周期批量取最近 limit 根 K 线 (1d/1h)，冷加载按周期单飞防击穿。 */
    public Map<String, List<KlineData>> fetchKlines(List<String> symbols, String interval, int limit) {
        if (symbols == null || symbols.isEmpty()) return Map.of();
        long now = System.currentTimeMillis();
        int need = limit + 1;

        CachedKlines c = klineCaches.get(interval);
        if (c != null && now - c.at() < KLINE_CACHE_TTL_MS
                && c.fetchedLimit() >= need && c.symbols().equals(symbols)) {
            return trimKlinesByPeriod(c.data(), limit);
        }

        Object lock = klineLocks.computeIfAbsent(interval, k -> new Object());
        synchronized (lock) {
            now = System.currentTimeMillis();
            c = klineCaches.get(interval);
            if (c != null && now - c.at() < KLINE_CACHE_TTL_MS
                    && c.fetchedLimit() >= need && c.symbols().equals(symbols)) {
                return trimKlinesByPeriod(c.data(), limit);
            }

            // 时间下界: 只取需要的区间(多留 10 根余量吸收停牌/缺口), 避免窗口函数扫该币全部历史。
            long since = now - (long) (need + 10) * intervalMillis(interval);
            Map<String, List<KlineData>> stored = dataStore.getKlinesBatch(symbols, interval, need, since);
            if (stored.size() < symbols.size() * 0.9) {
                log.warn("DB has {} klines for only {}/{} symbols; sync service may be behind",
                        interval, stored.size(), symbols.size());
            }
            klineCaches.put(interval, new CachedKlines(System.currentTimeMillis(), need, List.copyOf(symbols), stored));
            return trimKlinesByPeriod(stored, limit);
        }
    }

    public Map<String, List<OpenInterestData>> fetchOpenInterestHistoryBatch(List<String> symbols, int days) {
        return fetchOpenInterestHistoryBatch(symbols, "1d", days);
    }

    /** 按周期批量取 OI (1d/1h)，带 3 分钟单飞缓存避免同批次多分析器重复查库。 */
    public Map<String, List<OpenInterestData>> fetchOpenInterestHistoryBatch(
            List<String> symbols, String period, int limit) {
        if (symbols == null || symbols.isEmpty()) return Map.of();
        long now = System.currentTimeMillis();

        CachedOi c = oiCaches.get(period);
        if (c != null && now - c.at() < OI_CACHE_TTL_MS
                && c.fetchedLimit() >= limit && c.symbols().equals(symbols)) {
            return trimOiByPeriod(c.data(), limit);
        }

        Object lock = oiLocks.computeIfAbsent(period, k -> new Object());
        synchronized (lock) {
            now = System.currentTimeMillis();
            c = oiCaches.get(period);
            if (c != null && now - c.at() < OI_CACHE_TTL_MS
                    && c.fetchedLimit() >= limit && c.symbols().equals(symbols)) {
                return trimOiByPeriod(c.data(), limit);
            }

            // 时间下界: 同 fetchKlines, 只取需要的区间(多留 10 个周期吸收同步缺口),
            // 避免窗口函数物化该币全部 OI 历史 —— 1h OI 每天新增 24 行, 只增不减。
            long since = now - (long) (limit + 10) * intervalMillis(period);
            Map<String, List<OpenInterestData>> stored =
                    dataStore.getOpenInterestBatch(symbols, period, limit, since);
            if (stored.size() < symbols.size() * 0.9) {
                log.warn("DB has {} OI for only {}/{} symbols; sync service may be behind",
                        period, stored.size(), symbols.size());
            }
            oiCaches.put(period, new CachedOi(System.currentTimeMillis(), limit, List.copyOf(symbols), stored));
            return trimOiByPeriod(stored, limit);
        }
    }

    /** 1d / 4h / 1h 周期对应的毫秒数。 */
    public static long intervalMillis(String interval) {
        return switch (interval) {
            case "1d" -> DAY_MS;
            case "4h" -> 4 * HOUR_MS;
            case "1h" -> HOUR_MS;
            default -> throw new IllegalArgumentException("Unsupported interval: " + interval);
        };
    }

    /** 批量读多空比 (供分析器)。带时间下界避免窗口函数全表物化; 覆盖率 <90% 时打 warn。 */
    public Map<String, List<LongShortRatioData>> getLongShortRatioBatch(
            List<String> symbols, String ratioType, String period, int limit) {
        if (symbols == null || symbols.isEmpty()) return Map.of();
        long since = System.currentTimeMillis() - (long) (limit + 10) * intervalMillis(period);
        Map<String, List<LongShortRatioData>> stored =
                dataStore.getLongShortRatioBatch(symbols, ratioType, period, limit, since);
        if (stored.size() < symbols.size() * 0.9) {
            log.warn("DB has {} LSR for only {}/{} symbols; sync service may be behind",
                    ratioType, stored.size(), symbols.size());
        }
        return stored;
    }

    /** 各合约最新资金费率 (premium_index 快照, 小数形式如 0.0001 = 0.01%; 自动剔除滞后 >2h 的陈旧下架合约快照)。 */
    public Map<String, Double> getLastFundingRates() {
        long now = System.currentTimeMillis();
        long maxStaleMs = 2 * HOUR_MS;
        Map<String, Double> rates = new HashMap<>();
        for (PremiumIndexData p : dataStore.getAllPremiumIndex()) {
            if (p.getSymbol() == null) continue;
            if (p.getTime() > 0 && now - p.getTime() > maxStaleMs) continue;
            rates.put(p.getSymbol(), p.getLastFundingRateNum());
        }
        return rates;
    }

    private Map<String, List<KlineData>> trimKlinesByPeriod(Map<String, List<KlineData>> klineMap, int period) {
        Map<String, List<KlineData>> result = new ConcurrentHashMap<>();
        for (Map.Entry<String, List<KlineData>> entry : klineMap.entrySet()) {
            List<KlineData> klines = entry.getValue();
            if (klines.size() <= period) {
                result.put(entry.getKey(), List.copyOf(klines));
            } else {
                result.put(entry.getKey(), List.copyOf(klines.subList(klines.size() - period, klines.size())));
            }
        }
        return result;
    }

    private Map<String, List<OpenInterestData>> trimOiByPeriod(Map<String, List<OpenInterestData>> oiMap, int period) {
        Map<String, List<OpenInterestData>> result = new ConcurrentHashMap<>();
        for (Map.Entry<String, List<OpenInterestData>> entry : oiMap.entrySet()) {
            List<OpenInterestData> list = entry.getValue();
            if (list.size() <= period) {
                result.put(entry.getKey(), List.copyOf(list));
            } else {
                result.put(entry.getKey(), List.copyOf(list.subList(list.size() - period, list.size())));
            }
        }
        return result;
    }
}
