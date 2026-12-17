package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.KlineData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 盘中 3 分钟平地放量抢跑监控服务。
 *
 * <p>配合 {@code ba-sync} 每 3 分钟刷新的未收盘 {@code 1h} K 线（含实时价格、成交额与主动买盘），
 * 无需等待整点收盘与 :12 启动扫描，在起爆后 3~5 分钟内即可发现两类信号：
 * <ul>
 *   <li><b>潜伏池重点抢跑（🔥S级盘中抢跑）</b>：已命中 72h 潜伏观察池的币种刚抬头放量，门槛更低、响应最快。</li>
 *   <li><b>陌生币平地首爆（⚡盘中平地首爆）</b>：非潜伏池币种出现剧烈放量拉升，叠加绝对成交额、买盘与防长上影过滤。</li>
 * </ul>
 */
@Slf4j
@Service
public class IntradaySurgeService {

    private static final long HOUR_MS = 3_600_000L;
    private static final int H1_FETCH_LIMIT = 26;
    private static final int MIN_CLOSED_BARS = 12;

    public record SurgeHit(
            String symbol,
            boolean latent,
            String latentTag,
            double price,
            double changePercent,
            double volumeRateMultiple,
            double absVolumeMultiple,
            double liveQuoteVolume,
            double quoteVolume24h,
            double takerBuyRatio,
            double closePosition,
            double riskReward,
            int elapsedMinutes,
            boolean btcCrash,
            String note) {
    }

    private final JdbcDataStore dataStore;
    private final SymbolService symbolService;
    private final AppProperties props;
    private final WorkflowConfluenceService workflowConfluenceService;
    private final LongSupplier clock;
    private final ReentrantLock scanLock = new ReentrantLock();
    private volatile List<SurgeHit> lastHits = List.of();

    @Autowired
    public IntradaySurgeService(JdbcDataStore dataStore,
                                SymbolService symbolService,
                                AppProperties props,
                                ObjectProvider<WorkflowConfluenceService> workflowConfluenceProvider) {
        this(dataStore, symbolService, props,
                workflowConfluenceProvider == null ? null : workflowConfluenceProvider.getIfAvailable(),
                System::currentTimeMillis);
    }

    IntradaySurgeService(JdbcDataStore dataStore,
                         SymbolService symbolService,
                         AppProperties props,
                         WorkflowConfluenceService workflowConfluenceService,
                         LongSupplier clock) {
        this.dataStore = dataStore;
        this.symbolService = symbolService;
        this.props = props;
        this.workflowConfluenceService = workflowConfluenceService;
        this.clock = clock;
    }

    public List<SurgeHit> getLastHits() {
        return lastHits;
    }

    /** 扫描全市场当前未收盘 1h K 线，返回按优先级排序的盘中抢跑命中列表。 */
    public List<SurgeHit> scan() {
        AppProperties.IntradaySurgeConfig cfg = props.getIntradaySurge();
        if (cfg == null || !cfg.isEnabled()) return List.of();
        if (!scanLock.tryLock()) {
            log.debug("intraday-surge scan already running, skipping overlapping tick");
            return List.of();
        }
        try {
            return doScan(cfg);
        } finally {
            scanLock.unlock();
        }
    }

    private List<SurgeHit> doScan(AppProperties.IntradaySurgeConfig cfg) {
        long now = clock.getAsLong();
        List<String> symbols = symbolService.getSymbolNames();
        if (symbols == null || symbols.isEmpty()) return List.of();

        long since = now - 36L * HOUR_MS;
        Map<String, List<KlineData>> h1Map = dataStore.getKlinesBatch(symbols, "1h", H1_FETCH_LIMIT, since);
        if (h1Map == null || h1Map.isEmpty()) return List.of();

        BtcContext btc = computeBtcContext(h1Map.get("BTCUSDT"), now);

        List<SurgeHit> hits = new ArrayList<>();
        for (Map.Entry<String, List<KlineData>> entry : h1Map.entrySet()) {
            String symbol = entry.getKey();
            SurgeHit hit = evaluateSymbol(symbol, entry.getValue(), now, cfg, btc);
            if (hit != null) hits.add(hit);
        }

        hits.sort(Comparator.comparingInt((SurgeHit h) -> h.latent() ? 0 : 1)
                .thenComparing(Comparator.comparingDouble(SurgeHit::volumeRateMultiple).reversed())
                .thenComparing(Comparator.comparingDouble(SurgeHit::changePercent).reversed()));

        lastHits = List.copyOf(hits);
        if (!hits.isEmpty()) {
            long latentCount = hits.stream().filter(SurgeHit::latent).count();
            log.info("intraday-surge scan: symbols={} hits={} (latent={} surge={}) elapsed={}ms",
                    symbols.size(), hits.size(), latentCount, hits.size() - latentCount,
                    clock.getAsLong() - now);
        } else {
            log.debug("intraday-surge scan: symbols={} hits=0 elapsed={}ms",
                    symbols.size(), clock.getAsLong() - now);
        }
        return lastHits;
    }

