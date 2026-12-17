package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.model.AnalysisReport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 跨策略工作流协调与共振引擎（潜伏观察池 → 盘中点火共振 → 分级邮件推送）。
 *
 * <p>核心职责:
 * <ul>
 *   <li>维护最近 72 小时有效的「潜伏观察池」（底部吸筹、持仓背离偏多、散户空头拥挤）。</li>
 *   <li>为启动扫描 / 4h连涨 / 1h连涨提供 O(1) 内存共振评估，区分「🔥S级共振」与普通启动。</li>
 *   <li>出现 🔥S级共振 时即时发送 HTML 邮件告警（单币 12 小时内防重）。</li>
 *   <li>每日 08:15 日线批次完成后发送「每日早报」汇总邮件（潜伏观察池 + 首阴日见顶风控）。</li>
 * </ul>
 */
@Slf4j
@Service
public class WorkflowConfluenceService {

    public static final String SOURCE_ACCUMULATION = "底部吸筹";
    public static final String SOURCE_OI_LONG = "持仓背离";
    public static final String SOURCE_RETAIL_SHORT = "空头拥挤";

    private static final long DAILY_WATCHLIST_TTL_MS = 72L * 3_600_000L;
    private static final long RETAIL_WATCHLIST_TTL_MS = 4L * 3_600_000L;
    private static final long ALERT_COOLDOWN_MS = 12L * 3_600_000L;

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(SHANGHAI);
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(SHANGHAI);

    private record Entry(long updatedAt, double price, Integer score, String detail) {
    }

    public record WatchlistItem(String symbol, String source, double price, Integer score,
                                String detail, long updatedAt) {
    }

    public record AlertItem(String symbol, String triggerType, String confluenceTag,
                            double price, double changePercent, double riskReward, String note) {
    }

    private final EmailNotificationService emailService;
    private final AppProperties appProperties;
    private final LongSupplier clock;

    private final Map<String, Entry> accumulationPool = new ConcurrentHashMap<>();
    private final Map<String, Entry> oiLongPool = new ConcurrentHashMap<>();
    /** 每次全量刷新时整体替换不可变快照，避免 clear+put 窗口期并发读到空池或半截池。 */
    private volatile Map<String, Entry> retailShortPool = Map.of();
    private final Map<String, Long> lastConfluenceAlertAt = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSuddenSurgeAlertAt = new ConcurrentHashMap<>();

    private final Object confluenceAlertLock = new Object();
    private final Object suddenSurgeAlertLock = new Object();
    private final Object digestLock = new Object();
    private volatile String lastDigestDate = "";
    private volatile long lastAlertSentAt = 0L;

    @Autowired
    public WorkflowConfluenceService(EmailNotificationService emailService, AppProperties appProperties) {
        this(emailService, appProperties, System::currentTimeMillis);
    }

    WorkflowConfluenceService(EmailNotificationService emailService, AppProperties appProperties, LongSupplier clock) {
        this.emailService = emailService;
        this.appProperties = appProperties;
        this.clock = clock;
    }

    // ======================== 1. 潜伏观察池写入 ========================

    /** 将日线分析报告中的潜伏标的写入 72h 有效观察池（支持底部吸筹、持仓背离偏多）。 */
    public void recordDailyReport(AnalysisReport report) {
        if (report == null || report.getCoins() == null) return;
        long now = clock.getAsLong();
        String type = report.getAnalysisType();
        if (SOURCE_ACCUMULATION.equals(type)) {
            pruneExpired(accumulationPool, now, DAILY_WATCHLIST_TTL_MS);
            for (AnalysisReport.CoinAnalysis c : report.getCoins()) {
                if (c.getSymbol() != null && !c.getSymbol().isBlank()) {
                    accumulationPool.put(c.getSymbol(),
                            new Entry(now, c.getCurrentPrice(), c.getScore(), safe(c.getDetail())));
                }
            }
        } else if (SOURCE_OI_LONG.equals(type)) {
            pruneExpired(oiLongPool, now, DAILY_WATCHLIST_TTL_MS);
            for (AnalysisReport.CoinAnalysis c : report.getCoins()) {
                if (c.getSymbol() != null && !c.getSymbol().isBlank() && "long".equalsIgnoreCase(c.getSide())) {
                    oiLongPool.put(c.getSymbol(),
                            new Entry(now, c.getCurrentPrice(), c.getScore(), safe(c.getDetail())));
                }
            }
        }
    }

