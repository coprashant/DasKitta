import React, { useState, useEffect, useMemo, useCallback, useRef } from "react";
import { getAccountsApi } from "../../api/accounts";
import {
    cancelApplyJobApi,
    getIpoDetailsApi,
    getOpenIposApi,
    getApplyJobSnapshotApi,
    retryFailedApplyJobApi,
    startApplyJobApi,
    streamApplyJobApi,
} from "../../api/ipo";
import {
    IconCheckSmall,
    IconChevronDown,
    IconClose,
    MinusIcon,
    IconPlus,
    IconSearch,
    SpinnerIcon,
} from "../../components/Icons";
import Layout from "../../components/Layout/Layout.jsx";
import toast from "react-hot-toast";
import ipoData from "../../ipo_data.json";
import { bsToAd, nowNepal } from "../../dateUtils";
import SEO from "../../seo/SEO.jsx";
import { useNotifications } from "../../hooks/useNotifications";
import "./IPOApply.css";

const ACTIVE_APPLY_JOB_KEY = "ipo_apply_active_job";
const ACTIVE_APPLY_INFO_KEY = "ipo_apply_active_job_info";

const ROW_STATUS = {
    PENDING: ["Pending", "pending"],
    APPLYING: ["Applying", "applying"],
    SUCCESS: ["Success", "success"],
    FAILED: ["Failed", "failed"],
    CANCELLED: ["Cancelled", "cancelled"],
    ALREADY_APPLIED: ["Already applied", "cancelled"],
};

const readJobInfo = () => {
    try {
        return JSON.parse(localStorage.getItem(ACTIVE_APPLY_INFO_KEY));
    } catch {
        return null;
    }
};

const resolveErrorMessage = (error, fallback) => {
    if (!error?.response) {
        return "No internet connection. Check your network and try again.";
    }

    const status = error.response.status;
    if (status === 401) return "Your session has expired. Please sign in again.";
    if (status === 403) return "You do not have permission to perform this action.";
    if (status === 409) return "This application cannot be submitted in its current state.";
    if (status === 422) return "Some application details are invalid. Check your selections and try again.";
    if (status === 429) return "Too many requests. Please wait and try again.";
    // server messages marked INVALID_INPUT are written to be shown to users
    if (status === 400 && error.response.data?.code === "INVALID_INPUT" && error.response.data?.message) {
        return error.response.data.message;
    }
    if (status >= 500) return "The service is temporarily unavailable. Please try again.";
    return fallback;
};

const msToDhm = (ms) => {
    const totalMins = Math.floor(ms / 60000);
    return {
        days: Math.floor(totalMins / 1440),
        hrs: Math.floor((totalMins % 1440) / 60),
        mins: totalMins % 60,
    };
};

const getClosingCountdown = (closeDateBs) => {
    if (!closeDateBs) return null;
    try {
        const targetDate = bsToAd(closeDateBs);
        if (!targetDate) return null;
        const diff = targetDate - nowNepal();
        if (diff <= 0) return null;

        const { days, hrs, mins } = msToDhm(diff);
        if (days > 0) return `${days}d`;
        if (hrs > 0) return `${hrs}h`;
        if (mins > 0) return `${mins}m`;
        return null;
    } catch {
        return null;
    }
};

const getOpeningCountdown = (openDateBs) => {
    if (!openDateBs) return null;
    try {
        const targetDate = bsToAd(openDateBs);
        if (!targetDate) return "Opens today";
        const diff = targetDate - nowNepal();
        if (diff <= 0) return "Opens today";

        const { days, hrs, mins } = msToDhm(diff);
        if (days > 0) return `in ${days}d`;
        if (hrs > 0) return `in ${hrs}h`;
        if (mins > 0) return `in ${mins}m`;
        return "soon";
    } catch {
        return null;
    }
};

const formatBsDate = (bsDateStr) => {
    if (!bsDateStr) return "";
    const months = [
        "Baisakh", "Jestha", "Ashadh", "Shrawan",
        "Bhadra", "Ashwin", "Kartik", "Mangsir",
        "Poush", "Magh", "Falgun", "Chaitra",
    ];
    try {
        const parts = bsDateStr.split("-").map(Number);
        if (parts.length < 3 || isNaN(parts[1]) || isNaN(parts[2])) return bsDateStr;
        const m = parts[1];
        const d = parts[2];
        return months[m - 1] ? `${months[m - 1]} ${d}` : bsDateStr;
    } catch {
        return bsDateStr;
    }
};

const categorizeIpo = (ipo) => {
    if (!ipo || typeof ipo !== "object") return "Other Offerings";

    const shareTypeName = (ipo.shareTypeName || "").toLowerCase();
    const companyName = (ipo.companyName || "").toLowerCase();
    const shareType = (ipo.shareType || "").toLowerCase();
    const scrip = (ipo.scrip || "").toLowerCase();

    const text = `${shareTypeName} ${companyName} ${shareType} ${scrip}`;

    if (text.includes("foreign") || text.includes("migrant") || text.includes("feq") || text.includes("remittance")) {
        return "Foreign Employment Quota";
    }
    if (text.includes("local") || text.includes("project affected") || text.includes("affected residents")) {
        return "Project Affected Locals";
    }
    if (text.includes("staff") || text.includes("employee") || text.includes("institutional") || text.includes("qib")) {
        return "Employees & Reserved Quota";
    }
    if (text.includes("mutual fund") || text.includes("scheme") || text.includes("yojana") || text.includes("unit")) {
        return "Mutual Funds";
    }
    if (text.includes("debenture") || text.includes("bond") || text.includes("%")) {
        return "Debentures & Bonds";
    }
    if (text.includes("right")) {
        return "Right Shares";
    }
    if (text.includes("ordinary") || text.includes("ipo") || text.includes("general public") || shareTypeName.includes("ordinary")) {
        return "Ordinary Shares";
    }

    return "Other Offerings";
};

const safeIpoData = Array.isArray(ipoData) ? ipoData : [];

const IPO_STATUS_LABELS = {
    pipeline: "Pipeline",
    approved: "Approved",
    scheduled: "Scheduled",
    open: "Open",
    closed: "Closed",
};