    private SurgeHit evaluateSymbol(String symbol, List<KlineData> bars, long now,
                                    AppProperties.IntradaySurgeConfig cfg, BtcContext btc) {
        if (bars == null || bars.size() < MIN_CLOSED_BARS + 1) return null;

        KlineData live = null;
        List<KlineData> closed = new ArrayList<>(bars.size());
        for (KlineData k : bars) {
            if (k.getCloseTime() < now) {
                closed.add(k);
            } else if (k.getOpenTime() <= now && k.getCloseTime() >= now) {
                live = k;
            }
        }
        if (live == null || closed.size() < MIN_CLOSED_BARS) return null;

        long elapsedMs = now - live.getOpenTime();
        int minElapsedMin = Math.max(1, cfg.getMinElapsedMinutes());
        if (elapsedMs < minElapsedMin * 60_000L) return null;
        double elapsedMin = Math.min(60.0, elapsedMs / 60_000.0);

        double open = live.getOpenPrice();
        double close = live.getClosePrice();
        if (open <= 0 || close <= open) return null;
        double change = close / open - 1.0;

        int baseFrom = Math.max(0, closed.size() - 24);
        double baseSum = 0;
        int baseCount = closed.size() - baseFrom;
        for (int i = baseFrom; i < closed.size(); i++) {
            baseSum += closed.get(i).getQuoteVolume();
        }
        double avg1h = baseCount > 0 ? baseSum / baseCount : 0;
        if (avg1h <= 0) return null;

        double liveVol = live.getQuoteVolume();
        if (liveVol <= 0) return null;

        int qv24From = Math.max(0, closed.size() - 23);
        double qv24 = liveVol;
        for (int i = qv24From; i < closed.size(); i++) {
            qv24 += closed.get(i).getQuoteVolume();
        }

        double absVolMult = liveVol / avg1h;
        double volRateMult = (liveVol / elapsedMin * 60.0) / avg1h;

        double range = live.getHighPrice() - live.getLowPrice();
        double closePos = range > 0 ? (close - live.getLowPrice()) / range : 1.0;
        if (cfg.getMinClosePosition() > 0 && closePos < cfg.getMinClosePosition()) return null;

        double takerBuy = parseDoubleSafe(live.getTakerBuyQuoteAssetVolume());
        double takerRatio = (takerBuy > 0 && takerBuy <= liveVol) ? takerBuy / liveVol : Double.NaN;
        if (Double.isFinite(takerRatio) && cfg.getMinTakerBuyRatio() > 0
                && takerRatio < cfg.getMinTakerBuyRatio()) {
            return null;
        }

        String latentTag = workflowConfluenceService != null
                ? workflowConfluenceService.formatLatentConfluenceTag(symbol) : "";
        boolean latent = !latentTag.isEmpty();

        if (latent) {
            if (change < cfg.getLatentMinChangePercent() / 100.0) return null;
            if (volRateMult < cfg.getLatentMinVolumeRateMultiple()) return null;
            if (absVolMult < cfg.getLatentMinAbsoluteVolumeMultiple()) return null;
            if (liveVol < cfg.getLatentMinLiveQuoteVolume()) return null;
        } else {
            if (qv24 < cfg.getMinQuoteVolume24h()) return null;
            if (change < cfg.getMinChangePercent() / 100.0) return null;
            if (volRateMult < cfg.getMinVolumeRateMultiple()) return null;
            if (absVolMult < cfg.getMinAbsoluteVolumeMultiple()) return null;
            if (liveVol < cfg.getMinLiveQuoteVolume()) return null;
        }

        double stop = live.getLowPrice();
        double barMove = Math.max(close - open, 0);
        double target = close + Math.max(barMove, close * 0.08);
        double rr = SetupScanService.riskReward(close, stop, target);

        String takerNote = Double.isFinite(takerRatio)
                ? String.format(Locale.ROOT, " · 买盘 %.0f%%", takerRatio * 100) : "";
        String btcNote = btc.crash()
                ? " · ⚠️大盘急跌慎追"
                : (Double.isFinite(btc.chg1h()) && btc.chg1h() <= -0.005) ? " · 逆势抗跌" : "";
        int elapsedInt = Math.max(1, (int) Math.round(elapsedMin));
        String note = String.format(Locale.ROOT,
                "盘中%d分 %+.1f%% · 量速 %.0fx(已成交%.1fx/24h均量, %.0f万U)%s%s",
                elapsedInt, change * 100, volRateMult, absVolMult, liveVol / 10_000.0,
                takerNote, btcNote);

        return new SurgeHit(symbol, latent, latentTag, close, change, volRateMult, absVolMult,
                liveVol, qv24, Double.isFinite(takerRatio) ? takerRatio : 0.0, closePos,
                rr, elapsedInt, btc.crash(), note);
    }

    private record BtcContext(double chg1h, boolean crash) {
    }

    private static BtcContext computeBtcContext(List<KlineData> btcBars, long now) {
        if (btcBars == null || btcBars.isEmpty()) return new BtcContext(Double.NaN, false);
        KlineData latest = btcBars.get(btcBars.size() - 1);
        if (latest.getOpenPrice() <= 0 || now - latest.getOpenTime() > 3 * HOUR_MS) {
            return new BtcContext(Double.NaN, false);
        }
        double chg1h = latest.getClosePrice() / latest.getOpenPrice() - 1.0;
        double chg24h = Double.NaN;
        if (btcBars.size() >= 25) {
            double base24 = btcBars.get(btcBars.size() - 25).getClosePrice();
            if (base24 > 0) chg24h = latest.getClosePrice() / base24 - 1.0;
        }
        boolean crash = (Double.isFinite(chg1h) && chg1h <= -0.025)
                || (Double.isFinite(chg24h) && chg24h <= -0.06);
        return new BtcContext(chg1h, crash);
    }

    private static double parseDoubleSafe(String s) {
        if (s == null || s.isBlank()) return 0;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