    /** 刷新每小时「散户空头拥挤」潜伏名单（4h 有效）。 */
    public void recordRetailShortSymbols(Set<String> symbols) {
        long now = clock.getAsLong();
        if (symbols == null || symbols.isEmpty()) {
            retailShortPool = Map.of();
            return;
        }
        Map<String, Entry> next = new LinkedHashMap<>();
        for (String sym : symbols) {
            if (sym != null && !sym.isBlank()) {
                next.put(sym, new Entry(now, 0.0, null, ""));
            }
        }
        retailShortPool = Map.copyOf(next);
    }

    /** 刷新每小时「散户空头拥挤」潜伏明细（4h 有效）。 */
    public void recordRetailShortMatches(List<SetupScanService.SetupMatch> matches) {
        long now = clock.getAsLong();
        if (matches == null || matches.isEmpty()) {
            retailShortPool = Map.of();
            return;
        }
        Map<String, Entry> next = new LinkedHashMap<>();
        for (SetupScanService.SetupMatch m : matches) {
            if (m.symbol() != null && !m.symbol().isBlank()) {
                next.put(m.symbol(), new Entry(now, m.price(), null, safe(m.note())));
            }
        }
        retailShortPool = Map.copyOf(next);
    }

    /** 返回指定潜伏池的当前有效标的快照（按评分降序 / 币种排序）。 */
    public List<WatchlistItem> getPoolSnapshot(String source) {
        long now = clock.getAsLong();
        Map<String, Entry> pool;
        long ttl;
        if (SOURCE_ACCUMULATION.equals(source)) {
            pool = accumulationPool;
            ttl = DAILY_WATCHLIST_TTL_MS;
        } else if (SOURCE_OI_LONG.equals(source)) {
            pool = oiLongPool;
            ttl = DAILY_WATCHLIST_TTL_MS;
        } else if (SOURCE_RETAIL_SHORT.equals(source)) {
            pool = retailShortPool;
            ttl = RETAIL_WATCHLIST_TTL_MS;
        } else {
            return List.of();
        }
        List<WatchlistItem> out = new ArrayList<>();
        for (Map.Entry<String, Entry> e : pool.entrySet()) {
            Entry v = e.getValue();
            if (isFresh(v, now, ttl)) {
                out.add(new WatchlistItem(e.getKey(), source, v.price(), v.score(), v.detail(), v.updatedAt()));
            }
        }
        out.sort((a, b) -> {
            int sa = a.score() == null ? -1 : a.score();
            int sb = b.score() == null ? -1 : b.score();
            int cmp = Integer.compare(sb, sa);
            return cmp != 0 ? cmp : a.symbol().compareTo(b.symbol());
        });
        return out;
    }

    public String getLastDigestDate() {
        return lastDigestDate;
    }

    public long getLastAlertSentAt() {
        return lastAlertSentAt;
    }

    // ======================== 2. 共振查询 ========================

    /** 返回某币种当前命中的所有潜伏观察池来源标签（按优先级排序）。 */
    public List<String> getLatentSources(String symbol) {
        if (symbol == null || symbol.isBlank()) return List.of();
        long now = clock.getAsLong();
        List<String> sources = new ArrayList<>(3);
        if (isFresh(accumulationPool.get(symbol), now, DAILY_WATCHLIST_TTL_MS)) {
            sources.add(SOURCE_ACCUMULATION);
        }
        if (isFresh(oiLongPool.get(symbol), now, DAILY_WATCHLIST_TTL_MS)) {
            sources.add(SOURCE_OI_LONG);
        }
        if (isFresh(retailShortPool.get(symbol), now, RETAIL_WATCHLIST_TTL_MS)) {
            sources.add(SOURCE_RETAIL_SHORT);
        }
        return sources;
    }

    /** 拼装统一的共振标签，例如 "🔥S级共振:底部吸筹+空头拥挤"；无潜伏来源返回空串。 */
    public String formatLatentConfluenceTag(String symbol) {
        List<String> sources = getLatentSources(symbol);
        if (sources.isEmpty()) return "";
        return "🔥S级共振:" + String.join("+", sources);
    }

    // ======================== 3. 🔥S级共振即时邮件告警 (12h 单币防重) ========================

    /**
     * 检查启动扫描结果中的 🔥S级共振（潜伏池 ∩ 点火器），对 12 小时内未告警过的币种立即发邮件。
     */
    public EmailNotificationService.SendOutcome notifySetupConfluenceIfAny(
            Map<String, SetupScanService.ScanResult> scanResults) {
        return notifySetupConfluenceIfAny(scanResults, List.of());
    }

