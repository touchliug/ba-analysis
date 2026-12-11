package com.ba.analyzer.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.sql.ResultSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AlertServiceTest {

    private static final long HOUR = 3_600_000L;

    @Test
    void volRatioExcludesCurrentSpikeBarFromBaseline() {
        long nowHour = (System.currentTimeMillis() / HOUR) * HOUR;
        long lastClosedHour = nowHour - HOUR;

        // 构造 27 根已收盘 1h K 线：前 26 根每小时成交 10 万 U（基准均量 = 10 万 U），
        // 最新已收盘根成交突增至 120 万 U（真实量比 = 12.0x >= 10x VOL 阈值；
        // 旧逻辑若把当根算入均量，分母被拉高至 (230万+120万)/24=14.58万，量比会被压低到 8.23x 而漏报）。
        JdbcTemplate jdbc = new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> queryForList(String sql, Class<T> elementType) {
                return (List<T>) List.of("SPIKEUSDT");
            }

            @Override
            public void query(String sql, RowCallbackHandler rch, Object... args) {
                if (!sql.contains("FROM klines")) {
                    return;
                }
                try {
                    for (int idx = 0; idx < 27; idx++) {
                        long openTime = lastClosedHour - (26 - idx) * HOUR;
                        double close = idx == 26 ? 102.0 : 100.0; // 涨幅 +2% (<8%)，专门验证 VOL 信号
                        double qvol = idx == 26 ? 1_200_000.0 : 100_000.0;

                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("symbol")).thenReturn("SPIKEUSDT");
                        when(rs.getLong("open_time")).thenReturn(openTime);
                        when(rs.getDouble("c")).thenReturn(close);
                        when(rs.getDouble("v")).thenReturn(qvol);
                        rch.processRow(rs);
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        AlertService service = new AlertService(jdbc);
        List<AlertService.Alert> alerts = service.scan(2);

        assertEquals(1, alerts.size(), "12倍放量应触发 VOL 异动预警，不应因当根计入分母而漏报");
        AlertService.Alert alert = alerts.get(0);
        assertEquals("VOL", alert.type());
        assertEquals(12.0, alert.volRatio(), 1e-6, "量比应基于前24根均量计算");
        assertEquals(23 * 100_000.0 + 1_200_000.0, alert.quote24h(), 1e-2, "24h滚动成交额应保持完整");
    }

    @Test
    void oiChangeAlignsBarOpenToBarCloseSnapshots() {
        long nowHour = (System.currentTimeMillis() / HOUR) * HOUR;
        long lastClosedHour = nowHour - HOUR;

        JdbcTemplate jdbc = new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> queryForList(String sql, Class<T> elementType) {
                return (List<T>) List.of("OICOINSUSDT");
            }

            @Override
            public void query(String sql, RowCallbackHandler rch, Object... args) {
                try {
                    if (sql.contains("FROM klines")) {
                        for (int idx = 0; idx < 27; idx++) {
                            long openTime = lastClosedHour - (26 - idx) * HOUR;
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getString("symbol")).thenReturn("OICOINSUSDT");
                            when(rs.getLong("open_time")).thenReturn(openTime);
                            when(rs.getDouble("c")).thenReturn(100.0);
                            when(rs.getDouble("v")).thenReturn(500_000.0);
                            rch.processRow(rs);
                        }
                    } else if (sql.contains("FROM open_interest")) {
                        // lastClosedHour - 1h = 1000, lastClosedHour (open) = 1000, lastClosedHour + 1h (close) = 1200 (+20% OI)
                        long[] ts = {lastClosedHour - HOUR, lastClosedHour, lastClosedHour + HOUR};
                        double[] vals = {1000.0, 1000.0, 1200.0};
                        for (int i = 0; i < ts.length; i++) {
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getString("symbol")).thenReturn("OICOINSUSDT");
                            when(rs.getLong("t")).thenReturn(ts[i]);
                            when(rs.getObject("v")).thenReturn(vals[i]);
                            rch.processRow(rs);
                        }
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        AlertService service = new AlertService(jdbc);
        List<AlertService.Alert> alerts = service.scan(2);

        assertEquals(1, alerts.size());
        assertEquals("OI", alerts.get(0).type());
        assertEquals(lastClosedHour, alerts.get(0).time());
        assertEquals(0.20, alerts.get(0).oiChg1h(), 1e-6);
    }
}
