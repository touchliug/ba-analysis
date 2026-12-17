package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.KlineData;
import com.ba.analyzer.model.LongShortRatioData;
import com.ba.analyzer.model.OpenInterestData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 启动扫描（四个捕捉器，独立页面，不走分析器框架）。
 *
 * <p>背景: {@link HourlyRiseOiService} 要求「N 根 1h 连阳 + OI 净增」，只能抓到行情中段，
 * 且 OI 是滞后一小时的整点快照。EVAA 那类行情（OI 只 +57%、价格 +510%）用 OI 条件筛，
 * 结构上就会漏掉。这里改用「量能 + 形态 + 持仓结构」四条线：
 *
 * <ul>
 *   <li><b>volume-spike</b> 放量突破: 点火那一根（涨幅 + 量能倍数 + 站上 20 日高）。</li>
 *   <li><b>flag-breakout</b> 高位旗形: 大涨后窄幅横盘，放量突破旗形上沿。</li>
 *   <li><b>pullback-confirm</b> 突破回踩: 脉冲后回踩 38.2%~78.6% 且不破启动前收盘，放量收阳。</li>
 *   <li><b>retail-short</b> 散户空头拥挤: 点火前的观察名单（账户比 ≤0.55 + 大户比 ≥1.3 抬升）。</li>
 * </ul>
 *
 * <p>四个捕捉器共用一次全市场加载（1h + 1d K 线、1h OI、多空比、费率），
 * 结果按 type 分槽缓存在内存，不落库。
 */
@Slf4j
@Service
public class SetupScanService {

    public static final String TYPE_VOLUME_SPIKE = "volume-spike";
    public static final String TYPE_FLAG_BREAKOUT = "flag-breakout";
    public static final String TYPE_PULLBACK_CONFIRM = "pullback-confirm";
    public static final String TYPE_RETAIL_SHORT = "retail-short";

    private static final long HOUR_MS = 3_600_000L;
    private static final long DAY_MS = 86_400_000L;

    /** 1h K 线: 脉冲最多回溯 48 根 + 前置 24 根均量。 */
    private static final int H1_LIMIT = 120;
    /** 1d K 线: 30 日涨幅 + 20 日高。 */
    private static final int D1_LIMIT = 40;
    /** 1h OI: 算 24h 变化。 */
    private static final int OI_LIMIT = 30;
    /** 多空比: 最新值 + 抬升对比。 */
    private static final int LSR_LIMIT = 10;

    /** 最新已收盘 1h 超过 3 小时视为同步滞后。 */
    private static final long KLINE_STALE_MS = 3 * HOUR_MS;
    /** 多空比超过 6 小时视为滞后。 */
    private static final long RATIO_STALE_MS = 6 * HOUR_MS;
    /** OI 整点快照容差。 */
    private static final long OI_TOLERANCE_MS = 90 * 60_000L;

    /** 缓存最长复用 1 小时（与调度周期一致）。 */
    private static final long CACHE_MAX_AGE_MS = 3_600_000L;
    /** 拿不到扫描锁最多等这么久。 */
    private static final long DEFAULT_LOCK_WAIT_MS = 30_000L;

    /** 筛选器定义：type → (标题, 说明)。 */
    public record Def(String type, String title, String desc) {
    }

    public static final List<Def> DEFS = List.of(
            new Def(TYPE_VOLUME_SPIKE, "放量突破",
                    "单根已收盘 1h 涨幅 ≥5% 且成交额 ≥ 前 24 根均量 10 倍，收盘站上 20 日高"),
            new Def(TYPE_FLAG_BREAKOUT, "高位旗形",
                    "30 日涨幅 ≥50% 后横盘 10 根 1h（振幅 ≤8%），放量突破旗形上沿"),
            new Def(TYPE_PULLBACK_CONFIRM, "突破回踩",
                    "48 根内出现过 ≥20% + 10 倍量的脉冲，回踩 38.2%~78.6% 且不破启动前收盘，放量收阳"),
            new Def(TYPE_RETAIL_SHORT, "散户空头拥挤",
                    "散户账户多空比 ≤0.55（≤35% 做多）+ 大户持仓比 ≥1.3 且抬升，等点火")
    );

    /**
     * 命中项。百分比字段是小数（0.6939 = 69.39%），与 AlertService / HourlyRiseOiService 一致；
     * volumeRatio / riskReward 是倍数（189.0 = 189 倍）。
     */
    public record SetupMatch(
            String symbol,
            double price,
            /** 触发根涨幅（1h close/open）。 */
            double changePercent,
            /** 前置涨幅（旗形用 30 日，其余为 0）。 */
            double priorGainPercent,
            /** 触发根成交额 / 基准均量。 */
            double volumeRatio,
            /** volume-spike 为 0；flag 为旗形振幅；pullback 为回踩比例。 */
            double rangePercent,
            /** 关键位：20 日高 / 旗形上沿 / 脉冲高点 / 0。 */
            double breakoutPrice,
            double stopPrice,
            double targetPrice,
            double riskReward,
            /** OI 24h 变化（仅 retail-short 计算，其余为 0）。 */
            double oiChange24h,
            /** 散户账户多空比（仅 retail-short）。 */
            double retailRatio,
            /** 大户持仓多空比（仅 retail-short）。 */
            double topPositionRatio,
            /** 资金费率（小数，0.0001 = 0.01%）。 */
            double fundingRate,
            double quoteVolume24h,
            long triggerTime,
            int windowBars,
            String note) {
    }

    /** 一次扫描的完整结果。 */
    public record ScanResult(long scannedAt, String type, int totalSymbols, int matchedCount,
                             List<SetupMatch> matches) {
    }

