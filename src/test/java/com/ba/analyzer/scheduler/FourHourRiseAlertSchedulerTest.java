package com.ba.analyzer.scheduler;

import com.ba.analyzer.config.AppProperties;
import com.ba.analyzer.service.FourHourRiseAlertService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FourHourRiseAlertSchedulerTest {

    @Test
    void skipsWhenDisabled() {
        FourHourRiseAlertService svc = mock(FourHourRiseAlertService.class);
        AppProperties props = new AppProperties();
        props.getFourHourAlert().setEnabled(false);

        new FourHourRiseAlertScheduler(svc, props).runFourHourAlert();

        verifyNoInteractions(svc);
    }

    @Test
    void runsScheduledScanAndAlertWhenEnabled() {
        FourHourRiseAlertService svc = mock(FourHourRiseAlertService.class);
        AppProperties props = new AppProperties();
        props.getFourHourAlert().setEnabled(true);
        when(svc.runScheduledScanAndAlert()).thenReturn(
                new FourHourRiseAlertService.ScanResult(
                        1000L, 522, 3, 2, 2, 2, 10, 0, 0L, 0L,
                        new FourHourRiseAlertService.MailStatus(true, true, 1000L, 0L, "已发送"),
                        List.of()));

        new FourHourRiseAlertScheduler(svc, props).runFourHourAlert();

        verify(svc).runScheduledScanAndAlert();
    }

    @Test
    void swallowsException() {
        FourHourRiseAlertService svc = mock(FourHourRiseAlertService.class);
        when(svc.runScheduledScanAndAlert()).thenThrow(new IllegalStateException("db down"));
        AppProperties props = new AppProperties();

        new FourHourRiseAlertScheduler(svc, props).runFourHourAlert();

        verify(svc).runScheduledScanAndAlert();
    }
}
