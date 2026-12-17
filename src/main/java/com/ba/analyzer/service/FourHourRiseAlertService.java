package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.KlineData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 4 小时 K 线连涨后台监控与邮件告警服务（独立页面，不走分析器框架）。
 *
 * <p>口径：最近 N 根（默认 2）<strong>已收盘</strong> 4h K 线全部 {@code close > open}（严格大于，不设涨幅门槛）。
 * 每 4 小时在 :05 定时扫描一次；命中且当前 4h 收盘窗口尚未发过邮件时，自动汇总为一封 HTML 表格邮件发送。
 */
@Slf4j
@Service
public class FourHourRiseAlertService {

    public static final int MIN_PERIODS = 2;
    public static final int MAX_PERIODS = 10;

    private static final long FOUR_HOUR_MS = 4 * 3_600_000L;
    /** 最新已收盘 4h K 线距今超过 8 小时视为过期/停牌。 */
    private static final long KLINE_STALE_MS = 2 * FOUR_HOUR_MS;
    /** 缓存最长复用 1 小时，且跨越新的 4h 整点边界时立即重扫。 */
    private static final long CACHE_MAX_AGE_MS = 3_600_000L;
    /** 多取 20 根用于统计实际连阳根数 streak，至少取 26 根保证覆盖 24h 成交额（6 根 4h）。 */
    private static final int EXTRA_BARS = 20;
    private static final long DEFAULT_LOCK_WAIT_MS = 30_000L;

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(SHANGHAI);

    /** 命中项。百分比字段是小数（0.085 = +8.50%），与 HourlyRiseOiService / AlertService 一致。 */
    public record Match(
            String symbol,
            double price,
            double windowChangePercent,
            double prevBarChangePercent,
            double lastBarChangePercent,
            int periods,
            int streak,
            double streakChangePercent,
            long windowStart,
            long windowEnd,
            double lastBarQuoteVolume,
            double quoteVolume24h,
            double excessOverBtcPercent,
            double lastBarVolumeRatio,
            String confluenceTag) {
    }

    public record MailStatus(
            boolean enabled,
            boolean configured,
            long lastSentAt,
            long lastEmailedWindowEnd,
            String statusText) {
    }

    public record ScanResult(
            long scannedAt,
            int totalSymbols,
            int matchedCount,
            int periods,
            int configuredPeriods,
            int minPeriods,
            int maxPeriods,
            int skippedStale,
            long windowStart,
            long windowEnd,
            MailStatus mailStatus,
            List<Match> matches) {
    }

    public static class ScanBusyException extends RuntimeException {
        public ScanBusyException() {
            super("four-hour-rise scan is already running");
        }
    }

    private final DataFetchService dataFetchService;
    private final SymbolService symbolService;
    private final EmailNotificationService emailService;
    private final AppProperties appProperties;
    private final SetupScanService setupScanService;
    private final WorkflowConfluenceService workflowConfluenceService;
    private final long lockWaitMs;
    private final LongSupplier clock;

    private final Map<Integer, ScanResult> slots = new ConcurrentHashMap<>();
    private final Map<Integer, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Map<Integer, Long> scanCounts = new ConcurrentHashMap<>();

    private record MailState(long lastEmailedWindowEnd, long lastMailSentAt, String lastMailMessage) {
    }

    private final Object mailLock = new Object();
    private volatile MailState mailState = new MailState(0L, 0L, "");

    @Autowired
    public FourHourRiseAlertService(
            DataFetchService dataFetchService,
            SymbolService symbolService,
            EmailNotificationService emailService,
            AppProperties appProperties,
            ObjectProvider<SetupScanService> setupScanProvider,
            ObjectProvider<WorkflowConfluenceService> workflowConfluenceProvider) {
        this(dataFetchService, symbolService, emailService, appProperties,
                setupScanProvider == null ? null : setupScanProvider.getIfAvailable(),
                workflowConfluenceProvider == null ? null : workflowConfluenceProvider.getIfAvailable(),
                DEFAULT_LOCK_WAIT_MS, System::currentTimeMillis);
    }