    /** 扫描正在进行且没有可用缓存时抛出，由 Controller 映射为 503。 */
    public static class ScanBusyException extends RuntimeException {
        public ScanBusyException() {
            super("setup scan is already running");
        }
    }

    private final DataFetchService dataFetchService;
    private final SymbolService symbolService;
    private final AppProperties props;
    private final WorkflowConfluenceService workflowConfluenceService;
    private final long lockWaitMs;
    private final java.util.function.LongSupplier clock;

    private final Map<String, ScanResult> slots = new ConcurrentHashMap<>();
    private final ReentrantLock scanLock = new ReentrantLock();
    /** 已完成的整轮扫描次数，用于合并并发刷新。 */
    private volatile long scanCount;
    /** 底部平地首爆候选（不强制要求突破 20 日高点，供突发异动快报使用）。 */
    private volatile List<SetupMatch> lastSuddenSurgeCandidates = List.of();

    @Autowired
    public SetupScanService(DataFetchService dataFetchService, SymbolService symbolService,
                            AppProperties props,
                            ObjectProvider<WorkflowConfluenceService> workflowConfluenceProvider) {
        this(dataFetchService, symbolService, props,
                workflowConfluenceProvider == null ? null : workflowConfluenceProvider.getIfAvailable(),
                DEFAULT_LOCK_WAIT_MS, System::currentTimeMillis);
    }

    /** 供测试注入锁等待时长与时钟（生产用上面的四参构造器）。 */
    SetupScanService(DataFetchService dataFetchService, SymbolService symbolService,
                     AppProperties props, long lockWaitMs, java.util.function.LongSupplier clock) {
        this(dataFetchService, symbolService, props, null, lockWaitMs, clock);
    }

    SetupScanService(DataFetchService dataFetchService, SymbolService symbolService,
                     AppProperties props, WorkflowConfluenceService workflowConfluenceService,
                     long lockWaitMs, java.util.function.LongSupplier clock) {
        this.dataFetchService = dataFetchService;
        this.symbolService = symbolService;
        this.props = props;
        this.workflowConfluenceService = workflowConfluenceService;
        this.lockWaitMs = lockWaitMs;
        this.clock = clock;
    }

    /** 空值/未知 type 归一化；未知 type 抛 IllegalArgumentException（Controller 映射 400）。 */
    public static String normalizeType(String type) {
        if (type == null || type.isBlank()) return TYPE_VOLUME_SPIKE;
        String t = type.trim().toLowerCase(Locale.ROOT);
        for (Def d : DEFS) {
            if (d.type().equals(t)) return t;
        }
        throw new IllegalArgumentException("unknown setup scan type: " + type);
    }

    /**
     * 取结果：{@code refresh=false} 且有缓存时直接返回（页面轮询路径，不取锁）；
     * 否则取扫描锁，等锁期间如果有人刚扫完（完成计数变了）就直接复用。
     */
    public ScanResult getLatest(String type, boolean refresh) {
        String t = normalizeType(type);
        long now = clock.getAsLong();
        ScanResult cached = slots.get(t);
        if (!refresh && cached != null && now - cached.scannedAt() < CACHE_MAX_AGE_MS) return cached;

        long seen = scanCount;
        boolean locked;
        try {
            locked = scanLock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ScanBusyException();
        }
        if (!locked) {
            if (cached != null) return cached;
            throw new ScanBusyException();
        }
        try {
            if (scanCount > seen) {
                ScanResult again = slots.get(t);
                if (again != null) return again;
            }
            return doScanAll().getOrDefault(t,
                    new ScanResult(clock.getAsLong(), t, 0, 0, List.of()));
        } finally {
            scanLock.unlock();
        }
    }

    /** 立即整轮扫描并写入四个缓存槽（调度器走这里，不做缓存判断）。 */
    public Map<String, ScanResult> scanAll() {
        scanLock.lock();
        try {
            return doScanAll();
        } finally {
            scanLock.unlock();
        }
    }

    /** 返回最近一次扫描捕捉到的平地突发暴涨候选（不要求已突破 20 日高点）。 */
    public List<SetupMatch> getLastSuddenSurgeCandidates() {
        return lastSuddenSurgeCandidates;
    }

    /** 无锁读取当前内存缓存快照（不触发扫描、不阻塞，供工作流总览页使用）。 */
    public ScanResult peekCached(String type) {
        return slots.get(normalizeType(type));
    }

    /**
     * 读取指定类型当前内存缓存中的命中币种集合（纯内存 O(1) 读取，不触发扫描、不取锁，供跨策略共振打标使用）。
     * 缓存过期（超过 2 小时）或未扫描过时返回空集合。
     */
    public Set<String> getCachedMatchedSymbols(String type) {
        if (type == null || type.isBlank()) return Set.of();
        ScanResult cached = slots.get(type);
        if (cached == null || cached.matches().isEmpty()) return Set.of();
        if (clock.getAsLong() - cached.scannedAt() > 2 * CACHE_MAX_AGE_MS) return Set.of();
        Set<String> set = new HashSet<>(cached.matches().size() * 2);
        for (SetupMatch m : cached.matches()) {
            set.add(m.symbol());
        }
        return set;
    }

    // ======================== 扫描主体 ========================

