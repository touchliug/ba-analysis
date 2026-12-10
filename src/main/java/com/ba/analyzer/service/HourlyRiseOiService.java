package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.KlineData;
import com.ba.analyzer.model.OpenInterestData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 小时连涨 + OI 净增扫描（独立页面，不走分析器框架）。
 *
 * <p>口径：最近 N 根<strong>已收盘</strong> 1h K 线全部 {@code close > open}，且同一窗口内
 * {@code sum_open_interest}（币本位数量）净增。允许中间回落，只看区间两端。
 *
 * <p>只读 MySQL（经 {@link DataFetchService}），结果按 periods 分槽缓存在内存，不落库。
 */
@Slf4j
@Service
public class HourlyRiseOiService {

    public static final int MIN_PERIODS = 2;
    public static final int MAX_PERIODS = 24;

    private static final long HOUR_MS = 3_600_000L;
    /** OI 端点容差：OI 是整点快照，窗口端点是 :59:59.999。 */
    private static final long OI_TOLERANCE_MS = 30 * 60_000L;
    /** 端口点退化时，距窗口结束最远允许 2 小时。 */
    private static final long OI_FALLBACK_MAX_MS = 2 * HOUR_MS;
    /** 退化端点至少要覆盖 2 小时，否则不算「窗口净增」。 */
    private static final long OI_MIN_SPAN_MS = 2 * HOUR_MS;
    /** 最新已收盘 K 线超过 2 小时视为同步滞后。 */
    private static final long KLINE_STALE_MS = 2 * HOUR_MS;
    /** 多取一些根，用于 24h 成交额与停牌缺口。 */
    private static final int EXTRA_BARS = 20;
    /** 拿不到扫描锁最多等这么久（首扫实测 ~12.5s，10s 会让第二个请求误报 503）。 */
    private static final long DEFAULT_LOCK_WAIT_MS = 30_000L;
    /** 缓存最长复用 1 小时：调度器只刷配置的 periods，其他周期的槽靠这里兜底。 */
    private static final long CACHE_MAX_AGE_MS = 3_600_000L;

    /** 命中项。百分比字段是小数（0.0412 = 4.12%），与 AlertService 一致。 */
    public record Match(String symbol, double price, double priceChangePercent,
                        double oiChangePercent, int periods, long windowStart,
                        long windowEnd, long oiStartTime, long oiEndTime,
                        double quoteVolume24h, double excessOverBtcPercent,
                        double fundingRate, String confluenceTag) {
    }

    /** 一次扫描的完整结果。 */
    public record ScanResult(long scannedAt, int totalSymbols, int matchedCount,
                             int periods, int skippedNoOi, List<Match> matches) {
    }

    /** 扫描正在进行且没有可用缓存时抛出，由 Controller 映射为 503。 */
    public static class ScanBusyException extends RuntimeException {
        public ScanBusyException() {
            super("hourly-rise-oi scan is already running");
        }
    }

    private final DataFetchService dataFetchService;
    private final SymbolService symbolService;
    private final AppProperties appProperties;
    private final WorkflowConfluenceService workflowConfluenceService;
    private final long lockWaitMs;
    private final java.util.function.LongSupplier clock;
    private final Map<Integer, ScanResult> slots = new ConcurrentHashMap<>();
    private final Map<Integer, ReentrantLock> locks = new ConcurrentHashMap<>();
    /** 每个 periods 槽已完成的扫描次数，用于合并并发刷新。 */
    private final Map<Integer, Long> scanCounts = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public HourlyRiseOiService(DataFetchService dataFetchService,
                               SymbolService symbolService,
                               ObjectProvider<AppProperties> appPropertiesProvider,
                               ObjectProvider<WorkflowConfluenceService> workflowConfluenceProvider) {
        this(dataFetchService, symbolService,
                appPropertiesProvider == null ? null : appPropertiesProvider.getIfAvailable(),
                workflowConfluenceProvider == null ? null : workflowConfluenceProvider.getIfAvailable(),
                DEFAULT_LOCK_WAIT_MS, System::currentTimeMillis);
    }

    public HourlyRiseOiService(DataFetchService dataFetchService, SymbolService symbolService) {
        this(dataFetchService, symbolService, null, null, DEFAULT_LOCK_WAIT_MS, System::currentTimeMillis);
    }

    /** 供测试注入锁等待时长与时钟。 */
    HourlyRiseOiService(DataFetchService dataFetchService, SymbolService symbolService,
                        long lockWaitMs, java.util.function.LongSupplier clock) {
        this(dataFetchService, symbolService, null, null, lockWaitMs, clock);
    }

    HourlyRiseOiService(DataFetchService dataFetchService, SymbolService symbolService,
                        AppProperties appProperties, long lockWaitMs,
                        java.util.function.LongSupplier clock) {
        this(dataFetchService, symbolService, appProperties, null, lockWaitMs, clock);
    }

