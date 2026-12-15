# Earnings Tracker — API Contract

> Single source of truth between `backend/` and `frontend/`. Initially copied verbatim from §10 of [PROMPT-backend.md](PROMPT-backend.md). Any API change is made here in the same commit as the code, recorded in the changelog at the bottom, and noted in [PROGRESS-backend.md](PROGRESS-backend.md).

## 10. Shared contract (v1)

Write this section verbatim to **`docs/CONTRACT.md`**. It is the single source of truth for the frontend. If you change the API during implementation, update `docs/CONTRACT.md` in the same commit and note the change in PROGRESS.

### Conventions
- Base path `/api`. JSON uses camelCase. Every endpoint except `GET /api/health` requires `Authorization: Bearer <Firebase ID token>`.
- **`symbol`** is the canonical Yahoo-style ticker, uppercase:
  - US: `AAPL`, `BRK-B`
  - Europe: `SAP.DE`, `ASML.AS`, `MC.PA`, `AZN.L`, `NESN.SW`, `CEZ.PR`
  - URL-encode it in paths.
- **`region`**: `"US" | "EU"`. EU means any supported European exchange, including UK, CH and the Nordics.
- **Dates:** `YYYY-MM-DD` is the trading date in the exchange's local time. **Timestamps:** ISO-8601 UTC.
- **Money:** prices, EPS and revenue are in the stock's `currency` (ISO 4217); LSE pence are normalized to GBP. `marketCapUsd` is converted to USD.
- **Percentages:** `3.25` means +3.25%.
- **`ReportTime`**: `"BMO"` (before open), `"AMC"` (after close), `"DMH"` (during market hours), or `"UNKNOWN"`.
- **`EarningsResult`**: `"BEAT" | "MISS" | "INLINE"`.
- **Nulls:** any field may be `null` when no source has it. The UI renders `—`.
- **`asOf`** is when the data was fetched. **`stale: true`** means the upstream failed and cached data is being served.

### Errors
The HTTP status plus the body `{ "code": string, "message": string }`.