    private Map<String, ScanResult> doScanAll() {
        long startedAt = clock.getAsLong();
        List<String> symbols = symbolService.getSymbolNames();
        if (symbols == null || symbols.isEmpty()) {
            Map<String, ScanResult> empty = new LinkedHashMap<>();
            for (Def d : DEFS) {
                empty.put(d.type(), new ScanResult(startedAt, d.type(), 0, 0, List.of()));
            }
            slots.putAll(empty);
            scanCount++;
            log.warn("setup scan: no symbols (sync service may not have run yet)");
            return empty;
        }

        AppProperties.SetupScanConfig cfg = props.getSetupScan();

        Map<String, List<KlineData>> h1Raw = nullToEmpty(dataFetchService.fetchKlines(symbols, "1h", H1_LIMIT));
        Map<String, List<KlineData>> d1Raw = nullToEmpty(dataFetchService.fetchKlines(symbols, "1d", D1_LIMIT));
        Map<String, List<OpenInterestData>> oiRaw =
                nullToEmpty(dataFetchService.fetchOpenInterestHistoryBatch(symbols, "1h", OI_LIMIT));
        Map<String, List<LongShortRatioData>> retailRaw = nullToEmpty(
                dataFetchService.getLongShortRatioBatch(symbols, "GLOBAL_ACCOUNT", "1h", LSR_LIMIT));
        Map<String, List<LongShortRatioData>> topRaw = nullToEmpty(
                dataFetchService.getLongShortRatioBatch(symbols, "TOP_POSITION", "1h", LSR_LIMIT));
        Map<String, Double> funding = dataFetchService.getLastFundingRates();
        if (funding == null) funding = Map.of();

        List<SetupMatch> spikes = new ArrayList<>();
        List<SetupMatch> flags = new ArrayList<>();
        List<SetupMatch> pullbacks = new ArrayList<>();
        List<SetupMatch> retails = new ArrayList<>();
        List<SetupMatch> suddenSurges = new ArrayList<>();

        double btc1hChg = Double.NaN;
        double btc24hChg = Double.NaN;
        List<KlineData> btcH1 = closedOnly(h1Raw.get("BTCUSDT"), startedAt);
        if (!btcH1.isEmpty()) {
            KlineData btcLast = btcH1.get(btcH1.size() - 1);
            if (btcLast.getOpenPrice() > 0 && startedAt - btcLast.getCloseTime() <= KLINE_STALE_MS) {
                btc1hChg = btcLast.getClosePrice() / btcLast.getOpenPrice() - 1;
                if (btcH1.size() >= 25) {
                    double btc24Open = btcH1.get(btcH1.size() - 25).getClosePrice();
                    if (btc24Open > 0) btc24hChg = btcLast.getClosePrice() / btc24Open - 1;
                }
            }
        }
        boolean btcCrash = (Double.isFinite(btc1hChg) && btc1hChg <= -0.025)
                || (Double.isFinite(btc24hChg) && btc24hChg <= -0.06);

        for (Map.Entry<String, List<KlineData>> entry : h1Raw.entrySet()) {
            String symbol = entry.getKey();
            List<KlineData> h1 = closedOnly(entry.getValue(), startedAt);
            if (h1.isEmpty()) continue;
            if (startedAt - h1.get(h1.size() - 1).getCloseTime() > KLINE_STALE_MS) continue;

            double qv24 = quoteVolume24h(h1);
            if (qv24 < cfg.getLiquidity().getMinQuoteVolume24h()) continue;

            Ctx ctx = new Ctx(symbol, h1, closedOnly(d1Raw.get(symbol), startedAt),
                    orEmpty(oiRaw.get(symbol)), orEmpty(retailRaw.get(symbol)),
                    orEmpty(topRaw.get(symbol)), funding.getOrDefault(symbol, 0.0),
                    qv24, startedAt, btc1hChg, btcCrash);
            try {
                addIfPresent(spikes, detectVolumeSpike(ctx, cfg.getVolumeSpike()));
                addIfPresent(suddenSurges, detectSuddenSurge(ctx, cfg.getVolumeSpike(), cfg.getSuddenSurge()));
                addIfPresent(flags, detectFlagBreakout(ctx, cfg.getFlagBreakout()));
                addIfPresent(pullbacks, detectPullbackConfirm(ctx, cfg.getPullbackConfirm()));
                addIfPresent(retails, detectRetailShort(ctx, cfg.getRetailShort()));
            } catch (RuntimeException e) {
                log.debug("setup scan: skip {} ({})", symbol, e.toString());
            }
        }

        // 跨捕捉器 + 日线潜伏池共振打标: 同时命中日线潜伏池(底部吸筹/持仓背离)或散户空头拥挤的启动信号置顶标红
        Set<String> crowdedShorts = new HashSet<>(retails.size() * 2);
        for (SetupMatch r : retails) crowdedShorts.add(r.symbol());
        if (workflowConfluenceService != null) {
            workflowConfluenceService.recordRetailShortMatches(retails);
        }
        spikes = tagConfluence(spikes, crowdedShorts, workflowConfluenceService);
        flags = tagConfluence(flags, crowdedShorts, workflowConfluenceService);
        pullbacks = tagConfluence(pullbacks, crowdedShorts, workflowConfluenceService);

        Comparator<SetupMatch> confluenceFirst = Comparator.comparingInt(
                m -> m.note() != null && m.note().startsWith("[🔥") ? 0 : 1);

        spikes.sort(confluenceFirst
                .thenComparing(Comparator.comparingDouble(SetupMatch::volumeRatio).reversed())
                .thenComparing(Comparator.comparingDouble(SetupMatch::changePercent).reversed()));
        flags.sort(confluenceFirst
                .thenComparing(Comparator.comparingDouble(SetupMatch::riskReward).reversed())
                .thenComparing(Comparator.comparingDouble(SetupMatch::priorGainPercent).reversed()));
        pullbacks.sort(confluenceFirst
                .thenComparing(Comparator.comparingDouble(SetupMatch::riskReward).reversed()));
        retails.sort(Comparator.comparingInt((SetupMatch m) -> (m.fundingRate() < 0 && m.oiChange24h() > 0) ? 0 : 1)
                .thenComparingDouble(SetupMatch::retailRatio));

        Map<String, ScanResult> results = new LinkedHashMap<>();
        results.put(TYPE_VOLUME_SPIKE, result(startedAt, TYPE_VOLUME_SPIKE, symbols.size(), spikes));
        results.put(TYPE_FLAG_BREAKOUT, result(startedAt, TYPE_FLAG_BREAKOUT, symbols.size(), flags));
        results.put(TYPE_PULLBACK_CONFIRM,
                result(startedAt, TYPE_PULLBACK_CONFIRM, symbols.size(), pullbacks));
        results.put(TYPE_RETAIL_SHORT, result(startedAt, TYPE_RETAIL_SHORT, symbols.size(), retails));
        slots.putAll(results);
        lastSuddenSurgeCandidates = List.copyOf(suddenSurges);
        scanCount++;

        log.info("setup scan: symbols={} spike={} flag={} pullback={} retailShort={} elapsed={}ms",
                symbols.size(), spikes.size(), flags.size(), pullbacks.size(), retails.size(),
                clock.getAsLong() - startedAt);
        return results;
    }