    HourlyRiseOiService(DataFetchService dataFetchService, SymbolService symbolService,
                        AppProperties appProperties, WorkflowConfluenceService workflowConfluenceService,
                        long lockWaitMs, java.util.function.LongSupplier clock) {
        this.dataFetchService = dataFetchService;
        this.symbolService = symbolService;
        this.appProperties = appProperties;
        this.workflowConfluenceService = workflowConfluenceService;
        this.lockWaitMs = lockWaitMs;
        this.clock = clock;
    }

    public static int clampPeriods(int periods) {
        return Math.min(Math.max(periods, MIN_PERIODS), MAX_PERIODS);
    }

    /**
     * 取结果：{@code refresh=false} 且有缓存时直接返回（页面轮询路径，不取锁）；
     * 否则取该 periods 的扫描锁，等锁期间如果有人刚扫完（完成计数变了）就直接复用，
     * 避免缓存过期瞬间多个请求同时打全市场。
     */
    public ScanResult getLatest(int periods, boolean refresh) {
        int n = clampPeriods(periods);
        long now = clock.getAsLong();
        ScanResult cached = slots.get(n);
        // 缓存超过 1 小时就重扫：调度器只刷配置的 periods，用户切到 5/6 小时时这些槽也要更新
        if (!refresh && cached != null && now - cached.scannedAt() < CACHE_MAX_AGE_MS) return cached;

        // 用「完成计数」而不是时间戳判重：毫秒级时钟精度会让连续两次 refresh 被误合并
        long seen = scanCounts.getOrDefault(n, 0L);
        ReentrantLock lock = locks.computeIfAbsent(n, k -> new ReentrantLock());
        boolean locked;
        try {
            locked = lock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ScanBusyException();
        }
        if (!locked) {
            if (cached != null) return cached;
            throw new ScanBusyException();
        }
        try {
            if (scanCounts.getOrDefault(n, 0L) > seen) {
                ScanResult again = slots.get(n);
                if (again != null) return again;
            }
            return doScan(n);
        } finally {
            lock.unlock();
        }
    }

    /** 立即扫描并写入缓存槽（调度器走这里，同样获取该 periods 槽的扫描锁，避免与手动刷新并发打库/竞争写槽）。 */
    public ScanResult scan(int periods) {
        int n = clampPeriods(periods);
        ReentrantLock lock = locks.computeIfAbsent(n, k -> new ReentrantLock());
        lock.lock();
        try {
            return doScan(n);
        } finally {
            lock.unlock();
        }
    }