    /**
     * 检查启动扫描结果及底部平地首爆候选中的 🔥S级共振（潜伏池 ∩ 点火器），对 12 小时内未告警过的币种立即发邮件。
     */
    public EmailNotificationService.SendOutcome notifySetupConfluenceIfAny(
            Map<String, SetupScanService.ScanResult> scanResults,
            List<SetupScanService.SetupMatch> bottomSurgeCandidates) {
        boolean hasScan = scanResults != null && !scanResults.isEmpty();
        boolean hasExtra = bottomSurgeCandidates != null && !bottomSurgeCandidates.isEmpty();
        if ((!hasScan && !hasExtra) || !isMailAlertEnabled()) {
            return new EmailNotificationService.SendOutcome(false, "邮件未开启或无扫描结果");
        }
        synchronized (confluenceAlertLock) {
            long now = clock.getAsLong();
            pruneCooldown(lastConfluenceAlertAt, now);

            Map<String, AlertItem> toNotify = new LinkedHashMap<>();
            if (hasScan) {
                collectConfluenceItems(scanResults.get(SetupScanService.TYPE_VOLUME_SPIKE), "放量突破", now, toNotify);
                collectConfluenceItems(scanResults.get(SetupScanService.TYPE_FLAG_BREAKOUT), "高位旗形", now, toNotify);
                collectConfluenceItems(scanResults.get(SetupScanService.TYPE_PULLBACK_CONFIRM), "突破回踩", now, toNotify);
            }
            if (hasExtra) {
                collectBottomSurgeConfluenceItems(bottomSurgeCandidates, now, toNotify);
            }

            if (toNotify.isEmpty()) {
                return new EmailNotificationService.SendOutcome(false, "无新增 S级共振信号");
            }

            List<AlertItem> items = new ArrayList<>(toNotify.values());
            boolean btcCrash = items.stream().anyMatch(i -> i.note() != null && i.note().contains("⚠️大盘急跌"));
            String subject = String.format("[ba-analysis] %s🔥S级共振点火告警：共 %d 个潜伏池币种启动 (%s)",
                    btcCrash ? "[⚠️大盘急跌慎追] " : "",
                    items.size(), TIME_FMT.format(Instant.ofEpochMilli(now)));
            String html = buildConfluenceAlertHtml(items, now, btcCrash);
            EmailNotificationService.SendOutcome outcome =
                    emailService.sendHtmlEmail(subject, html, "S级共振告警",
                            items.stream().map(AlertItem::symbol).toList(), items.size());
            if (outcome.success()) {
                lastAlertSentAt = now;
                for (AlertItem item : items) {
                    lastConfluenceAlertAt.put(item.symbol(), now);
                }
            }
            return outcome;
        }
    }

    /**
     * 盘中 3 分钟抢跑告警：区分「潜伏池重点抢跑（🔥S级盘中抢跑）」与「陌生币平地首爆（⚡盘中平地首爆）」，
     * 分别与整点 S级共振告警 / 突发异动快报共享 12 小时单币防重冷却，避免盘中与整点重复轰炸。
     */
    public EmailNotificationService.SendOutcome notifyIntradayEarlyIgnitionIfAny(
            List<IntradaySurgeService.SurgeHit> hits) {
        if (hits == null || hits.isEmpty() || !isMailAlertEnabled()) {
            return new EmailNotificationService.SendOutcome(false, "邮件未开启或无盘中抢跑信号");
        }
        List<IntradaySurgeService.SurgeHit> latentHits = new ArrayList<>();
        List<IntradaySurgeService.SurgeHit> surgeHits = new ArrayList<>();
        for (IntradaySurgeService.SurgeHit h : hits) {
            if (h.latent()) latentHits.add(h);
            else surgeHits.add(h);
        }

        EmailNotificationService.SendOutcome latentOutcome = sendIntradayLatentAlert(latentHits);
        EmailNotificationService.SendOutcome surgeOutcome = sendIntradaySurgeAlert(surgeHits);
        if (latentOutcome.success() || surgeOutcome.success()) {
            return latentOutcome.success() ? latentOutcome : surgeOutcome;
        }
        return new EmailNotificationService.SendOutcome(false, "无新增盘中抢跑信号");
    }