    private static ScanResult result(long at, String type, int total, List<SetupMatch> matches) {
        return new ScanResult(at, type, total, matches.size(), List.copyOf(matches));
    }

    private static void addIfPresent(List<SetupMatch> out, SetupMatch m) {
        if (m != null) out.add(m);
    }

    // ======================== 捕捉器 1: 放量突破 ========================

    private SetupMatch detectVolumeSpike(Ctx c, AppProperties.VolumeSpikeConfig cfg) {
        List<KlineData> h = c.h1();
        int last = h.size() - 1;
        if (last < cfg.getAvgBars()) return null;

        KlineData trig = h.get(last);
        if (trig.getOpenPrice() <= 0) return null;

        double change = trig.getClosePrice() / trig.getOpenPrice() - 1;
        if (change < cfg.getMinChangePercent() / 100) return null;

        // 过滤冲高回落诱多长上影：要求收盘落在当根振幅上半区
        double trigRange = trig.getHighPrice() - trig.getLowPrice();
        double closePos = trigRange > 0 ? (trig.getClosePrice() - trig.getLowPrice()) / trigRange : 1.0;
        if (cfg.getMinClosePosition() > 0 && closePos < cfg.getMinClosePosition()) return null;

        double avg = avgQuoteVolume(h, last - cfg.getAvgBars(), last);
        if (avg <= 0) return null;
        double mult = trig.getQuoteVolume() / avg;
        if (mult < cfg.getMinVolumeMultiple()) return null;

        // 主动买盘占比校验（有 taker_buy_quote 数据时过滤对倒/冲高出货假放量）
        double takerBuy = parseDoubleSafe(trig.getTakerBuyQuoteAssetVolume());
        double takerRatio = (takerBuy > 0 && trig.getQuoteVolume() > 0 && takerBuy <= trig.getQuoteVolume())
                ? takerBuy / trig.getQuoteVolume() : Double.NaN;
        if (Double.isFinite(takerRatio) && cfg.getMinTakerBuyRatio() > 0 && takerRatio < cfg.getMinTakerBuyRatio()) {
            return null;
        }

        List<KlineData> d = c.d1();
        if (d.size() < cfg.getBreakoutDays()) return null;
        int from = d.size() - cfg.getBreakoutDays();
        double hi = Double.NEGATIVE_INFINITY;
        double lo = Double.POSITIVE_INFINITY;
        for (int i = from; i < d.size(); i++) {
            hi = Math.max(hi, d.get(i).getHighPrice());
            lo = Math.min(lo, d.get(i).getLowPrice());
        }
        double close = trig.getClosePrice();
        if (cfg.isRequireBreakout() && !(close > hi)) return null;
        if (hi <= 0 || lo <= 0 || lo >= hi) return null;

        // 首次突破校验: 触发根开盘价不应早已大幅远离 20 日高，避免把加速末端当成点火第一根
        if (cfg.isRequireBreakout() && cfg.getMaxDistanceAboveBreakoutPercent() > 0
                && trig.getOpenPrice() > hi * (1.0 + cfg.getMaxDistanceAboveBreakoutPercent() / 100.0)) {
            return null;
        }

        double stop = trig.getLowPrice();
        double boxHeight = hi - lo;
        double barMove = Math.max(close - trig.getOpenPrice(), 0);
        // 窄箱体猛烈突破时 close 可能已超过 hi + boxHeight，按突破位与现价较高者向上投射目标价，避免好票盈亏比算成 0
        double target = Math.max(hi + boxHeight, close + Math.max(boxHeight, barMove * 0.5));
        double rr = riskReward(close, stop, target);

        double oiChgRaw = oiChange24h(c.oi(), OI_TOLERANCE_MS);
        double oiChg = Double.isFinite(oiChgRaw) ? oiChgRaw : 0.0;
        String oiNote = Double.isFinite(oiChgRaw) ? String.format(Locale.ROOT, " · OI24h %+.1f%%", oiChgRaw * 100) : "";
        String takerNote = Double.isFinite(takerRatio) ? String.format(Locale.ROOT, " · 买盘 %.0f%%", takerRatio * 100) : "";
        String btcNote = c.btcCrash()
                ? " · ⚠️大盘急跌慎追"
                : (Double.isFinite(c.btc1hChange()) && c.btc1hChange() <= -0.005) ? " · 逆势抗跌" : "";
        String chaseWarn = change >= 0.25 ? " · 追高谨慎" : "";
        String note = String.format(Locale.ROOT,
                "1h %+.1f%% · 量 %.0fx · %s %.4f%s%s%s%s",
                change * 100, mult,
                close > hi ? "破 " + cfg.getBreakoutDays() + " 日高" : "20 日高",
                hi, oiNote, takerNote, btcNote, chaseWarn);
        return new SetupMatch(c.symbol(), close, change, 0, mult, 0, hi, stop, target, rr,
                oiChg, 0, 0, c.funding(), c.quoteVolume24h(), trig.getCloseTime(), 1, note);
    }

