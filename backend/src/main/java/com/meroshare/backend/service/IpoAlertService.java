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

        String subject = "A new IPO is calling: " + alert.companyName();
        String body = buildTextBody(user, alert, applyUrl);
        String html = buildHtmlBody(user, alert, applyUrl);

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

    private String buildTextBody(AppUser user, IpoAlert alert, String applyUrl) {
        StringBuilder body = new StringBuilder()
                .append("Hey ")
                .append(displayName(user))
                .append(", a new opportunity is open!\n\n")
                .append(alert.companyName())
                .append(" is now accepting IPO applications through DasKitta.\n");
        if (!alert.scrip().isBlank()) {
            body.append("Scrip: ").append(alert.scrip()).append('\n');
        }
        if (!alert.closeDate().isBlank()) {
            body.append("Application window closes: ").append(alert.closeDate()).append('\n');
        }
        return body.append("\nReview the IPO and apply from your dashboard: ").append(applyUrl)
                .append("\n\nA little heads-up from DasKitta: always review the issue details ")
                .append("before applying.")
                .append("\n\nYou are receiving this because your DasKitta account is verified.")
                .toString();
    }

    private String buildHtmlBody(AppUser user, IpoAlert alert, String applyUrl) {
        String greetingName = HtmlUtils.htmlEscape(displayName(user));
        String companyName = HtmlUtils.htmlEscape(alert.companyName());
        String scrip = HtmlUtils.htmlEscape(alert.scrip());
        String closeDate = HtmlUtils.htmlEscape(alert.closeDate());
        String escapedUrl = HtmlUtils.htmlEscape(applyUrl);

        StringBuilder details = new StringBuilder(
                "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" "
                        + "style=\"margin:24px 0; background-color:#F8FAFC; border:1px solid #E2E8F0; "
                        + "border-radius:12px;\">"
        );
        if (!scrip.isBlank()) {
            details.append("<tr><td style=\"padding:16px 18px 10px; width:42%; font-size:12px; "
                            + "font-weight:700; letter-spacing:0.8px; text-transform:uppercase; color:#64748B;\">Scrip</td>")
                    .append("<td style=\"padding:16px 18px 10px; font-size:15px; font-weight:700; color:#0F172A;\">")
                    .append(scrip).append("</td></tr>");
        }
        if (!closeDate.isBlank()) {
            details.append("<tr><td style=\"padding:")
                    .append(scrip.isBlank() ? "16px 18px" : "10px 18px 16px")
                    .append("; width:42%; font-size:12px; font-weight:700; letter-spacing:0.8px; "
                            + "text-transform:uppercase; color:#64748B;\">Closes</td>")
                    .append("<td style=\"padding:")
                    .append(scrip.isBlank() ? "16px 18px" : "10px 18px 16px")
                    .append("; font-size:15px; font-weight:600; color:#0F172A;\">")
                    .append(closeDate).append("</td></tr>");
        }
        details.append("</table>");

        return "<!DOCTYPE html>"
                + "<html lang=\"en\"><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">"
                + "<title>New IPO: " + companyName + "</title></head>"
                + "<body style=\"margin:0; padding:0; background-color:#F3F4F6; "
                + "font-family:-apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, 'Helvetica Neue', Arial, sans-serif;\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" "
                + "style=\"background-color:#F3F4F6; padding:40px 16px;\"><tr><td align=\"center\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" "
                + "style=\"max-width:512px; background-color:#FFFFFF; border-radius:16px; overflow:hidden; "
                + "border:1px solid #E5E7EB; box-shadow:0 10px 15px -3px rgba(0,0,0,0.05);\">"
                + "<tr><td style=\"background-color:#0F172A; padding:28px 36px;\">"
                + "<span style=\"color:#FFFFFF; font-size:22px; font-weight:800; letter-spacing:-0.5px;\">DasKitta</span>"
                + "</td></tr>"
                + "<tr><td style=\"padding:36px 36px 32px;\">"
                + "<span style=\"display:inline-block; padding:6px 10px; border-radius:999px; "
                + "background-color:#DCFCE7; color:#166534; font-size:11px; font-weight:800; "
                + "letter-spacing:0.8px; text-transform:uppercase;\">IPO window open</span>"
                + "<h1 style=\"margin:18px 0 10px; font-size:26px; font-weight:800; "
                + "color:#0F172A; line-height:1.25;\">A fresh opportunity, " + greetingName + ".</h1>"
                + "<p style=\"margin:0; font-size:15px; line-height:1.65; color:#475569;\">"
                + "<strong style=\"color:#0F172A;\">" + companyName + "</strong> is now accepting IPO applications."
                + "</p>"
                + details
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"margin:0 0 24px;\">"
                + "<tr><td><a href=\"" + escapedUrl + "\" style=\"display:block; padding:15px 22px; "
                + "border-radius:10px; background-color:#2563EB; color:#FFFFFF; text-align:center; "
                + "text-decoration:none; font-size:15px; font-weight:800;\">Review &amp; apply for this IPO</a></td></tr>"
                + "</table>"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" "
                + "style=\"background-color:#EFF6FF; border-left:4px solid #3B82F6; border-radius:4px;\">"
                + "<tr><td style=\"padding:12px 16px;\"><p style=\"margin:0; font-size:13px; line-height:1.5; color:#1E3A8A;\">"
                + "A quick reminder: review the issue details and your information carefully before submitting your application."
                + "</p></td></tr></table>"
                + "<p style=\"margin:22px 0 0; font-size:13px; line-height:1.5; color:#94A3B8;\">"
                + "The window closes sooner than it feels. We will keep an eye out for the next one too."
                + "</p></td></tr>"
                + "<tr><td style=\"padding:24px 36px; background-color:#F8FAFC; border-top:1px solid #F1F5F9; text-align:center;\">"
                + "<p style=\"margin:0 0 4px; font-size:12px; font-weight:500; color:#64748B;\">&copy; "
                + java.time.Year.now().getValue() + " DasKitta. All rights reserved.</p>"
                + "<p style=\"margin:0; font-size:12px; color:#94A3B8;\">"
                + "Sent to your verified DasKitta account. Please do not reply directly to this message.</p>"
                + "</td></tr></table></td></tr></table></body></html>";
    }

    private String displayName(AppUser user) {
        String username = user.getUsername();
        return username == null || username.isBlank() ? "there" : username.trim();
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
