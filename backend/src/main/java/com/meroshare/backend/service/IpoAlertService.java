package com.meroshare.backend.service;

import com.meroshare.backend.entity.AppUser;
import com.meroshare.backend.entity.Notification;
import com.meroshare.backend.repository.AppUserRepository;
import com.meroshare.backend.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import java.net.URI;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class IpoAlertService {

    static final String NOTIFICATION_TYPE = "ipo_available";

    private final IpoService ipoService;
    private final AppUserRepository appUserRepository;
    private final NotificationRepository notificationRepository;
    private final EmailServiceClient emailServiceClient;

    @Value("${ipo.alerts.enabled:true}")
    private boolean enabled = true;

    @Value("${ipo.alerts.frontend-url:https://daskitta.vercel.app}")
    private String frontendUrl;

    @Scheduled(
            fixedDelayString = "${ipo.alerts.poll-delay-ms:1800000}",
            initialDelayString = "${ipo.alerts.initial-delay-ms:60000}"
    )
    public void checkAndNotify() {
        if (!enabled) {
            return;
        }

        List<Map> openIpos = ipoService.getOpenIposForAlerts();
        if (openIpos.isEmpty()) {
            return;
        }

        List<AppUser> users = appUserRepository.findByEnabledTrue();
        if (users.isEmpty()) {
            return;
        }

        String applyUrl = buildApplyUrl();
        for (Map ipo : openIpos) {
            IpoAlert alert = IpoAlert.from(ipo);
            if (alert == null) {
                log.warn("[IPO_ALERT] Skipping an IPO without a stable companyShareId");
                continue;
            }

            for (AppUser user : users) {
                notifyUser(user, alert, applyUrl);
            }
        }
    }

    private void notifyUser(AppUser user, IpoAlert alert, String applyUrl) {
        if (user.getEmail() == null || user.getEmail().isBlank()) {
            log.warn("[IPO_ALERT] Skipping verified user {} because no email is stored", user.getId());
            return;
        }

        String detail = "ipo:" + alert.shareId();
        if (notificationRepository.existsByAppUserAndTypeAndDetail(
                user, NOTIFICATION_TYPE, detail)) {
            return;
        }

        String subject = "IPO now open: " + alert.companyName();
        String body = buildTextBody(alert, applyUrl);
        String html = buildHtmlBody(alert, applyUrl);

        try {
            emailServiceClient.sendEmail(
                    user.getEmail(),
                    subject,
                    body,
                    html,
                    "DasKitta IPO Alerts"
            );
        } catch (RuntimeException e) {
            log.warn("[IPO_ALERT] Email failed for user {} IPO {}: {}",
                    user.getId(), alert.shareId(), e.getMessage());
            return;
        }

        notificationRepository.save(Notification.builder()
                .appUser(user)
                .type(NOTIFICATION_TYPE)
                .title(subject)
                .body(alert.companyName() + " is open for IPO application.")
                .detail(detail)
                .targetUrl("/ipo/apply")
                .build());
    }

    private String buildApplyUrl() {
        try {
            URI base = URI.create(frontendUrl.trim());
            if (base.getHost() == null
                    || (!"http".equalsIgnoreCase(base.getScheme())
                    && !"https".equalsIgnoreCase(base.getScheme()))) {
                throw new IllegalArgumentException("Expected an absolute HTTP(S) URL");
            }
            return base.resolve("/ipo/apply").toString();
        } catch (Exception e) {
            throw new IllegalStateException("Invalid ipo.alerts.frontend-url: " + frontendUrl, e);
        }
    }

    private String buildTextBody(IpoAlert alert, String applyUrl) {
        StringBuilder body = new StringBuilder()
                .append("DasKitta IPO Alert\n\n")
                .append(alert.companyName())
                .append(" is now open for IPO application.\n");
        if (!alert.scrip().isBlank()) {
            body.append("Scrip: ").append(alert.scrip()).append('\n');
        }
        if (!alert.closeDate().isBlank()) {
            body.append("Closing date: ").append(alert.closeDate()).append('\n');
        }
        return body.append("\nApply now: ").append(applyUrl)
                .append("\n\nYou received this email because you have a verified DasKitta account.")
                .toString();
    }

    private String buildHtmlBody(IpoAlert alert, String applyUrl) {
        String companyName = HtmlUtils.htmlEscape(alert.companyName());
        String scrip = HtmlUtils.htmlEscape(alert.scrip());
        String closeDate = HtmlUtils.htmlEscape(alert.closeDate());
        String escapedUrl = HtmlUtils.htmlEscape(applyUrl);

        StringBuilder details = new StringBuilder();
        if (!scrip.isBlank()) {
            details.append("<p><strong>Scrip:</strong> ").append(scrip).append("</p>");
        }
        if (!closeDate.isBlank()) {
            details.append("<p><strong>Closing date:</strong> ").append(closeDate).append("</p>");
        }

        return "<!doctype html>"
                + "<html><body style=\"margin:0;padding:24px;background:#f8fafc;font-family:Arial,sans-serif;color:#0f172a;\">"
                + "<div style=\"max-width:560px;margin:auto;background:#ffffff;border:1px solid #e2e8f0;border-radius:16px;padding:28px;\">"
                + "<p style=\"margin:0 0 12px;color:#2563eb;font-weight:700;\">DasKitta IPO Alert</p>"
                + "<h1 style=\"margin:0 0 12px;font-size:24px;\">" + companyName + " is now open</h1>"
                + "<p style=\"line-height:1.6;\">This IPO is available for application in DasKitta.</p>"
                + details
                + "<p style=\"margin:28px 0;\"><a href=\"" + escapedUrl + "\" "
                + "style=\"display:inline-block;padding:12px 20px;border-radius:999px;background:#2563eb;color:#ffffff;text-decoration:none;font-weight:700;\">"
                + "Open Apply IPO</a></p>"
                + "<p style=\"font-size:12px;color:#64748b;\">You received this email because you have a verified DasKitta account.</p>"
                + "</div></body></html>";
    }

    private record IpoAlert(String shareId, String companyName, String scrip, String closeDate) {
        private static IpoAlert from(Map ipo) {
            String shareId = text(ipo.get("companyShareId"));
            if (shareId.isBlank()) {
                return null;
            }

            String companyName = text(ipo.get("companyName"));
            if (companyName.isBlank()) {
                companyName = "A new IPO";
            }

            return new IpoAlert(
                    shareId,
                    companyName,
                    text(ipo.get("scrip")),
                    text(ipo.get("issueCloseDate"))
            );
        }

        private static String text(Object value) {
            return value == null ? "" : String.valueOf(value).trim();
        }
    }
}