    /**
     * 平地突发暴涨检测（供 ⚡突发异动快报 使用）：不强制要求突破 20 日高点，
     * 避免底部深跌后平地拉出 +15%~50% 首根巨量阳线在进入快报前被 20 日高点条件刷掉。
     */
    private SetupMatch detectSuddenSurge(Ctx c,
                                         AppProperties.VolumeSpikeConfig spikeCfg,
                                         AppProperties.SuddenSurgeConfig surgeCfg) {
        if (surgeCfg == null || !surgeCfg.isEnabled()) return null;
        if (c.quoteVolume24h() < surgeCfg.getMinQuoteVolume24h()) return null;
        List<KlineData> h = c.h1();
        int last = h.size() - 1;
        if (last < spikeCfg.getAvgBars()) return null;

        KlineData trig = h.get(last);
        if (trig.getOpenPrice() <= 0) return null;
        double change = trig.getClosePrice() / trig.getOpenPrice() - 1;
        if (change < surgeCfg.getMinChangePercent() / 100.0) return null;

        double trigRange = trig.getHighPrice() - trig.getLowPrice();
        double closePos = trigRange > 0 ? (trig.getClosePrice() - trig.getLowPrice()) / trigRange : 1.0;
        if (spikeCfg.getMinClosePosition() > 0 && closePos < spikeCfg.getMinClosePosition()) return null;

        double avg = avgQuoteVolume(h, last - spikeCfg.getAvgBars(), last);
        if (avg <= 0) return null;
        double mult = trig.getQuoteVolume() / avg;
        if (mult < surgeCfg.getMinVolumeMultiple()) return null;

        double takerBuy = parseDoubleSafe(trig.getTakerBuyQuoteAssetVolume());
        double takerRatio = (takerBuy > 0 && trig.getQuoteVolume() > 0 && takerBuy <= trig.getQuoteVolume())
                ? takerBuy / trig.getQuoteVolume() : Double.NaN;
        if (Double.isFinite(takerRatio) && spikeCfg.getMinTakerBuyRatio() > 0
                && takerRatio < spikeCfg.getMinTakerBuyRatio()) {
            return null;
        }

        double close = trig.getClosePrice();
        double stop = trig.getLowPrice();
        double barMove = Math.max(close - trig.getOpenPrice(), 0);
        double target = close + Math.max(barMove, close * 0.10);
        double rr = riskReward(close, stop, target);

        double oiChgRaw = oiChange24h(c.oi(), OI_TOLERANCE_MS);
        double oiChg = Double.isFinite(oiChgRaw) ? oiChgRaw : 0.0;
        String oiNote = Double.isFinite(oiChgRaw) ? String.format(Locale.ROOT, " · OI24h %+.1f%%", oiChgRaw * 100) : "";
        String takerNote = Double.isFinite(takerRatio) ? String.format(Locale.ROOT, " · 买盘 %.0f%%", takerRatio * 100) : "";
        String btcNote = c.btcCrash()
                ? " · ⚠️大盘急跌慎追"
                : (Double.isFinite(c.btc1hChange()) && c.btc1hChange() <= -0.005) ? " · 逆势抗跌" : "";
        String note = String.format(Locale.ROOT,
                "1h %+.1f%% · 量 %.0fx · 平地首爆%s%s%s",
                change * 100, mult, oiNote, takerNote, btcNote);
        return new SetupMatch(c.symbol(), close, change, 0, mult, 0, close, stop, target, rr,
                oiChg, 0, 0, c.funding(), c.quoteVolume24h(), trig.getCloseTime(), 1, note);
    }

    // ======================== 捕捉器 2: 高位旗形 ========================

