package com.meroshare.backend.service;

import com.meroshare.backend.dto.IpoApplyRequest;
import com.meroshare.backend.dto.IpoApplyProgressEvent;
import com.meroshare.backend.dto.IpoApplyResult;
import com.meroshare.backend.dto.IpoApplicationResponse;
import com.meroshare.backend.dto.IpoIssueDetails;
import com.meroshare.backend.entity.AppUser;
import com.meroshare.backend.entity.IpoApplication;
import com.meroshare.backend.entity.MeroshareAccount;
import com.meroshare.backend.entity.CdscResultCache;
import com.meroshare.backend.exception.FastRuntimeException;
import com.meroshare.backend.exception.UserInputException;
import com.meroshare.backend.repository.AppUserRepository;
import com.meroshare.backend.repository.IpoApplicationRepository;
import com.meroshare.backend.repository.MeroshareAccountRepository;
import com.meroshare.backend.repository.CdscResultCacheRepository;
import com.meroshare.backend.security.EncryptionUtil;
import com.meroshare.backend.dto.CdscSummaryDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class IpoService {

    private final IpoApplicationRepository ipoApplicationRepository;
    private final MeroshareAccountRepository accountRepository;
    private final CdscResultCacheRepository cdscResultCacheRepository;
    private final AppUserRepository appUserRepository;
    private final MeroshareApiService meroshareApiService;
    private final EncryptionUtil encryptionUtil;
    private final IpoApplicationStore store;
    private final Random random = new Random();

    @Value("${ipo.kitta.validation.enabled:true}")
    private boolean kittaValidationEnabled = true;

    @Value("${ipo.kitta.enforce-multiple:true}")
    private boolean kittaEnforceMultiple = true;

    private static final DateTimeFormatter APPLIED_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private AppUser getAppUser(String username) {
        return appUserRepository.findByUsername(username)
                .orElseThrow(() -> new FastRuntimeException("User not found: " + username));
    }

    private MeroshareAccount getFirstAccount(String username) {
        AppUser appUser = getAppUser(username);
        List<MeroshareAccount> accounts = accountRepository.findByAppUserId(appUser.getId());
        if (accounts.isEmpty()) throw new FastRuntimeException("Add at least one Meroshare account first");
        return accounts.get(0);
    }

    private String loginAccount(MeroshareAccount account) {
        String plainPassword = decryptPasswordAndMigrate(account);
        return meroshareApiService.login(account.getDpId(), account.getUsername(), plainPassword);
    }

    private String loginAccountFresh(MeroshareAccount account) {
        String plainPassword = decryptPasswordAndMigrate(account);
        return meroshareApiService.loginFresh(account.getDpId(), account.getUsername(), plainPassword);
    }

    /*
     Decrypts the password and reencrypts it under the primary key if it
     was still on the legacy key, same self healing migration used for
     the pin field and in MeroshareAccountService.
    */
    private String decryptPasswordAndMigrate(MeroshareAccount account) {
        if (account.getPassword() == null || account.getPassword().isBlank()) {
            throw new FastRuntimeException("No encrypted password stored for account: " + account.getUsername());
        }
        try {
            EncryptionUtil.DecryptResult decrypted = encryptionUtil.decryptDetailed(account.getPassword());
            if (decrypted.legacyKey()) {
                account.setPassword(encryptionUtil.encrypt(decrypted.plainText()));
                accountRepository.save(account);
                log.info("MIGRATE reencrypted legacy password for account {}", account.getId());
            }
            return decrypted.plainText();
        } catch (Exception e) {
            log.error("[DECRYPT] Failed for password of '{}': {}", account.getUsername(), e.getMessage());
            throw new FastRuntimeException(
                    "Could not decrypt password for account '" + account.getUsername() +
                            "'. Please remove and re-add this Meroshare account.", e);
        }
    }

    @Transactional(readOnly = true)
    public List<Map> getPublicShareList() {
        return meroshareApiService.getPublicShareList();
    }

    public List getOpenIpos(String username) {
        MeroshareAccount account = getFirstAccount(username);
        String token = loginAccount(account);
        return meroshareApiService.getOpenIpos(token);
    }

    public List getOpenIposForAlerts() {
        List<MeroshareAccount> accounts = accountRepository.findAllForEnabledUsers();
        if (accounts.isEmpty()) {
            log.warn("[IPO_ALERT] Cannot check open IPOs because no verified user has a Meroshare account");
            return List.of();
        }

        for (MeroshareAccount account : accounts) {
            try {
                String token = loginAccount(account);
                return meroshareApiService.getOpenIpos(token);
            } catch (Exception e) {
                log.warn("[IPO_ALERT] Could not use Meroshare account {}: {}",
                        account.getId(), e.getMessage());
            }
        }

        log.warn("[IPO_ALERT] Open IPO check failed for all available Meroshare accounts");
        return List.of();
    }

    public List getClosedIpos(String username) {
        MeroshareAccount account = getFirstAccount(username);
        String token = loginAccount(account);
        return meroshareApiService.getApplicationHistory(token);
    }

    public Map<String, List> getIpoLists(String username) {
        MeroshareAccount account = getFirstAccount(username);
        String token = loginAccount(account);
        Map<String, List> result = new java.util.HashMap<>();
        result.put("open", meroshareApiService.getOpenIpos(token));
        result.put("closed", meroshareApiService.getApplicationHistory(token));
        return result;
    }

    public IpoIssueDetails getIpoDetails(String username, String shareId) {
        int id = parseShareId(shareId);
        MeroshareAccount account = getFirstAccount(username);
        String token = loginAccount(account);
        return meroshareApiService.getIpoDetails(token, id);
    }

    private int parseShareId(String shareId) {
        try {
            return Integer.parseInt(shareId);
        } catch (NumberFormatException | NullPointerException e) {
            throw new UserInputException("Share ID is not a valid number");
        }
    }

    /*
     Checks kitta against the issue's own minUnit, maxUnit and multiples
     of minUnit. If MeroShare details cannot be fetched or look wrong
     nothing is enforced here and MeroShare stays the final judge, so a
     failed lookup never blocks an application. Both switches exist so
     enforcement can be turned off through config if live behaviour
     differs from the API reference.
    */
    public void validateKitta(IpoApplyRequest request, String username) {
        if (!kittaValidationEnabled) return;

        IpoIssueDetails details;
        try {
            details = getIpoDetails(username, request.getShareId());
        } catch (Exception e) {
            log.warn("[APPLY] Issue details unavailable for share {}, skipping kitta limits: {}",
                    request.getShareId(), e.getMessage());
            return;
        }

        Integer min = details != null ? details.getMinUnit() : null;
        if (min == null || min <= 0) return;

        Integer max = details.getMaxUnit();
        if (max != null && max < min) max = null;

        int kitta = request.getKitta();
        if (kitta < min) {
            throw new UserInputException("Minimum kitta for this issue is " + min);
        }
        if (max != null && kitta > max) {
            throw new UserInputException("Maximum kitta for this issue is " + max);
        }
        if (kittaEnforceMultiple && kitta % min != 0) {
            throw new UserInputException("Kitta must be a multiple of " + min + " for this issue");
        }
    }

    public List<IpoApplyResult> applyForAll(IpoApplyRequest request, String username) {
        AppUser appUser = getAppUser(username);
        List<IpoApplyResult> results = new ArrayList<>();

        if (request.getShareId() == null || request.getShareId().isBlank()) {
            throw new FastRuntimeException("Share ID must not be blank");
        }
        try {
            Integer.parseInt(request.getShareId());
        } catch (NumberFormatException e) {
            throw new FastRuntimeException("Share ID is not a valid number: " + request.getShareId());
        }

        if (request.getCompanyName() == null || request.getCompanyName().isBlank()) {
            throw new FastRuntimeException("Company name must not be blank");
        }

        validateKitta(request, username);

        for (Long accountId : request.getAccountIds()) {
            if (accountId == null) {
                results.add(buildResult(null, null, null, "FAILED", "Account ID must not be null"));
                continue;
            }

            MeroshareAccount account = accountRepository.findById(accountId).orElse(null);

            if (account == null) {
                results.add(buildResult(accountId, null, null, "FAILED", "Account not found"));
                continue;
            }

            if (!account.getAppUser().getId().equals(appUser.getId())) {
                results.add(buildResult(accountId, account.getUsername(),
                        account.getFullName(), "FAILED", "Unauthorized"));
                continue;
            }

            if (ipoApplicationRepository.existsByMeroshareAccountIdAndShareId(
                    accountId, request.getShareId())) {
                results.add(buildResult(accountId, account.getUsername(),
                        account.getFullName(), "ALREADY_APPLIED",
                        "Already applied for this IPO from this account"));
                continue;
            }

            results.add(applySingleAccount(account, request));

            try {
                long jitter = 2000 + random.nextInt(3000);
                Thread.sleep(jitter);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("[APPLY_ALL] Thread interrupted, stopping remaining accounts");
                break;
            }
        }

        return results;
    }

    public void applyForAllStream(IpoApplyRequest request,
                                  String username,
                                  Consumer<IpoApplyProgressEvent> onProgress) {
        validateKitta(request, username);
        applyForAllStream(request, username, onProgress, () -> true);
    }

    public void applyForAllStream(IpoApplyRequest request,
                                  String username,
                                  Consumer<IpoApplyProgressEvent> onProgress,
                                  BooleanSupplier shouldContinue) {
        AppUser appUser = getAppUser(username);

        if (request.getShareId() == null || request.getShareId().isBlank()) {
            throw new FastRuntimeException("Share ID must not be blank");
        }
        try {
            Integer.parseInt(request.getShareId());
        } catch (NumberFormatException e) {
            throw new FastRuntimeException("Share ID is not a valid number: " + request.getShareId());
        }

        if (request.getCompanyName() == null || request.getCompanyName().isBlank()) {
            throw new FastRuntimeException("Company name must not be blank");
        }

        int total = request.getAccountIds().size();
        int processed = 0;
        int success = 0;
        int failed = 0;
        int cancelled = 0;
        long sequence = 1;

        onProgress.accept(IpoApplyProgressEvent.builder()
                .eventType("job_started")
                .sequence(sequence++)
                .totalCount(total)
                .processedCount(processed)
                .successCount(success)
                .failedCount(failed)
            .cancelledCount(cancelled)
                .pendingCount(total - processed)
                .build());

        boolean cancelledJob = false;

        for (Long accountId : request.getAccountIds()) {
            if (!shouldContinue.getAsBoolean()) {
            cancelledJob = true;
            break;
            }

            MeroshareAccount account = accountId != null
                    ? accountRepository.findById(accountId).orElse(null)
                    : null;

            String usernameValue = account != null ? account.getUsername() : null;
            String fullNameValue = account != null ? account.getFullName() : null;

            onProgress.accept(IpoApplyProgressEvent.builder()
                    .eventType("account_applying")
                    .sequence(sequence++)
                    .totalCount(total)
                    .processedCount(processed)
                    .successCount(success)
                    .failedCount(failed)
                    .cancelledCount(cancelled)
                    .pendingCount(total - processed)
                    .accountId(accountId)
                    .username(usernameValue)
                    .fullName(fullNameValue)
                    .status("APPLYING")
                    .message("Applying")
                    .build());

            IpoApplyResult result;

            if (accountId == null) {
                result = buildResult(null, null, null, "FAILED", "Account ID must not be null");
            } else if (account == null) {
                result = buildResult(accountId, null, null, "FAILED", "Account not found");
            } else if (!account.getAppUser().getId().equals(appUser.getId())) {
                result = buildResult(accountId, account.getUsername(), account.getFullName(), "FAILED", "Unauthorized");
            } else if (ipoApplicationRepository.existsByMeroshareAccountIdAndShareId(accountId, request.getShareId())) {
                result = buildResult(accountId, account.getUsername(), account.getFullName(), "FAILED", "Already applied for this IPO from this account");
            } else {
                result = applySingleAccount(account, request);
            }

            processed++;
            boolean ok = "SUCCESS".equals(result.getStatus());
            if (ok) {
                success++;
            } else {
                failed++;
            }

            onProgress.accept(IpoApplyProgressEvent.builder()
                    .eventType(ok ? "account_success" : "account_failed")
                    .sequence(sequence++)
                    .totalCount(total)
                    .processedCount(processed)
                    .successCount(success)
                    .failedCount(failed)
                    .cancelledCount(cancelled)
                    .pendingCount(Math.max(0, total - processed))
                    .accountId(result.getAccountId())
                    .username(result.getUsername())
                    .fullName(result.getFullName())
                    .status(ok ? "SUCCESS" : "FAILED")
                    .message(result.getMessage())
                    .build());

            if (processed < total) {
                try {
                    long jitter = 2000 + random.nextInt(3000);
                    long remaining = jitter;
                    while (remaining > 0) {
                        if (!shouldContinue.getAsBoolean()) {
                            cancelledJob = true;
                            break;
                        }
                        long chunk = Math.min(250, remaining);
                        Thread.sleep(chunk);
                        remaining -= chunk;
                    }
                    if (cancelledJob) {
                        break;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.warn("[APPLY_STREAM] Thread interrupted, stopping remaining accounts");
                    break;
                }
            }
        }

        if (cancelledJob) {
            cancelled = Math.max(0, total - processed);
        }

        onProgress.accept(IpoApplyProgressEvent.builder()
                .eventType(cancelledJob ? "job_cancelled" : "job_completed")
                .sequence(sequence)
                .totalCount(total)
                .processedCount(processed)
                .successCount(success)
                .failedCount(failed)
                .cancelledCount(cancelled)
                .pendingCount(cancelledJob ? 0 : Math.max(0, total - processed))
                .build());
    }

    public IpoApplyResult applySingleAccount(MeroshareAccount account, IpoApplyRequest request) {
        String token;
        try {
            token = loginAccount(account);
        } catch (Exception e) {
            log.error("[APPLY] Login failed for {}: {}", account.getUsername(), e.getMessage());
            return buildResult(account.getId(), account.getUsername(),
                    account.getFullName(), "FAILED", "Login failed: " + e.getMessage());
        }

        if (account.getBoid() == null || account.getBoid().isBlank()) {
            try {
                MeroshareApiService.AccountDetails ownDetail = meroshareApiService.fetchAccountDetails(token);
                account.setBoid(ownDetail.getBoid());
                account.setDemat(ownDetail.getDemat());
                store.saveAccount(account);
            } catch (Exception e) {
                log.error("[APPLY] fetchAccountDetails failed for {}: {}", account.getUsername(), e.getMessage());
                return buildResult(account.getId(), account.getUsername(),
                        account.getFullName(), "FAILED", "Could not fetch account details: " + e.getMessage());
            }
        }

        if (account.getCustomerId() == null || account.getCustomerId().isBlank()) {
            try {
                List<Map> banks = meroshareApiService.getUserBanks(token);
                if (banks.isEmpty()) {
                    return buildResult(account.getId(), account.getUsername(),
                            account.getFullName(), "FAILED",
                            "No bank linked to Meroshare account: " + account.getUsername() +
                                    ". Please link a bank in Meroshare and try again.");
                }

                // id from the bank list is used as bankId in the apply body
                String bankListId = String.valueOf(banks.get(0).get("id"));
                MeroshareApiService.BankDetails bankDetails =
                        meroshareApiService.fetchBankDetails(token, bankListId);

                if (bankDetails == null) {
                    return buildResult(account.getId(), account.getUsername(),
                            account.getFullName(), "FAILED",
                            "Could not fetch bank details for account: " + account.getUsername());
                }

                // store the bank list id as bankId for use in the apply body
                account.setBankId(bankDetails.getBankListId());
                account.setAccountNumber(bankDetails.getAccountNumber());
                account.setAccountBranchId(bankDetails.getAccountBranchId());
                account.setCustomerId(bankDetails.getCustomerId());
                // accountTypeId is required by the apply body
                account.setAccountTypeId(bankDetails.getAccountTypeId());
                store.saveAccount(account);
            } catch (Exception e) {
                log.error("[APPLY] Bank fetch failed for {}: {}", account.getUsername(), e.getMessage());
                return buildResult(account.getId(), account.getUsername(),
                        account.getFullName(), "FAILED", "Could not fetch bank details: " + e.getMessage());
            }
        }

        // guard for missing accountTypeId without requiring a full re-add
        if (account.getAccountTypeId() == null) {
            try {
                String bankListId = account.getBankId();
                MeroshareApiService.BankDetails bankDetails =
                        meroshareApiService.fetchBankDetails(token, bankListId);
                if (bankDetails != null) {
                    account.setAccountTypeId(bankDetails.getAccountTypeId());
                    store.saveAccount(account);
                }
            } catch (Exception e) {
                log.warn("[APPLY] accountTypeId fetch failed for {}: {}", account.getUsername(), e.getMessage());
            }
        }

        String decryptedPin;
        if (account.getPin() != null && !account.getPin().isBlank()) {
            try {
                EncryptionUtil.DecryptResult decrypted = encryptionUtil.decryptDetailed(account.getPin());
                decryptedPin = decrypted.plainText();
                if (decrypted.legacyKey()) {
                    account.setPin(encryptionUtil.encrypt(decryptedPin));
                    accountRepository.save(account);
                    log.info("MIGRATE reencrypted legacy pin for account {}", account.getId());
                }
            } catch (Exception e) {
                log.error("[APPLY] PIN decrypt failed for {}: {}", account.getUsername(), e.getMessage());
                return buildResult(account.getId(), account.getUsername(),
                        account.getFullName(), "FAILED",
                        "Could not decrypt PIN for account '" + account.getUsername() +
                                "'. Please remove and re-add this Meroshare account.");
            }
        } else {
            decryptedPin = "";
        }

        try {
            validateApplyFields(account);
        } catch (RuntimeException e) {
            return buildResult(account.getId(), account.getUsername(),
                    account.getFullName(), "FAILED", e.getMessage());
        }

        try {
            Integer.parseInt(account.getAccountBranchId());
        } catch (NumberFormatException e) {
            return buildResult(account.getId(), account.getUsername(),
                    account.getFullName(), "FAILED",
                    "Account branch ID is not a valid number for account: " + account.getUsername());
        }
        try {
            Integer.parseInt(account.getCustomerId());
        } catch (NumberFormatException e) {
            return buildResult(account.getId(), account.getUsername(),
                    account.getFullName(), "FAILED",
                    "Customer ID is not a valid number for account: " + account.getUsername());
        }

        IpoApplication application = store.savePending(
                account, request.getCompanyName(), request.getShareId(), request.getKitta());

        try {
            String freshToken = loginAccountFresh(account);

            int accountTypeId = account.getAccountTypeId() != null ? account.getAccountTypeId() : 1;

            String message = meroshareApiService.applyIpo(
                    freshToken,
                    Integer.parseInt(request.getShareId()),
                    account.getDemat(),
                    account.getBoid(),
                    account.getAccountNumber(),
                    account.getCustomerId(),
                    account.getAccountBranchId(),
                    account.getBankId(),
                    accountTypeId,
                    request.getKitta(),
                    account.getCrn(),
                    decryptedPin
            );

            log.info("[APPLY] SUCCESS for {}: {}", account.getUsername(), message);
            store.finalize(application.getId(), IpoApplication.ApplicationStatus.SUCCESS, message);
            return buildResult(account.getId(), account.getUsername(),
                    account.getFullName(), "SUCCESS", message);

        } catch (Exception e) {
            log.error("[APPLY] FAILED for {}: {}", account.getUsername(), e.getMessage());
            store.finalize(application.getId(), IpoApplication.ApplicationStatus.FAILED, e.getMessage());
            return buildResult(account.getId(), account.getUsername(),
                    account.getFullName(), "FAILED", e.getMessage());
        }
    }

    private void validateApplyFields(MeroshareAccount account) {
        if (account.getBoid() == null || account.getBoid().isBlank())
            throw new FastRuntimeException("BOID not set for account: " + account.getUsername());
        if (account.getDemat() == null || account.getDemat().isBlank())
            throw new FastRuntimeException("Demat not set for account: " + account.getUsername());
        if (account.getAccountNumber() == null || account.getAccountNumber().isBlank())
            throw new FastRuntimeException("Account number not set for account: " + account.getUsername());
        if (account.getCustomerId() == null || account.getCustomerId().isBlank())
            throw new FastRuntimeException("Customer ID not set for account: " + account.getUsername()
                    + ". Please re-add the account.");
        if (account.getAccountBranchId() == null || account.getAccountBranchId().isBlank())
            throw new FastRuntimeException("Account branch ID not set for account: " + account.getUsername());
        if (account.getBankId() == null || account.getBankId().isBlank())
            throw new FastRuntimeException("Bank ID not set for account: " + account.getUsername());
    }

    // streams one result at a time instead of collecting the whole list first
    public void checkResultsStream(String shareId, String username, Consumer<IpoApplicationResponse> onResult) {
        AppUser appUser = getAppUser(username);
        List<MeroshareAccount> accounts = accountRepository.findByAppUserId(appUser.getId());
        if (accounts.isEmpty()) throw new FastRuntimeException("Add at least one Meroshare account first");

        for (int i = 0; i < accounts.size(); i++) {
            IpoApplicationResponse res = checkResultForAccount(accounts.get(i), shareId);
            onResult.accept(res);
            if (i < accounts.size() - 1) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private IpoApplicationResponse checkResultForAccount(MeroshareAccount account, String shareId) {
        try {
            String token = loginAccount(account);
            List<Map> history = meroshareApiService.getApplicationHistory(token);
            log.info("[CHECK_RESULT] account={} historySize={} shareId={}",
                    account.getUsername(), history.size(), shareId);

            Map<String, Object> entry = findInHistory(history, shareId);

            if (entry == null) {
                return IpoApplicationResponse.builder()
                        .shareId(shareId)
                        .resultStatus(IpoApplication.ResultStatus.NOT_PUBLISHED.name())
                        .statusMessage("No application found for this IPO in this account")
                        .accountUsername(account.getUsername())
                        .accountFullName(account.getFullName())
                        .build();
            }

            String companyName = safeStr(entry.get("companyName"), safeStr(entry.get("scrip"), ""));
            String applicantFormId = safeStr(entry.get("applicantFormId"), null);

            IpoApplication.ResultStatus mappedStatus;
            int allottedKitta = 0;

            if (applicantFormId != null) {
                MeroshareApiService.ResultInfo detail =
                        meroshareApiService.checkResultDetail(token, applicantFormId);
                log.info("[CHECK_RESULT] account={} detailStatus={} kitta={}",
                        account.getUsername(), detail.getStatus(), detail.getAllottedKitta());
                mappedStatus = mapResultStatus(detail.getStatus());
                allottedKitta = detail.getAllottedKitta();
            } else {
                mappedStatus = mapResultStatus(safeStr(entry.get("statusName"), "UNKNOWN"));
            }

            String resolvedName = store.saveResult(
                    account.getId(), shareId, mappedStatus, allottedKitta, companyName);

            return IpoApplicationResponse.builder()
                    .shareId(shareId)
                    .companyName(resolvedName)
                    .resultStatus(mappedStatus.name())
                    .allottedKitta(allottedKitta)
                    .resultCheckedAt(LocalDateTime.now())
                    .accountUsername(account.getUsername())
                    .accountFullName(account.getFullName())
                    .build();

        } catch (Exception e) {
            log.warn("[CHECK_RESULT] Failed for {}: {}", account.getUsername(), e.getMessage());
            return IpoApplicationResponse.builder()
                    .shareId(shareId)
                    .resultStatus(IpoApplication.ResultStatus.UNKNOWN.name())
                    .statusMessage(e.getMessage())
                    .accountUsername(account.getUsername())
                    .accountFullName(account.getFullName())
                    .build();
        }
    }

    @Transactional(readOnly = true)
    public List<IpoApplicationResponse> getHistory(String username) {
        AppUser appUser = getAppUser(username);
        return ipoApplicationRepository.findAllByAppUserId(appUser.getId())
                .stream().map(this::toResponse).collect(Collectors.toList());
    }

    private IpoApplication.ResultStatus mapResultStatus(String status) {
        if (status == null) return IpoApplication.ResultStatus.NOT_PUBLISHED;

        String n = status.toUpperCase().trim().replace(" ", "_").replace("-", "_");

        return switch (n) {
            case "ALLOTED", "ALLOTTED", "ALLOCATE", "SHARE_ALLOTED", "SHARE_ALLOTTED" ->
                    IpoApplication.ResultStatus.ALLOTTED;
            case "NOT_ALLOTED", "NOT_ALLOTTED", "SHARE_NOT_ALLOTED", "SHARE_NOT_ALLOTTED", "REJECTED" ->
                    IpoApplication.ResultStatus.NOT_ALLOTTED;
            case "NOT_PUBLISHED", "RESULT_NOT_PUBLISHED", "PENDING",
                 "PROCESSING", "SUBMITTED", "RECEIVED", "VERIFIED", "UNVERIFIED" ->
                    IpoApplication.ResultStatus.NOT_PUBLISHED;
            case "TRANSACTION_SUCCESS", "APPROVED", "SUCCESS", "COMPLETE" ->
                    IpoApplication.ResultStatus.NOT_PUBLISHED;
            case "UNKNOWN" -> IpoApplication.ResultStatus.UNKNOWN;
            default -> {
                log.warn("[MAP_STATUS] Unrecognised status: '{}'", status);
                yield IpoApplication.ResultStatus.UNKNOWN;
            }
        };
    }

    @Transactional(readOnly = true)
    public List<Map<String, String>> getAppliedCompanies(String username) {
        AppUser appUser = getAppUser(username);
        List<MeroshareAccount> accounts = accountRepository.findByAppUserId(appUser.getId());
        if (accounts.isEmpty()) return List.of();

        MeroshareAccount account = accounts.get(0);
        try {
            String token = loginAccount(account);
            List<Map> history = meroshareApiService.getApplicationHistory(token);
            return history.stream()
                    .map(item -> {
                        Map<String, String> entry = new java.util.LinkedHashMap<>();
                        entry.put("companyShareId", safeStr(item.get("companyShareId"), ""));
                        entry.put("companyName", safeStr(item.get("companyName"), safeStr(item.get("scrip"), "")));
                        entry.put("scrip", safeStr(item.get("scrip"), ""));
                        return entry;
                    })
                    .filter(e -> !e.get("companyShareId").isBlank())
                    .distinct()
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.warn("[APPLIED_COMPANIES] Failed: {}", e.getMessage());
            return List.of();
        }
    }

    public CdscSummaryDto getCdscSummary(Long accountId, String username) {
        AppUser appUser = getAppUser(username);

        MeroshareAccount account = accountRepository.findById(accountId)
                .orElseThrow(() -> new FastRuntimeException("Account not found"));

        if (!account.getAppUser().getId().equals(appUser.getId())) {
            throw new FastRuntimeException("Unauthorized");
        }

        String token = loginAccount(account);
        List<Map> history = meroshareApiService.getApplicationHistory(token);

        Map<String, CdscResultCache> cacheByFormId = cdscResultCacheRepository
                .findByMeroshareAccountId(accountId)
                .stream()
                .collect(Collectors.toMap(CdscResultCache::getApplicantFormId, c -> c));

        Map<String, LocalDateTime> localAppliedDates = ipoApplicationRepository
                .findByMeroshareAccountId(accountId)
                .stream()
                .collect(Collectors.toMap(
                        IpoApplication::getShareId,
                        IpoApplication::getAppliedAt,
                        (a, b) -> a
                ));

        List<CdscSummaryDto.Item> items = new ArrayList<>();
        int allotted     = 0;
        int failed       = 0;
        int notPublished = 0;

        for (Map entry : history) {
            String applicantFormId = safeStr(entry.get("applicantFormId"), null);
            String companyName     = safeStr(entry.get("companyName"), safeStr(entry.get("scrip"), ""));
            String scrip           = safeStr(entry.get("scrip"), "");
            String shareTypeName   = safeStr(entry.get("shareTypeName"), "");
            String companyShareId  = safeStr(entry.get("companyShareId"), "");
            LocalDateTime localDate = localAppliedDates.get(companyShareId);
            String appliedDate = localDate != null ? localDate.format(APPLIED_DATE_FMT) : null;

            // CDSC history may already carry applied date for entries that were
            // not submitted through this app. Use it when local DB date is absent.
            if (appliedDate == null || appliedDate.isBlank()) {
                appliedDate = firstNonBlank(
                        safeStr(entry.get("appliedDate"), null),
                        safeStr(entry.get("applicationDate"), null),
                        safeStr(entry.get("createdDate"), null)
                );
            }

            String resultStatus  = "NOT_PUBLISHED";
            int    allottedKitta = 0;

            if (applicantFormId != null) {
                CdscResultCache cached = cacheByFormId.get(applicantFormId);

                boolean alreadyResolved = cached != null &&
                        ("ALLOTTED".equals(cached.getResultStatus()) ||
                                "NOT_ALLOTTED".equals(cached.getResultStatus()));

                if (alreadyResolved) {
                    resultStatus  = cached.getResultStatus();
                    allottedKitta = cached.getAllottedKitta();
                    log.debug("[CDSC_SUMMARY] cache hit formId={} status={}", applicantFormId, resultStatus);
                } else {
                    try {
                        MeroshareApiService.ResultInfo detail =
                                meroshareApiService.checkResultDetail(token, applicantFormId);
                        IpoApplication.ResultStatus mapped = mapResultStatus(detail.getStatus());
                        resultStatus  = mapped.name();
                        allottedKitta = detail.getAllottedKitta();
                        log.debug("[CDSC_SUMMARY] fetched formId={} status={}", applicantFormId, resultStatus);
                    } catch (Exception e) {
                        log.warn("[CDSC_SUMMARY] detail fetch failed for formId={}: {}",
                                applicantFormId, e.getMessage());
                        resultStatus = cached != null ? cached.getResultStatus() : "NOT_PUBLISHED";
                    }

                    store.upsertCache(cached, account, applicantFormId, companyShareId,
                            companyName, scrip, shareTypeName, resultStatus, allottedKitta);
                }
            }

            switch (resultStatus) {
                case "ALLOTTED"     -> allotted++;
                case "NOT_ALLOTTED" -> failed++;
                default             -> notPublished++;
            }

            items.add(CdscSummaryDto.Item.builder()
                    .companyName(companyName)
                    .scrip(scrip)
                    .shareTypeName(shareTypeName)
                    .applicantFormId(applicantFormId)
                    .companyShareId(companyShareId)
                    .resultStatus(resultStatus)
                    .allottedKitta(allottedKitta)
                    .appliedDate(appliedDate)
                    .build());
        }

        return CdscSummaryDto.builder()
                .total(history.size())
                .allotted(allotted)
                .failed(failed)
                .notPublished(notPublished)
                .items(items)
                .build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> findInHistory(List<Map> history, String shareId) {
        return (Map<String, Object>) history.stream()
                .filter(item -> shareId.equals(String.valueOf(item.get("companyShareId"))))
                .findFirst()
                .orElse(null);
    }

    private String safeStr(Object obj, String defaultValue) {
        if (obj == null) return defaultValue;
        String s = String.valueOf(obj);
        return s.equals("null") ? defaultValue : s;
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }

        return null;
    }

    private IpoApplyResult buildResult(Long accountId, String username,
                                       String fullName, String status, String message) {
        return IpoApplyResult.builder()
                .accountId(accountId)
                .username(username)
                .fullName(fullName)
                .status(status)
                .message(message)
                .build();
    }

    private IpoApplicationResponse toResponse(IpoApplication app) {
        return IpoApplicationResponse.builder()
                .id(app.getId())
                .companyName(app.getCompanyName())
                .shareId(app.getShareId())
                .appliedKitta(app.getAppliedKitta())
                .status(app.getStatus().name())
                .statusMessage(app.getStatusMessage())
                .resultStatus(app.getResultStatus() != null ? app.getResultStatus().name() : null)
                .allottedKitta(app.getAllottedKitta())
                .appliedAt(app.getAppliedAt())
                .resultCheckedAt(app.getResultCheckedAt())
                .accountUsername(app.getMeroshareAccount().getUsername())
                .accountFullName(app.getMeroshareAccount().getFullName())
                .build();
    }
}