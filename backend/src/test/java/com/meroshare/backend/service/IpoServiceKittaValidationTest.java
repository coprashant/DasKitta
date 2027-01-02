package com.meroshare.backend.service;

import com.meroshare.backend.dto.IpoApplyRequest;
import com.meroshare.backend.dto.IpoIssueDetails;
import com.meroshare.backend.entity.AppUser;
import com.meroshare.backend.entity.MeroshareAccount;
import com.meroshare.backend.exception.UserInputException;
import com.meroshare.backend.repository.AppUserRepository;
import com.meroshare.backend.repository.MeroshareAccountRepository;
import com.meroshare.backend.security.EncryptionUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IpoServiceKittaValidationTest {

    @Mock private AppUserRepository appUserRepository;
    @Mock private MeroshareAccountRepository accountRepository;
    @Mock private MeroshareApiService meroshareApiService;
    @Mock private EncryptionUtil encryptionUtil;
    @InjectMocks private IpoService ipoService;

    @BeforeEach
    void setUp() throws Exception {
        AppUser user = new AppUser();
        user.setId(1L);
        MeroshareAccount account = new MeroshareAccount();
        account.setPassword("enc");
        when(appUserRepository.findByUsername("u")).thenReturn(Optional.of(user));
        when(accountRepository.findByAppUserId(1L)).thenReturn(List.of(account));
        when(encryptionUtil.decryptDetailed(anyString()))
                .thenReturn(new EncryptionUtil.DecryptResult("plain", false));
        when(meroshareApiService.login(any(), any(), any())).thenReturn("token");
    }

    private IpoApplyRequest request(int kitta) {
        IpoApplyRequest r = new IpoApplyRequest();
        r.setShareId("787");
        r.setKitta(kitta);
        return r;
    }

    private IpoIssueDetails details(Integer min, Integer max) {
        return IpoIssueDetails.builder().minUnit(min).maxUnit(max).build();
    }

    @Test
    void usesIssueMinimumAndMaximum() {
        when(meroshareApiService.getIpoDetails("token", 787)).thenReturn(details(5, 100));

        assertDoesNotThrow(() -> ipoService.validateKitta(request(5), "u"));
        assertDoesNotThrow(() -> ipoService.validateKitta(request(100), "u"));
        assertThrows(UserInputException.class, () -> ipoService.validateKitta(request(4), "u"));
        assertThrows(UserInputException.class, () -> ipoService.validateKitta(request(101), "u"));
    }

    @Test
    void enforcesMultipleOfMinUnit() {
        when(meroshareApiService.getIpoDetails("token", 787)).thenReturn(details(10, 100));

        assertDoesNotThrow(() -> ipoService.validateKitta(request(30), "u"));
        assertThrows(UserInputException.class, () -> ipoService.validateKitta(request(15), "u"));
    }

    @Test
    void multipleCheckCanBeSwitchedOff() {
        ReflectionTestUtils.setField(ipoService, "kittaEnforceMultiple", false);
        when(meroshareApiService.getIpoDetails("token", 787)).thenReturn(details(10, 100));

        assertDoesNotThrow(() -> ipoService.validateKitta(request(15), "u"));
        assertThrows(UserInputException.class, () -> ipoService.validateKitta(request(5), "u"));
    }

    @Test
    void wholeCheckCanBeSwitchedOff() {
        ReflectionTestUtils.setField(ipoService, "kittaValidationEnabled", false);
        when(meroshareApiService.getIpoDetails("token", 787)).thenReturn(details(10, 100));

        assertDoesNotThrow(() -> ipoService.validateKitta(request(1), "u"));
    }

    @Test
    void ignoresInconsistentMaximum() {
        when(meroshareApiService.getIpoDetails("token", 787)).thenReturn(details(10, 5));

        assertDoesNotThrow(() -> ipoService.validateKitta(request(50), "u"));
    }

    @Test
    void skipsChecksWhenDetailsUnavailableOrInvalid() {
        when(meroshareApiService.getIpoDetails(any(), anyInt())).thenReturn(null);
        assertDoesNotThrow(() -> ipoService.validateKitta(request(1), "u"));

        when(meroshareApiService.getIpoDetails(any(), anyInt())).thenReturn(details(0, null));
        assertDoesNotThrow(() -> ipoService.validateKitta(request(1), "u"));
    }

    @Test
    void skipsChecksWhenLookupThrows() {
        when(meroshareApiService.getIpoDetails(any(), anyInt())).thenThrow(new RuntimeException("down"));

        assertDoesNotThrow(() -> ipoService.validateKitta(request(1), "u"));
    }

    @Test
    void alertLookupFallsBackToAnotherVerifiedUsersAccount() {
        MeroshareAccount unavailable = new MeroshareAccount();
        unavailable.setId(1L);
        unavailable.setDpId("dp-1");
        unavailable.setUsername("first");
        unavailable.setPassword("enc");

        MeroshareAccount available = new MeroshareAccount();
        available.setId(2L);
        available.setDpId("dp-2");
        available.setUsername("second");
        available.setPassword("enc");

        List<Map> openIpos = List.of(Map.of("companyShareId", 812));
        when(accountRepository.findAllForEnabledUsers()).thenReturn(List.of(unavailable, available));
        when(meroshareApiService.login("dp-1", "first", "plain"))
                .thenThrow(new RuntimeException("invalid stored credentials"));
        when(meroshareApiService.login("dp-2", "second", "plain")).thenReturn("token");
        when(meroshareApiService.getOpenIpos("token")).thenReturn(openIpos);

        assertSame(openIpos, ipoService.getOpenIposForAlerts());
    }
}