    FourHourRiseAlertService(
            DataFetchService dataFetchService,
            SymbolService symbolService,
            EmailNotificationService emailService,
            AppProperties appProperties,
            long lockWaitMs,
            LongSupplier clock) {
        this(dataFetchService, symbolService, emailService, appProperties, null, null, lockWaitMs, clock);
    }

    FourHourRiseAlertService(
            DataFetchService dataFetchService,
            SymbolService symbolService,
            EmailNotificationService emailService,
            AppProperties appProperties,
            SetupScanService setupScanService,
            long lockWaitMs,
            LongSupplier clock) {
        this(dataFetchService, symbolService, emailService, appProperties, setupScanService, null, lockWaitMs, clock);
    }

    FourHourRiseAlertService(
            DataFetchService dataFetchService,
            SymbolService symbolService,
            EmailNotificationService emailService,
            AppProperties appProperties,
            SetupScanService setupScanService,
            WorkflowConfluenceService workflowConfluenceService,
            long lockWaitMs,
            LongSupplier clock) {
        this.dataFetchService = dataFetchService;
        this.symbolService = symbolService;
        this.emailService = emailService;
        this.appProperties = appProperties;
        this.setupScanService = setupScanService;
        this.workflowConfluenceService = workflowConfluenceService;
        this.lockWaitMs = lockWaitMs;
        this.clock = clock;
    }

    public static int clampPeriods(int periods) {
        return Math.min(Math.max(periods, MIN_PERIODS), MAX_PERIODS);
    }

    /** 配置里的默认连涨根数（已 clamp 到合法范围）。 */
    public int configuredPeriods() {
        return clampPeriods(appProperties.getFourHourAlert().getPeriods());
    }

    /** 无锁读取当前内存缓存快照（不触发扫描、不阻塞，供工作流总览页使用）。 */
    public ScanResult peekCached(int periods) {
        ScanResult cached = slots.get(clampPeriods(periods));
        return cached == null ? null : withCurrentMailStatus(cached);
    }