    private SetupMatch detectFlagBreakout(Ctx c, AppProperties.FlagBreakoutConfig cfg) {
        List<KlineData> h = c.h1();
        int last = h.size() - 1;
        int flagStart = last - cfg.getFlagBars();
        if (flagStart <= 0) return null;

        KlineData trig = h.get(last);
        if (trig.getOpenPrice() <= 0) return null;
        double flagHigh = Double.NEGATIVE_INFINITY;
        double flagLow = Double.POSITIVE_INFINITY;
        for (int i = flagStart; i < last; i++) {
            flagHigh = Math.max(flagHigh, h.get(i).getHighPrice());
            flagLow = Math.min(flagLow, h.get(i).getLowPrice());
        }
        if (flagLow <= 0 || flagHigh <= flagLow) return null;

        double range = flagHigh / flagLow - 1;
        if (range > cfg.getMaxFlagRangePercent() / 100) return null;
        if (trig.getClosePrice() <= flagHigh) return null;

        double avg = avgQuoteVolume(h, flagStart, last);
        if (avg <= 0) return null;
        double mult = trig.getQuoteVolume() / avg;
        if (mult < cfg.getMinBreakoutVolumeMultiple()) return null;

        // 旗形缩量整理校验: 旗形均量应显著低于旗杆拉升期均量
        if (cfg.getMaxFlagToPoleVolumeRatio() > 0) {
            int poleStart = Math.max(0, flagStart - cfg.getFlagBars());
            double poleAvg = avgQuoteVolume(h, poleStart, flagStart);
            if (poleAvg > 0 && avg > poleAvg * cfg.getMaxFlagToPoleVolumeRatio()) return null;
        }

        List<KlineData> d = c.d1();
        if (d.size() < cfg.getPriorGainDays() + 1) return null;
        int baseIdx = d.size() - 1 - cfg.getPriorGainDays();

        // 找近 priorGainDays 天内的波段最高点及高点之前的波段最低收盘价，避免固定看 30 天前单日收盘漏掉中途挖坑后暴涨的标的
        double peakHigh = flagHigh;
        int dPeakIdx = d.size() - 1;
        double dMaxHigh = Double.NEGATIVE_INFINITY;
        for (int i = baseIdx; i < d.size(); i++) {
            double dh = d.get(i).getHighPrice();
            if (dh >= dMaxHigh) {
                dMaxHigh = dh;
                dPeakIdx = i;
            }
            peakHigh = Math.max(peakHigh, dh);
        }
        boolean h1ExceededDaily = false;
        for (int i = 0; i < last; i++) {
            if (h.get(i).getHighPrice() > peakHigh) {
                peakHigh = h.get(i).getHighPrice();
                h1ExceededDaily = true;
            }
        }
        int lowSearchEnd = h1ExceededDaily ? d.size() - 1 : dPeakIdx;
        double swingLow = Double.POSITIVE_INFINITY;
        for (int i = baseIdx; i <= lowSearchEnd; i++) {
            double dc = d.get(i).getClosePrice();
            if (dc > 0 && dc < swingLow) swingLow = dc;
        }
        if (!Double.isFinite(swingLow) || swingLow <= 0) return null;

        double priorGain = trig.getClosePrice() / swingLow - 1;
        if (priorGain < cfg.getMinPriorGainPercent() / 100) return null;

        // 校验旗形确实挂在波段高位，排除暴跌腰斩后在半山腰横盘的下跌中继
        if (cfg.getMaxPullbackFromPeakPercent() > 0 && peakHigh > 0) {
            double pullbackFromPeak = (peakHigh - flagLow) / peakHigh;
            if (pullbackFromPeak > cfg.getMaxPullbackFromPeakPercent() / 100.0) return null;
        }

        double stop = flagLow;
        double target = flagHigh + (flagHigh - flagLow) * cfg.getTargetFlagHeights();
        double rr = riskReward(trig.getClosePrice(), stop, target);

        String btcWarn = c.btcCrash() ? " · ⚠️大盘急跌慎追" : "";
        String note = String.format(Locale.ROOT,
                "波段 %+.0f%% · 旗形 %dh 振幅 %.1f%% · 破 %.4f · 量 %.1fx%s",
                priorGain * 100, cfg.getFlagBars(), range * 100, flagHigh, mult, btcWarn);
        return new SetupMatch(c.symbol(), trig.getClosePrice(), trig.getClosePrice() / trig.getOpenPrice() - 1,
                priorGain, mult, range, flagHigh, stop, target, rr,
                0, 0, 0, c.funding(), c.quoteVolume24h(), trig.getCloseTime(), cfg.getFlagBars(), note);
    }

    // ======================== 捕捉器 3: 突破回踩 ========================

