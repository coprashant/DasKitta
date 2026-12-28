import { toNum } from "./nepseMath";

const DAY = 864e5;
const NEPAL_DATE = new Intl.DateTimeFormat("en-CA", {
    timeZone: "Asia/Kathmandu", year: "numeric", month: "2-digit", day: "2-digit",
});

function dateOnly(value) {
    if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return null;
    const time = Date.parse(value);
    return Number.isFinite(time) && new Date(time).toISOString().slice(0, 10) === value ? value : null;
}

function timestamp(value) {
    if (typeof value !== "string") return null;
    const normalized = value.replace(" ", "T").replace(/(\.\d{3})\d+/, "$1");
    if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?(?:Z|[+-]\d{2}:\d{2})?$/.test(normalized)) return null;
    const time = Date.parse(/[Zz]$|[+-]\d{2}:\d{2}$/.test(normalized) ? normalized : `${normalized}+05:45`);
    return Number.isFinite(time) ? time : null;
}

function firstNumber(values, positive = false) {
    for (const value of values) {
        const n = toNum(value);
        if (n !== null && (!positive || n > 0)) return n;
    }
    return null;
}

function text(value) {
    if (value == null) return null;
    if (typeof value === "string" || typeof value === "number") return String(value);
    return value.description ?? value.name ?? value.code ?? null;
}

function quoteInfo(source) {
    const updatedAt = timestamp(source.lastUpdatedDateTime ?? source.lastUpdatedTime);
    return {
        source,
        price: firstNumber([source.lastTradedPrice, source.closePrice, source.currentValue], true),
        updatedAt,
        asOfDate: dateOnly(source.businessDate) ?? (updatedAt !== null ? NEPAL_DATE.format(updatedAt) : null),
    };
}

export function companySnapshot(details, quote) {
    const raw = details ?? {};
    const security = raw.security ?? raw.company ?? raw;
    const daily = quoteInfo(raw.securityDailyTradeDto ?? {});
    const live = quoteInfo(quote ?? {});
    const liveOlder = live.updatedAt !== null && daily.updatedAt !== null
        ? live.updatedAt < daily.updatedAt
        : live.asOfDate !== null && daily.asOfDate !== null && live.asOfDate < daily.asOfDate;
    const selected = live.price !== null && (daily.price === null || !liveOlder)
        ? live : daily.price !== null ? daily : quoteInfo(security);
    const sameDay = selected.asOfDate !== null && selected.asOfDate === daily.asOfDate;
    const sources = sameDay && selected === live ? [live.source, daily.source] : [selected.source];
    const numbers = (key, positive = false) => firstNumber(sources.map(source => source[key]), positive);
    const price = selected.price;
    const previousClose = firstNumber(sources.flatMap(source => [source.previousClose, source.previousDayClosePrice]), true);
    const change = price !== null && previousClose !== null
        ? price - previousClose : numbers("change") ?? numbers("pointChange");
    const percentageChange = previousClose !== null && change !== null
        ? change / previousClose * 100 : numbers("percentageChange") ?? numbers("perChange");
    const listedShares = firstNumber([raw.stockListedShares, security.listedShares, security.totalListedShares], true);
    const calculatedCap = price !== null && listedShares !== null ? price * listedShares : null;
    const marketCapDerived = calculatedCap !== null && Number.isFinite(calculatedCap);
    const reportedMarketCap = firstNumber([raw.marketCapitalization], true);
    const high52 = firstNumber([numbers("fiftyTwoWeekHigh", true), daily.source.fiftyTwoWeekHigh], true);
    const low52 = firstNumber([numbers("fiftyTwoWeekLow", true), daily.source.fiftyTwoWeekLow], true);

    return {
        name: text(security.securityName ?? security.companyName ?? security.name),
        sector: text(security.sectorName ?? security.sector)
            ?? text(security.companyId?.sectorMaster?.sectorDescription),
        instrument: text(security.instrumentType ?? security.securityType),
        shareGroup: text(security.shareGroupId?.name),
        listedShares,
        faceValue: firstNumber([security.faceValue], true),
        publicShares: firstNumber([raw.publicShares]),
        promoterShares: firstNumber([raw.promoterShares]),
        marketCap: marketCapDerived ? calculatedCap : reportedMarketCap,
        marketCapDerived,
        reportedMarketCap,
        price, previousClose, change, percentageChange,
        updatedAt: selected.updatedAt,
        asOfDate: selected.asOfDate,
        open: numbers("openPrice", true),
        high: numbers("highPrice", true),
        low: numbers("lowPrice", true),
        high52: high52 !== null && low52 !== null && high52 >= low52 ? high52 : null,
        low52: high52 !== null && low52 !== null && high52 >= low52 ? low52 : null,
    };
}

export function companyHistoryRows(raw) {
    const rows = Array.isArray(raw) ? raw : raw?.content ?? raw?.data;
    if (raw?.error === true || !Array.isArray(rows)
        || (raw?.totalPages != null && raw.totalPages > 1)
        || (raw?.totalElements != null && raw.totalElements !== rows.length)) {
        throw new Error("Company history is incomplete or unavailable");
    }
    const dates = new Set();
    for (const row of rows) {
        const date = dateOnly((row?.businessDate ?? row?.date ?? row?.tradeDate)?.slice?.(0, 10));
        if (!date || dates.has(date)) throw new Error("Company history contains invalid or duplicate dates");
        dates.add(date);
    }
    return rows;
}

export function companyMarketStats(points, snapshot, today = NEPAL_DATE.format(new Date())) {
    const completed = points.filter(p => p.d < today && p.c > 0 && Number.isFinite(p.c));
    const last120 = completed.slice(-120);
    const averageVolume = count => {
        const volumes = completed.slice(-count).map(p => p.v);
        return volumes.length === count && volumes.every(v => Number.isFinite(v) && v >= 0)
            ? volumes.reduce((sum, v) => sum + v, 0) / count : null;
    };
    let yearReturn = null;
    let yearReferenceDate = null;
    if (snapshot.price > 0 && dateOnly(snapshot.asOfDate)) {
        const end = new Date(`${snapshot.asOfDate}T00:00:00Z`);
        const target = new Date(Date.UTC(end.getUTCFullYear() - 1, end.getUTCMonth(), 1));
        const lastDay = new Date(Date.UTC(target.getUTCFullYear(), target.getUTCMonth() + 1, 0)).getUTCDate();
        target.setUTCDate(Math.min(end.getUTCDate(), lastDay));
        const cutoff = target.getTime();
        const cutoffDate = target.toISOString().slice(0, 10);
        const reference = completed.findLast(p => p.d <= cutoffDate);
        if (reference && cutoff - Date.parse(reference.d) <= 7 * DAY) {
            yearReturn = (snapshot.price / reference.c - 1) * 100;
            yearReferenceDate = reference.d;
        }
    }
    return {
        averageClose120: last120.length === 120 ? last120.reduce((sum, p) => sum + p.c, 0) / 120 : null,
        averageVolume30: averageVolume(30),
        averageVolume20: averageVolume(20),
        yearReturn, yearReferenceDate,
        completedSessions: completed.length,
        historyThrough: completed.at(-1)?.d ?? null,
    };
}
