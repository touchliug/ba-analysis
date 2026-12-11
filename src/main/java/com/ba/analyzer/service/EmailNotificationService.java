package com.ba.analyzer.service;

import com.ba.analyzer.config.AppProperties;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;

/**
 * 邮件通知服务（支持 HTML 正文、多收件人逗号分隔及未配置时的安全降级）。
 */
@Slf4j
@Service
public class EmailNotificationService {

    public record SendOutcome(boolean success, String message) {
    }

    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final AppProperties appProperties;
    private final String mailUsername;
    private final EmailLogService emailLogService;

    @Autowired
    public EmailNotificationService(
            ObjectProvider<JavaMailSender> mailSenderProvider,
            AppProperties appProperties,
            @Value("${spring.mail.username:}") String mailUsername,
            ObjectProvider<EmailLogService> emailLogProvider) {
        this(mailSenderProvider, appProperties, mailUsername,
                emailLogProvider == null ? null : emailLogProvider.getIfAvailable());
    }

    public EmailNotificationService(
            ObjectProvider<JavaMailSender> mailSenderProvider,
            AppProperties appProperties,
            @Value("${spring.mail.username:}") String mailUsername) {
        this(mailSenderProvider, appProperties, mailUsername, (EmailLogService) null);
    }

    EmailNotificationService(
            ObjectProvider<JavaMailSender> mailSenderProvider,
            AppProperties appProperties,
            String mailUsername,
            EmailLogService emailLogService) {
        this.mailSenderProvider = mailSenderProvider;
        this.appProperties = appProperties;
        this.mailUsername = mailUsername == null ? "" : mailUsername.trim();
        this.emailLogService = emailLogService;
    }

    public static String[] parseRecipients(String rawTo) {
        if (rawTo == null || rawTo.isBlank()) return new String[0];
        return Arrays.stream(rawTo.split("[,;]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
    }

    public String resolveFrom() {
        var mailCfg = appProperties.getFourHourAlert().getMail();
        String configuredFrom = mailCfg != null && mailCfg.getFrom() != null ? mailCfg.getFrom().trim() : "";
        return !configuredFrom.isEmpty() ? configuredFrom : mailUsername;
    }

    public String[] resolveRecipients() {
        var mailCfg = appProperties.getFourHourAlert().getMail();
        return parseRecipients(mailCfg == null ? "" : mailCfg.getTo());
    }

    public boolean isConfigured() {
        return mailSenderProvider.getIfAvailable() != null
                && !resolveFrom().isEmpty()
                && resolveRecipients().length > 0;
    }

    public String missingConfigReason() {
        if (mailSenderProvider.getIfAvailable() == null) {
            return "未配置 SMTP 服务 (spring.mail.host)";
        }
        if (resolveFrom().isEmpty()) {
            return "未配置发件人邮箱 (MAIL_USERNAME 或 ALERT_MAIL_FROM)";
        }
        if (resolveRecipients().length == 0) {
            return "未配置收件人邮箱 (ALERT_MAIL_TO)";
        }
        return "";
    }

    public SendOutcome sendFourHourRiseEmail(String subject, String htmlBody) {
        return sendHtmlEmail(subject, htmlBody, "4h连涨告警", List.of(), 0);
    }

    public SendOutcome sendFourHourRiseEmail(String subject, String htmlBody, List<String> symbols, int matchedCount) {
        return sendHtmlEmail(subject, htmlBody, "4h连涨告警", symbols, matchedCount);
    }

    public SendOutcome sendHtmlEmail(String subject, String htmlBody, String scene) {
        return sendHtmlEmail(subject, htmlBody, scene, List.of(), 0);
    }

    public SendOutcome sendHtmlEmail(String subject, String htmlBody, String scene,
                                     List<String> symbols, int matchedCount) {
        String batchNo = emailLogService != null ? emailLogService.nextBatchNo(scene) : "";
        String finalHtml = (emailLogService != null && !batchNo.isEmpty())
                ? emailLogService.appendBatchFooter(htmlBody, batchNo, scene)
                : htmlBody;

        if (!isConfigured()) {
            String reason = missingConfigReason();
            log.warn("Skip sending {} email: {}", scene, reason);
            if (emailLogService != null) {
                emailLogService.record(batchNo, scene, subject, String.join(",", resolveRecipients()),
                        symbols, matchedCount, false, reason, finalHtml);
            }
            return new SendOutcome(false, reason);
        }
        JavaMailSender sender = mailSenderProvider.getIfAvailable();
        String from = resolveFrom();
        String[] recipients = resolveRecipients();
        String recipientsStr = String.join(",", recipients);
        try {
            MimeMessage mimeMessage = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, false, "UTF-8");
            helper.setFrom(from);
            helper.setTo(recipients);
            helper.setSubject(subject);
            helper.setText(finalHtml, true);
            sender.send(mimeMessage);
            String msg = String.format("已发送至 %d 个收件人 (%s)%s",
                    recipients.length, recipientsStr,
                    batchNo.isEmpty() ? "" : " [标号:" + batchNo + "]");
            log.info("{} email sent: subject='{}', {}", scene, subject, msg);
            if (emailLogService != null) {
                emailLogService.record(batchNo, scene, subject, recipientsStr,
                        symbols, matchedCount, true, msg, finalHtml);
            }
            return new SendOutcome(true, msg);
        } catch (Exception e) {
            String err = "发送失败: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            log.error("Failed to send {} email", scene, e);
            if (emailLogService != null) {
                emailLogService.record(batchNo, scene, subject, recipientsStr,
                        symbols, matchedCount, false, err, finalHtml);
            }
            return new SendOutcome(false, err);
        }
    }
}
