package com.ba.analyzer.service;

import com.ba.analyzer.model.KlineData;
import com.ba.analyzer.model.OpenInterestData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DataFetchServiceTest {

    @Mock
    private JdbcDataStore dataStore;

    @InjectMocks
    private DataFetchService dataFetchService;

    @Test
    void reusesCachedKlinesWhenSmallerWindowIsRequested() {
        when(dataStore.getKlinesBatch(anyList(), eq("1d"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", klines(6)));

        Map<String, List<KlineData>> first = dataFetchService.fetchDailyKlines(List.of("BTCUSDT"), 5);
        Map<String, List<KlineData>> second = dataFetchService.fetchDailyKlines(List.of("BTCUSDT"), 3);

        assertEquals(5, first.get("BTCUSDT").size());
        assertEquals(3, second.get("BTCUSDT").size());
        verify(dataStore, times(1)).getKlinesBatch(anyList(), eq("1d"), anyInt(), anyLong());
    }

    @Test
    void refetchesWhenSymbolUniverseChanges() {
        when(dataStore.getKlinesBatch(anyList(), eq("1d"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", klines(6)))
                .thenReturn(Map.of("ETHUSDT", klines(6)));

        dataFetchService.fetchDailyKlines(List.of("BTCUSDT"), 5);
        dataFetchService.fetchDailyKlines(List.of("ETHUSDT"), 5);

        verify(dataStore, times(2)).getKlinesBatch(anyList(), eq("1d"), anyInt(), anyLong());
    }

    @Test
    void keepsDailyAndHourlyCachesSeparate() {
        when(dataStore.getKlinesBatch(anyList(), eq("1d"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", klines(6)));
        when(dataStore.getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", klines(6)));

        dataFetchService.fetchKlines(List.of("BTCUSDT"), "1d", 5);
        dataFetchService.fetchKlines(List.of("BTCUSDT"), "1h", 5);
        dataFetchService.fetchKlines(List.of("BTCUSDT"), "1d", 5);
        dataFetchService.fetchKlines(List.of("BTCUSDT"), "1h", 5);

        verify(dataStore, times(1)).getKlinesBatch(anyList(), eq("1d"), anyInt(), anyLong());
        verify(dataStore, times(1)).getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong());
    }

    @Test
    void supportsFourHourIntervalAndKeepsCacheSeparate() {
        assertEquals(4 * 3_600_000L, DataFetchService.intervalMillis("4h"));

        when(dataStore.getKlinesBatch(anyList(), eq("4h"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", klines(6)));
        when(dataStore.getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", klines(6)));

        dataFetchService.fetchKlines(List.of("BTCUSDT"), "4h", 4);
        dataFetchService.fetchKlines(List.of("BTCUSDT"), "4h", 2);
        dataFetchService.fetchKlines(List.of("BTCUSDT"), "1h", 4);

        verify(dataStore, times(1)).getKlinesBatch(anyList(), eq("4h"), anyInt(), anyLong());
        verify(dataStore, times(1)).getKlinesBatch(anyList(), eq("1h"), anyInt(), anyLong());
    }

    @Test
    void readsOpenInterestForRequestedPeriod() {
        OpenInterestData oi = new OpenInterestData();
        oi.setSymbol("BTCUSDT");
        oi.setSumOpenInterest("100");
        when(dataStore.getOpenInterestBatch(anyList(), eq("1h"), anyInt(), anyLong()))
                .thenReturn(Map.of("BTCUSDT", List.of(oi)));

        Map<String, List<OpenInterestData>> result =
                dataFetchService.fetchOpenInterestHistoryBatch(List.of("BTCUSDT"), "1h", 6);

        assertEquals(1, result.get("BTCUSDT").size());
        verify(dataStore).getOpenInterestBatch(anyList(), eq("1h"), anyInt(), anyLong());
    }

    @Test
    void boundsOpenInterestQueryByTime() {
        when(dataStore.getOpenInterestBatch(anyList(), eq("1h"), anyInt(), anyLong()))
                .thenReturn(Map.of());

        long before = System.currentTimeMillis();
        dataFetchService.fetchOpenInterestHistoryBatch(List.of("BTCUSDT"), "1h", 4);
        long after = System.currentTimeMillis();

        ArgumentCaptor<Long> since = ArgumentCaptor.forClass(Long.class);
        verify(dataStore).getOpenInterestBatch(anyList(), eq("1h"), eq(4), since.capture());
        // limit 4 + 10 根余量 = 14 小时; 下界必须落在这个窗口内, 否则会漏掉最新 OI
        long margin = 14 * 3_600_000L;
        assertTrue(since.getValue() <= after - margin, "since too new: " + since.getValue());
        assertTrue(since.getValue() >= before - margin, "since too old: " + since.getValue());
    }

    @Test
    void boundsLongShortRatioQueryByTimeAndFiltersStaleFundingRates() {
        when(dataStore.getLongShortRatioBatch(anyList(), eq("TOP_POSITION"), eq("1h"), anyInt(), anyLong()))
                .thenReturn(Map.of());
        long before = System.currentTimeMillis();
        dataFetchService.getLongShortRatioBatch(List.of("BTCUSDT"), "TOP_POSITION", "1h", 10);
        long after = System.currentTimeMillis();

        ArgumentCaptor<Long> since = ArgumentCaptor.forClass(Long.class);
        verify(dataStore).getLongShortRatioBatch(anyList(), eq("TOP_POSITION"), eq("1h"), eq(10), since.capture());
        long margin = 20 * 3_600_000L;
        assertTrue(since.getValue() <= after - margin && since.getValue() >= before - margin);

        // 资金费率快照新鲜度过滤: 滞后超过 2h 的旧快照剔除，2h 内及测试未填时间戳(0)保留
        long now = System.currentTimeMillis();
        com.ba.analyzer.model.PremiumIndexData fresh = new com.ba.analyzer.model.PremiumIndexData();
        fresh.setSymbol("FRESHUSDT");
        fresh.setLastFundingRate("-0.0012");
        fresh.setTime(now - 30 * 60_000L);

        com.ba.analyzer.model.PremiumIndexData stale = new com.ba.analyzer.model.PremiumIndexData();
        stale.setSymbol("DELISTEDUSDT");
        stale.setLastFundingRate("-0.0099");
        stale.setTime(now - 5 * 3_600_000L);

        when(dataStore.getAllPremiumIndex()).thenReturn(List.of(fresh, stale));
        Map<String, Double> rates = dataFetchService.getLastFundingRates();
        assertEquals(1, rates.size());
        assertEquals(-0.0012, rates.get("FRESHUSDT"), 1e-9);
    }

    @Test
    void reusesCachedOpenInterestWhenSmallerWindowIsRequested() {
        List<OpenInterestData> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            OpenInterestData o = new OpenInterestData();
            o.setSymbol("BTCUSDT");
            o.setTimestamp(i * 86_400_000L);
            o.setSumOpenInterest(String.valueOf(100 + i));
            list.add(o);
        }
        when(dataStore.getOpenInterestBatch(anyList(), eq("1d"), eq(6), anyLong()))
                .thenReturn(Map.of("BTCUSDT", list));

        Map<String, List<OpenInterestData>> first =
                dataFetchService.fetchOpenInterestHistoryBatch(List.of("BTCUSDT"), 6);
        Map<String, List<OpenInterestData>> second =
                dataFetchService.fetchOpenInterestHistoryBatch(List.of("BTCUSDT"), 3);

        assertEquals(6, first.get("BTCUSDT").size());
        assertEquals(3, second.get("BTCUSDT").size());
        verify(dataStore, times(1)).getOpenInterestBatch(anyList(), eq("1d"), eq(6), anyLong());
    }

    private static List<KlineData> klines(int count) {
        long day = 86_400_000L;
        List<KlineData> klines = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            KlineData k = new KlineData();
            k.setOpenTime(i * day);
            k.setCloseTime((i + 1) * day - 1);
            k.setOpen("10");
            k.setHigh("11");
            k.setLow("9");
            k.setClose("10.5");
            k.setQuoteAssetVolume("1000");
            klines.add(k);
        }
        return klines;
    }
}
