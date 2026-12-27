package com.meroshare.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meroshare.backend.dto.IpoIssueDetails;
import com.meroshare.backend.dto.PortfolioResponse;
import com.meroshare.backend.exception.FastRuntimeException;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class MeroshareApiService {

    private static final String MERO_SHARE_BASE   = "https://webbackend.cdsc.com.np/api/meroShare";
    private static final String PORTFOLIO_BASE    = "https://webbackend.cdsc.com.np/api/meroShareView";
    private static final String PUBLIC_RESULT_URL = "https://iporesult.cdsc.com.np";

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36 Edg/148.0.0.0";

    private static final long TOKEN_TTL_MS = 25 * 60 * 1000;

    // bound on webclient block calls so a hung cdsc response cant hold a thread forever
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final CdscHttpClient curlClient;

    private final Map<String, CachedToken> tokenCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> loginLocks = new ConcurrentHashMap<>();

    private static final long ISSUE_DETAILS_TTL_MS = 10 * 60 * 1000;
    private static final int ISSUE_DETAILS_CACHE_MAX = 200;
    private final Map<Integer, CachedIssueDetails> issueDetailsCache = new ConcurrentHashMap<>();

    private static class CachedIssueDetails {
        final IpoIssueDetails details;
        final long expiresAt = System.currentTimeMillis() + ISSUE_DETAILS_TTL_MS;

        CachedIssueDetails(IpoIssueDetails details) {
            this.details = details;
        }

        boolean isValid() {
            return System.currentTimeMillis() < expiresAt;
        }
    }

    private static class CachedToken {
        final String token;
        final long expiresAt;

        CachedToken(String token) {
            this.token     = token;
            this.expiresAt = System.currentTimeMillis() + TOKEN_TTL_MS;
        }

        boolean isValid() {
            return System.currentTimeMillis() < expiresAt;
        }
    }

    // tokenCache and loginLocks only shrink here, isValid alone never removes entries
    // this keeps memory bounded as more distinct meroshare accounts log in over time
    @Scheduled(fixedRate = 30 * 60 * 1000)
    public void cleanupExpiredLoginState() {
        int before = tokenCache.size();
        tokenCache.entrySet().removeIf(e -> !e.getValue().isValid());
        loginLocks.entrySet().removeIf(e -> !tokenCache.containsKey(e.getKey()) && !e.getValue().isLocked());
        int removed = before - tokenCache.size();
        if (removed > 0) {
            log.debug("[LOGIN_CACHE] Cleaned up {} expired token entries", removed);
        }
    }

    private WebClient.Builder baseHeaders(WebClient.Builder builder) {
        return builder
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader(HttpHeaders.ACCEPT,       "application/json, text/plain, */*")
                .defaultHeader("Accept-Encoding",        "gzip, deflate, br")
                .defaultHeader("Accept-Language",        "en-GB,en;q=0.9,en-US;q=0.8")
                .defaultHeader("Cache-Control",          "no-cache")
                .defaultHeader("Connection",             "keep-alive")
                .defaultHeader("Host",                   "webbackend.cdsc.com.np")
                .defaultHeader("Origin",                 "https://meroshare.cdsc.com.np")
                .defaultHeader("Pragma",                 "no-cache")
                .defaultHeader("Referer",                "https://meroshare.cdsc.com.np/")
                .defaultHeader("sec-ch-ua",              "\"Chromium\";v=\"148\", \"Microsoft Edge\";v=\"148\", \"Not/A)Brand\";v=\"99\"")
                .defaultHeader("sec-ch-ua-mobile",       "?0")
                .defaultHeader("sec-ch-ua-platform",     "\"Windows\"")
                .defaultHeader("Sec-Fetch-Dest",         "empty")
                .defaultHeader("Sec-Fetch-Mode",         "cors")
                .defaultHeader("Sec-Fetch-Site",         "same-site")
                .defaultHeader("User-Agent",             USER_AGENT)
                .codecs(c -> c.defaultCodecs().maxInMemorySize(8 * 1024 * 1024));
    }

    // clients built once and reused, not rebuilt on every call
    private final WebClient meroShareClient = baseHeaders(WebClient.builder().baseUrl(MERO_SHARE_BASE)).build();
    private final WebClient portfolioClient = baseHeaders(WebClient.builder().baseUrl(PORTFOLIO_BASE)).build();
    private final WebClient resultClient = WebClient.builder()
            .baseUrl(PUBLIC_RESULT_URL)
            .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .defaultHeader(HttpHeaders.ACCEPT,       "application/json, text/plain, */*")
            .defaultHeader("Accept-Encoding",        "gzip, deflate, br")
            .defaultHeader("Accept-Language",        "en-US,en;q=0.9")
            .defaultHeader("Cache-Control",          "no-cache")
            .defaultHeader("Connection",             "keep-alive")
            .defaultHeader("Origin",                 PUBLIC_RESULT_URL)
            .defaultHeader("Referer",                PUBLIC_RESULT_URL + "/")
            .defaultHeader("Sec-Fetch-Dest",         "empty")
            .defaultHeader("Sec-Fetch-Mode",         "cors")
            .defaultHeader("Sec-Fetch-Site",         "same-origin")
            .defaultHeader("User-Agent",             USER_AGENT)
            .codecs(c -> c.defaultCodecs().maxInMemorySize(8 * 1024 * 1024))
            .build();

    // sets auth header on a single request instead of baking it into a whole client
    private void applyAuth(HttpHeaders headers, String token) {
        if (token != null && !token.isBlank()) {
            headers.set("Authorization", token);
        }
    }

    public List<Map> getDpList() {
        String url = MERO_SHARE_BASE + "/capital/";
        try {
            String raw = meroShareClient.get().uri("/capital/")
                    .retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
            List<Map> result = parseJsonArray(raw, "DP_LIST");
            if (!result.isEmpty()) return result;
        } catch (Exception e) {
            log.warn("[DP_LIST] WebClient failed {}", e.getMessage());
        }
        String curlRaw = curlClient.get(url, null);
        return parseJsonArray(curlRaw, "DP_LIST_CURL");
    }

    public Map<String, Object> getBankByDp(Integer dpId) {
        List<Map> dpList = getDpList();
        Map<String, Object> match = dpList.stream()
                .filter(dp -> dpId.equals(dp.get("id")))
                .findFirst()
                .map(dp -> (Map<String, Object>) dp)
                .orElse(null);

        if (match == null) {
            log.warn("[BANK_BY_DP] No DP found for dpId {}", dpId);
            return Map.of();
        }

        Object bankId = match.get("bankId");
        if (bankId == null) bankId = match.get("id");

        log.info("[BANK_BY_DP] dpId {} bankId {}", dpId, bankId);
        return Map.of("bankId", bankId, "dpId", dpId);
    }

    public String login(String dpId, String username, String password) {
        String cacheKey = dpId + ":" + username;

        CachedToken cached = tokenCache.get(cacheKey);
        if (cached != null && cached.isValid()) {
            log.debug("[LOGIN] Returning cached token for {}", username);
            return cached.token;
        }

        ReentrantLock lock = loginLocks.computeIfAbsent(cacheKey, k -> new ReentrantLock());
        lock.lock();
        try {
            cached = tokenCache.get(cacheKey);
            if (cached != null && cached.isValid()) {
                return cached.token;
            }
            CachedToken ct = doLogin(dpId, username, password);
            tokenCache.put(cacheKey, ct);
            return ct.token;
        } finally {
            lock.unlock();
        }
    }

    public String loginFresh(String dpId, String username, String password) {
        String cacheKey = dpId + ":" + username;
        CachedToken cached = tokenCache.get(cacheKey);
        if (cached != null && cached.isValid()) {
            log.info("[LOGIN] Reusing valid cached token for fresh apply — skipping re-login for {}", username);
            return cached.token;
        }
        log.info("[LOGIN] No valid cached token, performing fresh login for {}", username);
        return login(dpId, username, password);
    }

    private CachedToken doLogin(String dpId, String username, String password) {
        int clientId;
        try {
            clientId = Integer.parseInt(dpId.trim());
        } catch (NumberFormatException e) {
            throw new FastRuntimeException("Invalid DP ID format " + dpId);
        }

        if (password == null || password.isBlank()) {
            throw new FastRuntimeException("Password is empty for user " + username);
        }

        Map<String, Object> body = Map.of(
                "clientId", clientId,
                "username", username.trim(),
                "password", password);

        log.info("[LOGIN] Attempting user {} dpId {}", username, dpId);

        try {
            ResponseEntity<String> response = meroShareClient.post()
                    .uri("/auth/")
                    .bodyValue(body)
                    .retrieve()
                    .toEntity(String.class)
                    .timeout(REQUEST_TIMEOUT)
                    .block();

            if (response != null) {
                String token = response.getHeaders().getFirst("Authorization");
                if (token != null && !token.isBlank()) {
                    validateLoginBody(response.getBody(), username);
                    log.info("[LOGIN] Token ok for {}", username);
                    return new CachedToken(token);
                }
                validateLoginBody(response.getBody(), username);
            }
        } catch (WebClientResponseException e) {
            String errBody = e.getResponseBodyAsString();
            log.error("[LOGIN] HTTP {} {}", e.getStatusCode(), errBody);
            if (e.getStatusCode().value() == 401 || e.getStatusCode().value() == 403) {
                throw new FastRuntimeException("Invalid credentials for " + username + ". " + extractMessage(errBody));
            }
            log.warn("[LOGIN] WebClient HTTP error trying curl");
        } catch (FastRuntimeException re) {
            // only real business errors skip curl, a timeout still falls through below
            throw re;
        } catch (Exception e) {
            log.warn("[LOGIN] WebClient failed {} trying curl", e.getMessage());
        }

        String curlRaw = curlClient.postJsonWithHeaders(MERO_SHARE_BASE + "/auth/", toJson(body), null);
        if (curlRaw != null && !isHtml(curlRaw)) {
            try {
                String token = curlClient.getLastResponseHeader("Authorization");
                if (token != null && !token.isBlank()) {
                    validateLoginBody(curlRaw, username);
                    log.info("[LOGIN] Token from curl for {}", username);
                    return new CachedToken(token);
                }
                validateLoginBody(curlRaw, username);
            } catch (RuntimeException re) {
                throw re;
            } catch (Exception e) {
                log.warn("[LOGIN] Curl response parse failed {}", e.getMessage());
            }
        }

        throw new FastRuntimeException(
                "Login failed for user '" + username + "'. CDSC API may be unreachable. Please try again later.");
    }

    private void validateLoginBody(String body, String username) {
        if (body == null || isHtml(body)) return;
        try {
            JsonNode n = objectMapper.readTree(body);
            boolean passwordExpired = n.has("passwordExpired") && n.get("passwordExpired").asBoolean();
            boolean accountExpired  = n.has("accountExpired")  && n.get("accountExpired").asBoolean();
            boolean dematExpired    = n.has("dematExpired")    && n.get("dematExpired").asBoolean();

            if (passwordExpired || accountExpired || dematExpired) {
                String msg = n.has("message")
                        ? n.get("message").asText("Account has expired issues")
                        : "Account has expired issues";
                throw new FastRuntimeException("Meroshare account issue for '" + username + "' " + msg);
            }
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ignored) {}
    }

    public AccountDetails fetchAccountDetails(String token) {
        String url = MERO_SHARE_BASE + "/ownDetail/";
        String raw = null;

        try {
            raw = meroShareClient.get().uri("/ownDetail/")
                    .headers(h -> applyAuth(h, token))
                    .retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
        } catch (Exception e) {
            log.warn("[OWN_DETAIL] WebClient failed {}", e.getMessage());
        }

        if (isHtml(raw)) {
            raw = curlClient.get(url, token);
        }

        if (isHtml(raw) || raw == null) {
            throw new FastRuntimeException("Could not fetch account details from CDSC. Please try again later.");
        }

        try {
            JsonNode node = objectMapper.readTree(raw);
            AccountDetails d = new AccountDetails();
            d.setFullName(getText(node, "name"));
            d.setBoid(getText(node, "boid"));
            d.setDemat(getText(node, "demat"));
            d.setDematExpiryDate(getText(node, "dematExpiryDate"));
            d.setAccountExpiryDate(getText(node, "expiredDateStr"));
            d.setPasswordExpiryDate(getText(node, "passwordExpiryDateStr"));
            log.info("[OWN_DETAIL] name {} boid {} dematExpiry {} accountExpiry {} passwordExpiry {}",
                    d.getFullName(), d.getBoid(), d.getDematExpiryDate(), d.getAccountExpiryDate(), d.getPasswordExpiryDate());
            return d;
        } catch (Exception e) {
            throw new FastRuntimeException("Failed to parse account details " + e.getMessage(), e);
        }
    }

    public BankDetails fetchBankDetails(String token, String bankListId) {
        String url = MERO_SHARE_BASE + "/bank/" + bankListId;
        String raw = null;

        try {
            raw = meroShareClient.get().uri("/bank/" + bankListId)
                    .headers(h -> applyAuth(h, token))
                    .retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
        } catch (Exception e) {
            log.warn("[BANK_DETAIL] WebClient failed {}", e.getMessage());
        }

        if (isHtml(raw)) {
            raw = curlClient.get(url, token);
        }

        if (isHtml(raw) || raw == null) {
            log.warn("[BANK_DETAIL] Could not fetch bank details for bankListId {}", bankListId);
            return null;
        }

        try {
            JsonNode root = objectMapper.readTree(raw);

            // CDSC returns an array — take the first element
            JsonNode node = root.isArray() ? root.get(0) : root;

            if (node == null || node.isNull()) {
                log.warn("[BANK_DETAIL] Empty array for bankListId {}", bankListId);
                return null;
            }

            BankDetails d = new BankDetails();
            d.setBankListId(bankListId);
            d.setAccountNumber(getText(node, "accountNumber"));
            d.setAccountBranchId(
                    node.has("accountBranchId") ? String.valueOf(node.get("accountBranchId").asInt()) : null
            );
            // "id" in the bank detail is used as customerId in the apply body
            d.setCustomerId(
                    node.has("id") ? String.valueOf(node.get("id").asLong()) : null
            );
            d.setAccountTypeId(
                    node.has("accountTypeId") ? node.get("accountTypeId").asInt() : 1
            );
            d.setBranchName(getText(node, "branchName"));

            log.info("[BANK_DETAIL] bankListId={} accountNumber={} customerId={} accountTypeId={}",
                    d.getBankListId(), d.getAccountNumber(), d.getCustomerId(), d.getAccountTypeId());
            return d;

        } catch (Exception e) {
            log.warn("[BANK_DETAIL] Parse failed {}", e.getMessage());
            return null;
        }
    }

    public List<Map> getUserBanks(String token) {
        String url = MERO_SHARE_BASE + "/bank/";
        try {
            String raw = meroShareClient.get().uri("/bank/")
                    .headers(h -> applyAuth(h, token))
                    .retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
            List<Map> result = parseJsonArray(raw, "USER_BANKS");
            if (!result.isEmpty()) return result;
        } catch (Exception e) {
            log.warn("[USER_BANKS] WebClient failed {}", e.getMessage());
        }
        String curlRaw = curlClient.get(url, token);
        return parseJsonArray(curlRaw, "USER_BANKS_CURL");
    }

    public List<Map> getOpenIpos(String token) {
        // correct endpoint is applicableIssue not currentIssue
        String url = MERO_SHARE_BASE + "/companyShare/applicableIssue/";
        Map<String, Object> payload = buildOpenIpoPayload();

        try {
            String raw = meroShareClient.post().uri("/companyShare/applicableIssue/")
                    .headers(h -> applyAuth(h, token))
                    .bodyValue(payload).retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
            List<Map> result = parseJsonResponse(raw, "OPEN_IPOS");
            if (!result.isEmpty()) return result;
        } catch (Exception e) {
            log.warn("[OPEN_IPOS] WebClient failed {}", e.getMessage());
        }

        String curlRaw = curlClient.postJson(url, toJson(payload), token);
        return parseJsonResponse(curlRaw, "OPEN_IPOS_CURL");
    }

    private Map<String, Object> buildOpenIpoPayload() {
        // full filterFieldParams and filterDateParams required by the API
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("filterDateParams", List.of(
                Map.of("alias", "", "condition", "", "key", "minIssueOpenDate",  "value", ""),
                Map.of("alias", "", "condition", "", "key", "maxIssueCloseDate", "value", "")
        ));
        p.put("filterFieldParams", List.of(
                Map.of("alias", "Scrip",         "key", "companyIssue.companyISIN.script"),
                Map.of("alias", "Company Name",  "key", "companyIssue.companyISIN.company.name"),
                Map.of("alias", "Issue Manager", "key", "companyIssue.assignedToClient.name", "value", "")
        ));
        p.put("page", 1);
        p.put("searchRoleViewConstants", "VIEW_APPLICABLE_SHARE");
        p.put("size", 10);
        return p;
    }

    // limits and price of one issue, cached because they do not change while an issue is open
    public IpoIssueDetails getIpoDetails(String token, int companyShareId) {
        CachedIssueDetails cached = issueDetailsCache.get(companyShareId);
        if (cached != null && cached.isValid()) return cached.details;

        String path = "/active/" + companyShareId;
        String url = MERO_SHARE_BASE + path;

        IpoIssueDetails details = null;
        try {
            String raw = meroShareClient.get().uri(path)
                    .headers(h -> applyAuth(h, token))
                    .retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
            details = parseIpoDetails(raw, companyShareId);
        } catch (Exception e) {
            log.warn("[IPO_DETAILS] WebClient failed {}", e.getMessage());
        }

        if (details == null) {
            try {
                details = parseIpoDetails(curlClient.get(url, token), companyShareId);
            } catch (Exception e) {
                log.warn("[IPO_DETAILS] curl failed {}", e.getMessage());
            }
        }

        if (details != null) {
            if (issueDetailsCache.size() >= ISSUE_DETAILS_CACHE_MAX) issueDetailsCache.clear();
            issueDetailsCache.put(companyShareId, new CachedIssueDetails(details));
        }
        return details;
    }

    private IpoIssueDetails parseIpoDetails(String raw, int companyShareId) {
        if (raw == null || raw.isBlank() || isHtml(raw)) {
            log.warn("[IPO_DETAILS] empty or HTML response for {}", companyShareId);
            return null;
        }
        try {
            JsonNode n = objectMapper.readTree(raw);
            if (n == null || !n.isObject() || !n.has("minUnit")) {
                log.warn("[IPO_DETAILS] Unrecognised shape for {} {}", companyShareId, snippet(raw));
                return null;
            }
            // public issue data only, logged so the live shape can be checked against the API reference
            log.info("[IPO_DETAILS] raw response for {} {}", companyShareId,
                    raw.substring(0, Math.min(1000, raw.length())).replaceAll("\\s+", " "));
            return IpoIssueDetails.builder()
                    .companyShareId(String.valueOf(companyShareId))
                    .minUnit(positiveInt(n, "minUnit"))
                    .maxUnit(positiveInt(n, "maxUnit"))
                    .sharePerUnit(positiveDouble(n, "sharePerUnit"))
                    .shareValue(positiveDouble(n, "shareValue"))
                    .shareTypeName(getText(n, "shareTypeName"))
                    .shareGroupName(getText(n, "shareGroupName"))
                    .build();
        } catch (Exception e) {
            log.warn("[IPO_DETAILS] Parse error {}", e.getMessage());
            return null;
        }
    }

    // numbers may come as 10 or 10.0, anything missing or not positive becomes null
    private Integer positiveInt(JsonNode n, String field) {
        JsonNode f = n.get(field);
        if (f == null || !f.isNumber()) return null;
        double v = f.asDouble();
        if (v <= 0 || v != Math.rint(v) || v > Integer.MAX_VALUE) return null;
        return (int) v;
    }

    private Double positiveDouble(JsonNode n, String field) {
        JsonNode f = n.get(field);
        if (f == null || !f.isNumber()) return null;
        double v = f.asDouble();
        return v > 0 && Double.isFinite(v) ? v : null;
    }

    public List<Map> getApplicationHistory(String token) {
        String url = MERO_SHARE_BASE + "/applicantForm/active/search/";
        Map<String, Object> payload = buildAppHistoryPayload();

        try {
            String raw = meroShareClient.post().uri("/applicantForm/active/search/")
                    .headers(h -> applyAuth(h, token))
                    .bodyValue(payload).retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
            List<Map> result = parseJsonResponse(raw, "APP_HISTORY");
            if (!result.isEmpty()) return result;
        } catch (Exception e) {
            log.warn("[APP_HISTORY] WebClient failed {}", e.getMessage());
        }

        String curlRaw = curlClient.postJson(url, toJson(payload), token);
        return parseJsonResponse(curlRaw, "APP_HISTORY_CURL");
    }

    private Map<String, Object> buildAppHistoryPayload() {
        // empty value in filterDateParams returns all history without date cutoff
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("filterFieldParams", List.of(
                Map.of("key", "companyShare.companyIssue.companyISIN.script",       "alias", "Scrip"),
                Map.of("key", "companyShare.companyIssue.companyISIN.company.name", "alias", "Company Name")
        ));
        p.put("page", 1);
        p.put("size", 200);
        p.put("searchRoleViewConstants", "VIEW_APPLICANT_FORM_COMPLETE");
        p.put("filterDateParams", List.of(
                Map.of("key", "appliedDate", "condition", "", "alias", "", "value", ""),
                Map.of("key", "appliedDate", "condition", "", "alias", "", "value", "")
        ));
        return p;
    }

    public String applyIpo(String token, int companyShareId, String demat, String boid,
                           String accountNumber, String customerId, String accountBranchId,
                           String bankId, int accountTypeId, int kitta, String crn, String pin) {

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accountBranchId", Integer.parseInt(accountBranchId));
        body.put("accountNumber",   accountNumber);
        body.put("accountTypeId",   accountTypeId);
        body.put("appliedKitta",    String.valueOf(kitta));
        body.put("bankId",          bankId);
        body.put("boid",            boid);
        body.put("companyShareId",  String.valueOf(companyShareId));
        body.put("crnNumber",       crn != null && !crn.isBlank() ? crn : accountNumber);
        body.put("customerId",      Integer.parseInt(customerId));
        body.put("demat",           demat);
        body.put("transactionPIN",  pin != null ? pin : "");

        log.info("[APPLY_IPO] companyShareId={} boid={} kitta={}", companyShareId, boid, kitta);

        String applyUrl = MERO_SHARE_BASE + "/applicantForm/share/apply/";

        try {
            String raw = meroShareClient.post()
                    .uri("/applicantForm/share/apply/")
                    .headers(h -> applyAuth(h, token))
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(String.class)
                    .timeout(REQUEST_TIMEOUT)
                    .block();
            log.info("[APPLY_IPO] WebClient response {}", snippet(raw));
            if (!isHtml(raw) && raw != null) {
                return extractApplyMessage(raw);
            }
        } catch (WebClientResponseException e) {
            String errBody = e.getResponseBodyAsString();
            int status = e.getStatusCode().value();
            log.warn("[APPLY_IPO] WebClient HTTP {} {}", status, errBody);

            if (status >= 400 && status < 500) {
                throw new FastRuntimeException(extractMessage(errBody));
            }

            log.warn("[APPLY_IPO] Server error {}, trying curl fallback", status);
        } catch (Exception e) {
            log.warn("[APPLY_IPO] WebClient failed {}, trying curl", e.getMessage());
        }

        String curlRaw = curlClient.postJson(applyUrl, toJson(body), token);
        log.info("[APPLY_IPO_CURL] Response {}", snippet(curlRaw));
        if (!isHtml(curlRaw) && curlRaw != null) {
            return extractApplyMessage(curlRaw);
        }

        throw new FastRuntimeException("IPO application failed. Unable to reach CDSC API. Please try again later.");
    }

    private String extractApplyMessage(String raw) {
        try {
            JsonNode n = objectMapper.readTree(raw);
            // success status from CDSC is CREATED not true or APPLIED_SUCCESS
            if (n.has("status")) {
                String status = n.get("status").asText("");
                if (!"CREATED".equalsIgnoreCase(status) && !status.isBlank()) {
                    throw new FastRuntimeException(extractMessage(raw));
                }
            }
            if (n.has("message")) {
                String msg = n.get("message").asText("");
                if (!msg.isBlank()) return msg;
            }
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ignored) {}
        return "Applied successfully";
    }

    public ResultInfo checkResultDetail(String token, String applicantFormId) {
        String url = MERO_SHARE_BASE + "/applicantForm/report/detail/" + applicantFormId;
        log.info("[RESULT_DETAIL] applicantFormId {}", applicantFormId);

        try {
            String raw = meroShareClient.get()
                    .uri("/applicantForm/report/detail/" + applicantFormId)
                    .headers(h -> applyAuth(h, token))
                    .retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
            log.info("[RESULT_DETAIL] WebClient raw {}", snippet300(raw));
            if (!isHtml(raw) && raw != null) return parseDetailResult(raw);
        } catch (Exception e) {
            log.warn("[RESULT_DETAIL] WebClient failed {}", e.getMessage());
        }

        String curlRaw = curlClient.get(url, token);
        log.info("[RESULT_DETAIL] Curl raw {}", snippet300(curlRaw));
        if (!isHtml(curlRaw) && curlRaw != null) return parseDetailResult(curlRaw);

        ResultInfo result = new ResultInfo();
        result.setStatus("UNKNOWN");
        return result;
    }

    private ResultInfo parseDetailResult(String raw) {
        ResultInfo result = new ResultInfo();
        result.setStatus("UNKNOWN");
        try {
            JsonNode root = objectMapper.readTree(raw);
            JsonNode node = root.has("body") && root.get("body").isObject()
                    ? root.get("body") : root;
            result.setStatus(node.has("statusName") ? node.get("statusName").asText("UNKNOWN") : "UNKNOWN");
            result.setAllottedKitta(node.has("receivedKitta") ? node.get("receivedKitta").asInt(0) : 0);
            log.info("[RESULT_DETAIL_PARSE] statusName {} receivedKitta {}",
                    result.getStatus(), result.getAllottedKitta());
        } catch (Exception e) {
            log.warn("[RESULT_DETAIL_PARSE] {}", e.getMessage());
        }
        return result;
    }

    public List<Map> getPublicShareList() {
        String url = PUBLIC_RESULT_URL + "/result/companyShares/fileUploaded";

        try {
            String raw = resultClient.get()
                    .uri("/result/companyShares/fileUploaded")
                    .retrieve().bodyToMono(String.class).timeout(REQUEST_TIMEOUT).block();
            log.info("[SHARE_LIST] WebClient raw first 300 {}", snippet300(raw));
            if (!isHtml(raw) && raw != null) {
                List<Map> r = parseShareList(raw, "SHARE_LIST");
                if (!r.isEmpty()) return r;
            }
        } catch (Exception e) {
            log.warn("[SHARE_LIST] WebClient {}", e.getMessage());
        }

        String curlRaw = curlClient.get(url, null);
        log.info("[SHARE_LIST] Curl raw first 300 {}", snippet300(curlRaw));
        if (!isHtml(curlRaw) && curlRaw != null) {
            return parseShareList(curlRaw, "SHARE_LIST_CURL");
        }

        return List.of();
    }

    private List<Map> parseShareList(String raw, String context) {
        if (isHtml(raw)) {
            log.warn("[{}] HTML WAF block", context);
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(raw);
            if (root.isArray()) {
                log.info("[{}] bare array size {}", context, root.size());
                return nodeArrayToList(root);
            }
            if (root.has("body") && root.get("body").isObject()) {
                JsonNode body = root.get("body");
                String[] innerKeys = {"companyShareList", "object", "data", "list", "shares"};
                for (String key : innerKeys) {
                    if (body.has(key) && body.get(key).isArray()) {
                        log.info("[{}] found at body {} size {}", context, key, body.get(key).size());
                        return nodeArrayToList(body.get(key));
                    }
                }
            }
            String[] wrappers = {"object", "data", "result", "list", "shares", "companyShares", "companyShareList"};
            for (String key : wrappers) {
                if (root.has(key) && root.get(key).isArray()) {
                    log.info("[{}] wrapped under {} size {}", context, key, root.get(key).size());
                    return nodeArrayToList(root.get(key));
                }
            }
            log.warn("[{}] Could not find array in response shape {}", context, snippet300(raw));
            return List.of();
        } catch (Exception e) {
            log.warn("[{}] Parse error {}", context, e.getMessage());
            return List.of();
        }
    }

    public PortfolioResponse getPortfolio(String token, String dpCode, String demat,
                                          String dpId, String username) {

        String portfolioUrl = PORTFOLIO_BASE + "/myPortfolio/";

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientCode", dpCode);
        payload.put("demat",      List.of(demat));
        payload.put("page",       1);
        payload.put("size",       500);
        payload.put("sortAsc",    true);
        payload.put("sortBy",     "script");

        log.info("[PORTFOLIO] dpCode {} demat {}", dpCode, demat);

        String raw = null;

        try {
            raw = portfolioClient
                    .post()
                    .uri("/myPortfolio/")
                    .headers(h -> applyAuth(h, token))
                    .bodyValue(payload)
                    .retrieve()
                    .bodyToMono(String.class)
                    .timeout(REQUEST_TIMEOUT)
                    .block();
            log.info("[PORTFOLIO] WebClient snippet {}", snippet300(raw));
        } catch (Exception e) {
            log.warn("[PORTFOLIO] WebClient failed {}", e.getMessage());
        }

        if (isHtml(raw)) {
            log.warn("[PORTFOLIO] WebClient returned HTML trying curl");
            raw = curlClient.postJson(portfolioUrl, toJson(payload), token);
            log.info("[PORTFOLIO] Curl snippet {}", snippet300(raw));
        }

        if (isHtml(raw) || raw == null) {
            log.error("[PORTFOLIO] Both returned HTML or null {}", snippet300(raw));
            throw new FastRuntimeException("Could not fetch portfolio. Please try again later.");
        }

        return parsePortfolioResponse(raw);
    }

    private PortfolioResponse parsePortfolioResponse(String raw) {
        try {
            JsonNode root = objectMapper.readTree(raw);

            double totalLTP       = root.has("totalValueOfLastTransPrice")
                    ? root.get("totalValueOfLastTransPrice").asDouble(0)  : 0;
            double totalPrevClose = root.has("totalValueOfPrevClosingPrice")
                    ? root.get("totalValueOfPrevClosingPrice").asDouble(0) : 0;

            JsonNode itemsNode = root.has("meroShareMyPortfolio")
                    ? root.get("meroShareMyPortfolio")
                    : objectMapper.createArrayNode();
            // totalItems is a float in the API response
            int totalItems = root.has("totalItems") ? (int) root.get("totalItems").asDouble(0) : 0;

            List<PortfolioResponse.PortfolioItem> items = new ArrayList<>();
            for (JsonNode n : itemsNode) {
                items.add(PortfolioResponse.PortfolioItem.builder()
                        .script(getText(n, "script"))
                        .scriptDesc(getText(n, "scriptDesc"))
                        .currentBalance(n.has("currentBalance") ? n.get("currentBalance").asDouble(0) : 0)
                        .lastTransactionPrice(parseDoubleFromText(n, "lastTransactionPrice"))
                        .previousClosingPrice(parseDoubleFromText(n, "previousClosingPrice"))
                        .valueAsOfLTP(n.has("valueOfLastTransPrice")
                                ? n.get("valueOfLastTransPrice").asDouble(0)      : 0)
                        .valueAsOfPrevClose(n.has("valueOfPrevClosingPrice")
                                ? n.get("valueOfPrevClosingPrice").asDouble(0)    : 0)
                        .build());
            }

            return PortfolioResponse.builder()
                    .totalValueLTP(totalLTP)
                    .totalValuePrevClose(totalPrevClose)
                    .totalItems(totalItems)
                    .items(items)
                    .build();

        } catch (Exception e) {
            throw new FastRuntimeException("Failed to parse portfolio response " + e.getMessage(), e);
        }
    }

    private double parseDoubleFromText(JsonNode node, String field) {
        if (!node.has(field)) return 0;
        JsonNode f = node.get(field);
        if (f.isNumber()) return f.asDouble(0);
        try {
            return Double.parseDouble(f.asText("0").replace(",", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String snippet300(String s) {
        if (s == null) return "null";
        return s.substring(0, Math.min(300, s.length())).replaceAll("\\s+", " ");
    }

    private boolean isHtml(String raw) {
        if (raw == null || raw.isBlank()) return true;
        String t = raw.stripLeading();
        return t.startsWith("<") || t.startsWith("<!DOCTYPE");
    }

    private List<Map> parseJsonArray(String raw, String context) {
        if (isHtml(raw)) {
            log.warn("[{}] HTML response or WAF block", context);
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            if (node.isArray()) return nodeArrayToList(node);
            return List.of();
        } catch (Exception e) {
            log.warn("[{}] Parse error {}", context, e.getMessage());
            return List.of();
        }
    }

    private List<Map> parseJsonResponse(String raw, String context) {
        if (isHtml(raw)) {
            log.warn("[{}] HTML response or WAF block", context);
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(raw);
            if (root.isArray()) return nodeArrayToList(root);
            // results are wrapped under the object key
            if (root.has("object") && root.get("object").isArray())
                return nodeArrayToList(root.get("object"));
            if (root.has("data") && root.get("data").isArray())
                return nodeArrayToList(root.get("data"));
            log.warn("[{}] Unrecognised JSON shape {}", context, snippet(raw));
            return List.of();
        } catch (Exception e) {
            log.warn("[{}] Parse error {}", context, e.getMessage());
            return List.of();
        }
    }

    private List<Map> nodeArrayToList(JsonNode arrayNode) {
        List<Map> result = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            result.add(objectMapper.convertValue(item, Map.class));
        }
        return result;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new FastRuntimeException("JSON serialization failed", e);
        }
    }

    private String extractMessage(String raw) {
        if (raw == null || raw.isBlank() || isHtml(raw)) return "Unknown error from CDSC";
        try {
            JsonNode n = objectMapper.readTree(raw);
            if (n.has("message")) return n.get("message").asText(raw);
        } catch (Exception ignored) {}
        return raw.length() > 200 ? raw.substring(0, 200) + "..." : raw;
    }

    private String snippet(String s) {
        if (s == null) return "null";
        return s.substring(0, Math.min(200, s.length())).replaceAll("\\s+", " ");
    }

    private String getText(JsonNode node, String field) {
        return node.has(field) ? node.get(field).asText(null) : null;
    }

    @Data
    public static class AccountDetails {
        private String fullName;
        private String boid;
        private String demat;
        private String dematExpiryDate;
        private String accountExpiryDate;
        private String passwordExpiryDate;
    }

    @Data
    public static class BankDetails {
        // bankListId carries the id from GET bank list used as bankId in apply body
        private String bankListId;
        private String accountNumber;
        private String accountBranchId;
        private String customerId;
        private String branchName;
        private Integer accountTypeId;
    }

    @Data
    public static class ResultInfo {
        private String status;
        private int allottedKitta;
    }
}