    private EmailNotificationService.SendOutcome sendIntradayLatentAlert(
            List<IntradaySurgeService.SurgeHit> latentHits) {
        if (latentHits.isEmpty()) {
            return new EmailNotificationService.SendOutcome(false, "无潜伏池盘中抢跑信号");
        }
        synchronized (confluenceAlertLock) {
            long now = clock.getAsLong();
            pruneCooldown(lastConfluenceAlertAt, now);

            List<AlertItem> items = new ArrayList<>();
            for (IntradaySurgeService.SurgeHit h : latentHits) {
                Long lastAt = lastConfluenceAlertAt.get(h.symbol());
                if (lastAt != null && now - lastAt < ALERT_COOLDOWN_MS) continue;
                String tag = (h.latentTag() != null && !h.latentTag().isEmpty())
                        ? h.latentTag() : "🔥S级共振";
                items.add(new AlertItem(h.symbol(), "盘中抢跑", tag, h.price(),
                        h.changePercent(), h.riskReward(), safe(h.note())));
            }
            if (items.isEmpty()) {
                return new EmailNotificationService.SendOutcome(false, "潜伏池盘中信号均在冷却期内");
            }
            boolean btcCrash = latentHits.stream().anyMatch(IntradaySurgeService.SurgeHit::btcCrash);
            String subject = String.format("[ba-analysis] %s🔥S级盘中抢跑点火：共 %d 个潜伏池币种刚启动 (%s)",
                    btcCrash ? "[⚠️大盘急跌慎追] " : "",
                    items.size(), TIME_FMT.format(Instant.ofEpochMilli(now)));
            String html = buildAlertHtml(
                    "🔥 S级盘中抢跑点火（未收盘 1h 实时监测）",
                    "共振来源",
                    "#dc2626", "#fef2f2", "#fecaca",
                    items, now, btcCrash);
            EmailNotificationService.SendOutcome outcome =
                    emailService.sendHtmlEmail(subject, html, "S级盘中抢跑",
                            items.stream().map(AlertItem::symbol).toList(), items.size());
            if (outcome.success()) {
                lastAlertSentAt = now;
                for (AlertItem item : items) {
                    lastConfluenceAlertAt.put(item.symbol(), now);
                }
            }
            return outcome;
        }
    }

    private EmailNotificationService.SendOutcome sendIntradaySurgeAlert(
            List<IntradaySurgeService.SurgeHit> surgeHits) {
        if (surgeHits.isEmpty()) {
            return new EmailNotificationService.SendOutcome(false, "无盘中平地首爆信号");
        }
        synchronized (suddenSurgeAlertLock) {
            long now = clock.getAsLong();
            pruneCooldown(lastSuddenSurgeAlertAt, now);

            List<AlertItem> items = new ArrayList<>();
            for (IntradaySurgeService.SurgeHit h : surgeHits) {
                Long lastAt = lastSuddenSurgeAlertAt.get(h.symbol());
                if (lastAt != null && now - lastAt < ALERT_COOLDOWN_MS) continue;
                String tag = String.format("量速 %.0fx · 盘中 %+.1f%%",
                        h.volumeRateMultiple(), h.changePercent() * 100);
                items.add(new AlertItem(h.symbol(), "盘中首爆", tag, h.price(),
                        h.changePercent(), h.riskReward(), safe(h.note())));
            }
            if (items.isEmpty()) {
                return new EmailNotificationService.SendOutcome(false, "盘中平地首爆信号均在冷却期内");
            }
            boolean btcCrash = surgeHits.stream().anyMatch(IntradaySurgeService.SurgeHit::btcCrash);
            String subject = String.format("[ba-analysis] %s⚡盘中平地首爆抢跑：共 %d 个合约正在放量拉升 (%s)",
                    btcCrash ? "[⚠️大盘急跌慎追] " : "",
                    items.size(), TIME_FMT.format(Instant.ofEpochMilli(now)));
            String html = buildAlertHtml(
                    "⚡ 盘中平地首爆抢跑（未收盘 1h 实时监测）",
                    "异动强度",
                    "#d97706", "#fffbeb", "#fde68a",
                    items, now, btcCrash);
            EmailNotificationService.SendOutcome outcome =
                    emailService.sendHtmlEmail(subject, html, "盘中平地首爆",
                            items.stream().map(AlertItem::symbol).toList(), items.size());
            if (outcome.success()) {
                lastAlertSentAt = now;
                for (AlertItem item : items) {
                    lastSuddenSurgeAlertAt.put(item.symbol(), now);
                }
            }
            return outcome;
        }
    }

    /**
     * 检查放量突破结果中的「平地突发暴涨」币种（未命中潜伏池但单根 1h 剧烈放量突破），
     * 满足突发异动阈值且 12 小时内未告警过的币种立即发送「突发异动快报」邮件。
     */
    public EmailNotificationService.SendOutcome notifySuddenSurgeIfAny(
            Map<String, SetupScanService.ScanResult> scanResults) {
        return notifySuddenSurgeIfAny(scanResults, List.of());
    }

