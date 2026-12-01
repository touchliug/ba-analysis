package com.ba.analyzer.controller;

import com.ba.analyzer.service.EmailNotificationService;
import com.ba.analyzer.service.FourHourRiseAlertService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FourHourRiseAlertControllerTest {

    private static FourHourRiseAlertService.ScanResult empty(int periods) {
        return new FourHourRiseAlertService.ScanResult(
                System.currentTimeMillis(), 522, 0, periods, periods, 2, 10, 0, 0L, 0L,
                new FourHourRiseAlertService.MailStatus(false, false, 0L, 0L, "未配置"),
                List.of());
    }

    @Test
    void clampsPeriodsAndReturnsLatest() {
        FourHourRiseAlertService svc = mock(FourHourRiseAlertService.class);
        when(svc.getLatest(2, true)).thenReturn(empty(2));
        when(svc.getLatest(10, false)).thenReturn(empty(10));
        FourHourRiseAlertController controller = new FourHourRiseAlertController(svc);

        ResponseEntity<?> lo = controller.fourHourRise(1, true);
        ResponseEntity<?> hi = controller.fourHourRise(99, false);

        assertEquals(200, lo.getStatusCode().value());
        assertEquals(200, hi.getStatusCode().value());
        verify(svc).getLatest(2, true);
        verify(svc).getLatest(10, false);
    }

    @Test
    void returns503WhenBusyAnd500OnError() {
        FourHourRiseAlertService svc = mock(FourHourRiseAlertService.class);
        when(svc.getLatest(2, true)).thenThrow(new FourHourRiseAlertService.ScanBusyException());
        when(svc.getLatest(2, false)).thenThrow(new IllegalStateException("db down"));
        FourHourRiseAlertController controller = new FourHourRiseAlertController(svc);

        assertEquals(503, controller.fourHourRise(2, true).getStatusCode().value());
        assertEquals(500, controller.fourHourRise(2, false).getStatusCode().value());
    }

    @Test
    void usesConfiguredPeriodsWhenParamMissing() {
        FourHourRiseAlertService svc = mock(FourHourRiseAlertService.class);
        when(svc.configuredPeriods()).thenReturn(3);
        when(svc.getLatest(3, false)).thenReturn(empty(3));
        when(svc.sendManualAlertEmail(3))
                .thenReturn(new EmailNotificationService.SendOutcome(true, "已发送"));
        when(svc.currentMailStatus()).thenReturn(
                new FourHourRiseAlertService.MailStatus(true, true, 123L, 456L, "已发送"));
        FourHourRiseAlertController controller = new FourHourRiseAlertController(svc);

        assertEquals(200, controller.fourHourRise(null, false).getStatusCode().value());
        assertEquals(200, controller.sendMail(null).getStatusCode().value());
        verify(svc).getLatest(3, false);
        verify(svc).sendManualAlertEmail(3);
    }

    @Test
    void sendMailReturns200OnSuccessAnd400OnFailure() {
        FourHourRiseAlertService svc = mock(FourHourRiseAlertService.class);
        when(svc.currentMailStatus()).thenReturn(
                new FourHourRiseAlertService.MailStatus(true, true, 123L, 456L, "已发送"));
        when(svc.sendManualAlertEmail(2))
                .thenReturn(new EmailNotificationService.SendOutcome(true, "已发送至 1 个收件人"));
        when(svc.sendManualAlertEmail(3))
                .thenReturn(new EmailNotificationService.SendOutcome(false, "未配置收件人邮箱"));
        FourHourRiseAlertController controller = new FourHourRiseAlertController(svc);

        ResponseEntity<Map<String, Object>> ok = controller.sendMail(2);
        assertEquals(200, ok.getStatusCode().value());
        assertNotNull(ok.getBody());
        assertEquals(Boolean.TRUE, ok.getBody().get("success"));

        ResponseEntity<Map<String, Object>> bad = controller.sendMail(3);
        assertEquals(400, bad.getStatusCode().value());
        assertNotNull(bad.getBody());
        assertEquals(Boolean.FALSE, bad.getBody().get("success"));
    }
}