| Status | `code` |
|---|---|
| 400 | `BAD_REQUEST` |
| 401 | `UNAUTHENTICATED` |
| 403 | `NOT_ALLOWED` (email not on the allowlist or not verified) |
| 404 | `SYMBOL_NOT_FOUND` |
| 404 | `NOT_FOUND` (unknown endpoint) |
| 405 | `METHOD_NOT_ALLOWED` |
| 429 | `RATE_LIMITED` |
| 500 | `INTERNAL_ERROR` (unexpected server error) |
| 503 | `UPSTREAM_UNAVAILABLE` (no cached data available) |
| 400 | `T212_INVALID_CREDENTIALS` (Trading 212 rejected the key on save) |
| 400 | `T212_MISSING_PERMISSIONS` (the key lacks a permission the app needs; `message` names it) |
| 409 | `T212_NOT_CONNECTED` (no Trading 212 key saved for the caller) |
| 409 | `T212_GROUP_NOT_EMPTY` (deleting a group that still has trades; take them out first) |
| 429 | `T212_RATE_LIMITED` (Trading 212's per-account limit, and nothing cached to serve) |
| 503 | `T212_NOT_CONFIGURED` (the server has no `T212_ENCRYPTION_KEY`; the rest of the API works) |
| 503 | `T212_UNAVAILABLE` (Trading 212 failed or timed out, and nothing cached to serve) |

### Types
```ts
type Region = "US" | "EU";
type ReportTime = "BMO" | "AMC" | "DMH" | "UNKNOWN";
type EarningsResult = "BEAT" | "MISS" | "INLINE";

type SearchResult = {
  symbol: string; name: string; exchange: string; region: Region;
  currency: string; logoUrl: string | null;
};

type EarningsEvent = {
  symbol: string; name: string; exchange: string; region: Region; logoUrl: string | null;
  date: string; time: ReportTime;
  fiscalQuarter: number | null; fiscalYear: number | null;
  currency: string | null;
  epsEstimate: number | null; epsActual: number | null;
  revenueEstimate: number | null; revenueActual: number | null;
  marketCapUsd: number | null;
};

type EarningsStats = {
  quartersAnalyzed: number;
  beatRate: number | null;                       // percent
  streak: { result: "BEAT" | "MISS"; count: number } | null;
  avgAbsReactionPercent: number | null;
};

type StockOverview = {
  symbol: string; name: string; exchange: string; region: Region; currency: string;
  logoUrl: string | null; sector: string | null; industry: string | null; website: string | null;
  quote: { price: number; change: number; changePercent: number; previousClose: number; asOf: string };
  keyStats: {
    marketCap: number | null; marketCapUsd: number | null;
    week52High: number | null; week52Low: number | null;
    peRatio: number | null; epsTtm: number | null; avgVolume: number | null;
  };
  performance: { w1: number | null; m1: number | null; ytd: number | null; y1: number | null };
  nextEarnings: EarningsEvent | null;
  earningsStats: EarningsStats;
  asOf: string; stale: boolean;
};

type PriceBar = { date: string; time: string | null /* 1D only: bar start (ISO) */; open: number; high: number; low: number; close: number; volume: number };
type EarningsMarker = {
  date: string;                // reaction day (the bar where the move shows)
  reportDate: string; time: ReportTime;
  result: EarningsResult | "UPCOMING" | null;
  epsSurprisePercent: number | null;
};

type HistoryRow = {
  periodStart: string; periodEnd: string;
  close: number; changePercent: number | null; volume: number;
  hasEarnings: boolean; partial: boolean;
};

type EarningsReaction = {
  preRunUpPercent: number | null; gapPercent: number | null;
  reactionDayPercent: number | null; driftPercent: number | null;
};

type EarningsQuarter = {
  date: string; time: ReportTime; timeAssumed: boolean;
  fiscalQuarter: number | null; fiscalYear: number | null; currency: string | null;
  eps: { estimate: number | null; actual: number | null; surprisePercent: number | null };
  revenue: { estimate: number | null; actual: number | null; surprisePercent: number | null };
  result: EarningsResult | null;
  reaction: EarningsReaction | null;
};

type EventCategory = "CENTRAL_BANK" | "INFLATION" | "JOBS" | "GROWTH" | "TREASURY" | "MARKET_STRUCTURE" | "EARNINGS" | "POLITICS";
type Importance = "LOW" | "MEDIUM" | "HIGH";

type MarketEvent = {
  id: string; date: string /* publisher's local day */;
  startsAt: string | null /* UTC; null when allDay */; allDay: boolean;
  title: string; label: string /* short, for tiles: "CPI", "FOMC" */;
  category: EventCategory; country: "US" | "EU" | "GB" | "JP";
  importance: Importance; note: string | null;
  moveRatio: number | null /* S&P 500 median move on such days ÷ an ordinary day */;
  sourceUrl: string | null;
  symbol: string | null; logoUrl: string | null; reportTime: ReportTime | null; // EARNINGS events only
};

type RecommendationPeriod = { period: string /* YYYY-MM */; strongBuy: number; buy: number; hold: number; sell: number; strongSell: number };
type NewsItem = { headline: string; source: string; url: string; publishedAt: string; imageUrl: string | null; summary: string | null };

// ---- Trading 212 (per user). Money is in the account currency unless a field says otherwise. ----
type T212Environment = "LIVE" | "DEMO";
type T212SyncState = "IDLE" | "RUNNING" | "FAILED";
type T212Side = "BUY" | "SELL";
type T212PositionStatus = "OPEN" | "CLOSED";
type T212TradeKind = "TRADE" | "STOCK_SPLIT" | "CORPORATE_ACTION";  // CORPORATE_ACTION: any other non-trade fill type
type T212TransactionType = "DEPOSIT" | "WITHDRAW" | "FEE" | "TRANSFER" | "INTEREST_ON_FREE_CASH" | "LENDING_INTEREST";

type T212Status = {
  connected: boolean;
  environment: T212Environment | null;
  keyHint: string | null;              // last 4 characters of the API key; never the key or secret
  accountCurrency: string | null;
  credentialsValid: boolean | null;    // false once Trading 212 rejects the stored key; null when not connected
  connectedAt: string | null;
  syncState: T212SyncState;            // IDLE when not connected
  syncStartedAt: string | null;        // the running or the last sync
  lastSyncAt: string | null;           // last successful sync
  lastError: { code: string; message: string } | null;  // of the last failed sync
  serverIpHint: string | null;         // the server's IP, to restrict the key to; from config
};

type T212InstrumentRef = { t212Ticker: string; symbol: string | null; name: string; logoUrl: string | null; totalPnl: number };

type T212Summary = {
  from: string | null; to: string | null; tz: string;   // the period asked for; both null = all time
  accountCurrency: string;
  // As of now (live, cached ~10 s); null when Trading 212 is unavailable and nothing is cached
  totalValue: number | null; cash: number | null; invested: number | null /* cost basis of holdings */;
  currentValue: number | null /* of holdings */; unrealizedPnl: number | null;
  // In the period
  realizedPnl: number; dividends: number; fees: number /* trade fees + taxes + FEE transactions */;
  interest: number; deposits: number; withdrawals: number; netDeposits: number;
  tradeCount: number;
  totalPnl: number;                    // realized + dividends − fees, plus unrealizedPnl only when includesUnrealized
  includesUnrealized: boolean;         // true only for all time
  totalPnlPct: number | null;          // all time only: totalPnl ÷ total bought value
  rateOfReturnPct: number | null;      // all time only: money-weighted rate of return (see the P/L definitions)
  todayPnl: number | null;             // any period: change since the previous US close, deposits excluded
  todayPnlPct: number | null;          // todayPnl ÷ the account value at that close
  best: T212InstrumentRef | null; worst: T212InstrumentRef | null;   // by totalPnl in the period
  syncState: T212SyncState; lastSyncAt: string | null;
  asOf: string; stale: boolean;
};

type T212Instrument = {
  t212Ticker: string;                  // "AAPL_US_EQ"
  symbol: string | null;               // app symbol; null when unmapped (no stock-detail link)
  name: string; isin: string | null; logoUrl: string | null;
  instrumentCurrency: string | null;   // prices below are in this currency (LSE pence normalized to GBP)
  status: T212PositionStatus;
  quantity: number;                    // held now; 0 when CLOSED
  averageCost: number | null;          // instrument currency, OPEN only
  currentPrice: number | null;         // instrument currency, OPEN only
  value: number | null; costBasis: number | null;   // account currency, OPEN only, as of now
  // In the period
  bought: { quantity: number; value: number }; sold: { quantity: number; value: number };
  realizedPnl: number; dividends: number; fees: number;
  unrealizedPnl: number | null;        // OPEN only, as of now
  totalPnl: number;                    // realized + dividends − fees (+ unrealized for all time)
  totalPnlPct: number | null;          // all time only: totalPnl ÷ total bought value
  tradeCount: number;
  // All time
  firstTradeAt: string | null; lastTradeAt: string | null;
};

type T212Trade = {
  id: string; executedAt: string;
  t212Ticker: string; symbol: string | null; name: string;
  side: T212Side; kind: T212TradeKind;
  quantity: number;                    // always positive
  price: number | null; priceCurrency: string | null;   // instrument currency (pence normalized)
  value: number;                       // account currency, always positive
  fees: number; taxes: number;         // account currency
  fxRate: number | null;
  realizedPnl: number | null;          // SELL only, before fees and taxes
  orderType: "MARKET" | "LIMIT" | "STOP" | "STOP_LIMIT" | null;
  original: T212Original | null;       // set when the trade settled in another currency than the account's
  groupId: string | null;              // the T212Group it is in; null when in none (always null for non-TRADE fills)
};

// Multi-currency accounts settle some trades and dividends in another wallet (e.g. USD in a CZK account). The
// main amounts are then converted to the account currency at the close of that day, so every sum stays in one
// currency; this keeps the amounts as they settled.
type T212Original = {
  currency: string;                    // the currency it settled in
  value: number;                       // trade value, or the net dividend amount
  fees: number | null; taxes: number | null; realizedPnl: number | null;   // trades only
  rate: number | null;                 // account currency per unit used for the conversion; null if none was found
};

type T212Dividend = {
  id: string; paidAt: string;
  t212Ticker: string; symbol: string | null; name: string;
  quantity: number;                    // shares the dividend was paid on
  amount: number;                      // net, account currency
  grossPerShare: number | null; grossPerShareCurrency: string | null;
  type: string;                        // Trading 212's dividend type, e.g. "ORDINARY"
  original: T212Original | null;       // set when paid in another currency than the account's
};

type T212HoldingPosition = {         // money as of now
  t212Ticker: string; symbol: string | null; name: string; logoUrl: string | null;
  quantity: number; value: number | null; pnl: number | null /* unrealized */; pnlPct: number | null;
};
type T212Pie = {
  id: number | null; name: string | null;   // both null when the pies could not be read (grouped fallback)
  value: number | null;                     // investments + the pie's uninvested cash, as Trading 212 shows it
  pnl: number | null; pnlPct: number | null;
  positions: T212HoldingPosition[];         // largest value first
};
type T212AllocationItem = {           // one instrument held now, inside and outside pies together
  t212Ticker: string; symbol: string | null; name: string; logoUrl: string | null;
  value: number; weightPct: number /* of total */; pnlPct: number | null /* unrealized profit/loss, % of cost */;
};
type T212HoldingEarnings = {          // a stock held now with its next earnings report
  t212Ticker: string; symbol: string /* always mapped */; name: string; logoUrl: string | null;
  value: number /* account currency */; next: EarningsEvent | null /* null = no upcoming date known */;
};
type T212Holding = { kind: "PIE"; pie: T212Pie; position: null } | { kind: "POSITION"; pie: null; position: T212HoldingPosition };
type T212HistoryRange = "1D" | "1W" | "1M" | "3M" | "1Y" | "ALL";
type T212HistoryPoint = { at: string; value: number; netDeposits: number | null /* deposits − withdrawals up to at */; profit: number | null /* value − netDeposits */ };

type T212Transaction = { id: string; at: string; type: T212TransactionType; amount: number /* signed: − = money out */; currency: string };

// A group: the user's own "pie", built from the buys and sells they assign to it, with its own average price.
type T212GroupHolding = {
  t212Ticker: string; symbol: string | null; name: string; logoUrl: string | null;
  quantity: number;                    // shares held in the group now
  invested: number;                    // their cost at the group's average price, before fees
  value: number | null;                // live: quantity × the position's value per share; null when not known
  unrealizedPnl: number | null;        // value − invested
  unrealizedPnlPct: number | null;     // unrealizedPnl ÷ invested × 100
};
type T212Group = {
  id: string; name: string; createdAt: string;
  tradeCount: number;
  bought: number; sold: number;        // value of the group's buys and sells, as T212Trade.value
  invested: number;                    // sum of the holdings' invested
  value: number | null;                // sum of the holdings' known values; null when live values are unavailable
  realizedPnl: number;                 // the group's sells at the group's average price, before fees and taxes
  fees: number;                        // fees and taxes of the group's trades
  unrealizedPnl: number | null;        // sum over the holdings with a known value; null when value is null
  totalPnl: number;                    // realizedPnl − fees + unrealizedPnl (when known)
  totalPnlPct: number | null;          // totalPnl ÷ bought × 100; null without buys
  holdings: T212GroupHolding[];        // largest value first
  oversold: T212OversoldStock[];       // stocks the group sells more of than it holds (buys not assigned yet)
};
type T212OversoldStock = { t212Ticker: string; symbol: string | null; name: string; missing: number /* shares sold without a buy in the group */; missingValue: number /* their part of the sells' value (as T212Trade.value), account currency */ };
type T212GroupTrade = T212Trade & {
  groupRealizedPnl: number | null;     // SELL only, at the group's average price, before fees (shares sold without a cost in the group: Trading 212's realizedPnl)
  oversold: boolean;                   // a sell of more shares than the group held at that moment
};
```

### Endpoints
| Method & path | Response | Notes |
|---|---|---|
| `GET /api/health` | `{ status: "UP" }` | Public |
| `GET /api/me` | `{ uid, email, allowed: true }` | 403 if not allowed |
| `GET /api/search?q=&limit=10` | `SearchResult[]` | `q` must be ≥1 char; max 20 results; US + EU equities only |
| `GET /api/stocks/{symbol}` | `StockOverview` | Used above the fold |
| `GET /api/stocks/{symbol}/prices?range=1D\|1W\|1M\|2M\|3M\|6M\|1Y\|3Y\|5Y&interval=1m\|5m\|15m\|30m\|1h\|1d\|1wk` | `{ symbol, currency, range, interval, bars: PriceBar[] /* oldest first */, baseClose: number \| null /* last close before the range */, earningsMarkers: EarningsMarker[], asOf, stale }` | Daily bars (1D: 5-minute bars of the latest session); markers include upcoming events within the range |
| `GET /api/stocks/{symbol}/history?period=DAILY\|WEEKLY\|MONTHLY&before=YYYY-MM-DD&limit=30` | `{ period, rows: HistoryRow[] /* newest first */, nextBefore: string \| null }` | `limit` max 100 |
| `GET /api/stocks/{symbol}/earnings` | `{ upcoming: EarningsEvent \| null, quarters: EarningsQuarter[] /* newest first, max 12 */, stats: EarningsStats, asOf, stale }` | |
| `GET /api/stocks/{symbol}/recommendations` | `RecommendationPeriod[]` | Newest first, max 6; may be empty |
| `GET /api/stocks/{symbol}/news?limit=10` | `NewsItem[]` | May be empty |
| `GET /api/stocks/{symbol}/peers` | `SearchResult[]` | Max 8; may be empty |
| `GET /api/calendar?from=&to=&minMarketCapUsd=0&region=ALL\|US\|EU&followedOnly=false` | `{ from, to, days: { date: string, events: EarningsEvent[] }[] }` | Every date in the range is present (possibly empty). Events are sorted by `marketCapUsd` desc, nulls last. `minMarketCapUsd > 0` excludes unknown caps. Max span 42 days. |
| `GET /api/market-events?from=&to=&minImportance=LOW\|MEDIUM\|HIGH&region=ALL\|US\|EU\|OTHER&includeEarnings=true` | `{ from, to, days: { date: string, events: MarketEvent[] }[] }` | Every date in the range is present (possibly empty). Events with at least `minImportance` (default `LOW`), most important first, then all-day events, then by time. `region` filters by `country` (`OTHER` = not US or EU). `includeEarnings=false` leaves out the mega-cap reports. Max span 42 days. |
| `GET /api/followed/earnings` | `{ upcoming: EarningsEvent[] /* date ≥ today, asc */, noUpcomingDate: SearchResult[] }` | Based on the caller's `users/{uid}/follows` |
| `GET /api/fx/latest` | `{ base: "USD", usdPerUnit: Record<string /* ISO currency */, number> }` | Today's rates (daily) of USD, EUR, GBP, CHF, SEK, NOK, DKK, PLN, CZK, only for the approximate display currency. A currency without a rate is missing |
| `POST /api/notifications/test` | `202 { sentTo: string }` | |
| `POST /api/admin/jobs/{jobName}/run` | `202 { jobName, startedAt }` | `calendar-refresh`, `market-events-refresh`, `eu-universe-refresh`, `prices-refresh`, `earnings-digest`, `t212-sync`, `t212-snapshot` |
| `GET /api/t212/status` | `T212Status` | Works when not connected (`connected: false`) |
| `PUT /api/t212/credentials` | `T212Status` | Body `{ apiKey: string, apiSecret: string \| null, environment: T212Environment }`. Validates with Trading 212, encrypts, stores, starts the first sync (`syncState: "RUNNING"`) |
| `DELETE /api/t212/credentials` | `204` | Deletes the key **and** all synced data. Idempotent |
| `POST /api/t212/sync` | `202 T212Status` | Incremental sync; if one is running, returns its status and starts nothing |
| `GET /api/t212/summary?from=&to=&tz=` | `T212Summary` | |
| `GET /api/t212/holdings` | `{ accountCurrency, items: T212Holding[] /* largest value first */, piesAvailable: boolean, asOf, stale }` | Open positions as Trading 212 lists them: each pie is one item |
| `GET /api/t212/allocation` | `{ accountCurrency, total: number, items: T212AllocationItem[] /* largest value first */, asOf, stale }` | Open positions as shares of their value |
| `GET /api/t212/holdings/earnings` | `{ accountCurrency, items: T212HoldingEarnings[], asOf, stale }` | Every open position mapped to a stock and worth more than 1,000 CZK (converted from the account currency at today's rate; kept when no rate is available), with its next earnings report: those with a date first (soonest first), then those without; each by value, largest first. Stored earnings only: a stock never loaded, or without a date and last loaded over a day ago, is loaded in the background (one at a time) and shows on a later request |
| `GET /api/t212/allocation/day-changes?minValue=` | `{ changes: Record<string /* t212Ticker */, number /* percent */>, asOf, stale }` | Today's price change of the largest open positions; with `minValue`, of every position worth at least that many US dollars |
| `GET /api/t212/history?range=1D\|1W\|1M\|3M\|1Y\|ALL&interval=5m\|15m\|30m\|1h\|4h\|1d\|close\|1w\|1mo\|6mo\|1y` | `{ range, interval, accountCurrency, points: T212HistoryPoint[] /* oldest first, last of each interval */, asOf, stale }` | Account value history; default `range=1M`. Each range offers every interval shorter than itself (ALL offers all); defaults: 1D `5m`, 1W and 1M `1h`, 3M `4h`, 1Y and ALL `1d`. `close` keeps one point per US session (offered like `1d`): its last at or before 16:00 New York, a moment after it (or on a weekend) counting toward the next weekday, so each point is the value at that close and the newest is the session in progress. `1w` starts on Monday; `1mo`, `6mo` and `1y` on the calendar month, half-year and year (Europe/Prague). Missing `interval` = the default; unknown range or an interval not offered → 400. Stored data only |
| `GET /api/t212/instruments?from=&to=&tz=&status=OPEN\|CLOSED\|ALL` | `{ from, to, tz, accountCurrency, items: T212Instrument[], asOf, stale }` | Sorted by `totalPnl` desc |
| `GET /api/t212/instruments/{t212Ticker}` | `{ accountCurrency, instrument: T212Instrument /* all time */, trades: (T212Trade & { positionAfter: number })[], dividends: T212Dividend[], asOf, stale }` | Both lists newest first. 404 `NOT_FOUND` if the caller never held it |
| `GET /api/t212/trades?from=&to=&tz=&side=BUY\|SELL&ticker=&cursor=&limit=50` | `{ items: T212Trade[] /* newest first */, nextCursor: string \| null, accountCurrency, asOf, stale }` | `limit` 1–100; `ticker` is a `t212Ticker`, or several comma-separated (max 50) |
| `GET /api/t212/dividends?from=&to=&tz=&ticker=` | `{ from, to, tz, accountCurrency, total: number, items: T212Dividend[] /* newest first */, asOf, stale }` | |
| `GET /api/t212/transactions?from=&to=&tz=&type=` | `{ from, to, tz, accountCurrency, totals: { deposits, withdrawals, fees, interest }, items: T212Transaction[] /* newest first */, asOf, stale }` | `type` is one `T212TransactionType`; totals ignore it |
| `GET /api/t212/groups` | `{ accountCurrency, items: T212Group[] /* largest value first */, ungrouped: { value: number \| null, holdings: T212GroupHolding[] }, asOf, stale }` | All time. `ungrouped` = the shares held in no group |
| `POST /api/t212/groups` | `201 T212Group` | Body `{ name: string }` |
| `GET /api/t212/groups/{id}` | `{ accountCurrency, group: T212Group, trades: T212GroupTrade[] /* newest first */, asOf, stale }` | 404 `NOT_FOUND` for an unknown id |
| `PATCH /api/t212/groups/{id}` | `T212Group` | Body `{ name: string }` (rename) |
| `DELETE /api/t212/groups/{id}` | `204` | Only an empty group: one with trades → 409 `T212_GROUP_NOT_EMPTY`. 404 for an unknown id |
| `PUT /api/t212/trades/group` | `204` | Body `{ tradeIds: string[], groupId: string \| null }`: moves the trades into that group, or out of any group with `null` |

### Firestore — user-owned documents (written by the frontend)
```
users/{uid}
  email: string, displayName: string | null, createdAt: timestamp,
  settings: {
    theme: "light" | "dark" | "system",          // default "system"
    notificationsEnabled: boolean,                // default true
    notifyDaysBefore: number,                     // 1–7, default 1
    notificationEmail: string | null,             // null = use auth email
    language?: "en" | "cs" | null,                // optional; null/missing = not chosen (device language)
    termHints?: boolean,                          // optional; show the ⓘ term explanations, default true
    roundNumbers?: boolean,                       // optional; display amounts without decimals, default false
    allocationMode?: "today" | "total",           // optional; asset allocation treemap view, default "today"
    allocationUnit?: "pct" | "amount"             // optional; its change in percent or money, default "pct"
  }
users/{uid}/follows/{symbol}   { symbol, name, exchange, region, logoUrl, followedAt: timestamp }
users/{uid}/notes/{symbol}     { symbol, text, updatedAt: timestamp }
```
Backend-only collections (all client access is denied by the rules): `symbols`, `prices`, `earnings`, `earningsCalendar`, `fx`, `jobRuns`, `notificationLog`, `viewed`, `t212Credentials`, `t212` (with its subcollections).

---

## Implementation notes

Behaviour the tables above leave open, as the backend implements it. No field names or types differ from v1.

- **Symbols in paths** are case-insensitive (`sap.de` → `SAP.DE`). An unsupported format or exchange suffix returns 400.
- **`GET /api/search`**: `q` is 1–64 characters after trimming. US and EU results are interleaved, with exact symbol matches first (`sap` → `SAP.DE`, `SAP`, …). `logoUrl` is filled only for stocks whose profile is already cached.
- **`GET /api/stocks/{symbol}/prices`**:
  - `range` defaults to `1Y`, counted back from the latest bar. Only completed sessions are returned.
  - `1D` is the latest session (the running one while the exchange is open) in 5-minute bars with `time` set; `date` is the session day in the exchange's zone, `baseClose` the previous session's close, `earningsMarkers` empty. Not stored; reused for 2 minutes.
  - `interval` is optional. Each range allows only some (the first is the default; any other value is 400): `1D`: 5m, 1m, 15m, 30m, 1h · `1W`: 1d, 1m, 5m, 15m, 30m, 1h · `1M`: 1d, 15m, 30m, 1h · `2M` to `1Y`: 1d, 1h, 1wk · `3Y`, `5Y`: 1d, 1wk. Intraday intervals over a longer range work like `1D` (`time` set, `earningsMarkers` empty, `baseClose` the last daily close before the range). A `1wk` bar covers a calendar week and is dated by its last session; markers keep their reaction day.
  - `earningsMarkers` holds the reported quarters whose reaction day falls within the range, plus the next upcoming report. That marker has `result: "UPCOMING"` and a `date` equal to its expected reaction day under the timing rule, with weekends skipped.
- **`GET /api/stocks/{symbol}/history`**:
  - `period` defaults to `DAILY` and `limit` to 30 (1–100).
  - `before` is exclusive: only rows whose `periodStart` is earlier. `nextBefore` is the last row's `periodStart` when more rows exist.
  - `periodStart` and `periodEnd` are the first and last trading days of the period.
  - Weekly and monthly `volume` is the sum of daily volumes. A partial day uses the live quote's volume when the source has one, otherwise 0.
- **`GET /api/stocks/{symbol}/earnings`**:
  - `quarters` holds reported quarters only. A report counts as reported after its date, or on its date once the actual is known.
  - `upcoming` is the next unreported report.
  - `time` is what the source reported (`UNKNOWN` when not known). `timeAssumed: true` means the reaction was computed with the UNKNOWN rule.
- **`GET /api/stocks/{symbol}/news`**: `limit` is 1–50, default 10.
- **`GET /api/calendar`**: `from` and `to` are required and inclusive, at most 42 days (`to − from + 1 ≤ 42`). Events come from the daily calendar job, so a date it has not covered yet is empty.
- **`GET /api/market-events`**: `from` and `to` are required and inclusive, at most 42 days. Same range rules as `/api/calendar`.
  - Macro, central-bank and market-structure events come from the daily `market-events-refresh` job (US: the Compass Economic Calendar; ECB, Bank of England, Bank of Japan and US elections: a curated list in the backend). US macro dates reach about 13 months ahead, but the feed confirms release dates only a few months out, so far-future months show mostly FOMC, ECB, BoE, BoJ and market holidays.
  - Reports of companies with a market cap of at least $200B are included from the earnings calendar (`category: "EARNINGS"`, `allDay: true`, `symbol`, `logoUrl`, `reportTime`; `importance` is `HIGH` from $500B, else `MEDIUM`).
  - `date` is the day in the publisher's own time zone (US events: New York); `startsAt` is the exact instant, to be shown in the viewer's time zone. `title`, `label` and `note` are in English.
  - There are no forecast or actual values. `moveRatio` is present for some US events only.
- **`GET /api/followed/earnings`** uses stored data only. A followed stock whose earnings have never been loaded is listed in `noUpcomingDate` and loaded in the background, so it normally appears on the next request.
- **`asOf` / `stale` on combined responses** (overview, prices, earnings): `asOf` is the oldest fetch time among the data used. `stale` is true if any of it was served from cache after a provider failure.
- **`POST /api/notifications/test`** (no request body) sends the email before answering:
  - It goes to `settings.notificationEmail` if set, otherwise the account email. `sentTo` is that address.
  - It lists the caller's followed stocks with an earnings date in the next 7 days, or sample data (marked as such) if there are none. The subject starts with `[Test]`.
  - One per minute per user; a second call within the minute returns 429 `RATE_LIMITED`.
  - 503 `UPSTREAM_UNAVAILABLE` when the server has no mail settings or the mail server refuses the message.
- **`POST /api/admin/jobs/{jobName}/run`** (no request body) is open to every allowed user:
  - It starts the job in the background and answers at once. `startedAt` is an ISO-8601 UTC timestamp.
  - If that job is already running, the response carries the running job's `startedAt` and no second run starts.
  - An unknown `jobName` returns 400. The outcome is recorded in the backend-only `jobRuns/{jobName}` document (Firebase console).

### Trading 212 (`/api/t212/**`)

Every endpoint acts on the caller's own account only; there is no way to address another user. The browser never talks to Trading 212. Field-level sources are in [DATA-SOURCES.md](DATA-SOURCES.md#trading-212-public-api-per-user-brokerage-data).

- **Not configured:** without `T212_ENCRYPTION_KEY` on the server, every `/api/t212/**` endpoint (including `status`) returns 503 `T212_NOT_CONFIGURED`. The frontend hides the feature's controls and explains why.
- **Not connected:** `GET /status` answers `connected: false`; every read endpoint and `POST /sync` return 409 `T212_NOT_CONNECTED`.
- **`PUT /credentials`:**
  - `apiKey` is required (1–200 characters after trimming). `apiSecret` is required for current keys; `null` or `""` sends the key alone as the `Authorization` header (Trading 212's legacy keys).
  - The backend checks the key with Trading 212 (account summary, positions, one page each of order, dividend and transaction history). 401 → 400 `T212_INVALID_CREDENTIALS` (nothing stored). 403 on any of them → 400 `T212_MISSING_PERMISSIONS`, `message` lists the missing permissions. Trading 212 down → 503 `T212_UNAVAILABLE`.
  - Replacing a key for the **same** Trading 212 account keeps the synced data; a key for a **different** account (or environment) deletes it and syncs from scratch.
  - Neither the key nor the secret is ever returned or logged; `keyHint` is the last 4 characters of the key.
- **`DELETE /credentials`** stops a running sync, then deletes the stored key and every synced document. 204 even when nothing was stored.
- **Sync:** history (orders, dividends, transactions) is copied from Trading 212 into backend-only storage. The first sync reads everything; later ones stop at the first item already stored. It starts after `PUT /credentials`, on `POST /sync`, and every 6 hours (`t212-sync` job, all connected users). One sync per user at a time. A first sync of a long history can take minutes (Trading 212 allows 20 history pages of 50 per minute); until it finishes, read endpoints answer with what is stored so far and `syncState: "RUNNING"`.
- **Rejected key later:** when Trading 212 answers 401/403 during a sync or a live call, status shows `credentialsValid: false`, `syncState: "FAILED"`, `lastError.code: "T212_INVALID_CREDENTIALS"`; read endpoints keep serving stored history with `stale: true` until the user replaces the key or disconnects.
- **Live values** (summary totals, open positions: quantity, average cost, current price, value, unrealized P/L) are fetched from Trading 212 and cached per user for about 10 s. If that fails, the last good values are served with `stale: true`; with none, the live fields are `null`, `stale` is `true`, and `status` (OPEN/CLOSED) follows the synced history. Read endpoints never fail because Trading 212 is down. `/trades`, `/dividends` and `/transactions` use stored data only.
- **`asOf`** is the oldest of the last successful sync and the live fetch used (now, before the first sync finishes). **`stale`** is also `true` when the last sync failed or the stored key no longer works.
- **Balance history:** Trading 212 has no balance history, so the `t212-snapshot` job stores each connected user's account value every minute, on the minute (Europe/Prague), skipping a value equal to the last stored one (points before 2026-10-09 are 5 minutes apart, before that 15) from the cached live values; history starts when the job first ran. A stale or failed value is skipped, never filled in. `/history` returns the last point of each interval; intervals start on Europe/Prague clock boundaries (weeks on Monday). `netDeposits` is computed when read from the synced transactions (other currencies at today's rate), so a deposit shows up once synced and never counts as profit. Trading 212 dates a `WITHDRAW` when it is processed, but the money leaves the account when it is requested, up to days earlier; the snapshots therefore also store the cash (`availableToTrade + inPies + reservedForOrders`, since 2026-11-03), and a withdrawal in the account currency counts from the latest cash step of exactly its amount (or of the sum of withdrawals processed within 10 minutes) in the 14 days before, skipping steps with a fill or another transaction inside. Without such a step it counts from its own time. This applies to `netDeposits`, `profit` and `todayPnl`.
- **`best` / `worst`** are the instruments of the period with the highest and lowest `totalPnl`; `worst` is `null` with fewer than two.
- **`/transactions?type=`** is case-insensitive; `totals` always cover every type of the period. `interest` is `INTEREST_ON_FREE_CASH` + `LENDING_INTEREST`. Amounts in another currency than the account's (e.g. a USD deposit into a CZK account) are converted at today's rate for the totals, so those totals are approximate; the items keep their own currency.
- **Periods:** `from` and `to` are optional `YYYY-MM-DD` days, both inclusive, read in the IANA time zone `tz` (default `UTC`; the frontend sends the device's zone). Missing `from` = since the first item; missing `to` = today. Both missing = all time. `from > to` or an unknown `tz` → 400.
- **P/L definitions** (average-cost method, as Trading 212 shows it):
  - `realizedPnl` = Trading 212's realized result of each sell in the period, **before** fees and taxes; the cost basis comes from all earlier buys, including those before `from`.
  - `fees` = fees and taxes of every trade in the period (buys and sells) plus `FEE` transactions. `dividends` = net dividends paid in the period.
  - `unrealizedPnl` is always **as of now** and only counted in `totalPnl` for all time (`includesUnrealized: true`). There is no historical portfolio value.
  - `totalPnl` = `realizedPnl` + `dividends` − `fees` (+ `unrealizedPnl` for all time). `interest`, deposits and withdrawals are not part of it.
  - `totalPnlPct` (all time only) = `totalPnl` ÷ the total value of all buys × 100.
  - `rateOfReturnPct` (all time only) = Trading 212's "Rate of return": the money-weighted rate of return (internal rate of return) of every `DEPOSIT` and `WITHDRAW` against `totalValue` now, as one rate over the time since the first deposit (not annualized). Trading 212 does not publish its exact formula, so it can differ from the app by about a percentage point. `null` without deposits or without a live `totalValue`.
  - `todayPnl` (any period, as of now) = live `totalValue` − the last stored account value (`t212/{uid}/snapshots`) at the previous US close − the `DEPOSIT`s and `WITHDRAW`s after that value. The previous close is 16:00 America/New_York on the weekday before the current one (today in Europe/Prague, Friday on a weekend; holidays are not skipped; so after Prague midnight today runs from that evening's close), because Trading 212 measures a day's change from the previous close and the value keeps moving after it (extended hours, FX). `todayPnlPct` = `todayPnl` ÷ that value × 100, so it covers the whole account, cash and FX moves included. Both `null` without a stored value from before today (e.g. the first day after connecting), without a live `totalValue`, or when a deposit since then could not be converted.
- **`GET /allocation`:** `total` is the sum of the open positions' live values (cash excluded). Live positions only, no quotes, so it answers as fast as `/holdings`.
- **`GET /allocation/day-changes`:** today's price change of the 24 largest positions (the mapped symbol's quote, in percent, cached 60 s on the server). Unmapped instruments, smaller positions, failed quotes and quotes last traded more than 7 days ago are left out of `changes`. `minValue` (US dollars, 0 or more; otherwise 400 `BAD_REQUEST`) replaces the 24 limit: every open position whose value, converted from the account currency at the latest rate, is at least `minValue` (a position is kept when no rate is available). It can take tens of seconds while quotes are uncached (Finnhub allows about one call a second), which is why it is separate; the frontend caches it for 45 s.
- **`GET /instruments`:** all time lists every instrument ever traded or held; a period lists the instruments with a trade or dividend in it. `status` (default `ALL`) filters by the current state. `bought`/`sold`/`realizedPnl`/`dividends`/`fees`/`tradeCount` are for the period; quantity, prices, value and unrealized P/L are as of now.
- **`GET /holdings`:** a position partly in a pie appears twice: its pie part inside the pie, the rest as its own item (quantity, value and result pro rata). Pie values and results are Trading 212's own (pie average price); outside pies the result is the position's unrealized P/L, `pnlPct` = that ÷ its cost. Pies come from Trading 212's deprecated pie endpoints (`pies:read`), reused for 5 minutes; when they fail, `piesAvailable: false` and all pie parts form one pie with `id` and `name` `null`. No pies at all: only `POSITION` items.
- **`{t212Ticker}` in paths** is case-sensitive (`SAPd_EQ`). `positionAfter` is the number of shares held right after that trade.
- **`GET /trades`:** filled trades only (cancelled and rejected orders are not stored), including corporate-action fills (`kind`). `cursor` is opaque; pass `nextCursor` back with the same filters.
- **Groups** (the user's own pies; all time, the period selector does not apply):
  - A group holds the shares of its trades. A buy adds its quantity and its value before fees to the group's cost; a sell takes `average × quantity` off it, where the average is the group's own (cost ÷ shares in the group). A sell's `groupRealizedPnl` = its proceeds before fees − that cost, so it differs from Trading 212's `realizedPnl` when the position has buys outside the group (as with Trading 212's pies).
  - Live value per share = the live position's `value ÷ quantity` (account currency, today's FX), the same figure as `/holdings`. A holding the account no longer has (its sell is in no group, or in another) has `value: null` and still counts in `invested`. When Trading 212 is down, `value` and `unrealizedPnl` are `null` with `stale: true`; the rest comes from stored trades.
  - Stock splits and corporate actions without a value are never assigned: each scales every group's shares of that stock by the account's quantity after ÷ before, keeping the cost.
  - Only `kind: "TRADE"` fills can be assigned (400 `BAD_REQUEST` for others or an unknown id; at most 500 ids per call). A trade is in at most one group, so assigning it moves it. Any assignment is accepted, even one that leaves a group selling more shares than it holds at that moment (a sell added before its buys, or a buy removed after its shares were sold in the group). Such a sell has `oversold: true`, its stock is listed in `T212Group.oversold`, only the shares the group held are taken off, and its `groupRealizedPnl` = their share of the proceeds − their cost, plus Trading 212's `realizedPnl` for the other shares (pro rata), since those have no cost in the group.
  - `name`: 1–40 characters after trimming; at most 30 groups (400 otherwise). Names need not be unique.
  - `ungrouped.holdings`: per open position, the shares in no group (live quantity − the groups' quantity, never negative), `invested` at the position's average cost. Largest value first.
- **`symbol`** is mapped from the Trading 212 ticker and instrument data; `null` when no supported exchange matches. `logoUrl` as for search results (stored profile, else `null`).
- **Firestore** (backend-only, rules deny all client access): `t212Credentials/{uid}` (encrypted key and secret, hint, environment) and `t212/{uid}` (sync state) with subcollections `orders`, `dividends`, `transactions` (items bucketed by month), `instruments`, `snapshots` (one document per day: `{ points: [{ at, value }] }`) and `groups` (one document `all`: `{ items: [{ id, name, createdAt, trades: [tradeId] }] }`). `DELETE /credentials` deletes the groups too.

---

## Changelog

| Date | Change |
|---|---|
| 2026-09-26 | v1: initial contract, verbatim from the prompt. |
| 2026-09-27 | Errors: added `404 NOT_FOUND` (unknown endpoint), `405 METHOD_NOT_ALLOWED` and `500 INTERNAL_ERROR`, so every error response has a documented code. |
| 2026-09-27 | Added "Implementation notes": defaults, limits, cursor paging, marker and quarter semantics, the inclusive 42-day calendar span. No field changes. |
| 2026-09-27 | Implementation notes for `POST /api/notifications/test` (recipient, 7-day window, sample data, 429, 503) and `POST /api/admin/jobs/{jobName}/run` (background start, already-running behaviour, 400). No field changes. |
| 2026-10-02 | Added `GET /api/market-events` with `MarketEvent`, `EventCategory` and `Importance` (additive; nothing existing changed), and the `market-events-refresh` job. |
| 2026-10-02 | Trading 212 portfolio (additive): `/api/t212/**` endpoints, the `T212…` types, six `T212_…` error codes, the `t212-sync` job and the backend-only `t212Credentials` / `t212` collections. Differences from the feature prompt: `apiSecret` may be `null` for legacy keys, `T212_MISSING_PERMISSIONS` is new, `DELETE` answers 204, periods take a `tz`, and fees are reported separately from realized P/L (see the P/L definitions). |
| 2026-10-02 | Trading 212 read endpoints implemented. Refinement: they never answer 503/429 because Trading 212 is down; live fields are `null` with `stale: true` instead (the 503/429 codes stay for connecting and for `PUT`). Notes on `asOf`, `best`/`worst` and `/transactions` totals. No field changes. |
| 2026-10-02 | After checking a real account: transaction totals convert other currencies at today's rate; the realized-P/L note says how Trading 212 computes it. No field changes. |
| 2026-10-03 | Added `GET /api/t212/holdings` with `T212Holding`, `T212Pie` and `T212HoldingPosition` (additive): open positions grouped by pie. |
| 2026-10-03 | Prices: ranges `1D`, `2M`, `3M`, `3Y` (additive); `PriceBar.time` (null except for 1D). |
| 2026-10-03 | `GET /api/t212/trades`: `ticker` accepts several comma-separated tickers (max 50). Additive. |
| 2026-10-03 | Prices: optional `interval` (`5m`, `15m`, `30m`, `1h`, `1d`, `1wk`), allowed per range, echoed in the response. Additive: without it nothing changes. |
| 2026-10-03 | Prices: `interval=1m` for `1D` and `1W`. Additive. |
| 2026-10-03 | Added `GET /api/t212/allocation` with `T212AllocationItem` (additive). |
| 2026-10-03 | `T212Summary.rateOfReturnPct`: money-weighted rate of return, all time only. Additive. |
| 2026-10-04 | `T212AllocationItem.dayChangePct` removed; today's change moved to the new `GET /api/t212/allocation/day-changes`, so `/allocation` no longer waits for quotes. Breaking (frontend and backend change together). |
| 2026-10-04 | Added `GET /api/t212/history` with `T212HistoryPoint` and the `t212-snapshot` job (every 15 minutes, `t212/{uid}/snapshots`). Additive. |
| 2026-10-04 | `GET /api/t212/history`: new `interval` parameter and response field (`15m`–`1w`, offered per range). Frontend and backend change together. |
| 2026-10-04 | `t212-snapshot` runs every 5 minutes (was 15); `GET /api/t212/history` offers `interval=5m` for `1D` and `1W`. Additive. |
| 2026-10-05 | `GET /api/t212/history`: the `1D` default interval is now `5m` (was `15m`). |
| 2026-10-05 | `GET /api/t212/history`: new intervals `1mo`, `6mo`, `1y`; every range offers every interval shorter than itself. Additive. |
| 2026-10-05 | Firestore `users/{uid}.settings.roundNumbers?: boolean` (display amounts without decimals; frontend only). Additive. |
| 2026-10-05 | Trading 212 multi-currency (additive): `T212Trade.original` and `T212Dividend.original` (`T212Original`) for trades and dividends settled in another currency than the account's. Their `value`, `fees`, `taxes`, `realizedPnl` and `amount` are now converted to the account currency at the close of the trade day, so all sums are in the account currency. |
| 2026-10-05 | Added `GET /api/fx/latest` (additive): today's FX rates for the display currency. |
| 2026-10-09 | `t212-snapshot` runs every minute (was 5) and skips a value equal to the last stored one; no shape change. `interval=5m` is still the finest. Additive. |
| 2026-10-09 | `GET /api/t212/history`: new `interval=1m`, offered for every range. Additive. |
| 2026-10-09 | `T212AllocationItem.pnlPct` (unrealized profit/loss in percent of cost, null when unknown). Additive. |
| 2026-10-16 | Trading 212 groups (additive): `/api/t212/groups` endpoints, `PUT /api/t212/trades/group`, `T212Group`, `T212GroupHolding`, `T212GroupTrade`, `T212Trade.groupId`, error code `T212_GROUP_OVERSOLD` and the backend-only `t212/{uid}/groups` document. |
| 2026-10-16 | Groups: assigning never fails on an oversell any more; the error code `T212_GROUP_OVERSOLD` is removed, and `T212Group.oversold` (`T212OversoldStock`) and `T212GroupTrade.oversold` report it instead. Frontend and backend change together. |
| 2026-10-20 | `T212Pie.value` now includes the pie's uninvested cash (Trading 212's `cash`), as the Trading 212 app shows it; before it was the investments only. Same shape. |
| 2026-10-21 | Live values are cached about 10 s (was 60 s). Same shape. |
| 2026-10-21 | `T212OversoldStock.missingValue`: the value of the shares sold without a buy in the group, in the account currency. Additive. |
| 2026-10-22 | Groups: the shares of an oversold sell that have no cost in the group now count Trading 212's `realizedPnl` for them (pro rata) in `groupRealizedPnl` and the group's `realizedPnl`, instead of 0. Same shape. |
| 2026-10-22 | `DELETE /api/t212/groups/{id}` refuses a group that still has trades: 409 `T212_GROUP_NOT_EMPTY` (new error code). Before, its trades became ungrouped. |
| 2026-10-22 | `T212Summary.todayPnl` and `todayPnlPct`: today's profit/loss since midnight (Europe/Prague) from the stored account values. Additive. |
| 2026-11-03 | `todayPnl` / `todayPnlPct` are measured from the previous US close instead of Prague midnight; withdrawals count from when they left the cash (history `netDeposits`/`profit` and `todayPnl`). No field changes. |
| 2026-11-10 | `GET /api/t212/history`: new `interval=close`, the value at each US close (16:00 New York), offered wherever `1d` is. Additive. |
| 2026-11-10 | `todayPnl` / `todayPnlPct`: the current day is the Europe/Prague date (was New York's), so after Prague midnight today is measured from that evening's US close. No field changes. |
| 2026-12-04 | Added `GET /api/t212/holdings/earnings` with `T212HoldingEarnings` (additive): next earnings of the held stocks in one request, instead of one `/stocks/{symbol}/earnings` per stock (those were rate limited). Positions worth 1,000 CZK or less are left out. |
| 2026-12-15 | `GET /api/t212/allocation/day-changes`: optional `minValue` (US dollars) quotes every position worth at least that much instead of the 24 largest; quotes older than 7 days are left out. Additive. |
| 2026-12-15 | Firestore `users/{uid}.settings.allocationMode?: "today" \| "total"` and `allocationUnit?: "pct" \| "amount"` (the asset allocation treemap's switches, synced across devices; frontend only). Additive. |