const FUTURE_IPO_STATUSES = new Set(["pipeline", "approved", "scheduled"]);

const normalizeIpoStatus = (status) => {
    const normalized = String(status || "").trim().toLowerCase();
    return normalized === "upcoming" ? "scheduled" : normalized;
};

const getDateSortValue = (date) => {
    if (!date) return Number.POSITIVE_INFINITY;
    try {
        return bsToAd(date).getTime();
    } catch {
        return Number.POSITIVE_INFINITY;
    }
};

const upcomingIpos = safeIpoData
    .filter((d) => {
        if (!d) return false;
        return FUTURE_IPO_STATUSES.has(normalizeIpoStatus(d.status));
    })
    .sort((a, b) => {
        const statusOrder = { scheduled: 0, approved: 1, pipeline: 2 };
        const statusDiff =
            statusOrder[normalizeIpoStatus(a.status)] -
            statusOrder[normalizeIpoStatus(b.status)];
        if (statusDiff !== 0) return statusDiff;

        return getDateSortValue(a.openDate) - getDateSortValue(b.openDate);
    });

const closingMap = safeIpoData.reduce((acc, d) => {
    if (d && normalizeIpoStatus(d.status) === "open" && d.closeDate && d.companyShareId) {
        acc[d.companyShareId] = d.closeDate;
    }
    return acc;
}, {});

const DEFAULT_MIN_KITTA = 10;

const formatRs = (n) =>
    `Rs ${Number(n).toLocaleString("en-IN", { maximumFractionDigits: 2 })}`;

// min, max and step come from the issue itself, step is minUnit as per the MeroShare reference
const getKittaError = (value, min, max, step) => {
    if (!Number.isInteger(value) || value < min) return `Minimum kitta is ${min}`;
    if (max && value > max) return `Maximum kitta is ${max}`;
    if (step > 1 && value % step !== 0) return `Kitta must be a multiple of ${step}`;
    return null;
};

