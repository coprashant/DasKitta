import { fmt, fmtCompact, fmtSigned, dirClass } from "./nepseUtils";
import { SkeletonRows } from "./nepseShared.jsx";

const QUOTE_TIME = new Intl.DateTimeFormat("en-GB", {
    timeZone: "Asia/Kathmandu", year: "numeric", month: "short", day: "2-digit",
    hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false,
});

function OverviewRow({ label, children, note, tone = "" }) {
    return (
        <div className="company-overview-row">
            <dt>{label}</dt>
            <dd className={tone}>
                {children ?? "--"}
                {note && <span className="company-overview-note">{note}</span>}
            </dd>
        </div>
    );
}

const shares = value => value == null ? "--" : fmt(value, Number.isInteger(value) ? 0 : 2);

export default function CompanyOverview({ snapshot, metrics, stats, shareGroup, loading = false }) {
    if (loading) return <SkeletonRows count={10} columns={2} />;

    const quoteTime = snapshot.updatedAt !== null
        ? QUOTE_TIME.format(snapshot.updatedAt)
        : snapshot.asOfDate ? `${snapshot.asOfDate} (date only)` : null;

    return (
        <section className="company-overview" aria-label="Stock overview">
            <p className="ledger-heading">stock overview</p>
            <dl className="company-overview-list">
                <OverviewRow label="Sector">{snapshot.sector}</OverviewRow>
                <OverviewRow label="Market price (Rs.)">{fmt(snapshot.price)}</OverviewRow>
                <OverviewRow label="Change" tone={dirClass(snapshot.change)}>
                    {snapshot.change !== null ? fmtSigned(snapshot.change) : "--"}
                    {snapshot.percentageChange !== null && ` (${fmtSigned(snapshot.percentageChange)}%)`}
                </OverviewRow>
                <OverviewRow label="Quote as of (NPT)">{quoteTime}</OverviewRow>
                <OverviewRow label="Listed shares">{shares(snapshot.listedShares)}</OverviewRow>
                <OverviewRow
                    label="Market cap (Rs.)"
                >
                    {fmtCompact(snapshot.marketCap)}
                </OverviewRow>
                <OverviewRow label="52-week high / low">
                    {snapshot.high52 !== null ? `${fmt(snapshot.high52)} / ${fmt(snapshot.low52)}` : "--"}
                </OverviewRow>
                <OverviewRow label="120-session avg close (Rs.)">
                    {fmt(metrics.averageClose120)}
                </OverviewRow>
                <OverviewRow label="30-session avg volume" >
                    {fmt(metrics.averageVolume30, 2)}
                </OverviewRow>
                <OverviewRow
                    label="1-year price return"
                    tone={dirClass(metrics.yearReturn)}
                >
                    {metrics.yearReturn !== null ? `${fmtSigned(metrics.yearReturn)}%` : "--"}
                </OverviewRow>
            </dl>
            <details className="company-overview-extra">
                <summary>Additional details</summary>
                <dl className="company-overview-list">
                    <OverviewRow label="Open (Rs.)">{fmt(snapshot.open)}</OverviewRow>
                    <OverviewRow label="Day high / low (Rs.)">
                        {snapshot.high !== null && snapshot.low !== null ? `${fmt(snapshot.high)} / ${fmt(snapshot.low)}` : "--"}
                    </OverviewRow>
                    <OverviewRow label="Instrument">{snapshot.instrument}</OverviewRow>
                    <OverviewRow label="Share group">{snapshot.shareGroup ?? shareGroup}</OverviewRow>
                    <OverviewRow label="Face value (Rs.)">{fmt(snapshot.faceValue)}</OverviewRow>
                    <OverviewRow label="Public shares">{shares(snapshot.publicShares)}</OverviewRow>
                    <OverviewRow label="Promoter shares">{shares(snapshot.promoterShares)}</OverviewRow>
                    <OverviewRow label="Reported market cap (Rs.)" >
                        {fmtCompact(snapshot.reportedMarketCap)}
                    </OverviewRow>
                    <OverviewRow label="RSI 14">{fmt(stats?.rsi, 1)}</OverviewRow>
                    <OverviewRow label="20-session avg volume">{fmtCompact(metrics.averageVolume20)}</OverviewRow>
                    <OverviewRow label="1-month history return">
                        {stats?.returns?.["1M"] != null ? `${fmtSigned(stats.returns["1M"])}%` : "--"}
                    </OverviewRow>
                </dl>
            </details>
        </section>
    );
}
