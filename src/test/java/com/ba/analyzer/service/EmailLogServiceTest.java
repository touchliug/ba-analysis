package com.ba.analyzer.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailLogServiceTest {

    @Test
    void generatesScenePrefixedBatchNoAndAppendsFooter() {
        // 2026-12-11 10:45:00 Beijing = 2026-12-11 02:45:00 UTC = 1796957100000L
        EmailLogService service = new EmailLogService(mock(JdbcTemplate.class), () -> 1_796_957_100_000L);

        String sc = service.nextBatchNo("S级共振告警");
        String fh = service.nextBatchNo("4h连涨告警");
        String dy = service.nextBatchNo("每日早报");

        assertThat(sc).isEqualTo("SC-20261211-104500-01");
        assertThat(fh).isEqualTo("4H-20261211-104500-02");
        assertThat(dy).isEqualTo("DY-20261211-104500-03");

        String html = service.appendBatchFooter("<div><p>正文</p></div>", sc, "S级共振告警");
        assertThat(html).contains("回溯标号: <strong>" + sc + "</strong>");
        assertThat(html).endsWith("</div>");
    }

    @Test
    @SuppressWarnings("unchecked")
    void createsTableOnceAndPersistsAndQueriesLogs() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicInteger ddlCount = new AtomicInteger(0);
        when(jdbc.update(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        EmailLogService.LogSummary expected = new EmailLogService.LogSummary(
                1L, "SC-20261211-104500-01", "S级共振告警", "标题", "a@qq.com",
                "ZETAUSDT,SKYAIUSDT", 2, true, "已发送", 1_796_957_100_000L);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(expected));

        EmailLogService service = new EmailLogService(jdbc, () -> 1_796_957_100_000L);
        service.record("SC-20261211-104500-01", "S级共振告警", "标题", "a@qq.com",
                List.of("ZETAUSDT", "SKYAIUSDT"), 2, true, "已发送", "<div>ok</div>");
        List<EmailLogService.LogSummary> rows = service.list("S级共振告警", "ZETA", 20);

        verify(jdbc).execute(anyString()); // DDL 只建一次
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).batchNo()).isEqualTo("SC-20261211-104500-01");
        assertThat(rows.get(0).symbols()).contains("ZETAUSDT");
        assertThat(ddlCount.get()).isZero();
    }

    @Test
    void degradesGracefullyOnDatabaseFailureWhenQueryingLogs() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        org.mockito.Mockito.doThrow(new RuntimeException("read-only user")).when(jdbc).execute(anyString());
        EmailLogService service = new EmailLogService(jdbc, () -> 1_796_957_100_000L);

        assertThat(service.list("ALL", "", 20)).isEmpty();
        assertThat(service.detail("SC-20261211-104500-01")).isNull();
    }
}