const IPOApply = () => {
    const { refresh: refreshNotifications } = useNotifications();
    const [ipos, setIpos] = useState([]);
    const [accounts, setAccounts] = useState([]);
    const [selectedIpo, setSelectedIpo] = useState(null);
    const [selectedAccounts, setSelectedAccounts] = useState([]);
    const [kitta, setKitta] = useState(10);
    const [kittaInput, setKittaInput] = useState("10");
    const [, setCountdownTick] = useState(0);
    const [retryingIpos, setRetryingIpos] = useState(false);
    const [retryingAccounts, setRetryingAccounts] = useState(false);
    const [accountsLoaded, setAccountsLoaded] = useState(false);
    const [confirmOpen, setConfirmOpen] = useState(false);
    const [loading, setLoading] = useState(true);
    const [ipoError, setIpoError] = useState(null);
    const [accountsError, setAccountsError] = useState(null);
    const [applying, setApplying] = useState(false);
    const [results, setResults] = useState([]);
    const [jobInfo, setJobInfo] = useState(readJobInfo);
    const accountsRef = useRef(null);
    const [progressDone, setProgressDone] = useState(false);
    const [reconnecting, setReconnecting] = useState(false);
    const [cancelling, setCancelling] = useState(false);
    const [activeJobId, setActiveJobId] = useState(null);
    const [progressSummary, setProgressSummary] = useState({
        totalCount: 0,
        processedCount: 0,
        successCount: 0,
        failedCount: 0,
        cancelledCount: 0,
        pendingCount: 0,
    });
    const [showOthers, setShowOthers] = useState(false);
    const [accountSearch, setAccountSearch] = useState("");
    const [searchOpen, setSearchOpen] = useState(false);
    const progressSeqRef = useRef(0);
    const applyingRef = useRef(false);
    const activeJobRef = useRef(null);
    const streamAbortRef = useRef(null);
    const mountedRef = useRef(false);
    const kittaRef = useRef(kitta);

    // null until loaded or when MeroShare details are unavailable, then the old defaults apply
    const [issueDetails, setIssueDetails] = useState(null);
    const minKitta = issueDetails?.minUnit ?? DEFAULT_MIN_KITTA;
    const maxKitta = issueDetails?.maxUnit >= minKitta ? issueDetails.maxUnit : null;
    const kittaStep = issueDetails?.minUnit ?? 1;
    const ratePerKitta = issueDetails?.sharePerUnit ?? null;

    const hydrateSnapshot = useCallback(async (jobId) => {
        const snapRes = await getApplyJobSnapshotApi(jobId);
        const snap = snapRes?.data || {};
        const rows = Array.isArray(snap.accounts) ? snap.accounts : [];

        setResults(rows.map((r) => ({
            accountId: r.accountId,
            username: r.username || "",
            fullName: r.fullName || "",
            status: r.status || "PENDING",
            message: r.message || "",
        })));

        setProgressSummary({
            totalCount: Number(snap.totalCount || rows.length || 0),
            processedCount: Number(snap.processedCount || 0),
            successCount: Number(snap.successCount || 0),
            failedCount: Number(snap.failedCount || 0),
            cancelledCount: Number(snap.cancelledCount || 0),
            pendingCount: Number(snap.pendingCount || 0),
        });

        progressSeqRef.current = Number(snap.lastSequence || 0);
        setProgressDone(Boolean(snap.completed));
        if (snap.completed) {
            setApplying(false);
            applyingRef.current = false;
            localStorage.removeItem(ACTIVE_APPLY_JOB_KEY);
        }
        return snap;
    }, []);

    const processProgressEvent = useCallback((jobId, data) => {
        if (!data || activeJobRef.current !== jobId) return;

        const sequence = Number(data.sequence || 0);
        if (sequence > 0 && sequence <= progressSeqRef.current) return;
        if (sequence > 0) progressSeqRef.current = sequence;

        setProgressSummary((prev) => ({
            totalCount: Number(data.totalCount ?? prev.totalCount),
            processedCount: Number(data.processedCount ?? prev.processedCount),
            successCount: Number(data.successCount ?? prev.successCount),
            failedCount: Number(data.failedCount ?? prev.failedCount),
            cancelledCount: Number(data.cancelledCount ?? prev.cancelledCount),
            pendingCount: Number(data.pendingCount ?? prev.pendingCount),
        }));

        if (data.eventType === "job_completed" || data.eventType === "job_cancelled") {
            setProgressDone(true);
            setApplying(false);
            setCancelling(false);
            applyingRef.current = false;
            localStorage.removeItem(ACTIVE_APPLY_JOB_KEY);
            refreshNotifications();
        }

        if (data.accountId == null) return;

        const accountId = data.accountId;
        const status =
            data.status ||
            (data.eventType === "account_applying"
                ? "APPLYING"
                : data.eventType === "account_success"
                    ? "SUCCESS"
                    : data.eventType === "account_cancelled"
                        ? "CANCELLED"
                        : "FAILED");

        setResults((prev) => {
            const ix = prev.findIndex((row) => String(row.accountId) === String(accountId));
            const nextRow = {
                accountId,
                username: data.username || prev[ix]?.username || "",
                fullName: data.fullName || prev[ix]?.fullName || "",
                status,
                message: data.message || (status === "APPLYING" ? "Applying" : ""),
            };

            if (ix === -1) return [...prev, nextRow];
            const copy = [...prev];
            copy[ix] = nextRow;
            return copy;
        });
    }, [refreshNotifications]);

    const attachJobStream = useCallback(async (jobId, fromSequence = 0, retryCount = 0) => {
        if (!mountedRef.current || activeJobRef.current !== jobId) return;

        streamAbortRef.current?.abort();
        const controller = new AbortController();
        streamAbortRef.current = controller;

        await streamApplyJobApi(
            jobId,
            fromSequence,
            ({ data }) => processProgressEvent(jobId, data),
            async () => {
                if (!mountedRef.current || activeJobRef.current !== jobId) return;

                const snap = await hydrateSnapshot(jobId);
                if (!mountedRef.current || activeJobRef.current !== jobId) return;

                setReconnecting(false);
                if (snap?.completed) {
                    localStorage.removeItem(ACTIVE_APPLY_JOB_KEY);
                    if (Number(snap.successCount || 0) > 0) {
                        toast.success(`Applied for ${Number(snap.successCount)} account(s)`);
                    }
                    if (Number(snap.failedCount || 0) > 0) {
                        toast.error(`${Number(snap.failedCount)} account(s) failed`);
                    }
                    if (Number(snap.cancelledCount || 0) > 0) {
                        toast("Remaining accounts cancelled");
                    }
                    refreshNotifications();
                }
            },
            async () => {
                if (!mountedRef.current || !applyingRef.current || activeJobRef.current !== jobId) {
                    return;
                }

                try {
                    setReconnecting(true);
                    const snap = await hydrateSnapshot(jobId);
                    if (!mountedRef.current || activeJobRef.current !== jobId) return;

                    if (snap?.completed) {
                        setReconnecting(false);
                        return;
                    }

                    if (retryCount < 2) {
                        await attachJobStream(jobId, Number(snap.lastSequence || 0), retryCount + 1);
                        return;
                    }
                } catch {
                    if (!mountedRef.current || activeJobRef.current !== jobId) return;
                }

                if (!mountedRef.current || activeJobRef.current !== jobId) return;
                setReconnecting(false);
                setApplying(false);
                applyingRef.current = false;
                toast.error("Connection to application progress was lost. The application may still be processing.");
            },
            controller.signal
        );
    }, [hydrateSnapshot, processProgressEvent, refreshNotifications]);

    useEffect(() => {
        applyingRef.current = applying;
    }, [applying]);

    useEffect(() => {
        activeJobRef.current = activeJobId;
        // only save here so a reload can resume
        if (activeJobId) localStorage.setItem(ACTIVE_APPLY_JOB_KEY, activeJobId);
    }, [activeJobId]);


    useEffect(() => {
        mountedRef.current = true;
        return () => {
            mountedRef.current = false;
            streamAbortRef.current?.abort();
        };
    }, []);

    useEffect(() => {
        let isMounted = true;
        const stored = localStorage.getItem(ACTIVE_APPLY_JOB_KEY);
        if (!stored) return undefined;

        const resume = async () => {
            try {
                setActiveJobId(stored);
                activeJobRef.current = stored;
                const snap = await hydrateSnapshot(stored);
                if (!isMounted) return;
                if (!snap?.completed) {
                    setApplying(true);
                    applyingRef.current = true;
                    await attachJobStream(stored, Number(snap.lastSequence || 0), 0);
                }
            } catch {
                if (isMounted) {
                    localStorage.removeItem(ACTIVE_APPLY_JOB_KEY);
                    setActiveJobId(null);
                }
            }
        };

        resume();
        return () => {
            isMounted = false;
        };
    }, [attachJobStream, hydrateSnapshot]);

    useEffect(() => {
        const handleVisibility = async () => {
            if (document.visibilityState !== "visible" || !activeJobRef.current || !applyingRef.current) return;
            const jobId = activeJobRef.current;
            try {
                const snap = await hydrateSnapshot(jobId);
                if (!snap?.completed && activeJobRef.current === jobId) {
                    setReconnecting(true);
                    await attachJobStream(jobId, Number(snap.lastSequence || 0), 0);
                }
            } catch {
                setReconnecting(true);
            }
        };

        document.addEventListener("visibilitychange", handleVisibility);
        return () => document.removeEventListener("visibilitychange", handleVisibility);
    }, [attachJobStream, hydrateSnapshot]);

    useEffect(() => {
        const id = window.setInterval(() => setCountdownTick((v) => v + 1), 30000);
        return () => window.clearInterval(id);
    }, []);

    useEffect(() => {
        if (!confirmOpen) return undefined;
        const handleKeyDown = (event) => {
            if (event.key === "Escape") setConfirmOpen(false);
        };
        document.addEventListener("keydown", handleKeyDown);
        return () => document.removeEventListener("keydown", handleKeyDown);
    }, [confirmOpen]);

    const fetchIpos = useCallback(async () => {
        setIpoError(null);
        try {
            const res = await getOpenIposApi();
            if (!mountedRef.current) return;
            setIpos(Array.isArray(res?.data) ? res.data : []);
        } catch (err) {
            if (!mountedRef.current) return;
            const message = resolveErrorMessage(err, "Failed to load open IPOs");
            setIpoError(message);
            toast.error(message);
        }
    }, []);

    const fetchAccounts = useCallback(async () => {
        setAccountsError(null);
        try {
            const res = await getAccountsApi();
            if (!mountedRef.current) return;
            setAccounts(Array.isArray(res?.data) ? res.data : []);
            setAccountsLoaded(true);
        } catch (err) {
            if (!mountedRef.current) return;
            const message = resolveErrorMessage(err, "Failed to load accounts");
            setAccountsError(message);
        }
    }, []);

    const fetchData = useCallback(async () => {
        setLoading(true);
        await Promise.allSettled([fetchIpos(), fetchAccounts()]);
        if (mountedRef.current) setLoading(false);
    }, [fetchAccounts, fetchIpos]);

    useEffect(() => {
        fetchData();
    }, [fetchData]);

    const selectedShareId = selectedIpo?.companyShareId;
    useEffect(() => {
        setIssueDetails(null);
        if (!selectedShareId) return undefined;
        let stale = false;
        getIpoDetailsApi(selectedShareId)
            .then((res) => {
                const d = res?.data;
                if (!stale && d && typeof d === "object" && d.minUnit) setIssueDetails(d);
            })
            .catch(() => {
                // keep the default minimum, the server still checks on apply
            });
        return () => { stale = true; };
    }, [selectedShareId]);

    useEffect(() => {
        kittaRef.current = kitta;
    }, [kitta]);

    // keep the entered kitta valid for the newly loaded issue
    useEffect(() => {
        if (!issueDetails || applyingRef.current) return;
        if (getKittaError(kittaRef.current, minKitta, maxKitta, kittaStep)) {
            setKitta(minKitta);
            setKittaInput(String(minKitta));
        }
    }, [issueDetails, minKitta, maxKitta, kittaStep]);

    useEffect(() => {
        if (!accountsLoaded) return;
        const validIds = new Set(accounts.map((a) => a.id));
        setSelectedAccounts((prev) => prev.filter((id) => validIds.has(id)));
    }, [accounts, accountsLoaded]);

    const filteredAccounts = useMemo(() => {
        const q = accountSearch.trim().toLowerCase();
        if (!q) return accounts;
        return accounts.filter(
            (a) =>
                a?.fullName?.toLowerCase().includes(q) ||
                a?.username?.toLowerCase().includes(q)
        );
    }, [accounts, accountSearch]);

    const groupedIpos = useMemo(() => {
        if (!Array.isArray(ipos)) return {};

        return ipos.reduce((acc, ipo) => {
            if (!ipo || typeof ipo !== "object") return acc;
            const cat = categorizeIpo(ipo);
            if (!acc[cat]) acc[cat] = [];
            acc[cat].push(ipo);
            return acc;
        }, {});
    }, [ipos]);

    const toggleAccount = useCallback((id) => {
        setSelectedAccounts((p) =>
            p.includes(id) ? p.filter((a) => a !== id) : [...p, id]
        );
    }, []);

    const selectAll = useCallback(() => {
        const visibleIds = filteredAccounts.map((a) => a.id);
        const allVisible =
            visibleIds.length > 0 &&
            visibleIds.every((id) => selectedAccounts.includes(id));

        if (allVisible) {
            setSelectedAccounts((p) => p.filter((id) => !visibleIds.includes(id)));
        } else {
            setSelectedAccounts((p) => [...new Set([...p, ...visibleIds])]);
        }
    }, [filteredAccounts, selectedAccounts]);

    const allVisibleSelected = useMemo(() => {
        return (
            filteredAccounts.length > 0 &&
            filteredAccounts.every((a) => selectedAccounts.includes(a.id))
        );
    }, [filteredAccounts, selectedAccounts]);

    const handleSelectIpo = useCallback((ipo) => {
        setSelectedIpo(ipo);
        setResults([]);
    }, []);

    const closeSearch = useCallback(() => {
        setSearchOpen(false);
        setAccountSearch("");
    }, []);

    const submitApply = useCallback(async () => {
        if (!mountedRef.current || applyingRef.current) return;

        const normalizedKitta = Number(kitta);
        const kittaError = getKittaError(normalizedKitta, minKitta, maxKitta, kittaStep);
        if (kittaError) {
            setKitta(minKitta);
            setKittaInput(String(minKitta));
            toast.error(kittaError);
            return;
        }

        if (!selectedIpo || !selectedAccounts.length) return;

        setConfirmOpen(false);
        setApplying(true);
        applyingRef.current = true;
        setReconnecting(false);
        setCancelling(false);
        setProgressDone(false);
        progressSeqRef.current = 0;

        const seeded = selectedAccounts.map((id) => {
            const account = accounts.find((a) => a.id === id);
            return {
                accountId: id,
                username: account?.username || "",
                fullName: account?.fullName || "",
                status: "PENDING",
                message: "Queued",
            };
        });

        const info = {
            name: selectedIpo.companyName || selectedIpo.scrip,
            kitta: normalizedKitta,
            rate: ratePerKitta,
        };
        setJobInfo(info);
        localStorage.setItem(ACTIVE_APPLY_INFO_KEY, JSON.stringify(info));
        closeSearch();

        // bring progress into view on phones
        if (window.matchMedia("(max-width: 767px)").matches) {
            requestAnimationFrame(() => accountsRef.current?.scrollIntoView({ behavior: "smooth" }));
        }

        setResults(seeded);
        setProgressSummary({
            totalCount: selectedAccounts.length,
            processedCount: 0,
            successCount: 0,
            failedCount: 0,
            cancelledCount: 0,
            pendingCount: selectedAccounts.length,
        });

        try {
            const start = await startApplyJobApi({
                shareId: String(selectedIpo.companyShareId),
                companyName: selectedIpo.companyName || selectedIpo.scrip || "Unknown",
                kitta: normalizedKitta,
                accountIds: selectedAccounts,
            });
            const jobId = start?.data?.jobId;
            if (!jobId) throw new Error("Could not start apply job");
            if (!mountedRef.current) return;

            setActiveJobId(jobId);
            activeJobRef.current = jobId;
            await attachJobStream(jobId, 0, 0);
        } catch (err) {
            if (!mountedRef.current) return;
            toast.error(resolveErrorMessage(err, "Apply failed"));
            // nothing started so return to the form
            setResults([]);
            setProgressDone(false);
            setApplying(false);
            setCancelling(false);
            applyingRef.current = false;
            localStorage.removeItem(ACTIVE_APPLY_JOB_KEY);
            setActiveJobId(null);
            activeJobRef.current = null;
        }
    }, [selectedIpo, selectedAccounts, kitta, accounts, attachJobStream, closeSearch, minKitta, maxKitta, kittaStep, ratePerKitta]);

    const handleApply = useCallback(() => {
        const normalizedKitta = Number(kitta);
        if (!selectedIpo) {
            toast.error("Select an IPO first");
            return;
        }
        if (!selectedAccounts.length) {
            toast.error("Select at least one account");
            return;
        }
        const kittaError = getKittaError(normalizedKitta, minKitta, maxKitta, kittaStep);
        if (kittaError) {
            toast.error(kittaError);
            return;
        }
        if (applyingRef.current) return;
        closeSearch();
        setConfirmOpen(true);
    }, [kitta, selectedIpo, selectedAccounts.length, closeSearch, minKitta, maxKitta, kittaStep]);

    const handleRetryFailed = useCallback(async () => {
        if (!activeJobId || applyingRef.current) return;

        try {
            setApplying(true);
            applyingRef.current = true;
            setReconnecting(false);
            setCancelling(false);
            setProgressDone(false);
            progressSeqRef.current = 0;

            const retry = await retryFailedApplyJobApi(activeJobId);
            const nextJobId = retry?.data?.jobId;
            if (!nextJobId) {
                throw new Error("Could not start retry job");
            }

            setActiveJobId(nextJobId);
            activeJobRef.current = nextJobId;
            await hydrateSnapshot(nextJobId);
            await attachJobStream(nextJobId, progressSeqRef.current, 0);
        } catch (err) {
            toast.error(resolveErrorMessage(err, "Retry failed"));
            setApplying(false);
            setCancelling(false);
            applyingRef.current = false;
            setProgressDone(true);
        }
    }, [activeJobId, attachJobStream, hydrateSnapshot]);

    const handleResumeProgress = useCallback(async () => {
        if (!activeJobId || applyingRef.current) return;
        try {
            setApplying(true);
            applyingRef.current = true;
            setReconnecting(true);
            await hydrateSnapshot(activeJobId);
            await attachJobStream(activeJobId, progressSeqRef.current, 0);
        } catch (err) {
            setReconnecting(false);
            setApplying(false);
            applyingRef.current = false;
            toast.error(resolveErrorMessage(err, "Resume failed"));
        }
    }, [activeJobId, hydrateSnapshot, attachJobStream]);

    const handleCancelRemaining = useCallback(async () => {
        if (!activeJobId || !applyingRef.current || cancelling) return;
        try {
            setCancelling(true);
            await cancelApplyJobApi(activeJobId);
        } catch (err) {
            setCancelling(false);
            toast.error(resolveErrorMessage(err, "Cancel failed"));
        }
    }, [activeJobId, cancelling]);

    const canApply = useMemo(
        () => Boolean(selectedIpo) && selectedAccounts.length > 0 && !applying && (progressDone || !activeJobId),
        [selectedIpo, selectedAccounts.length, applying, progressDone, activeJobId]
    );

    const inJob = applying || results.length > 0;
    let view = confirmOpen ? "confirm" : "choose";
    if (inJob) view = progressDone ? "done" : applying ? "apply" : "lost";

    const countLabel = (n) => `${n} account${n !== 1 ? "s" : ""}`;
    const plural = countLabel(selectedAccounts.length);
    const totalKitta = kitta * selectedAccounts.length;
    const ipoName = selectedIpo?.companyName || selectedIpo?.scrip;

    const { totalCount, processedCount, successCount, failedCount, cancelledCount } = progressSummary;
    const doneText = `${processedCount} of ${totalCount} done`;
    const resultText = [
        `${successCount} successful`,
        `${failedCount} failed`,
        cancelledCount > 0 ? `${cancelledCount} cancelled` : null,
    ].filter(Boolean).join(", ");

    const panelTitle = {
        choose: "Your application",
        confirm: "Review application",
        apply: cancelling ? "Cancelling remaining" : reconnecting ? "Reconnecting" : "Applying",
        lost: "Connection lost",
        done: "Completed",
    }[view];

    // label explains why the button is off
    const applyLabel = () => {
        if (!selectedIpo) return "Choose an IPO";
        if (!selectedAccounts.length) return "Select accounts";
        if (!canApply) return "Application pending";
        return "Review application";
    };

    const renderApplyBtn = (label) => (
        <button type="button" className="ipo-apply-btn" onClick={handleApply} disabled={!canApply}>
            {label}
        </button>
    );

    const finishJob = () => {
        streamAbortRef.current?.abort();
        activeJobRef.current = null;
        localStorage.removeItem(ACTIVE_APPLY_JOB_KEY);
        localStorage.removeItem(ACTIVE_APPLY_INFO_KEY);
        setActiveJobId(null);
        setJobInfo(null);
        setResults([]);
        setProgressDone(false);
        setSelectedAccounts([]);
    };

    const renderActions = () => {
        if (view === "choose") return renderApplyBtn(applyLabel());
        if (view === "confirm") {
            return (
                <div className="ipo-actions">
                    <button type="button" className="ipo-apply-btn" onClick={submitApply} disabled={!canApply}>
                        Apply for {plural}
                    </button>
                    <button type="button" className="ipo-alt-btn" onClick={() => setConfirmOpen(false)}>Back</button>
                </div>
            );
        }
        if (view === "apply") {
            return (
                <div className="ipo-actions">
                    <button type="button" className="ipo-alt-btn danger" onClick={handleCancelRemaining} disabled={cancelling || !activeJobId}>
                        {cancelling ? "Cancelling" : "Cancel remaining"}
                    </button>
                </div>
            );
        }
        if (view === "lost") {
            return (
                <div className="ipo-actions">
                    <button type="button" className="ipo-apply-btn" onClick={handleResumeProgress}>Resume</button>
                </div>
            );
        }
        return (
            <div className="ipo-actions">
                {failedCount > 0 && activeJobId && (
                    <button type="button" className="ipo-apply-btn" onClick={handleRetryFailed}>Retry failed</button>
                )}
                <button type="button" className="ipo-alt-btn" onClick={finishJob}>Done</button>
            </div>
        );
    };

    const renderPanel = () => {
        const shownKitta = inJob ? jobInfo?.kitta : kitta;
        const shownCount = inJob ? totalCount : selectedAccounts.length;
        const shownRate = inJob ? jobInfo?.rate : ratePerKitta;
        return (
            <>
                <h2 className="ipo-section-label">{panelTitle}</h2>
                <div className="ipo-lines">
                    <div className="ipo-line"><span>IPO</span><strong>{(inJob ? jobInfo?.name : ipoName) || (inJob ? "Selected IPO" : "Not chosen")}</strong></div>
                    <div className="ipo-line"><span>Kitta per account</span><strong>{shownKitta ?? "-"}</strong></div>
                    <div className="ipo-line"><span>Accounts</span><strong>{shownCount}</strong></div>
                    {shownRate > 0 && shownKitta > 0 && (
                        <>
                            <div className="ipo-line"><span>Rate per kitta</span><strong>{formatRs(shownRate)}</strong></div>
                            <div className="ipo-line"><span>Amount per account</span><strong>{formatRs(shownKitta * shownRate)}</strong></div>
                        </>
                    )}
                    <div className="ipo-line ipo-total"><span>Total kitta</span><strong>{shownKitta ? shownKitta * shownCount : "-"}</strong></div>
                    {shownRate > 0 && shownKitta > 0 && (
                        <div className="ipo-line"><span>Total amount</span><strong>{formatRs(shownKitta * shownRate * shownCount)}</strong></div>
                    )}
                </div>
                {inJob && <p className="ipo-panel-status">{view === "done" ? resultText : doneText}</p>}
                {renderActions()}
                {(view === "choose" || view === "confirm") && (
                    <span className="ipo-hint ipo-summary-note">
                        {view === "confirm" ? "Check the selected accounts before applying" : ""}
                    </span>
                )}
            </>
        );
    };

    const renderIpoItem = (ipo) => {
        if (!ipo) return null;
        const sel = selectedIpo?.companyShareId === ipo.companyShareId;
        const closeDateBs = closingMap[ipo.companyShareId];
        const countdown = closeDateBs ? getClosingCountdown(closeDateBs) : null;
        return (
            <button
                type="button"
                key={ipo.companyShareId}
                className={`ipo-item${sel ? " selected" : ""}`}
                onClick={() => handleSelectIpo(ipo)}
                aria-pressed={sel}
            >
                <div className="ipo-item-body">
                    <div className="ipo-name-row">
                        <p className="ipo-name">{ipo.companyName}</p>
                        <span className="ipo-lifecycle-badge open">Open</span>
                        {countdown && <span className="ipo-countdown-badge">Closes in {countdown}</span>}
                    </div>
                    <p className="ipo-meta">
                        {ipo.scrip} · ID {ipo.companyShareId}
                    </p>
                </div>
                <div className={`ipo-radio${sel ? " on" : ""}`}>
                    {sel && <span className="ipo-radio-dot" />}
                </div>
            </button>
        );
    };

    const setKittaBoth = (value) => {
        setKitta(value);
        setKittaInput(String(value));
    };

    // snaps typed or stepped values onto the allowed range
    const clampKitta = (value) => {
        let v = Number.isFinite(value) && value > 0 ? Math.floor(value) : minKitta;
        if (maxKitta && v > maxKitta) v = maxKitta;
        if (kittaStep > 1) v = Math.max(minKitta, Math.floor(v / kittaStep) * kittaStep);
        return Math.max(minKitta, v);
    };

    const quickKitta = [1, 2, 5]
        .map((m) => minKitta * m)
        .filter((n) => !maxKitta || n <= maxKitta);

    const renderProgress = () => {
        const rows = progressDone
            ? [...results].sort((a, b) => (b.status === "FAILED") - (a.status === "FAILED"))
            : results;
        const percent = totalCount > 0 ? Math.min(100, (processedCount / totalCount) * 100) : 0;
        return (
            <section className="ipo-section ipo-progress" ref={accountsRef}>
                <div className="ipo-head">
                    <h2 className="ipo-section-label">Accounts</h2>
                    <span className="ipo-hint" aria-live="polite">{progressDone ? resultText : doneText}</span>
                </div>
                <div className="ipo-track"><div style={{ width: `${percent}%` }} /></div>
                <div className="ipo-acc-list">
                    {rows.map((row, index) => {
                        const [label, tone] = ROW_STATUS[row.status] || ROW_STATUS.PENDING;
                        const showMessage = row.message && !["Applying", "Queued"].includes(row.message);
                        return (
                            <div key={`${row.accountId ?? row.username}_${index}`} className="ipo-acc-row">
                                <span className="ipo-acc-info">
                                    <span className="ipo-name">{row.fullName || row.username || "Account"}</span>
                                    <span className="ipo-meta">{row.username}</span>
                                    {showMessage && <span className="ipo-meta">{row.message}</span>}
                                </span>
                                <span className={`ipo-status ${tone}`}>
                                    {row.status === "APPLYING" && <SpinnerIcon />}
                                    {label}
                                </span>
                            </div>
                        );
                    })}
                </div>
            </section>
        );
    };

    const renderAccounts = () => (
        <section className="ipo-section">
            <div className="ipo-head">
                <h2 className="ipo-section-label">Accounts</h2>
                {accounts.length > 0 && <span className="ipo-hint">{selectedAccounts.length} of {accounts.length} selected</span>}
                {view === "choose" && !accountsError && accounts.length > 3 && (
                    <button
                        type="button"
                        className="ipo-icon-btn"
                        aria-label="Search accounts"
                        aria-expanded={searchOpen}
                        onClick={() => (searchOpen ? closeSearch() : setSearchOpen(true))}
                    >
                        <IconSearch size={14} />
                    </button>
                )}
                {view === "choose" && !accountsError && filteredAccounts.length > 0 && (
                    <button type="button" className="ipo-link" onClick={selectAll}>
                        {allVisibleSelected ? "Deselect all" : "Select all"}
                    </button>
                )}
            </div>

            {searchOpen && !accountsError && (
                <div className="ipo-search">
                    <input
                        type="text"
                        autoFocus
                        placeholder="Search accounts"
                        aria-label="Search accounts"
                        value={accountSearch}
                        onChange={(e) => setAccountSearch(e.target.value)}
                        onKeyDown={(e) => { if (e.key === "Escape") closeSearch(); }}
                    />
                    <button type="button" className="ipo-icon-btn" aria-label="Close search" onClick={closeSearch}>
                        <IconClose />
                    </button>
                </div>
            )}

            {accountsError ? (
                <div className="empty-state">
                    <p style={{ color: "var(--danger)" }}>{accountsError}</p>
                    <button
                        type="button"
                        className="btn btn-secondary"
                        disabled={retryingAccounts}
                        onClick={async () => {
                            setRetryingAccounts(true);
                            try { await fetchAccounts(); } finally { setRetryingAccounts(false); }
                        }}
                    >
                        {retryingAccounts ? "Retrying..." : "Retry"}
                    </button>
                </div>
            ) : filteredAccounts.length === 0 ? (
                <div className="empty-state">
                    <p>{accounts.length === 0 ? "No accounts connected." : "No accounts match your search."}</p>
                </div>
            ) : (
                <div className="ipo-acc-list">
                    {filteredAccounts.filter((a) => view === "choose" || selectedAccounts.includes(a.id)).map((acc) => {
                        const on = selectedAccounts.includes(acc.id);
                        return (
                            <button type="button" key={acc.id} className="ipo-acc-row" onClick={() => toggleAccount(acc.id)} disabled={view === "confirm"} aria-pressed={on}>
                                <span className={`ipo-checkbox${on ? " on" : ""}`}>{on && <IconCheckSmall size={10} />}</span>
                                <span className="ipo-acc-info">
                                    <span className="ipo-name">{acc.fullName}</span>
                                    <span className="ipo-meta">{acc.username}{acc.dpCode ? ` · DP ${acc.dpCode}` : ""}</span>
                                </span>
                            </button>
                        );
                    })}
                </div>
            )}
        </section>
    );

    const renderKitta = () => (
        <section className="ipo-section">
            <div className="ipo-head">
                <h2 className="ipo-section-label">Kitta</h2>
                <span className="ipo-hint">
                    Minimum {minKitta}{maxKitta ? `, maximum ${maxKitta}` : ""}{kittaStep > 1 ? `, multiples of ${kittaStep}` : ""}
                </span>
            </div>
            <div className="kitta-row">
                <button type="button" className="kitta-btn" aria-label="Decrease kitta" onClick={() => setKittaBoth(Math.max(minKitta, kitta - kittaStep))}>
                    <MinusIcon />
                </button>
                <input
                    type="text"
                    inputMode="numeric"
                    className="kitta-input"
                    aria-label="Kitta to apply"
                    value={kittaInput}
                    onChange={(e) => {
                        const value = e.target.value;
                        if (!/^\d*$/.test(value)) return;
                        setKittaInput(value);
                        setKitta(Number(value));
                    }}
                    onBlur={() => setKittaBoth(clampKitta(Number(kittaInput)))}
                />
                <button type="button" className="kitta-btn" aria-label="Increase kitta" onClick={() => setKittaBoth(clampKitta(kitta + kittaStep))}>
                    <IconPlus size={15} strokeWidth={2.5} />
                </button>
                <div className="kitta-quick">
                    {quickKitta.map((n) => (
                        <button type="button" key={n} aria-pressed={kitta === n} onClick={() => setKittaBoth(n)}>{n}</button>
                    ))}
                </div>
            </div>
        </section>
    );

    const renderUpcomingCard = () => {
        if (upcomingIpos.length === 0) return null;
        return (
            <div className="ipo-section" style={{ animationDelay: "0.18s" }}>
                <div className="ipo-section-label">Upcoming IPOs</div>
                <div className="ipo-upcoming-list">
                    {upcomingIpos.map((ipo) => {
                        const status = normalizeIpoStatus(ipo.status);
                        const dateText = [
                            ipo.openDate ? `Opens ${formatBsDate(ipo.openDate)}` : null,
                            ipo.closeDate ? `Closes ${formatBsDate(ipo.closeDate)}` : null,
                        ].filter(Boolean);
                        const metaText = [ipo.scrip, ...dateText].filter(Boolean).join(" · ");
                        const countdown = status === "scheduled" && ipo.openDate
                            ? getOpeningCountdown(ipo.openDate)
                            : null;

                        return (
                            <div key={ipo.id || ipo.companyName} className="ipo-upcoming-row">
                                <div className="ipo-upcoming-info">
                                    <div className="ipo-upcoming-name-row">
                                        <p className="ipo-upcoming-name">{ipo.companyName}</p>
                                        <span className={`ipo-lifecycle-badge ${status}`}>
                                            {IPO_STATUS_LABELS[status]}
                                        </span>
                                    </div>
                                    {metaText && <p className="ipo-upcoming-meta">{metaText}</p>}
                                </div>
                                {countdown && (
                                    <span className="ipo-opening-badge">{countdown}</span>
                                )}
                            </div>
                        );
                    })}
                </div>
            </div>
        );
    };

    const renderIpoList = () => {
        if (!ipos || !Array.isArray(ipos) || ipos.length === 0) {
            return (
                <div className="empty-state">
                    <p>No offerings available at the moment.</p>
                </div>
            );
        }

        const primaryCategory = "Ordinary Shares";
        const primaryItems = groupedIpos[primaryCategory] || [];
        const hasPrimary = primaryItems.length > 0;
        let activeCategory = primaryCategory;
        let activeItems = primaryItems;

        if (!hasPrimary) {
            const fallbackEntry = Object.entries(groupedIpos).find(
                ([, items]) => Array.isArray(items) && items.length > 0
            );
            if (fallbackEntry) {
                activeCategory = fallbackEntry[0];
                activeItems = fallbackEntry[1];
            }
        }
        const otherCategories = Object.entries(groupedIpos).filter(
            ([category, items]) => category !== activeCategory && Array.isArray(items) && items.length > 0
        );

        const otherCount = otherCategories.reduce(
            (sum, [_, items]) => sum + items.length,
            0
        );

        return (
            <>
                <div className="ipo-group">
                    <div className="ipo-group-label">
                        {activeCategory} ({activeItems.length})
                    </div>
                    {activeItems.length > 0 ? (
                        activeItems.map(renderIpoItem)
                    ) : (
                        <div className="empty-state">
                            <p>No IPOs currently open.</p>
                        </div>
                    )}
                </div>

                {otherCategories.length > 0 && (
                    <div className="ipo-others-wrap">
                        <button
                            type="button"
                            className="ipo-toggle-others"
                            onClick={() => setShowOthers((prev) => !prev)}
                        >
                            {showOthers
                                ? "Hide Other Categories"
                                : `Other Categories & Reserved Quotas (${otherCount})`}
                            <IconChevronDown size={13} rotated={showOthers} />
                        </button>
                        {showOthers && (
                            <div className="ipo-others-content anim-fade-up">
                                {otherCategories.map(([cat, catIpos]) => (
                                    <div key={cat} className="ipo-group">
                                        <div className="ipo-group-label">
                                            {cat} ({catIpos.length})
                                        </div>
                                        {catIpos.map(renderIpoItem)}
                                    </div>
                                ))}
                            </div>
                        )}
                    </div>
                )}
            </>
        );
    };

    // placeholders match the loaded layout
    const bone = (width, height, extra) => <span className="skeleton" style={{ width, height, ...extra }} />;

    const skelRows = (count) => Array.from({ length: count }, (_, i) => (
        <div key={i} className="ipo-skel-row">
            {bone(18, 18, { flexShrink: 0 })}
            <span className="ipo-skel-lines">{bone("60%", 12)}{bone("38%", 10)}</span>
        </div>
    ));

    const renderSkeleton = () => (
        <div className="ipo-layout" aria-busy="true">
            <span className="sr-only" role="status">Loading</span>
            <div className="ipo-main" aria-hidden="true">
                <section className="ipo-section">
                    {bone(96, 16)}
                    {bone(120, 10)}
                    {skelRows(2)}
                </section>
                <section className="ipo-section">
                    {bone(48, 16)}
                    <div className="kitta-row">{bone(44, 44)}{bone(72, 44)}{bone(44, 44)}<div className="kitta-quick">{bone(148, 44, { width: "100%" })}</div></div>
                </section>
                <section className="ipo-section">
                    {bone(80, 16)}
                    <div className="ipo-acc-list">{skelRows(4)}</div>
                </section>
            </div>
            <aside className="ipo-summary" aria-hidden="true">
                {bone(130, 16)}
                {[1, 2, 3, 4].map((n) => <div key={n} className="ipo-line">{bone(90, 12)}{bone(56, 12)}</div>)}
                {bone("100%", 48)}
                {bone(190, 10, { alignSelf: "center" })}
            </aside>
            <div className="ipo-sticky-bar" aria-hidden="true">
                <span className="ipo-skel-lines">{bone(64, 12)}{bone(110, 10)}</span>
                {bone(120, 48)}
            </div>
        </div>
    );

    const retryIpos = async () => {
        setRetryingIpos(true);
        try { await fetchIpos(); } finally { setRetryingIpos(false); }
    };

    return (
        <>
            <Layout>
                <SEO
                    title="Apply for IPOs"
                    description="Apply for open NEPSE IPOs across all your Meroshare accounts in one click. Select the IPO, pick accounts, and submit in seconds."
                    canonical="/ipo/apply"
                    noindex={true}
                />
                <div className="page ipo-page">
                    <h1 className="page-title">Apply for IPO</h1>

                    {loading ? (
                        renderSkeleton()
                    ) : (
                        <div className="ipo-layout">
                            <div className="ipo-main">
                                {/* locked while reviewing or applying */}
                                <fieldset className="ipo-lock" disabled={view !== "choose"}>
                                    <section className="ipo-section">
                                        <h2 className="ipo-section-label">Choose IPO</h2>
                                        {ipoError ? (
                                            <div className="empty-state">
                                                <p style={{ color: "var(--danger)" }}>{ipoError}</p>
                                                <button type="button" className="btn btn-secondary" disabled={retryingIpos} onClick={retryIpos}>
                                                    {retryingIpos ? "Retrying..." : "Retry"}
                                                </button>
                                            </div>
                                        ) : (
                                            <div className="ipo-list">{renderIpoList()}</div>
                                        )}
                                    </section>
                                    {renderKitta()}
                                </fieldset>
                                {inJob ? renderProgress() : renderAccounts()}
                            </div>

                            <div className="ipo-sidebar">
                                {/* desktop summary */}
                                <aside className="ipo-summary">{renderPanel()}</aside>
                                {renderUpcomingCard()}
                            </div>

                            {/* mobile bar */}
                            <div className={`ipo-sticky-bar view-${view}`}>
                                {view === "choose" ? (
                                    <>
                                        <div className="ipo-sticky-summary">
                                            <strong>{totalKitta} kitta</strong>
                                            <span>{selectedIpo?.scrip ? `${selectedIpo.scrip}, ` : ""}{plural}</span>
                                        </div>
                                        {renderApplyBtn(canApply ? "Review" : applyLabel())}
                                    </>
                                ) : renderPanel()}
                            </div>
                        </div>
                    )}
                </div>
            </Layout>
        </>
    );
};

export default IPOApply;