    private ScanResult doScan(int n) {
        long startedAt = clock.getAsLong();
        List<String> symbols = symbolService.getSymbolNames();
        if (symbols == null || symbols.isEmpty()) {
            ScanResult empty = new ScanResult(startedAt, 0, 0, n, 0, List.of());
            slots.put(n, empty);
            scanCounts.merge(n, 1L, Long::sum);
            log.warn("hourly-rise-oi scan: no symbols (sync service may not have run yet)");
            return empty;
        }

        int limit = Math.max(n + EXTRA_BARS, 24);
        Map<String, List<KlineData>> klineMap = dataFetchService.fetchKlines(symbols, "1h", limit);
        Map<String, List<OpenInterestData>> oiMap =
                dataFetchService.fetchOpenInterestHistoryBatch(symbols, "1h", limit);
        Map<String, Double> fundingMap = dataFetchService.getLastFundingRates();
        if (klineMap == null) klineMap = Map.of();
        if (oiMap == null) oiMap = Map.of();
        if (fundingMap == null) fundingMap = Map.of();

        double btcWindowChange = computeBtcWindowChange(klineMap.get("BTCUSDT"), n, startedAt);

        List<Match> matches = new ArrayList<>();
        int skippedNoOi = 0;

        for (Map.Entry<String, List<KlineData>> entry : klineMap.entrySet()) {
            String symbol = entry.getKey();
            List<KlineData> all = entry.getValue();
            if (all == null || all.isEmpty()) continue;

            List<KlineData> closed = new ArrayList<>();
            for (KlineData k : all) {
                if (k.getCloseTime() < startedAt) closed.add(k);
            }
            if (closed.isEmpty()) continue;
            if (startedAt - closed.get(closed.size() - 1).getCloseTime() > KLINE_STALE_MS) continue;
            if (closed.size() < n) continue;

            List<KlineData> win = closed.subList(closed.size() - n, closed.size());
            boolean allUp = true;
            for (KlineData k : win) {
                if (k.getClosePrice() <= k.getOpenPrice()) {
                    allUp = false;
                    break;
                }
            }
            if (!allUp) continue;

            KlineData first = win.get(0);
            KlineData last = win.get(win.size() - 1);
            long windowStart = first.getOpenTime();
            long windowEnd = last.getCloseTime();

            List<OpenInterestData> oiList = oiMap.getOrDefault(symbol, List.of());
            OpenInterestData oiStart = nearest(oiList, windowStart, OI_TOLERANCE_MS);
            OpenInterestData oiEnd = nearest(oiList, windowEnd, OI_TOLERANCE_MS);
            if (oiEnd == null) {
                oiEnd = latestBetween(oiList, windowStart + OI_MIN_SPAN_MS, startedAt);
                if (oiEnd != null && Math.abs(windowEnd - oiEnd.getTimestamp()) > OI_FALLBACK_MAX_MS) oiEnd = null;
            }
            if (oiStart == null || oiEnd == null || oiEnd.getTimestamp() <= oiStart.getTimestamp()) {
                skippedNoOi++;
                continue;
            }

            double startOi = sumOpenInterest(oiStart);
            double endOi = sumOpenInterest(oiEnd);
            if (startOi <= 0 || endOi <= startOi) continue;
            double oiChange = endOi / startOi - 1;

            double price = last.getClosePrice();
            double firstOpen = first.getOpenPrice();
            double priceChange = firstOpen <= 0 ? 0 : price / firstOpen - 1;
            double excessOverBtc = Double.isFinite(btcWindowChange) ? priceChange - btcWindowChange : priceChange;
            int qvFrom = Math.max(0, closed.size() - 24);
            double quoteVolume24h = 0;
            for (KlineData k : closed.subList(qvFrom, closed.size())) {
                quoteVolume24h += k.getQuoteVolume();
            }

            double minQv = appProperties != null ? appProperties.getHourlyScan().getMinQuoteVolume24h() : 0;
            double minChgPct = appProperties != null ? appProperties.getHourlyScan().getMinPriceChangePercent() : 0;
            double minOiPct = appProperties != null ? appProperties.getHourlyScan().getMinOiChangePercent() : 0;
            double minExcessPct = appProperties != null ? appProperties.getHourlyScan().getMinExcessOverBtcPercent() : 0;
            if (minQv > 0 && quoteVolume24h < minQv) continue;
            if (minChgPct > 0 && priceChange * 100 < minChgPct) continue;
            if (minOiPct > 0 && oiChange * 100 < minOiPct) continue;
            if (minExcessPct > 0 && Double.isFinite(btcWindowChange) && excessOverBtc * 100 < minExcessPct) continue;

            double fundingRate = fundingMap.getOrDefault(symbol, 0.0);
            String confluenceTag = workflowConfluenceService != null
                    ? workflowConfluenceService.formatLatentConfluenceTag(symbol) : "";

            matches.add(new Match(symbol, price, priceChange, oiChange, n,
                    windowStart, windowEnd, oiStart.getTimestamp(), oiEnd.getTimestamp(),
                    quoteVolume24h, excessOverBtc, fundingRate, confluenceTag));
        }

        matches.sort(Comparator.comparingInt((Match m) -> m.confluenceTag().isEmpty() ? 1 : 0)
                .thenComparing(Comparator.comparingDouble(Match::oiChangePercent).reversed())
                .thenComparing(Comparator.comparingDouble(Match::priceChangePercent).reversed()));

        ScanResult result = new ScanResult(startedAt, symbols.size(), matches.size(), n,
                skippedNoOi, List.copyOf(matches));
        slots.put(n, result);
        scanCounts.merge(n, 1L, Long::sum);
        log.info("hourly-rise-oi scan: symbols={} matched={} skippedNoOi={} periods={} elapsed={}ms",
                symbols.size(), matches.size(), skippedNoOi, n, clock.getAsLong() - startedAt);
        return result;
    }

    /** 只解析 sum_open_interest（币数）；空白或非法返回 0，调用方据此跳过。 */
    static double sumOpenInterest(OpenInterestData oi) {
        String v = oi.getSumOpenInterest();
        if (v == null || v.isBlank()) return 0;
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 取时间戳距 target 最近、且不超过 tolerance 的记录；没有则返回 null。 */
    private static OpenInterestData nearest(List<OpenInterestData> oi, long target, long tolerance) {
        OpenInterestData best = null;
        long bestDiff = Long.MAX_VALUE;
        for (OpenInterestData o : oi) {
            long diff = Math.abs(o.getTimestamp() - target);
            if (diff <= tolerance && diff < bestDiff) {
                best = o;
                bestDiff = diff;
            }
        }
        return best;
    }

    /** 取 [minTs, maxTs] 内时间戳最大的记录（结束点还没同步时的退化路径）。 */
    private static OpenInterestData latestBetween(List<OpenInterestData> oi, long minTs, long maxTs) {
        OpenInterestData best = null;
        for (OpenInterestData o : oi) {
            long t = o.getTimestamp();
            if (t >= minTs && t <= maxTs && (best == null || t > best.getTimestamp())) best = o;
        }
        return best;
    }

    private static double computeBtcWindowChange(List<KlineData> btcAll, int n, long startedAt) {
        if (btcAll == null || btcAll.isEmpty()) return Double.NaN;
        List<KlineData> closed = new ArrayList<>();
        for (KlineData k : btcAll) {
            if (k.getCloseTime() < startedAt) closed.add(k);
        }
        if (closed.size() < n) return Double.NaN;
        KlineData last = closed.get(closed.size() - 1);
        if (startedAt - last.getCloseTime() > KLINE_STALE_MS) return Double.NaN;
        KlineData first = closed.get(closed.size() - n);
        if (first.getOpenPrice() <= 0) return Double.NaN;
        return last.getClosePrice() / first.getOpenPrice() - 1;
    }
}
