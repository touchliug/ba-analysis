package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailNotificationServiceTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<JavaMailSender> providerOf(JavaMailSender sender) {
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sender);
        return provider;
    }

    @Test
    void parsesCommaSeparatedRecipientsAndSkipsWhenUnconfigured() {
        assertArrayEquals(
                new String[]{"a@qq.com", "b@163.com"},
                EmailNotificationService.parseRecipients(" a@qq.com , b@163.com ;  "));
        assertArrayEquals(new String[0], EmailNotificationService.parseRecipients("  , ; "));

        AppProperties props = new AppProperties();
        EmailNotificationService unconfigured =
                new EmailNotificationService(providerOf(null), props, "");

        assertFalse(unconfigured.isConfigured());
        EmailNotificationService.SendOutcome outcome =
                unconfigured.sendFourHourRiseEmail("标题", "<p>内容</p>");
        assertFalse(outcome.success());
        assertTrue(outcome.message().contains("未配置"));
    }

    @Test
    void sendsMimeMessageWhenConfigured() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);

        AppProperties props = new AppProperties();
        props.getFourHourAlert().getMail().setTo("user1@qq.com, user2@qq.com");
        EmailNotificationService svc =
                new EmailNotificationService(providerOf(sender), props, "sender@qq.com");

        assertTrue(svc.isConfigured());
        EmailNotificationService.SendOutcome outcome =
                svc.sendFourHourRiseEmail("[ba-analysis] 4h告警", "<table><tr><td>BTCUSDT</td></tr></table>");

        assertTrue(outcome.success());
        verify(sender).send(mime);
        assertEquals("[ba-analysis] 4h告警", mime.getSubject());
    }

    @Test
    void capturesMailExceptionGracefully() {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);
        doThrow(new MailSendException("535 auth failed")).when(sender).send(any(MimeMessage.class));

        AppProperties props = new AppProperties();
        props.getFourHourAlert().getMail().setFrom("bot@qq.com");
        props.getFourHourAlert().getMail().setTo("dest@qq.com");
        EmailNotificationService svc =
                new EmailNotificationService(providerOf(sender), props, "");

        EmailNotificationService.SendOutcome outcome =
                svc.sendFourHourRiseEmail("标题", "<p>内容</p>");

        assertFalse(outcome.success());
        assertTrue(outcome.message().contains("535 auth failed"));
    }

    @Test
    void recordsEmailWithBatchNoWhenEmailLogServiceIsPresent() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getDefaultInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);

        EmailLogService logSvc = new EmailLogService(
                mock(org.springframework.jdbc.core.JdbcTemplate.class), () -> 1_796_957_100_000L);
        EmailLogService spyLog = org.mockito.Mockito.spy(logSvc);

        AppProperties props = new AppProperties();
        props.getFourHourAlert().getMail().setTo("dest@qq.com");
        EmailNotificationService svc =
                new EmailNotificationService(providerOf(sender), props, "bot@qq.com", spyLog);

        EmailNotificationService.SendOutcome outcome = svc.sendFourHourRiseEmail(
                "[ba-analysis] 4h告警", "<div><table><tr><td>ZETAUSDT</td></tr></table></div>",
                java.util.List.of("ZETAUSDT"), 1);

        assertTrue(outcome.success());
        assertTrue(outcome.message().contains("4H-20261211-104500-01"));
        String body = (String) mime.getContent();
        assertTrue(body.contains("4H-20261211-104500-01"));
        verify(spyLog).record(
                org.mockito.ArgumentMatchers.eq("4H-20261211-104500-01"),
                org.mockito.ArgumentMatchers.eq("4h连涨告警"),
                org.mockito.ArgumentMatchers.eq("[ba-analysis] 4h告警"),
                org.mockito.ArgumentMatchers.eq("dest@qq.com"),
                org.mockito.ArgumentMatchers.eq(java.util.List.of("ZETAUSDT")),
                org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.eq(true),
                org.mockito.ArgumentMatchers.contains("4H-20261211-104500-01"),
                org.mockito.ArgumentMatchers.contains("回溯标号"));
    }
}