    /**
     * 同上，额外接收未突破 20 日高点但满足平地首爆阈值的候选币种列表。
     */
    public EmailNotificationService.SendOutcome notifySuddenSurgeIfAny(
            Map<String, SetupScanService.ScanResult> scanResults,
            List<SetupScanService.SetupMatch> bottomSurgeCandidates) {
        var cfg = appProperties.getSetupScan().getSuddenSurge();
        if (!isMailAlertEnabled() || cfg == null || !cfg.isEnabled()) {
            return new EmailNotificationService.SendOutcome(false, "突发异动快报未开启或无扫描结果");
        }
        SetupScanService.ScanResult spikeResult = scanResults == null
                ? null : scanResults.get(SetupScanService.TYPE_VOLUME_SPIKE);
        List<SetupScanService.SetupMatch> primary =
                (spikeResult != null && spikeResult.matches() != null) ? spikeResult.matches() : List.of();
        List<SetupScanService.SetupMatch> extra =
                bottomSurgeCandidates != null ? bottomSurgeCandidates : List.of();
        if (primary.isEmpty() && extra.isEmpty()) {
            return new EmailNotificationService.SendOutcome(false, "无新增突发异动信号");
        }

        synchronized (suddenSurgeAlertLock) {
            long now = clock.getAsLong();
            pruneCooldown(lastSuddenSurgeAlertAt, now);

            double minChange = cfg.getMinChangePercent() / 100.0;
            Map<String, AlertItem> bySymbol = new LinkedHashMap<>();
            collectSuddenSurgeItems(primary, minChange, cfg, now, bySymbol);
            collectSuddenSurgeItems(extra, minChange, cfg, now, bySymbol);

            if (bySymbol.isEmpty()) {
                return new EmailNotificationService.SendOutcome(false, "无新增突发异动信号");
            }
            List<AlertItem> items = new ArrayList<>(bySymbol.values());

            boolean btcCrash = items.stream().anyMatch(i -> i.note() != null && i.note().contains("⚠️大盘急跌"));
            String subject = String.format("[ba-analysis] %s⚡突发异动快报：共 %d 个合约放量暴涨 (%s)",
                    btcCrash ? "[⚠️大盘急跌慎追] " : "",
                    items.size(), TIME_FMT.format(Instant.ofEpochMilli(now)));
            String html = buildSuddenSurgeAlertHtml(items, now, btcCrash);
            EmailNotificationService.SendOutcome outcome =
                    emailService.sendHtmlEmail(subject, html, "突发异动快报",
                            items.stream().map(AlertItem::symbol).toList(), items.size());
            if (outcome.success()) {
                lastAlertSentAt = now;
                for (AlertItem item : items) {
                    lastSuddenSurgeAlertAt.put(item.symbol(), now);
                }
            }
            return outcome;
        }
    }

    private void collectSuddenSurgeItems(List<SetupScanService.SetupMatch> matches, double minChange,
                                         AppProperties.SuddenSurgeConfig cfg, long now,
                                         Map<String, AlertItem> out) {
        for (SetupScanService.SetupMatch m : matches) {
            if (out.containsKey(m.symbol())) continue;
            // 命中潜伏池的标的已由 S级共振告警 负责推送，避免同一扫描周期重复发两封邮件
            if ((m.note() != null && m.note().startsWith("[🔥")) || !getLatentSources(m.symbol()).isEmpty()) {
                continue;
            }
            Long lastAt = lastSuddenSurgeAlertAt.get(m.symbol());
            if (lastAt != null && now - lastAt < ALERT_COOLDOWN_MS) continue;
            if (m.changePercent() < minChange) continue;
            if (m.volumeRatio() < cfg.getMinVolumeMultiple()) continue;
            if (m.quoteVolume24h() < cfg.getMinQuoteVolume24h()) continue;

            String tag = String.format("量 %.0fx · 1h %+.1f%%", m.volumeRatio(), m.changePercent() * 100);
            out.put(m.symbol(), new AlertItem(m.symbol(), "放量首爆", tag, m.price(),
                    m.changePercent(), m.riskReward(), safe(m.note())));
        }
    }

