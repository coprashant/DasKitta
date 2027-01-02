package com.meroshare.backend.service;

import com.meroshare.backend.entity.AppUser;
import com.meroshare.backend.entity.Notification;
import com.meroshare.backend.repository.AppUserRepository;
import com.meroshare.backend.repository.NotificationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IpoAlertServiceTest {

    @Mock private IpoService ipoService;
    @Mock private AppUserRepository appUserRepository;
    @Mock private NotificationRepository notificationRepository;
    @Mock private EmailServiceClient emailServiceClient;
    @InjectMocks private IpoAlertService ipoAlertService;

    private AppUser user;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(ipoAlertService, "enabled", true);
        ReflectionTestUtils.setField(
                ipoAlertService,
                "frontendUrl",
                "https://daskitta.vercel.app"
        );

        user = AppUser.builder()
                .id(7L)
                .username("verified-user")
                .email("verified@example.com")
                .enabled(true)
                .build();
    }

    private void stubOpenIpo() {
        when(ipoService.getOpenIposForAlerts()).thenReturn(List.of(Map.of(
                "companyShareId", 812,
                "companyName", "Example & Co",
                "scrip", "EXAMPLE",
                "issueCloseDate", "May 27, 2026 5:00:00 PM"
        )));
        when(appUserRepository.findByEnabledTrue()).thenReturn(List.of(user));
    }

    @Test
    void emailsVerifiedUserAndCreatesOneDeduplicationRecord() {
        stubOpenIpo();
        when(notificationRepository.existsByAppUserAndTypeAndDetail(
                user, IpoAlertService.NOTIFICATION_TYPE, "ipo:812"
        )).thenReturn(false);

        ipoAlertService.checkAndNotify();

        verify(emailServiceClient).sendEmail(
                eq("verified@example.com"),
                eq("A new IPO is calling: Example & Co"),
                contains("https://daskitta.vercel.app/ipo/apply"),
                contains("https://daskitta.vercel.app/ipo/apply"),
                eq("DasKitta IPO Alerts")
        );
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(emailServiceClient).sendEmail(
                eq("verified@example.com"),
                eq("A new IPO is calling: Example & Co"),
                any(String.class),
                html.capture(),
                eq("DasKitta IPO Alerts")
        );
        assertTrue(html.getValue().contains("Example &amp; Co"));
        assertTrue(html.getValue().contains("A fresh opportunity, verified-user."));
        assertTrue(html.getValue().contains("IPO window open"));
        assertTrue(html.getValue().contains("Review &amp; apply for this IPO"));

        ArgumentCaptor<Notification> saved = ArgumentCaptor.forClass(Notification.class);
        verify(notificationRepository).save(saved.capture());
        org.junit.jupiter.api.Assertions.assertEquals(
                IpoAlertService.NOTIFICATION_TYPE, saved.getValue().getType());
        org.junit.jupiter.api.Assertions.assertEquals(
                "ipo:812", saved.getValue().getDetail());
        org.junit.jupiter.api.Assertions.assertEquals(
                "/ipo/apply", saved.getValue().getTargetUrl());
    }

    @Test
    void doesNotEmailOrCreateAnotherRecordWhenAlreadyNotified() {
        stubOpenIpo();
        when(notificationRepository.existsByAppUserAndTypeAndDetail(
                user, IpoAlertService.NOTIFICATION_TYPE, "ipo:812"
        )).thenReturn(true);

        ipoAlertService.checkAndNotify();

        verify(emailServiceClient, never()).sendEmail(any(), any(), any(), any(), any());
        verify(notificationRepository, never()).save(any());
    }

    @Test
    void leavesNoMarkerWhenEmailFailsSoNextPollCanRetry() {
        stubOpenIpo();
        when(notificationRepository.existsByAppUserAndTypeAndDetail(
                user, IpoAlertService.NOTIFICATION_TYPE, "ipo:812"
        )).thenReturn(false);
        org.mockito.Mockito.doThrow(new RuntimeException("email provider unavailable"))
                .when(emailServiceClient)
                .sendEmail(any(), any(), any(), any(), any());

        ipoAlertService.checkAndNotify();

        verify(notificationRepository, never()).save(any());
    }

    @Test
    void doesNothingWhenAlertsAreDisabled() {
        ReflectionTestUtils.setField(ipoAlertService, "enabled", false);

        ipoAlertService.checkAndNotify();

        verify(ipoService, never()).getOpenIposForAlerts();
    }
}