    private SetupMatch detectPullbackConfirm(Ctx c, AppProperties.PullbackConfirmConfig cfg) {
        List<KlineData> h = c.h1();
        int last = h.size() - 1;
        if (last < cfg.getSpikeLookbackBars() + 1) return null;

        // 1) 在最近 lookback 根里找最近一次脉冲（优先匹配完整连续阳线段，避免把多根主升脉冲截断为单根而污染前 24 根均量基准）
        int from = Math.max(25, last - cfg.getSpikeLookbackBars());
        int maxBars = Math.max(1, cfg.getMaxSpikeBars());
        int spikeStartIdx = -1;
        int spikeEndIdx = -1;
        double spikePeakVol = 0;
        for (int endIdx = last - 1; endIdx >= from; endIdx--) {
            int maxValidLen = 0;
            while (maxValidLen < maxBars) {
                int idx = endIdx - maxValidLen;
                if (idx < 25) break;
                KlineData b = h.get(idx);
                if (b.getOpenPrice() <= 0 || b.getClosePrice() <= b.getOpenPrice()) break;
                maxValidLen++;
            }
            for (int len = maxValidLen; len >= 1; len--) {
                int startIdx = endIdx - len + 1;
                double baseOpen = h.get(startIdx).getOpenPrice();
                double endClose = h.get(endIdx).getClosePrice();
                if ((endClose / baseOpen - 1) * 100 < cfg.getMinSpikeChangePercent()) continue;
                double avg = avgQuoteVolume(h, Math.max(0, startIdx - 24), startIdx);
                if (avg <= 0) continue;
                double runAvgVol = avgQuoteVolume(h, startIdx, endIdx + 1);
                if (runAvgVol / avg < cfg.getMinSpikeVolumeMultiple()) continue;
                double maxVolInRun = 0;
                for (int j = startIdx; j <= endIdx; j++) {
                    maxVolInRun = Math.max(maxVolInRun, h.get(j).getQuoteVolume());
                }
                spikeStartIdx = startIdx;
                spikeEndIdx = endIdx;
                spikePeakVol = maxVolInRun;
                break;
            }
            if (spikeStartIdx >= 0) break;
        }
        if (spikeStartIdx < 0) return null;

        double spikeLow = Double.POSITIVE_INFINITY;
        for (int i = spikeStartIdx; i <= spikeEndIdx; i++) {
            spikeLow = Math.min(spikeLow, h.get(i).getLowPrice());
        }
        double preSpikeClose = h.get(spikeStartIdx - 1).getClosePrice();
        if (!Double.isFinite(spikeLow) || spikeLow <= 0 || preSpikeClose <= 0) return null;

        // 取脉冲起点至确认根之前的完整主升波段最高点（兼容连续多根 1h 拉升后的见顶回踩）
        double waveHigh = h.get(spikeStartIdx).getHighPrice();
        int peakIdx = spikeStartIdx;
        for (int i = spikeStartIdx; i < last; i++) {
            if (h.get(i).getHighPrice() > waveHigh) {
                waveHigh = h.get(i).getHighPrice();
                peakIdx = i;
            }
        }
        if (waveHigh <= spikeLow || peakIdx >= last - 1) return null;

        // 2) 回踩深度 38.2%~78.6%（按波段最高点之后测算），且脉冲后全程不破启动前收盘
        for (int i = spikeEndIdx + 1; i <= last; i++) {
            if (h.get(i).getLowPrice() < preSpikeClose * 0.99) return null;
        }
        double pullbackLow = Double.POSITIVE_INFINITY;
        for (int i = peakIdx + 1; i <= last; i++) {
            pullbackLow = Math.min(pullbackLow, h.get(i).getLowPrice());
        }
        if (!Double.isFinite(pullbackLow)) return null;
        double retrace = (waveHigh - pullbackLow) / (waveHigh - spikeLow);
        if (retrace < cfg.getMinRetrace() || retrace > cfg.getMaxRetrace()) return null;

        // 3) 回踩段缩量（波段见顶后至触发根之前）
        double pullbackAvg = avgQuoteVolume(h, peakIdx + 1, last);
        if (pullbackAvg > 0 && spikePeakVol > 0 && pullbackAvg > spikePeakVol * cfg.getMaxPullbackVolumeRatio()) {
            return null;
        }

        // 4) 确认根：收阳 + 站上上一根高点 + 实体收在上半区(防长上影) + 量能不低于回踩段均量
        KlineData trig = h.get(last);
        if (trig.getOpenPrice() <= 0 || trig.getClosePrice() <= trig.getOpenPrice()) return null;
        if (trig.getClosePrice() <= h.get(last - 1).getHighPrice()) return null;
        double trigRange = trig.getHighPrice() - trig.getLowPrice();
        double trigClosePos = trigRange > 0 ? (trig.getClosePrice() - trig.getLowPrice()) / trigRange : 1.0;
        if (cfg.getMinConfirmClosePosition() > 0 && trigClosePos < cfg.getMinConfirmClosePosition()) return null;

        // 用「回踩段」而不是「最近 6 根」做基准：脉冲根的量会把基准拉高，导致真正确认时反而量比不足
        double prevAvg = avgQuoteVolume(h, Math.max(peakIdx + 1, last - 6), last);
        if (prevAvg > 0 && trig.getQuoteVolume() < prevAvg * cfg.getMinConfirmVolumeRatio()) return null;

        double stop = pullbackLow;
        double target = trig.getClosePrice() < waveHigh
                ? waveHigh
                : trig.getClosePrice() + (waveHigh - pullbackLow);
        double rr = riskReward(trig.getClosePrice(), stop, target);
        if (cfg.getMinRiskReward() > 0 && rr < cfg.getMinRiskReward()) return null;

        String btcWarn = c.btcCrash() ? " · ⚠️大盘急跌慎追" : "";
        String note = String.format(Locale.ROOT,
                "脉冲 %+.0f%% · 回踩 %.1f%% · 确认 %+.1f%% · 缩量 %.0f%%%s",
                (waveHigh / preSpikeClose - 1) * 100,
                retrace * 100,
                (trig.getClosePrice() / trig.getOpenPrice() - 1) * 100,
                spikePeakVol > 0 ? pullbackAvg / spikePeakVol * 100 : 0,
                btcWarn);
        return new SetupMatch(c.symbol(), trig.getClosePrice(),
                trig.getClosePrice() / trig.getOpenPrice() - 1,
                0, trig.getQuoteVolume() / Math.max(prevAvg, 1e-9), retrace,
                waveHigh, stop, target, rr,
                0, 0, 0, c.funding(), c.quoteVolume24h(), trig.getCloseTime(), last - spikeStartIdx, note);
    }

    // ======================== 捕捉器 4: 散户空头拥挤 ========================

