package com.ba.analyzer.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * 邮件推送历史记录与回溯标号服务。
 *
 * <p>将每次邮件推送（标题、场景、标号、涉及币种、命中数、发送结果及完整 HTML 正文）写入 MySQL
 * {@code email_push_log} 表，供后续回溯胜率与页面预览使用。表在首次读写时自动按需创建；
 * 若数据库暂不可用，只记 warn 日志，不阻断邮件发送主流程。
 */
@Slf4j
@Service
public class EmailLogService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter BATCH_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(SHANGHAI);

    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS email_push_log (
              id BIGINT AUTO_INCREMENT PRIMARY KEY,
              batch_no VARCHAR(40) NOT NULL UNIQUE,
              scene VARCHAR(40) NOT NULL,
              subject VARCHAR(255) NOT NULL,
              recipients VARCHAR(512) NOT NULL DEFAULT '',
              symbols TEXT,
              matched_count INT NOT NULL DEFAULT 0,
              success TINYINT(1) NOT NULL DEFAULT 0,
              send_message VARCHAR(512) NOT NULL DEFAULT '',
              html_body MEDIUMTEXT,
              created_at BIGINT NOT NULL,
              INDEX idx_created_at (created_at),
              INDEX idx_scene_created (scene, created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    public record LogSummary(long id, String batchNo, String scene, String subject,
                             String recipients, String symbols, int matchedCount,
                             boolean success, String sendMessage, long createdAt) {
    }

    public record LogDetail(long id, String batchNo, String scene, String subject,
                            String recipients, String symbols, int matchedCount,
                            boolean success, String sendMessage, String htmlBody, long createdAt) {
    }

    private static final long KEEP_DAYS_MS = 90L * 86_400_000L;
    private static final long PRUNE_INTERVAL_MS = 86_400_000L;

    private final JdbcTemplate jdbc;
    private final LongSupplier clock;
    private final AtomicInteger seq = new AtomicInteger(0);
    private volatile boolean tableReady = false;
    private volatile long lastPrunedAt = 0L;

    @Autowired
    public EmailLogService(JdbcTemplate jdbc) {
        this(jdbc, System::currentTimeMillis);
    }

    EmailLogService(JdbcTemplate jdbc, LongSupplier clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 按场景与北京时间生成唯一可追溯标号，例如 SC-20261211-104500-01。 */
    public String nextBatchNo(String scene) {
        String prefix = switch (scene == null ? "" : scene) {
            case "S级共振告警", "S级盘中抢跑", "S-tier confluence" -> "SC";
            case "突发异动快报", "盘中平地首爆", "sudden surge" -> "SG";
            case "4h连涨告警", "4h rise alert" -> "4H";
            case "每日早报", "daily morning digest" -> "DY";
            default -> "EM";
        };
        String ts = BATCH_TIME_FMT.format(Instant.ofEpochMilli(clock.getAsLong()));
        int n = Math.floorMod(seq.incrementAndGet(), 100);
        return String.format("%s-%s-%02d", prefix, ts, n);
    }

    public String appendBatchFooter(String htmlBody, String batchNo, String scene) {
        String body = htmlBody == null ? "" : htmlBody;
        String footer = String.format(
                "<div style=\"margin-top:12px;padding-top:8px;border-top:1px solid #e5e7eb;"
                        + "font-size:11px;color:#888;\">回溯标号: <strong>%s</strong> · 场景: %s</div>",
                escapeHtml(batchNo), escapeHtml(scene == null ? "" : scene));
        int lastDiv = body.lastIndexOf("</div>");
        if (lastDiv > 0) {
            return body.substring(0, lastDiv) + footer + body.substring(lastDiv);
        }
        return body + footer;
    }

    public void record(String batchNo, String scene, String subject, String recipients,
                       List<String> symbols, int matchedCount, boolean success,
                       String sendMessage, String htmlBody) {
        if (jdbc == null) return;
        try {
            ensureTable();
            String symJoined = (symbols == null || symbols.isEmpty()) ? "" : String.join(",", symbols);
            long now = clock.getAsLong();
            jdbc.update("""
                    INSERT INTO email_push_log
                    (batch_no, scene, subject, recipients, symbols, matched_count, success, send_message, html_body, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    batchNo,
                    truncate(scene, 40),
                    truncate(subject, 255),
                    truncate(recipients, 512),
                    symJoined,
                    matchedCount,
                    success ? 1 : 0,
                    truncate(sendMessage, 512),
                    htmlBody,
                    now);
            pruneOldLogsIfDue(now);
        } catch (Exception e) {
            log.warn("Failed to persist email push log (batchNo={}): {}", batchNo, e.getMessage());
        }
    }

    private void pruneOldLogsIfDue(long now) {
        if (now - lastPrunedAt < PRUNE_INTERVAL_MS) return;
        lastPrunedAt = now;
        try {
            int deleted = jdbc.update("DELETE FROM email_push_log WHERE created_at < ?", now - KEEP_DAYS_MS);
            if (deleted > 0) {
                log.info("Pruned {} old email_push_log rows (>90 days)", deleted);
            }
        } catch (Exception e) {
            log.debug("Skip pruning old email_push_log rows: {}", e.getMessage());
        }
    }

    public List<LogSummary> list(String scene, String keyword, int limit) {
        if (jdbc == null) return List.of();
        try {
            ensureTable();
            int lim = Math.min(Math.max(limit, 1), 200);
            StringBuilder sql = new StringBuilder(
                    "SELECT id, batch_no, scene, subject, recipients, symbols, matched_count, "
                            + "success, send_message, created_at FROM email_push_log WHERE 1=1");
            List<Object> args = new ArrayList<>();
            if (scene != null && !scene.isBlank() && !"ALL".equalsIgnoreCase(scene)) {
                sql.append(" AND scene = ?");
                args.add(scene.trim());
            }
            if (keyword != null && !keyword.isBlank()) {
                String like = "%" + keyword.trim() + "%";
                sql.append(" AND (batch_no LIKE ? OR symbols LIKE ? OR subject LIKE ?)");
                args.add(like);
                args.add(like);
                args.add(like);
            }
            sql.append(" ORDER BY created_at DESC, id DESC LIMIT ?");
            args.add(lim);

            return jdbc.query(sql.toString(), (rs, rowNum) -> new LogSummary(
                    rs.getLong("id"),
                    rs.getString("batch_no"),
                    rs.getString("scene"),
                    rs.getString("subject"),
                    rs.getString("recipients"),
                    rs.getString("symbols"),
                    rs.getInt("matched_count"),
                    rs.getInt("success") == 1,
                    rs.getString("send_message"),
                    rs.getLong("created_at")), args.toArray());
        } catch (Exception e) {
            log.warn("Failed to query email_push_log list (check DB permissions or table): {}", e.getMessage());
            return List.of();
        }
    }

    public LogDetail detail(String batchNo) {
        if (jdbc == null || batchNo == null || batchNo.isBlank()) return null;
        try {
            ensureTable();
            List<LogDetail> rows = jdbc.query(
                    "SELECT id, batch_no, scene, subject, recipients, symbols, matched_count, "
                            + "success, send_message, html_body, created_at FROM email_push_log WHERE batch_no = ?",
                    (rs, rowNum) -> new LogDetail(
                            rs.getLong("id"),
                            rs.getString("batch_no"),
                            rs.getString("scene"),
                            rs.getString("subject"),
                            rs.getString("recipients"),
                            rs.getString("symbols"),
                            rs.getInt("matched_count"),
                            rs.getInt("success") == 1,
                            rs.getString("send_message"),
                            rs.getString("html_body"),
                            rs.getLong("created_at")),
                    batchNo.trim());
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            log.warn("Failed to query email_push_log detail (batchNo={}): {}", batchNo, e.getMessage());
            return null;
        }
    }

    private void ensureTable() {
        if (tableReady) return;
        synchronized (this) {
            if (tableReady) return;
            jdbc.execute(DDL);
            tableReady = true;
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