    private void collectBottomSurgeConfluenceItems(List<SetupScanService.SetupMatch> candidates,
                                                   long now, Map<String, AlertItem> out) {
        for (SetupScanService.SetupMatch m : candidates) {
            if (m.symbol() == null || m.symbol().isBlank()) continue;
            String tag = formatLatentConfluenceTag(m.symbol());
            if (tag.isEmpty()) continue;
            Long lastAt = lastConfluenceAlertAt.get(m.symbol());
            if (lastAt != null && now - lastAt < ALERT_COOLDOWN_MS) continue;
            String note = "[" + tag + "] " + safe(m.note());
            out.compute(m.symbol(), (sym, existing) -> {
                if (existing == null) {
                    return new AlertItem(sym, "平地首爆", tag, m.price(), m.changePercent(), m.riskReward(), note);
                }
                Set<String> triggers = new LinkedHashSet<>(List.of(existing.triggerType().split("\\+")));
                triggers.add("平地首爆");
                return new AlertItem(sym, String.join("+", triggers), existing.confluenceTag(),
                        existing.price(), existing.changePercent(), Math.max(existing.riskReward(), m.riskReward()),
                        existing.note());
            });
        }
    }

    private void collectConfluenceItems(SetupScanService.ScanResult r, String triggerTitle,
                                        long now, Map<String, AlertItem> out) {
        if (r == null || r.matches() == null) return;
        for (SetupScanService.SetupMatch m : r.matches()) {
            if (m.note() == null || !m.note().startsWith("[🔥")) continue;
            Long lastAt = lastConfluenceAlertAt.get(m.symbol());
            if (lastAt != null && now - lastAt < ALERT_COOLDOWN_MS) continue;

            int endBracket = m.note().indexOf(']');
            String tag = endBracket > 1 ? m.note().substring(1, endBracket) : "🔥S级共振";
            out.compute(m.symbol(), (sym, existing) -> {
                if (existing == null) {
                    return new AlertItem(sym, triggerTitle, tag, m.price(), m.changePercent(), m.riskReward(), m.note());
                }
                Set<String> triggers = new LinkedHashSet<>(List.of(existing.triggerType().split("\\+")));
                triggers.add(triggerTitle);
                return new AlertItem(sym, String.join("+", triggers), existing.confluenceTag(),
                        existing.price(), existing.changePercent(), Math.max(existing.riskReward(), m.riskReward()),
                        existing.note());
            });
        }
    }

    // ======================== 4. 每日 08:15 早报汇总邮件 ========================

    /**
     * 每日日线批次跑完后，汇总「底部吸筹 + 持仓背离(偏多) + 首阴日(见顶风控)」发送早报邮件（按北京日期每日防重）。
     */
    public EmailNotificationService.SendOutcome sendDailyMorningDigest(Map<String, AnalysisReport> dailyReports) {
        return sendMorningDigestInternal(dailyReports, true);
    }

    /** 手动发送今日早报汇总邮件（供前端按钮测试或重发，不受每日防重限制）。 */
    public EmailNotificationService.SendOutcome sendManualMorningDigest(Map<String, AnalysisReport> dailyReports) {
        return sendMorningDigestInternal(dailyReports, false);
    }

    private EmailNotificationService.SendOutcome sendMorningDigestInternal(
            Map<String, AnalysisReport> dailyReports, boolean enforceScheduleRules) {
        if (dailyReports == null || dailyReports.isEmpty()) {
            return new EmailNotificationService.SendOutcome(false, "暂无日线报告，请先点击「一键运行完整工作流」");
        }
        if (enforceScheduleRules && !isMailAlertEnabled()) {
            return new EmailNotificationService.SendOutcome(false, "早报邮件未开启");
        }
        AnalysisReport accum = dailyReports.get(SOURCE_ACCUMULATION);
        AnalysisReport oiDiv = dailyReports.get(SOURCE_OI_LONG);
        AnalysisReport firstYin = dailyReports.get("首阴日");

        int accumCount = accum != null && accum.getCoins() != null ? accum.getCoins().size() : 0;
        List<AnalysisReport.CoinAnalysis> oiLongs = filterLongOi(oiDiv);
        int firstYinCount = firstYin != null && firstYin.getCoins() != null ? firstYin.getCoins().size() : 0;
        if (accumCount == 0 && oiLongs.isEmpty() && firstYinCount == 0) {
            return new EmailNotificationService.SendOutcome(false, "今日早报无命中标的");
        }

        long now = clock.getAsLong();
        String today = DATE_FMT.format(Instant.ofEpochMilli(now));
        synchronized (digestLock) {
            if (enforceScheduleRules && today.equals(lastDigestDate)) {
                log.info("Daily morning digest already sent for {}, skipping duplicate", today);
                return new EmailNotificationService.SendOutcome(false, "今日早报已发送");
            }
            String subject = String.format("[ba-analysis] 每日早报(%s)：底部吸筹%d · 持仓偏多%d · 首阴风控%d",
                    today, accumCount, oiLongs.size(), firstYinCount);
            String html = buildMorningDigestHtml(today, accum, oiLongs, firstYin);
            Set<String> allSyms = new LinkedHashSet<>();
            if (accum != null && accum.getCoins() != null) {
                accum.getCoins().forEach(c -> { if (c.getSymbol() != null) allSyms.add(c.getSymbol()); });
            }
            oiLongs.forEach(c -> { if (c.getSymbol() != null) allSyms.add(c.getSymbol()); });
            if (firstYin != null && firstYin.getCoins() != null) {
                firstYin.getCoins().forEach(c -> { if (c.getSymbol() != null) allSyms.add(c.getSymbol()); });
            }
            int totalMatched = accumCount + oiLongs.size() + firstYinCount;
            EmailNotificationService.SendOutcome outcome = emailService.sendHtmlEmail(
                    subject, html, "每日早报", new ArrayList<>(allSyms), totalMatched);
            if (outcome.success()) {
                lastDigestDate = today;
            }
            return outcome;
        }
    }