    private SetupMatch detectRetailShort(Ctx c, AppProperties.RetailShortConfig cfg) {
        if (c.retail().isEmpty() || c.top().isEmpty()) return null;

        LongShortRatioData retail = c.retail().get(c.retail().size() - 1);
        LongShortRatioData top = c.top().get(c.top().size() - 1);
        if (c.now() - retail.getTimestamp() > RATIO_STALE_MS) return null;
        if (c.now() - top.getTimestamp() > RATIO_STALE_MS) return null;

        double retailRatio = retail.getRatioValue();
        double topRatio = top.getRatioValue();
        if (retailRatio <= 0 || topRatio <= 0) return null;
        if (retailRatio > cfg.getMaxRetailRatio()) return null;
        if (topRatio < cfg.getMinTopPositionRatio()) return null;

        int idx = Math.max(0, c.top().size() - 1 - cfg.getTopRiseLookback());
        double topPrev = c.top().get(idx).getRatioValue();
        if (!(topRatio > topPrev)) return null;

        // 修复原 OI 缺失返回 0 导致静默放行的漏洞: OI 数据不足时直接跳过
        double oiChg = oiChange24h(c.oi(), OI_TOLERANCE_MS);
        if (!Double.isFinite(oiChg)) return null;
        if (oiChg * 100 < cfg.getMinOiChange24hPercent()) return null;

        List<KlineData> h = c.h1();
        KlineData lastBar = h.get(h.size() - 1);
        double close = lastBar.getClosePrice();
        if (close <= 0) return null;
        // 过滤单边阴跌通道（做市商被动网格接多也会推高大户持仓比，必须确认价格未处于持续破位下跌中）
        if (cfg.getMaxPriceDrop24hPercent() > 0 && h.size() >= 25) {
            double base24 = h.get(h.size() - 25).getClosePrice();
            if (base24 > 0 && (close / base24 - 1) * 100 < -cfg.getMaxPriceDrop24hPercent()) {
                return null;
            }
        }
        if (cfg.getMaxPriceDrop6hPercent() > 0 && h.size() >= 7) {
            double base6 = h.get(h.size() - 7).getClosePrice();
            if (base6 > 0 && (close / base6 - 1) * 100 < -cfg.getMaxPriceDrop6hPercent()) {
                return null;
            }
        }

        double longAccountPct = retailRatio / (1 + retailRatio) * 100;

        String note = String.format(Locale.ROOT,
                "散户 %.2f（%.0f%% 做多）· 大户 %.2f（%+.2f）· OI 24h %+.1f%% · 费率 %+.4f%%",
                retailRatio, longAccountPct, topRatio, topRatio - topPrev,
                oiChg * 100, c.funding() * 100);
        return new SetupMatch(c.symbol(), lastBar.getClosePrice(), 0, 0, 0, 0, 0, 0, 0, 0,
                oiChg, retailRatio, topRatio, c.funding(), c.quoteVolume24h(),
                retail.getTimestamp(), 0, note);
    }

    // ======================== 工具 ========================

    private record Ctx(String symbol, List<KlineData> h1, List<KlineData> d1,
                       List<OpenInterestData> oi, List<LongShortRatioData> retail,
                       List<LongShortRatioData> top, double funding,
                       double quoteVolume24h, long now, double btc1hChange, boolean btcCrash) {
    }

    private static List<SetupMatch> tagConfluence(List<SetupMatch> list, Set<String> crowdedShorts,
                                                  WorkflowConfluenceService confluenceService) {
        if (list.isEmpty()) return list;
        if (crowdedShorts.isEmpty() && confluenceService == null) return list;
        List<SetupMatch> out = new ArrayList<>(list.size());
        for (SetupMatch m : list) {
            String tag = "";
            if (confluenceService != null) {
                tag = confluenceService.formatLatentConfluenceTag(m.symbol());
            } else if (crowdedShorts.contains(m.symbol())) {
                tag = "🔥共振:空头拥挤";
            }
            if (!tag.isEmpty()) {
                out.add(new SetupMatch(m.symbol(), m.price(), m.changePercent(), m.priorGainPercent(),
                        m.volumeRatio(), m.rangePercent(), m.breakoutPrice(), m.stopPrice(), m.targetPrice(),
                        m.riskReward(), m.oiChange24h(), m.retailRatio(), m.topPositionRatio(),
                        m.fundingRate(), m.quoteVolume24h(), m.triggerTime(), m.windowBars(),
                        "[" + tag + "] " + m.note()));
            } else {
                out.add(m);
            }
        }
        return out;
    }

    /** 目标/止损/现价三者构成的盈亏比；任一无效返回 0。 */
    static double riskReward(double price, double stop, double target) {
        if (price <= 0 || stop <= 0 || target <= 0) return 0;
        double risk = price - stop;
        double reward = target - price;
        if (risk <= 0 || reward <= 0) return 0;
        return reward / risk;
    }

    static List<KlineData> closedOnly(List<KlineData> all, long now) {
        if (all == null || all.isEmpty()) return List.of();
        List<KlineData> out = new ArrayList<>(all.size());
        for (KlineData k : all) {
            if (k.getCloseTime() < now) out.add(k);
        }
        return out;
    }

    /** 最近 24 根已收盘 1h 的成交额合计。 */
    static double quoteVolume24h(List<KlineData> h1) {
        int from = Math.max(0, h1.size() - 24);
        double sum = 0;
        for (int i = from; i < h1.size(); i++) sum += h1.get(i).getQuoteVolume();
        return sum;
    }

    static double avgQuoteVolume(List<KlineData> bars, int fromInclusive, int toExclusive) {
        int from = Math.max(0, fromInclusive);
        int to = Math.min(bars.size(), toExclusive);
        if (to <= from) return 0;
        double sum = 0;
        for (int i = from; i < to; i++) sum += bars.get(i).getQuoteVolume();
        return sum / (to - from);
    }

    /** OI 24h 变化（币本位），端点缺失返回 NaN。 */
    static double oiChange24h(List<OpenInterestData> oi, long tolerance) {
        if (oi == null || oi.size() < 2) return Double.NaN;
        OpenInterestData end = oi.get(oi.size() - 1);
        long target = end.getTimestamp() - DAY_MS;
        OpenInterestData start = null;
        long best = Long.MAX_VALUE;
        for (OpenInterestData o : oi) {
            long diff = Math.abs(o.getTimestamp() - target);
            if (diff <= tolerance && diff < best) {
                best = diff;
                start = o;
            }
        }
        if (start == null) return Double.NaN;
        double s = parseOi(start);
        double e = parseOi(end);
        return s > 0 ? e / s - 1 : Double.NaN;
    }

    private static double parseDoubleSafe(String s) {
        if (s == null || s.isBlank()) return 0;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double parseOi(OpenInterestData oi) {
        String v = oi.getSumOpenInterest();
        if (v == null || v.isBlank()) return 0;
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static <K, V> Map<K, V> nullToEmpty(Map<K, V> map) {
        return map == null ? Map.of() : map;
    }
}