    public ScanResult getLatest(int periods, boolean refresh) {
        int n = clampPeriods(periods);
        long now = clock.getAsLong();
        ScanResult cached = slots.get(n);
        if (!refresh && cached != null && isCacheFresh(cached.scannedAt(), now)) {
            return withCurrentMailStatus(cached);
        }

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
            if (cached != null) return withCurrentMailStatus(cached);
            throw new ScanBusyException();
        }
        try {
            if (scanCounts.getOrDefault(n, 0L) > seen) {
                ScanResult again = slots.get(n);
                if (again != null) return withCurrentMailStatus(again);
            }
            return doScan(n);
        } finally {
            lock.unlock();
        }
    }

    private static boolean isCacheFresh(long scannedAt, long now) {
        if (now - scannedAt >= CACHE_MAX_AGE_MS) return false;
        // 跨越新的 4h 整点边界时强制失效重扫
        return (now / FOUR_HOUR_MS) == (scannedAt / FOUR_HOUR_MS);
    }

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
            ScanResult empty = new ScanResult(
                    startedAt, 0, 0, n, configuredPeriods(), MIN_PERIODS, MAX_PERIODS,
                    0, 0L, 0L, currentMailStatus(), List.of());
            slots.put(n, empty);
            scanCounts.merge(n, 1L, Long::sum);
            log.warn("four-hour-rise scan: no symbols");
            return empty;
        }

        int limit = Math.max(n + EXTRA_BARS, 26);
        Map<String, List<KlineData>> klineMap = dataFetchService.fetchKlines(symbols, "4h", limit);
        if (klineMap == null) klineMap = Map.of();

        List<Match> matches = new ArrayList<>();
        int skippedStale = 0;
        long maxWindowStart = 0L;
        long maxWindowEnd = 0L;

        // 计算 BTC 同窗口 4h 涨跌幅作为大盘基准（用于过滤大盘普涨跟风币并展示相对强弱）
        double btcWindowChange = computeBtcWindowChange(klineMap.get("BTCUSDT"), n, startedAt);

        // 轻量读取启动扫描内存缓存，用于跨策略共振打标（纯内存读取，不触发新扫描）
        Set<String> spikeSyms = setupScanService != null
                ? setupScanService.getCachedMatchedSymbols(SetupScanService.TYPE_VOLUME_SPIKE) : Set.of();
        Set<String> flagSyms = setupScanService != null
                ? setupScanService.getCachedMatchedSymbols(SetupScanService.TYPE_FLAG_BREAKOUT) : Set.of();
        Set<String> pullbackSyms = setupScanService != null
                ? setupScanService.getCachedMatchedSymbols(SetupScanService.TYPE_PULLBACK_CONFIRM) : Set.of();
        Set<String> retailShortSyms = setupScanService != null
                ? setupScanService.getCachedMatchedSymbols(SetupScanService.TYPE_RETAIL_SHORT) : Set.of();

        for (Map.Entry<String, List<KlineData>> entry : klineMap.entrySet()) {
            String symbol = entry.getKey();
            List<KlineData> all = entry.getValue();
            if (all == null || all.isEmpty()) continue;

            List<KlineData> closed = new ArrayList<>();
            for (KlineData k : all) {
                if (k.getCloseTime() < startedAt) closed.add(k);
            }
            if (closed.isEmpty()) continue;

            KlineData last = closed.get(closed.size() - 1);
            if (startedAt - last.getCloseTime() > KLINE_STALE_MS) {
                skippedStale++;
                continue;
            }
            if (closed.size() < n) continue;

            int streak = 0;
            for (int i = closed.size() - 1; i >= 0; i--) {
                KlineData k = closed.get(i);
                if (k.getClosePrice() <= k.getOpenPrice()) break;
                streak++;
            }
            if (streak < n) continue;

            List<KlineData> win = closed.subList(closed.size() - n, closed.size());
            KlineData first = win.get(0);
            KlineData prev = closed.get(closed.size() - 2);

            long windowStart = first.getOpenTime();
            long windowEnd = last.getCloseTime();
            double price = last.getClosePrice();
            double windowChange = safeChange(first.getOpenPrice(), price);
            double prevBarChange = safeChange(prev.getOpenPrice(), prev.getClosePrice());
            double lastBarChange = safeChange(last.getOpenPrice(), last.getClosePrice());
            KlineData streakFirst = closed.get(closed.size() - streak);
            double streakChange = safeChange(streakFirst.getOpenPrice(), price);

            double lastBarVol = last.getQuoteVolume();
            int qvFrom = Math.max(0, closed.size() - 6);
            double quoteVolume24h = 0;
            for (int i = qvFrom; i < closed.size(); i++) {
                quoteVolume24h += closed.get(i).getQuoteVolume();
            }

            // 最新 4h 相对前 6 根 4h 均额的量比
            int prevVolFrom = Math.max(0, closed.size() - 7);
            int prevVolCount = (closed.size() - 1) - prevVolFrom;
            double prevVolAvg = 0;
            if (prevVolCount > 0) {
                for (int i = prevVolFrom; i < closed.size() - 1; i++) {
                    prevVolAvg += closed.get(i).getQuoteVolume();
                }
                prevVolAvg /= prevVolCount;
            }
            double lastBarVolRatio = prevVolAvg > 0 ? lastBarVol / prevVolAvg : 1.0;

            // 最新 4h 收盘位置 (过滤冲高回落长上影; 若高低价未填充则不拦截)
            double lastRange = last.getHighPrice() - last.getLowPrice();
            double lastClosePos = lastRange > 0 ? (price - last.getLowPrice()) / lastRange : 1.0;

            double excessOverBtc = Double.isFinite(btcWindowChange) ? windowChange - btcWindowChange : windowChange;

            var alertCfg = appProperties.getFourHourAlert();
            double minQv = alertCfg.getMinQuoteVolume24h();
            double minWinChgPct = alertCfg.getMinWindowChangePercent();
            double minVolRatio = alertCfg.getMinLastBarVolumeRatio();
            double minClosePos = alertCfg.getMinLastBarClosePosition();
            double minExcessPct = alertCfg.getMinExcessOverBtcPercent();
            if (minQv > 0 && quoteVolume24h < minQv) continue;
            double effectiveChange = first.getOpenPrice() > 0 ? windowChange : lastBarChange;
            if (minWinChgPct > 0 && effectiveChange * 100 < minWinChgPct) continue;
            if (minVolRatio > 0 && prevVolCount > 0 && lastBarVolRatio < minVolRatio) continue;
            if (minClosePos > 0 && lastClosePos < minClosePos) continue;
            if (minExcessPct > 0 && Double.isFinite(btcWindowChange)
                    && excessOverBtc * 100 < minExcessPct) continue;

            if (windowEnd > maxWindowEnd) {
                maxWindowEnd = windowEnd;
                maxWindowStart = windowStart;
            }

            String confluence = buildConfluenceTag(symbol, spikeSyms, flagSyms, pullbackSyms,
                    retailShortSyms, workflowConfluenceService);

            matches.add(new Match(
                    symbol,
                    price,
                    windowChange,
                    prevBarChange,
                    lastBarChange,
                    n,
                    streak,
                    streakChange,
                    windowStart,
                    windowEnd,
                    lastBarVol,
                    quoteVolume24h,
                    excessOverBtc,
                    lastBarVolRatio,
                    confluence));
        }

        matches.sort(Comparator.comparingInt((Match m) -> m.confluenceTag().isEmpty() ? 1 : 0)
                .thenComparing(Comparator.comparingDouble(Match::windowChangePercent).reversed())
                .thenComparing(Comparator.comparingDouble(Match::quoteVolume24h).reversed())
                .thenComparing(Match::symbol));

        ScanResult result = new ScanResult(
                startedAt,
                symbols.size(),
                matches.size(),
                n,
                configuredPeriods(),
                MIN_PERIODS,
                MAX_PERIODS,
                skippedStale,
                maxWindowStart,
                maxWindowEnd,
                currentMailStatus(),
                List.copyOf(matches));
        slots.put(n, result);
        scanCounts.merge(n, 1L, Long::sum);
        log.info("four-hour-rise scan: symbols={} matched={} skippedStale={} periods={} elapsed={}ms",
                symbols.size(), matches.size(), skippedStale, n, clock.getAsLong() - startedAt);
        return result;
    }

    /**
     * 定时任务入口：扫描配置的 periods（默认 2），若命中 > 0 且当前 4h 窗口尚未成功发信，则自动发送汇总邮件。
     */
    public ScanResult runScheduledScanAndAlert() {
        int periods = clampPeriods(appProperties.getFourHourAlert().getPeriods());
        ScanResult result = scan(periods);
        var mailCfg = appProperties.getFourHourAlert().getMail();
        boolean mailEnabled = mailCfg != null && mailCfg.isEnabled();
        if (!mailEnabled || result.matchedCount() == 0 || result.windowEnd() <= 0) {
            return withCurrentMailStatus(result);
        }
        synchronized (mailLock) {
            MailState curState = mailState;
            if (result.windowEnd() <= curState.lastEmailedWindowEnd()) {
                log.info("four-hour-rise alert email already sent for windowEnd={}, skipping duplicate",
                        formatTime(result.windowEnd()));
                return withCurrentMailStatus(result);
            }

            List<String> syms = result.matches().stream().map(Match::symbol).toList();
            EmailNotificationService.SendOutcome outcome =
                    emailService.sendFourHourRiseEmail(buildEmailSubject(result), buildEmailHtml(result),
                            syms, result.matchedCount());
            if (outcome.success()) {
                long sentAt = clock.getAsLong();
                String msg = String.format("已发送 (%s, %d个合约)",
                        formatTime(sentAt), result.matchedCount());
                mailState = new MailState(result.windowEnd(), sentAt, msg);
            } else {
                mailState = new MailState(curState.lastEmailedWindowEnd(), curState.lastMailSentAt(), outcome.message());
            }
            slots.computeIfPresent(periods, (k, cur) -> withCurrentMailStatus(cur));
            return withCurrentMailStatus(result);
        }
    }

    /**
     * 手动发送当前扫描结果的告警邮件（供前端「发送告警邮件」按钮测试或重发，不受周期防重限制）。
     */
    public EmailNotificationService.SendOutcome sendManualAlertEmail(int periods) {
        int n = clampPeriods(periods);
        ScanResult result = getLatest(n, false);
        synchronized (mailLock) {
            MailState curState = mailState;
            if (!emailService.isConfigured()) {
                String reason = emailService.missingConfigReason();
                mailState = new MailState(curState.lastEmailedWindowEnd(), curState.lastMailSentAt(), reason);
                slots.computeIfPresent(n, (k, cur) -> withCurrentMailStatus(cur));
                return new EmailNotificationService.SendOutcome(false, reason);
            }
            List<String> syms = result.matches().stream().map(Match::symbol).toList();
            EmailNotificationService.SendOutcome outcome =
                    emailService.sendFourHourRiseEmail(buildEmailSubject(result), buildEmailHtml(result),
                            syms, result.matchedCount());
            if (outcome.success()) {
                long sentAt = clock.getAsLong();
                String msg = String.format("手动已发送 (%s, %d个合约)",
                        formatTime(sentAt), result.matchedCount());
                // 手动测试/重发不推进 lastEmailedWindowEnd，避免压制当前 4h 窗口的定时告警
                mailState = new MailState(curState.lastEmailedWindowEnd(), sentAt, msg);
            } else {
                mailState = new MailState(curState.lastEmailedWindowEnd(), curState.lastMailSentAt(), outcome.message());
            }
            slots.computeIfPresent(n, (k, cur) -> withCurrentMailStatus(cur));
            return outcome;
        }
    }

    public MailStatus currentMailStatus() {
        var mailCfg = appProperties.getFourHourAlert().getMail();
        boolean enabled = mailCfg != null && mailCfg.isEnabled();
        boolean configured = emailService.isConfigured();
        MailState state = mailState;
        String text;
        if (!state.lastMailMessage().isEmpty()) {
            text = state.lastMailMessage();
        } else if (!configured) {
            text = "邮件未配置 (" + emailService.missingConfigReason() + ")";
        } else if (!enabled) {
            text = "定时发信未开启 (可手动点击发送测试)";
        } else {
            text = "定时发信已开启 · 等待触发";
        }
        return new MailStatus(enabled, configured, state.lastMailSentAt(), state.lastEmailedWindowEnd(), text);
    }

    private ScanResult withCurrentMailStatus(ScanResult r) {
        return new ScanResult(
                r.scannedAt(), r.totalSymbols(), r.matchedCount(), r.periods(),
                r.configuredPeriods(), r.minPeriods(), r.maxPeriods(),
                r.skippedStale(), r.windowStart(), r.windowEnd(), currentMailStatus(), r.matches());
    }

    static String buildEmailSubject(ScanResult r) {
        String winEndStr = r.windowEnd() > 0 ? formatTime(r.windowEnd() + 1) : formatTime(r.scannedAt());
        return String.format("[ba-analysis] 4h K线连涨告警：共 %d 个合约连续 %d 根4h上涨 (%s)",
                r.matchedCount(), r.periods(), winEndStr);
    }

    static String buildEmailHtml(ScanResult r) {
        StringBuilder sb = new StringBuilder(4096);
        String winStr = r.windowEnd() > 0
                ? formatTime(r.windowStart()) + " ~ " + formatTime(r.windowEnd() + 1)
                : "--";
        sb.append("<div style=\"font-family:Arial,sans-serif;font-size:13px;color:#222;\">");
        sb.append("<h3 style=\"margin:0 0 8px 0;\">币安 U 本位合约 4h K 线连续 ")
          .append(r.periods()).append(" 根上涨告警</h3>");
        sb.append("<p style=\"margin:4px 0;color:#555;\">")
          .append("4h 窗口（北京时间）：<strong>").append(winStr).append("</strong> · ")
          .append("扫描合约：<strong>").append(r.totalSymbols()).append("</strong> · ")
          .append("命中数量：<strong style=\"color:#16a34a;\">").append(r.matchedCount()).append("</strong>")
          .append("</p>");

        if (r.matches().isEmpty()) {
            sb.append("<p>当前窗口没有符合条件的合约。</p></div>");
            return sb.toString();
        }

        sb.append("<table style=\"border-collapse:collapse;width:100%;margin-top:10px;font-size:12px;\">");
        sb.append("<thead><tr style=\"background:#f3f4f6;text-align:left;\">")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">#</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">币种</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">现价</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">").append(r.periods()).append("根4h累计涨幅</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">相对BTC超额</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">前一根4h</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">最新4h</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">最新4h量比</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">实际连阳</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">最新4h成交额</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid #e5e7eb;\">24h成交额</th>")
          .append("</tr></thead><tbody>");

        int idx = 1;
        for (Match m : r.matches()) {
            String badge = (m.confluenceTag() != null && !m.confluenceTag().isEmpty())
                    ? " <span style=\"color:#dc2626;font-size:11px;\">[" + escapeHtml(m.confluenceTag()) + "]</span>"
                    : "";
            sb.append("<tr>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">").append(idx++).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;font-weight:bold;\">")
              .append(escapeHtml(m.symbol())).append(badge).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">").append(plainPrice(m.price())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;color:#16a34a;font-weight:bold;\">")
              .append(formatPct(m.windowChangePercent())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(formatPct(m.excessOverBtcPercent())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;color:#16a34a;\">")
              .append(formatPct(m.prevBarChangePercent())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;color:#16a34a;\">")
              .append(formatPct(m.lastBarChangePercent())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(String.format("%.1fx", m.lastBarVolumeRatio())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(m.streak()).append("根 (").append(formatPct(m.streakChangePercent())).append(")</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(formatVol(m.lastBarQuoteVolume())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(formatVol(m.quoteVolume24h())).append("</td>")
              .append("</tr>");
        }
        sb.append("</tbody></table></div>");
        return sb.toString();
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
        return safeChange(first.getOpenPrice(), last.getClosePrice());
    }

    private static String buildConfluenceTag(String symbol, Set<String> spikes, Set<String> flags,
                                             Set<String> pullbacks, Set<String> retailShorts,
                                             WorkflowConfluenceService confluenceService) {
        java.util.LinkedHashSet<String> tags = new java.util.LinkedHashSet<>();
        if (confluenceService != null) {
            tags.addAll(confluenceService.getLatentSources(symbol));
        } else if (retailShorts.contains(symbol)) {
            tags.add("空头拥挤");
        }
        if (spikes.contains(symbol)) tags.add("放量突破");
        if (flags.contains(symbol)) tags.add("高位旗形");
        if (pullbacks.contains(symbol)) tags.add("突破回踩");
        if (tags.isEmpty()) return "";
        return "🔥共振:" + String.join("+", tags);
    }

    private static double safeChange(double open, double close) {
        if (open <= 0 || !Double.isFinite(open) || !Double.isFinite(close)) return 0.0;
        return close / open - 1.0;
    }

    private static String formatTime(long epochMs) {
        if (epochMs <= 0) return "--";
        return TIME_FMT.format(Instant.ofEpochMilli(epochMs));
    }

    private static String formatPct(double ratio) {
        return String.format("%+.2f%%", ratio * 100.0);
    }

    private static String formatVol(double v) {
        if (v >= 1e8) return String.format("%.2f亿U", v / 1e8);
        if (v >= 1e4) return String.format("%.1f万U", v / 1e4);
        return String.format("%.0fU", v);
    }

    private static String plainPrice(double price) {
        if (!Double.isFinite(price)) return "0";
        return BigDecimal.valueOf(price).stripTrailingZeros().toPlainString();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