    // ======================== HTML 模板与工具 ========================

    private boolean isMailAlertEnabled() {
        var wfCfg = appProperties.getWorkflow();
        if (wfCfg != null && wfCfg.getMailEnabled() != null) {
            return wfCfg.getMailEnabled();
        }
        var mailCfg = appProperties.getFourHourAlert().getMail();
        return mailCfg != null && mailCfg.isEnabled();
    }

    private static List<AnalysisReport.CoinAnalysis> filterLongOi(AnalysisReport oiDiv) {
        if (oiDiv == null || oiDiv.getCoins() == null) return List.of();
        List<AnalysisReport.CoinAnalysis> out = new ArrayList<>();
        for (AnalysisReport.CoinAnalysis c : oiDiv.getCoins()) {
            if ("long".equalsIgnoreCase(c.getSide())) out.add(c);
        }
        return out;
    }

    static String buildConfluenceAlertHtml(List<AlertItem> items, long now) {
        return buildConfluenceAlertHtml(items, now, false);
    }

    static String buildConfluenceAlertHtml(List<AlertItem> items, long now, boolean btcCrash) {
        return buildAlertHtml(
                "🔥 S级共振点火告警（潜伏池 + 盘中启动）",
                "共振来源",
                "#dc2626", "#fef2f2", "#fecaca",
                items, now, btcCrash);
    }

    static String buildSuddenSurgeAlertHtml(List<AlertItem> items, long now, boolean btcCrash) {
        return buildAlertHtml(
                "⚡ 突发异动快报（平地放量首爆）",
                "异动强度",
                "#d97706", "#fffbeb", "#fde68a",
                items, now, btcCrash);
    }

    private static String buildAlertHtml(String title, String tagHeader,
                                         String titleColor, String headerBg, String headerBorder,
                                         List<AlertItem> items, long now, boolean btcCrash) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("<div style=\"font-family:Arial,sans-serif;font-size:13px;color:#222;\">");
        sb.append("<h3 style=\"margin:0 0 8px 0;color:").append(titleColor).append(";\">").append(title).append("</h3>");
        if (btcCrash) {
            sb.append("<p style=\"padding:8px 10px;background:#fef2f2;border:1px solid #fecaca;color:#b91c1c;font-weight:bold;border-radius:4px;\">")
              .append("⚠️ 风险提示：当前 BTC 正处于急跌状态（1h≤-2.5% 或 24h≤-6%），逆势突破假突破概率较高，务必严控仓位或等待企稳后再进场。</p>");
        }
        sb.append("<p style=\"margin:4px 0;color:#555;\">触发时间（北京时间）：<strong>")
          .append(TIME_FMT.format(Instant.ofEpochMilli(now)))
          .append("</strong> · 命中数量：<strong>").append(items.size()).append("</strong>（同一币种 12h 内不重复提醒）</p>");
        sb.append("<table style=\"border-collapse:collapse;width:100%;margin-top:10px;font-size:12px;\">");
        sb.append("<thead><tr style=\"background:").append(headerBg).append(";text-align:left;\">")
          .append("<th style=\"padding:6px 8px;border:1px solid ").append(headerBorder).append(";\">币种</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid ").append(headerBorder).append(";\">点火形态</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid ").append(headerBorder).append(";\">").append(tagHeader).append("</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid ").append(headerBorder).append(";\">现价</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid ").append(headerBorder).append(";\">触发涨跌</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid ").append(headerBorder).append(";\">盈亏比</th>")
          .append("<th style=\"padding:6px 8px;border:1px solid ").append(headerBorder).append(";\">详情</th>")
          .append("</tr></thead><tbody>");
        for (AlertItem item : items) {
            sb.append("<tr>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;font-weight:bold;\">")
              .append(escapeHtml(item.symbol())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;color:#16a34a;font-weight:bold;\">")
              .append(escapeHtml(item.triggerType())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;color:").append(titleColor).append(";font-weight:bold;\">")
              .append(escapeHtml(item.confluenceTag())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">").append(plainPrice(item.price())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(String.format("%+.2f%%", item.changePercent() * 100)).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(String.format("%.1f", item.riskReward())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">").append(escapeHtml(item.note())).append("</td>")
              .append("</tr>");
        }
        sb.append("</tbody></table></div>");
        return sb.toString();
    }

    static String buildMorningDigestHtml(String dateStr, AnalysisReport accum,
                                         List<AnalysisReport.CoinAnalysis> oiLongs,
                                         AnalysisReport firstYin) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<div style=\"font-family:Arial,sans-serif;font-size:13px;color:#222;\">");
        sb.append("<h3 style=\"margin:0 0 8px 0;\">📊 ba-analysis 每日早报（").append(dateStr).append("）</h3>");
        sb.append("<p style=\"margin:4px 0 12px 0;color:#555;\">潜伏观察池已自动载入 72 小时共振池，盘中一旦触发放量突破/旗形/回踩将自动发送 🔥S级共振 即时提醒。</p>");

        appendSection(sb, "1. 底部吸筹（双轨蓄力观察池，等点火）",
                accum != null ? accum.getCoins() : List.of(), "#16a34a", 15);
        appendSection(sb, "2. 持仓背离（偏多吸筹）", oiLongs, "#2563eb", 15);
        appendSection(sb, "3. 首阴日（见顶止盈 / 做空风控）",
                firstYin != null ? firstYin.getCoins() : List.of(), "#dc2626", 15);

        sb.append("</div>");
        return sb.toString();
    }

    private static void appendSection(StringBuilder sb, String title,
                                      List<AnalysisReport.CoinAnalysis> coins, String accent, int maxRows) {
        sb.append("<h4 style=\"margin:14px 0 6px 0;color:").append(accent).append(";\">")
          .append(title).append("（共 ").append(coins == null ? 0 : coins.size()).append(" 个）</h4>");
        if (coins == null || coins.isEmpty()) {
            sb.append("<p style=\"color:#888;margin:4px 0;\">今日无命中。</p>");
            return;
        }
        sb.append("<table style=\"border-collapse:collapse;width:100%;font-size:12px;\">");
        sb.append("<thead><tr style=\"background:#f3f4f6;text-align:left;\">")
          .append("<th style=\"padding:5px 8px;border:1px solid #e5e7eb;\">币种</th>")
          .append("<th style=\"padding:5px 8px;border:1px solid #e5e7eb;\">现价</th>")
          .append("<th style=\"padding:5px 8px;border:1px solid #e5e7eb;\">评分</th>")
          .append("<th style=\"padding:5px 8px;border:1px solid #e5e7eb;\">明细 / 盯盘点火线</th>")
          .append("</tr></thead><tbody>");
        int limit = Math.min(coins.size(), maxRows);
        for (int i = 0; i < limit; i++) {
            AnalysisReport.CoinAnalysis c = coins.get(i);
            sb.append("<tr>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;font-weight:bold;\">")
              .append(escapeHtml(safe(c.getSymbol()))).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">").append(plainPrice(c.getCurrentPrice())).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(c.getScore() == null ? "-" : c.getScore()).append("</td>")
              .append("<td style=\"padding:5px 8px;border:1px solid #e5e7eb;\">")
              .append(escapeHtml(safe(c.getDetail()))).append("</td>")
              .append("</tr>");
        }
        sb.append("</tbody></table>");
    }

    private static boolean isFresh(Entry e, long now, long ttlMs) {
        return e != null && now - e.updatedAt() <= ttlMs;
    }

    private static void pruneExpired(Map<String, Entry> map, long now, long ttlMs) {
        map.entrySet().removeIf(e -> now - e.getValue().updatedAt() > ttlMs);
    }

    private static void pruneCooldown(Map<String, Long> map, long now) {
        map.entrySet().removeIf(e -> now - e.getValue() > ALERT_COOLDOWN_MS);
    }

    private static String safe(String s) {
        return s == null ? "" : s;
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
