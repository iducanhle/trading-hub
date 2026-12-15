package com.earningstracker.t212;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.earningstracker.fx.FxService;
import com.earningstracker.market.Logos;
import com.earningstracker.market.Quote;
import com.earningstracker.service.ProfileService;
import com.earningstracker.service.QuoteService;
import com.earningstracker.t212.T212PortfolioEngine.FillResult;
import com.earningstracker.t212.T212PortfolioEngine.InstrumentResult;
import com.earningstracker.web.dto.T212Dtos;
import com.earningstracker.web.error.ApiException;
import com.earningstracker.web.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** The Trading 212 read endpoints: stored history plus live values, through {@link T212PortfolioEngine}. */
@Service
public class T212PortfolioService {

    private static final Logger log = LoggerFactory.getLogger(T212PortfolioService.class);

    public enum StatusFilter {
        OPEN, CLOSED, ALL
    }

    public enum SideFilter {
        BUY, SELL
    }

    private static final Comparator<T212Fill> NEWEST_FIRST = Comparator.comparing(T212Fill::executedAt)
            .thenComparing(T212Fill::id).reversed();
    private static final Set<String> INTEREST = Set.of("INTEREST_ON_FREE_CASH", "LENDING_INTEREST");

    private final T212ConnectionService connection;
    private final T212DataStore store;
    private final T212LiveService liveService;
    private final T212PieService pieService;
    private final ProfileService profiles;
    private final QuoteService quotes;
    private final FxService fx;
    private final T212SnapshotStore snapshots;
    private final T212Logos t212Logos;
    private final T212GroupStore groups;
    private final Clock clock;

    public T212PortfolioService(T212ConnectionService connection, T212DataStore store, T212LiveService liveService,
            T212PieService pieService, ProfileService profiles, QuoteService quotes, FxService fx,
            T212SnapshotStore snapshots, T212Logos t212Logos, T212GroupStore groups, Clock clock) {
        this.t212Logos = t212Logos;
        this.groups = groups;
        this.connection = connection;
        this.store = store;
        this.liveService = liveService;
        this.pieService = pieService;
        this.profiles = profiles;
        this.quotes = quotes;
        this.fx = fx;
        this.snapshots = snapshots;
        this.clock = clock;
    }

    /**
     * What every response needs; {@code live} is null when not asked for or not available. {@code groupOf} maps the
     * id of each trade in a group to the group's id.
     */
    record Context(T212State state, T212UserData data, T212UserData raw, Map<String, Double> fillRates,
            Map<String, Double> dividendRates, T212Live live, Instant asOf, boolean stale,
            Map<String, String> groupOf) {

        Map<String, T212Live.Position> positions() {
            return live == null ? null : live.positions();
        }

        String currency() {
            if (state.accountCurrency() != null) {
                return state.accountCurrency();
            }
            return live != null && live.account().currency() != null ? live.account().currency() : null;
        }
    }

    Context context(String uid, boolean withLive) {
        T212State state = connection.requireConnected(uid);
        T212UserData raw = store.load(uid);
        T212Live live = withLive ? liveService.live(uid).orElse(null) : null;
        Instant asOf = Stream.of(state.lastSyncAt(), live == null ? null : live.fetchedAt()).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(clock.instant());
        boolean stale = state.syncState() == T212State.SyncState.FAILED || connection.credentialsUnusable(uid)
                || (withLive && (live == null || live.stale()));
        String currency = state.accountCurrency() != null ? state.accountCurrency()
                : live != null ? live.account().currency() : null;
        Map<String, Double> fillRates = new HashMap<>();
        Map<String, Double> dividendRates = new HashMap<>();
        T212UserData data = inAccountCurrency(raw, currency, fillRates, dividendRates);
        return new Context(state, data, raw, fillRates, dividendRates, live, asOf, stale, groups.groupOf(uid));
    }

    /**
     * Multi-currency accounts settle some trades and dividends in another currency; every sum is in the account
     * currency, so those are converted at the close of their day. The rates used are recorded by id.
     */
    private T212UserData inAccountCurrency(T212UserData raw, String accountCurrency, Map<String, Double> fillRates,
            Map<String, Double> dividendRates) {
        if (accountCurrency == null || (raw.fills().values().stream().allMatch(f -> f.currency() == null)
                && raw.dividends().values().stream().allMatch(d -> d.currency() == null))) {
            return raw;
        }
        List<T212Fill> fills = raw.fills().values().stream().map(f -> {
            Double rate = rateOn(f.currency(), accountCurrency, f.executedAt());
            if (rate == null) {
                return f;
            }
            fillRates.put(f.id(), rate);
            return f.converted(rate);
        }).toList();
        List<T212DividendPayment> dividends = raw.dividends().values().stream().map(d -> {
            Double rate = rateOn(d.currency(), accountCurrency, d.paidAt());
            if (rate == null) {
                return d;
            }
            dividendRates.put(d.id(), rate);
            return d.converted(rate);
        }).toList();
        return raw.withFills(fills).withDividends(dividends);
    }

    /** Account currency per unit of {@code currency} on the day of {@code at}; null when there is nothing to do. */
    private Double rateOn(String currency, String accountCurrency, Instant at) {
        if (currency == null || currency.equalsIgnoreCase(accountCurrency)) {
            return null;
        }
        Double rate = fx.rateOn(currency, accountCurrency, at.atZone(ZoneOffset.UTC).toLocalDate());
        if (rate == null) {
            // No rate for that day: today's rate keeps the sums in one currency (better than mixing currencies).
            rate = inAccountCurrency(1.0, currency, accountCurrency);
            if (rate == null) {
                log.warn("No {}→{} rate; amounts left unconverted", currency, accountCurrency);
            }
        }
        return rate;
    }

    public T212Dtos.Summary summary(String uid, T212Period period) {
        Context ctx = context(uid, true);
        T212PortfolioEngine.Result result = T212PortfolioEngine.compute(ctx.data(), ctx.positions(), period);
        List<InstrumentResult> instruments = T212PortfolioEngine.inPeriod(result, period);

        double realized = 0;
        double dividends = 0;
        double fees = 0;
        double totalBought = 0;
        int trades = 0;
        for (InstrumentResult instrument : result.instruments().values()) {
            realized += instrument.realizedPnl();
            dividends += instrument.dividends();
            fees += instrument.fees();
            trades += instrument.tradeCount();
            totalBought += instrument.totalBoughtAllTime();
        }
        CashTotals cash = cashTotals(ctx.data().transactions().values().stream()
                .filter(t -> period.contains(t.at())).toList(), ctx.currency());
        fees += cash.fees();
        double deposits = cash.deposits();
        double withdrawals = cash.withdrawals();
        double interest = cash.interest();

        T212Live.Account account = ctx.live() == null ? null : ctx.live().account();
        Double unrealized = account == null ? null : account.unrealizedPnl() != null ? account.unrealizedPnl()
                : ctx.live().positions().values().stream().map(T212Live.Position::unrealizedPnl)
                        .filter(Objects::nonNull).reduce(Double::sum).orElse(null);
        boolean includesUnrealized = period.allTime() && unrealized != null;
        double totalPnl = realized + dividends - fees + (includesUnrealized ? unrealized : 0);
        Double pct = period.allTime() && totalBought > 0 ? round(totalPnl / totalBought * 100) : null;
        Double totalValue = account == null ? null : account.totalValue();
        Double rateOfReturn = period.allTime() && totalValue != null
                ? rateOfReturn(ctx.data().transactions().values(), ctx.currency(), totalValue) : null;
        Today today = today(uid, ctx, totalValue);

        Map<String, T212Dtos.InstrumentRef> refs = refs(ctx, instruments, period.allTime());
        List<T212Dtos.InstrumentRef> ranked = refs.values().stream()
                .sorted(Comparator.comparingDouble(T212Dtos.InstrumentRef::totalPnl).reversed()).toList();
        T212Dtos.InstrumentRef best = ranked.isEmpty() ? null : ranked.getFirst();
        T212Dtos.InstrumentRef worst = ranked.size() < 2 ? null : ranked.getLast();

        return new T212Dtos.Summary(period.from(), period.to(), period.tz(), ctx.currency(),
                totalValue, account == null ? null : account.cash(),
                account == null ? null : account.invested(), account == null ? null : account.currentValue(),
                unrealized, round(realized), round(dividends), round(fees), round(interest), round(deposits),
                round(withdrawals), round(deposits - withdrawals), trades, round(totalPnl), includesUnrealized, pct,
                rateOfReturn, today.pnl(), today.pct(), best, worst, connection.status(uid).syncState(), ctx.state().lastSyncAt(), ctx.asOf(), ctx.stale());
    }

    public T212Dtos.InstrumentList instruments(String uid, T212Period period, StatusFilter status) {
        Context ctx = context(uid, true);
        T212PortfolioEngine.Result result = T212PortfolioEngine.compute(ctx.data(), ctx.positions(), period);
        List<InstrumentResult> selected = T212PortfolioEngine.inPeriod(result, period).stream()
                .filter(i -> status == StatusFilter.ALL || (status == StatusFilter.OPEN) == i.open()).toList();
        Map<String, String> logos = logos(ctx, selected.stream().map(InstrumentResult::ticker).toList());
        List<T212Dtos.Instrument> items = selected.stream()
                .map(i -> instrument(ctx, i, period.allTime(), logos))
                .sorted(Comparator.comparingDouble(T212Dtos.Instrument::totalPnl).reversed()).toList();
        return new T212Dtos.InstrumentList(period.from(), period.to(), period.tz(), ctx.currency(), items,
                ctx.asOf(), ctx.stale());
    }

    /**
     * Open positions as Trading 212 lists them: each pie as one row with its instruments, and every position (or
     * the part of it outside pies) as another, largest value first. Outside pies the values come from the live
     * positions; inside a pie from the pie itself, falling back to the position's share where it has none.
     */
    public T212Dtos.HoldingList holdings(String uid) {
        Context ctx = context(uid, true);
        Map<String, T212Live.Position> live = ctx.positions() == null ? Map.of() : ctx.positions();
        boolean anyInPies = live.values().stream().anyMatch(p -> p.quantityInPies() > QUANTITY_EPSILON);
        List<T212PieService.Pie> pies = anyInPies ? pieService.pies(uid).orElse(null) : List.of();
        Set<String> tickers = new java.util.HashSet<>(live.keySet());
        if (pies != null) {
            pies.forEach(pie -> pie.items().forEach(item -> tickers.add(item.ticker())));
        }
        Map<String, String> logos = logos(ctx, List.copyOf(tickers));

        List<T212Dtos.Holding> items = new java.util.ArrayList<>();
        for (T212Live.Position position : live.values()) {
            double outside = position.quantity() - position.quantityInPies();
            if (outside > QUANTITY_EPSILON) {
                items.add(new T212Dtos.Holding("POSITION", null, share(ctx, position, outside, logos)));
            }
        }
        if (pies != null) {
            for (T212PieService.Pie pie : pies) {
                List<T212Dtos.HoldingPosition> rows = pie.items().stream()
                        .map(item -> pieItem(ctx, item, live.get(item.ticker()), logos)).sorted(BY_VALUE).toList();
                T212PieService.Result r = pie.result();
                Double invested = r.value() != null ? r.value() : sum(rows, T212Dtos.HoldingPosition::value);
                // Trading 212 shows a pie's value with its uninvested cash; result.value is the investments only.
                Double value = invested == null ? null : round(invested + (pie.cash() == null ? 0 : pie.cash()));
                Double pnl = r.pnl() != null ? round(r.pnl()) : sum(rows, T212Dtos.HoldingPosition::pnl);
                Double pct = r.pnlCoef() != null ? round(r.pnlCoef() * 100) : percent(pnl, value);
                items.add(new T212Dtos.Holding("PIE", new T212Dtos.Pie(pie.id(), pie.name(), value, pnl, pct, rows),
                        null));
            }
        } else {
            List<T212Dtos.HoldingPosition> rows = live.values().stream()
                    .filter(p -> p.quantityInPies() > QUANTITY_EPSILON)
                    .map(p -> share(ctx, p, p.quantityInPies(), logos)).sorted(BY_VALUE).toList();
            Double value = sum(rows, T212Dtos.HoldingPosition::value);
            Double pnl = sum(rows, T212Dtos.HoldingPosition::pnl);
            items.add(new T212Dtos.Holding("PIE", new T212Dtos.Pie(null, null, value, pnl, percent(pnl, value), rows),
                    null));
        }
        items.sort(Comparator.comparing(T212PortfolioService::holdingValue,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return new T212Dtos.HoldingList(ctx.currency(), items, pies != null, ctx.asOf(), ctx.stale());
    }

    /** How many of the largest positions get today's price change (one quote each, cached for 60 s). */
    static final int QUOTED_POSITIONS = 24;

    /**
     * Open positions as shares of their total value, largest first, each instrument once (inside and outside pies
     * together). Live positions only, no quotes: today's change comes from {@link #dayChanges(String)}.
     */
    public T212Dtos.Allocation allocation(String uid) {
        Context ctx = context(uid, true);
        List<T212Live.Position> held = held(ctx);
        double total = held.stream().mapToDouble(T212Live.Position::value).sum();
        Map<String, String> logos = logos(ctx, held.stream().map(T212Live.Position::ticker).toList());
        List<T212Dtos.AllocationItem> items = held.stream().map(p -> {
            T212InstrumentInfo info = info(ctx, p.ticker());
            Double pnlPct = p.unrealizedPnl() == null || p.cost() == null || p.cost() <= 0 ? null
                    : round(p.unrealizedPnl() / p.cost() * 100);
            return new T212Dtos.AllocationItem(p.ticker(), info.symbol(), name(info), logos.get(p.ticker()),
                    round(p.value()), round(p.value() / total * 100), pnlPct);
        }).toList();
        return new T212Dtos.Allocation(ctx.currency(), round(total), items, ctx.asOf(), ctx.stale());
    }

    /**
     * One step of {@link #history}: the last point of each 1, 5, 15 or 30 minutes, hour, 4 hours, day, week, month,
     * half-year or year, or of each US session ({@code close}: the value at each US close, see {@link #sessionClose}).
     * {@code minutes} also orders them against a range (approximate for the calendar steps).
     */
    public enum HistoryInterval {
        M1("1m", 1), M5("5m", 5), M15("15m", 15), M30("30m", 30), H1("1h", 60), H4("4h", 240), D1("1d", 1440),
        CLOSE("close", 1440),
        W1("1w", 10_080), MO1("1mo", 44_640), MO6("6mo", 263_520), Y1("1y", 527_040);

        private final String code;
        private final int minutes;

        HistoryInterval(String code, int minutes) {
            this.code = code;
            this.minutes = minutes;
        }

        public String code() {
            return code;
        }

        public static Optional<HistoryInterval> parse(String code) {
            return Arrays.stream(values()).filter(i -> i.code.equalsIgnoreCase(code)).findFirst();
        }

        /** The start of the step containing {@code at}, in Europe/Prague time (weeks start on Monday). */
        Instant bucket(Instant at) {
            if (this == CLOSE) {
                return sessionClose(at);
            }
            ZonedDateTime local = at.atZone(T212SnapshotStore.ZONE);
            ZonedDateTime day = local.truncatedTo(ChronoUnit.DAYS);
            switch (this) {
                case W1 -> {
                    return day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toInstant();
                }
                case MO1 -> {
                    return day.withDayOfMonth(1).toInstant();
                }
                case MO6 -> {
                    return day.withDayOfYear(1).withMonth(local.getMonthValue() <= 6 ? 1 : 7).toInstant();
                }
                case Y1 -> {
                    return day.withDayOfYear(1).toInstant();
                }
                default -> { }
            }
            int minuteOfDay = local.getHour() * 60 + local.getMinute();
            return day.plusMinutes(minuteOfDay / minutes * minutes).toInstant();
        }
    }

    /** How far back {@link #history} reaches; it offers every interval shorter than itself (ALL offers all). */
    public enum HistoryRange {
        D1("1D", Duration.ofDays(1), HistoryInterval.M5),
        W1("1W", Duration.ofDays(7), HistoryInterval.H1),
        M1("1M", Duration.ofDays(31), HistoryInterval.H1),
        M3("3M", Duration.ofDays(92), HistoryInterval.H4),
        Y1("1Y", Duration.ofDays(366), HistoryInterval.D1),
        ALL("ALL", null, HistoryInterval.D1);

        private final String code;
        private final Duration span;
        private final HistoryInterval defaultInterval;
        private final Set<HistoryInterval> intervals;

        HistoryRange(String code, Duration span, HistoryInterval defaultInterval) {
            this.code = code;
            this.span = span;
            this.defaultInterval = defaultInterval;
            this.intervals = java.util.EnumSet.noneOf(HistoryInterval.class);
            for (HistoryInterval i : HistoryInterval.values()) {
                if (span == null || i.minutes < span.toMinutes()) {
                    intervals.add(i);
                }
            }
        }

        public String code() {
            return code;
        }

        public HistoryInterval defaultInterval() {
            return defaultInterval;
        }

        public boolean offers(HistoryInterval interval) {
            return intervals.contains(interval);
        }

        public static Optional<HistoryRange> parse(String code) {
            return Arrays.stream(values()).filter(r -> r.code.equalsIgnoreCase(code)).findFirst();
        }
    }

    private record Today(Double pnl, Double pct) {
        static final Today UNKNOWN = new Today(null, null);
    }

    /**
     * Today's profit/loss: the live account value minus the last stored value at the previous US close (see
     * {@link #previousClose}), less the deposits and withdrawals since then; the percentage is of that value. Trading
     * 212 measures a day's change from the previous close, and the value keeps moving after it (extended hours, FX),
     * so a midnight value would differ by that. Unknown without a value from before then, without the live value, or
     * when a deposit since then could not be converted.
     */
    private Today today(String uid, Context ctx, Double totalValue) {
        if (totalValue == null) {
            return Today.UNKNOWN;
        }
        Instant close = previousClose(clock.instant());
        List<T212SnapshotStore.Point> points = snapshots.points(uid);
        T212SnapshotStore.Point base = null;
        for (T212SnapshotStore.Point p : points) {
            if (p.at().isAfter(close)) {
                break;
            }
            base = p;
        }
        if (base == null || base.value() <= 0) {
            return Today.UNKNOWN;
        }
        double flows = 0;
        for (Flow flow : flows(ctx, points)) {
            if (flow.at().isAfter(base.at())) {
                if (flow.amount() == null) {
                    return Today.UNKNOWN;
                }
                flows += flow.amount();
            }
        }
        double pnl = totalValue - base.value() - flows;
        return new Today(round(pnl), round(pnl / base.value() * 100));
    }

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    /**
     * The US regular close (16:00 New York) of the trading day before the current one: the current one is today in
     * Europe/Prague (the user's day, so after Prague midnight today runs from the close that evening), or Friday on a
     * weekend. Holidays count as trading days (the value barely moves on them).
     */
    static Instant previousClose(Instant now) {
        LocalDate session = now.atZone(T212SnapshotStore.ZONE).toLocalDate();
        while (isWeekend(session)) {
            session = session.minusDays(1);
        }
        LocalDate previous = session.minusDays(1);
        while (isWeekend(previous)) {
            previous = previous.minusDays(1);
        }
        return previous.atTime(16, 0).atZone(NEW_YORK).toInstant();
    }

    /**
     * The US regular close (16:00 New York) ending the session a moment counts toward: that weekday's close until it
     * (inclusive), afterwards and on a weekend the next weekday's, so a session's last point is its value at the close.
     */
    static Instant sessionClose(Instant at) {
        ZonedDateTime local = at.atZone(NEW_YORK);
        LocalDate session = local.toLocalDate();
        if (local.toLocalTime().isAfter(LocalTime.of(16, 0))) {
            session = session.plusDays(1);
        }
        while (isWeekend(session)) {
            session = session.plusDays(1);
        }
        return session.atTime(16, 0).atZone(NEW_YORK).toInstant();
    }

    private static boolean isWeekend(LocalDate day) {
        return day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY;
    }

    /** A deposit or withdrawal in the account currency (null when it could not be converted). */
    private record Flow(Instant at, Double amount) {
    }

    /**
     * Every deposit and withdrawal, oldest first, a withdrawal at the time it left the stored cash when that is
     * known ({@link T212FlowTiming}), otherwise at its own (processing) time.
     */
    private List<Flow> flows(Context ctx, List<T212SnapshotStore.Point> points) {
        Map<String, Instant> withdrawn = T212FlowTiming.withdrawalTimes(points, ctx.data().transactions().values(),
                ctx.data().fills().values(), ctx.currency());
        return ctx.data().transactions().values().stream()
                .filter(t -> t.type().equals("DEPOSIT") || t.type().equals("WITHDRAW"))
                .map(t -> new Flow(withdrawn.getOrDefault(t.id(), t.at()),
                        inAccountCurrency(t.amount(), t.currency(), ctx.currency())))
                .sorted(Comparator.comparing(Flow::at)).toList();
    }

    /**
     * The stored account values ({@link T212SnapshotStore}) of the range, the last of each interval, oldest first,
     * each with the net deposits up to then. Never calls Trading 212.
     */
    public T212Dtos.History history(String uid, HistoryRange range, HistoryInterval interval) {
        Context ctx = context(uid, false);
        Instant now = clock.instant();
        List<T212SnapshotStore.Point> all = snapshots.points(uid);
        Map<Instant, T212SnapshotStore.Point> lastPerStep = new java.util.TreeMap<>();
        for (T212SnapshotStore.Point p : all) {
            if (range.span == null || !p.at().isBefore(now.minus(range.span))) {
                lastPerStep.put(interval.bucket(p.at()), p);
            }
        }
        List<T212SnapshotStore.Point> points = List.copyOf(lastPerStep.values());

        List<Flow> flows = flows(ctx, all);
        List<T212Dtos.HistoryPoint> result = new java.util.ArrayList<>();
        int next = 0;
        Double netDeposits = 0.0;
        for (T212SnapshotStore.Point p : points) {
            while (next < flows.size() && !flows.get(next).at().isAfter(p.at())) {
                Double amount = flows.get(next++).amount();
                netDeposits = netDeposits == null || amount == null ? null : netDeposits + amount;
            }
            result.add(new T212Dtos.HistoryPoint(p.at(), round(p.value()),
                    netDeposits == null ? null : round(netDeposits),
                    netDeposits == null ? null : round(p.value() - netDeposits)));
        }
        return new T212Dtos.History(range.code(), interval.code(), ctx.currency(), result, ctx.asOf(), ctx.stale());
    }

    /**
     * Today's price change of the {@link #QUOTED_POSITIONS} largest open positions by Trading 212 ticker, from the
     * quote of their mapped symbol; unmapped instruments and failed quotes are left out. Slow while the quotes are
     * not cached (Finnhub allows about one call a second), which is why it is separate from {@link #allocation}.
     */
    public T212Dtos.DayChanges dayChanges(String uid) {
        return dayChanges(uid, null);
    }

    /**
     * As {@link #dayChanges(String)}, but with {@code minValueUsd} every open position worth at least that many US
     * dollars instead of the largest {@link #QUOTED_POSITIONS}. A position is kept when its value cannot be converted
     * to dollars (no rate for the account currency).
     */
    public T212Dtos.DayChanges dayChanges(String uid, Double minValueUsd) {
        Context ctx = context(uid, true);
        List<T212Live.Position> positions = minValueUsd == null
                ? held(ctx).stream().limit(QUOTED_POSITIONS).toList()
                : held(ctx).stream().filter(p -> worthAtLeast(p, ctx.currency(), minValueUsd)).toList();
        Map<String, String> symbols = new java.util.LinkedHashMap<>();
        for (T212Live.Position position : positions) {
            String symbol = info(ctx, position.ticker()).symbol();
            if (symbol != null) {
                symbols.put(position.ticker(), symbol);
            }
        }
        Map<String, Double> bySymbol = quoteChanges(symbols.values().stream().distinct().toList());
        Map<String, Double> changes = new java.util.LinkedHashMap<>();
        symbols.forEach((ticker, symbol) -> {
            Double change = bySymbol.get(symbol);
            if (change != null) {
                changes.put(ticker, change);
            }
        });
        return new T212Dtos.DayChanges(changes, ctx.asOf(), ctx.stale());
    }

    /** Whether the position's value (in the account currency) is at least {@code minUsd} US dollars. */
    private boolean worthAtLeast(T212Live.Position position, String accountCurrency, double minUsd) {
        Double usd = fx.toUsd(position.value(), accountCurrency);
        return usd == null || usd >= minUsd;
    }

    /** Live positions with a value, largest first. */
    private static List<T212Live.Position> held(Context ctx) {
        Map<String, T212Live.Position> live = ctx.positions() == null ? Map.of() : ctx.positions();
        return live.values().stream().filter(p -> p.value() != null && p.value() > 0)
                .sorted(Comparator.comparingDouble(T212Live.Position::value).reversed()).toList();
    }

    /**
     * Today's price change in percent by symbol, quotes fetched in parallel. A failed quote is left out, and so is a
     * stale one (last traded more than a week ago): its 0 % would be made up.
     */
    private Map<String, Double> quoteChanges(List<String> symbols) {
        Map<String, Double> changes = new java.util.concurrent.ConcurrentHashMap<>();
        Instant staleBefore = clock.instant().minus(java.time.Duration.ofDays(7));
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (String symbol : symbols) {
                executor.submit(() -> {
                    try {
                        Quote quote = quotes.quote(symbol).value();
                        if (quote.asOf().isBefore(staleBefore)) {
                            return;
                        }
                        changes.put(symbol, round(quote.changePercent()));
                    } catch (RuntimeException e) {
                        // no change for this one
                    }
                });
            }
        }
        return changes;
    }

    public T212Dtos.InstrumentDetail instrument(String uid, String ticker) {
        Context ctx = context(uid, true);
        T212PortfolioEngine.Result result = T212PortfolioEngine.compute(ctx.data(), ctx.positions(),
                T212Period.ALL_TIME);
        InstrumentResult instrument = result.instruments().get(ticker);
        if (instrument == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "No trades, dividends or position for " + ticker);
        }
        Map<String, String> logos = logos(ctx, List.of(ticker));
        List<T212Dtos.DetailTrade> trades = result.fills().values().stream()
                .filter(f -> f.fill().ticker().equals(ticker))
                .sorted(Comparator.comparing(FillResult::fill, NEWEST_FIRST))
                .map(f -> detailTrade(ctx, f)).toList();
        List<T212Dtos.Dividend> dividends = ctx.data().dividends().values().stream()
                .filter(d -> d.ticker().equals(ticker))
                .sorted(Comparator.comparing(T212DividendPayment::paidAt).thenComparing(T212DividendPayment::id)
                        .reversed())
                .map(d -> dividend(ctx, d)).toList();
        return new T212Dtos.InstrumentDetail(ctx.currency(), instrument(ctx, instrument, true, logos), trades,
                dividends, ctx.asOf(), ctx.stale());
    }

    public T212Dtos.TradePage trades(String uid, T212Period period, SideFilter side, Set<String> tickers, String cursor,
            int limit) {
        Context ctx = context(uid, false);
        Cursor after = Cursor.decode(cursor);
        T212PortfolioEngine.Result result = T212PortfolioEngine.compute(ctx.data(), null, T212Period.ALL_TIME);
        List<FillResult> matching = result.fills().values().stream()
                .filter(f -> period.contains(f.fill().executedAt()))
                .filter(f -> side == null || f.fill().side().name().equals(side.name()))
                .filter(f -> tickers.isEmpty() || tickers.contains(f.fill().ticker()))
                .sorted(Comparator.comparing(FillResult::fill, NEWEST_FIRST))
                .filter(f -> after == null || after.isBefore(f.fill()))
                .limit(limit + 1L).toList();
        List<FillResult> page = matching.size() > limit ? matching.subList(0, limit) : matching;
        String next = matching.size() > limit ? Cursor.of(page.getLast().fill()).encode() : null;
        return new T212Dtos.TradePage(page.stream().map(f -> trade(ctx, f)).toList(), next, ctx.currency(),
                ctx.asOf(), ctx.stale());
    }

    public T212Dtos.DividendList dividends(String uid, T212Period period, String ticker) {
        Context ctx = context(uid, false);
        List<T212Dtos.Dividend> items = ctx.data().dividends().values().stream()
                .filter(d -> period.contains(d.paidAt()))
                .filter(d -> ticker == null || d.ticker().equals(ticker))
                .sorted(Comparator.comparing(T212DividendPayment::paidAt).thenComparing(T212DividendPayment::id)
                        .reversed())
                .map(d -> dividend(ctx, d)).toList();
        double total = items.stream().mapToDouble(T212Dtos.Dividend::amount).sum();
        return new T212Dtos.DividendList(period.from(), period.to(), period.tz(), ctx.currency(), round(total), items,
                ctx.asOf(), ctx.stale());
    }

    public T212Dtos.TransactionList transactions(String uid, T212Period period, String type) {
        Context ctx = context(uid, false);
        List<T212CashTransaction> inPeriod = ctx.data().transactions().values().stream()
                .filter(t -> period.contains(t.at()))
                .sorted(Comparator.comparing(T212CashTransaction::at).thenComparing(T212CashTransaction::id)
                        .reversed())
                .toList();
        CashTotals cash = cashTotals(inPeriod, ctx.currency());
        List<T212Dtos.Transaction> items = inPeriod.stream().filter(t -> type == null || t.type().equals(type))
                .map(t -> new T212Dtos.Transaction(t.id(), t.at(), t.type(), t.amount(), t.currency())).toList();
        return new T212Dtos.TransactionList(period.from(), period.to(), period.tz(), ctx.currency(),
                new T212Dtos.TransactionTotals(round(cash.deposits()), round(cash.withdrawals()), round(cash.fees()),
                        round(cash.interest())),
                items, ctx.asOf(), ctx.stale());
    }

    // ---- mapping ----

    private static final double QUANTITY_EPSILON = 1e-9;
    private static final Comparator<T212Dtos.HoldingPosition> BY_VALUE = Comparator.comparing(
            T212Dtos.HoldingPosition::value, Comparator.nullsLast(Comparator.reverseOrder()));

    /** {@code quantity} of a live position, with its value and unrealized result taken pro rata. */
    private static T212Dtos.HoldingPosition share(Context ctx, T212Live.Position position, double quantity,
            Map<String, String> logos) {
        double part = position.quantity() > 0 ? quantity / position.quantity() : 0;
        Double value = position.value() == null ? null : round(position.value() * part);
        Double pnl = position.unrealizedPnl() == null ? null : round(position.unrealizedPnl() * part);
        Double pct = position.unrealizedPnl() != null && position.cost() != null && position.cost() > 0
                ? round(position.unrealizedPnl() / position.cost() * 100) : null;
        T212InstrumentInfo info = info(ctx, position.ticker());
        return new T212Dtos.HoldingPosition(position.ticker(), info.symbol(), name(info), logos.get(position.ticker()),
                quantity, value, pnl, pct);
    }

    private static T212Dtos.HoldingPosition pieItem(Context ctx, T212PieService.Item item, T212Live.Position live,
            Map<String, String> logos) {
        T212PieService.Result r = item.result();
        T212Dtos.HoldingPosition fallback = live == null ? null : share(ctx, live, item.ownedQuantity(), logos);
        Double value = r.value() != null ? round(r.value()) : fallback == null ? null : fallback.value();
        Double pnl = r.pnl() != null ? round(r.pnl()) : fallback == null ? null : fallback.pnl();
        Double pct = r.pnlCoef() != null ? round(r.pnlCoef() * 100) : fallback == null ? null : fallback.pnlPct();
        T212InstrumentInfo info = info(ctx, item.ticker());
        return new T212Dtos.HoldingPosition(item.ticker(), info.symbol(), name(info), logos.get(item.ticker()),
                item.ownedQuantity(), value, pnl, pct);
    }

    private static Double holdingValue(T212Dtos.Holding holding) {
        return holding.pie() != null ? holding.pie().value() : holding.position().value();
    }

    private static Double sum(List<T212Dtos.HoldingPosition> rows,
            java.util.function.Function<T212Dtos.HoldingPosition, Double> field) {
        return rows.stream().map(field).filter(Objects::nonNull).reduce(Double::sum).map(T212PortfolioService::round)
                .orElse(null);
    }

    /** The result as a percentage of the cost (value − result); null when either is missing. */
    private static Double percent(Double pnl, Double value) {
        if (pnl == null || value == null || value - pnl <= 0) {
            return null;
        }
        return round(pnl / (value - pnl) * 100);
    }

    private static Double round(Double value) {
        return value == null ? null : round(value.doubleValue());
    }

    private T212Dtos.Instrument instrument(Context ctx, InstrumentResult i, boolean allTime,
            Map<String, String> logos) {
        T212InstrumentInfo info = info(ctx, i.ticker());
        T212Live.Position live = i.live();
        double total = i.totalPnl(allTime);
        Double pct = allTime && i.totalBoughtAllTime() > 0 ? round(total / i.totalBoughtAllTime() * 100) : null;
        String currency = info.currency() != null ? info.priceCurrency()
                : live != null ? live.priceCurrency() : null;
        return new T212Dtos.Instrument(i.ticker(), info.symbol(), name(info), info.isin(), logos.get(i.ticker()),
                currency, i.open() ? "OPEN" : "CLOSED", i.heldQuantity(),
                live == null ? null : live.averagePrice(), live == null ? null : live.currentPrice(),
                live == null ? null : live.value(), live == null ? null : live.cost(),
                new T212Dtos.Amounts(i.boughtQuantity(), round(i.boughtValue())),
                new T212Dtos.Amounts(i.soldQuantity(), round(i.soldValue())), i.realizedPnl(), i.dividends(),
                i.fees(), i.unrealizedPnl(), round(total), pct, i.tradeCount(), i.firstTradeAt(), i.lastTradeAt());
    }

    private Map<String, T212Dtos.InstrumentRef> refs(Context ctx, List<InstrumentResult> instruments,
            boolean allTime) {
        Map<String, String> logos = logos(ctx, instruments.stream().map(InstrumentResult::ticker).toList());
        return instruments.stream().collect(Collectors.toMap(InstrumentResult::ticker, i -> {
            T212InstrumentInfo info = info(ctx, i.ticker());
            return new T212Dtos.InstrumentRef(i.ticker(), info.symbol(), name(info), logos.get(i.ticker()),
                    round(i.totalPnl(allTime)));
        }, (a, b) -> a, java.util.LinkedHashMap::new));
    }

    T212Dtos.Trade trade(Context ctx, FillResult f) {
        T212Fill fill = f.fill();
        T212InstrumentInfo info = info(ctx, fill.ticker());
        return new T212Dtos.Trade(fill.id(), fill.executedAt(), fill.ticker(), info.symbol(), name(info),
                fill.side().name(), fill.kind(), fill.quantity(), fill.price(), fill.priceCurrency(), fill.value(),
                fill.fees(), fill.taxes(), fill.fxRate(), f.realizedPnl() == null ? null : round(f.realizedPnl()),
                fill.orderType(), original(ctx, fill.id()), ctx.groupOf().get(fill.id()));
    }

    /** What a trade settled as when that was not the account currency; null otherwise. */
    private static T212Dtos.Original original(Context ctx, String fillId) {
        T212Fill raw = ctx.raw().fills().get(fillId);
        if (raw == null || raw.currency() == null) {
            return null;
        }
        return new T212Dtos.Original(raw.currency(), raw.value(), raw.fees(), raw.taxes(),
                raw.realizedPnl() == null ? null : round(raw.realizedPnl()), ctx.fillRates().get(fillId));
    }

    private T212Dtos.DetailTrade detailTrade(Context ctx, FillResult f) {
        T212Dtos.Trade t = trade(ctx, f);
        return new T212Dtos.DetailTrade(t.id(), t.executedAt(), t.t212Ticker(), t.symbol(), t.name(), t.side(),
                t.kind(), t.quantity(), t.price(), t.priceCurrency(), t.value(), t.fees(), t.taxes(), t.fxRate(),
                t.realizedPnl(), t.orderType(), t.original(), t.groupId(), f.positionAfter());
    }

    private T212Dtos.Dividend dividend(Context ctx, T212DividendPayment d) {
        T212InstrumentInfo info = info(ctx, d.ticker());
        return new T212Dtos.Dividend(d.id(), d.paidAt(), d.ticker(), info.symbol(), name(info), d.quantity(),
                d.amount(), d.grossPerShare(), d.grossPerShareCurrency(), d.type(), dividendOriginal(ctx, d.id()));
    }

    private static T212Dtos.Original dividendOriginal(Context ctx, String id) {
        T212DividendPayment raw = ctx.raw().dividends().get(id);
        if (raw == null || raw.currency() == null) {
            return null;
        }
        return new T212Dtos.Original(raw.currency(), raw.amount(), null, null, null, ctx.dividendRates().get(id));
    }

    /** Stored instrument data, else what the live position says, else the ticker alone. */
    static T212InstrumentInfo info(Context ctx, String ticker) {
        T212InstrumentInfo stored = ctx.data().instruments().get(ticker);
        if (stored != null) {
            return stored;
        }
        T212Live.Position live = ctx.positions() == null ? null : ctx.positions().get(ticker);
        if (live != null) {
            return new T212InstrumentInfo(ticker, live.name(), live.isin(), live.currency(),
                    T212SymbolMapper.map(ticker, live.currency()));
        }
        return new T212InstrumentInfo(ticker, null, null, null, T212SymbolMapper.map(ticker, null));
    }

    static String name(T212InstrumentInfo info) {
        return info.name() != null ? info.name() : info.ticker();
    }

    /**
     * Logo URLs by ticker: Trading 212's own icon when it has one, else for instruments with a mapped symbol the
     * stored profile's logo, else the ticker's Parqet logo.
     */
    Map<String, String> logos(Context ctx, List<String> tickers) {
        Map<String, String> symbols = new java.util.HashMap<>();
        for (String ticker : tickers) {
            String symbol = info(ctx, ticker).symbol();
            if (symbol != null) {
                symbols.put(ticker, symbol);
            }
        }
        Map<String, String> stored = symbols.isEmpty() ? Map.of() : profiles.logos(symbols.values());
        Map<String, String> logos = new java.util.HashMap<>();
        symbols.forEach((ticker, symbol) -> logos.put(ticker, Logos.orParqet(symbol, stored.get(symbol))));
        logos.putAll(t212Logos.urls(tickers));
        return logos;
    }

    /** The money-weighted rate of return in percent, over every deposit and withdrawal; see {@link T212RateOfReturn}. */
    private Double rateOfReturn(java.util.Collection<T212CashTransaction> transactions, String accountCurrency,
            double totalValue) {
        List<T212RateOfReturn.Flow> flows = new java.util.ArrayList<>();
        for (T212CashTransaction t : transactions) {
            if (!t.type().equals("DEPOSIT") && !t.type().equals("WITHDRAW")) {
                continue;
            }
            Double amount = inAccountCurrency(t.amount(), t.currency(), accountCurrency);
            if (amount != null) {
                flows.add(new T212RateOfReturn.Flow(t.at(), amount));
            }
        }
        Double rate = T212RateOfReturn.compute(flows, totalValue, clock.instant());
        return rate == null ? null : round(rate * 100);
    }

    /** Deposits, withdrawals and fees as positive amounts, interest signed; all in the account currency. */
    private record CashTotals(double deposits, double withdrawals, double fees, double interest) {
    }

    /**
     * Totals in the account currency. A transaction in another currency (a USD deposit into a CZK account) is
     * converted at today's rate, so its total is approximate; without a rate it is left out of the totals.
     */
    private CashTotals cashTotals(List<T212CashTransaction> transactions, String accountCurrency) {
        double deposits = 0;
        double withdrawals = 0;
        double fees = 0;
        double interest = 0;
        for (T212CashTransaction t : transactions) {
            Double amount = inAccountCurrency(t.amount(), t.currency(), accountCurrency);
            if (amount == null) {
                continue;
            }
            switch (t.type()) {
                case "DEPOSIT" -> deposits += amount;
                case "WITHDRAW" -> withdrawals -= amount;
                case "FEE" -> fees -= amount; // fees are negative; a refund is positive and lowers the total
                default -> {
                    if (INTEREST.contains(t.type())) {
                        interest += amount;
                    }
                }
            }
        }
        return new CashTotals(deposits, withdrawals, fees, interest);
    }

    private Double inAccountCurrency(double amount, String currency, String accountCurrency) {
        if (currency == null || accountCurrency == null || currency.equalsIgnoreCase(accountCurrency)) {
            return amount;
        }
        Double usd = fx.toUsd(amount, currency);
        Double usdPerUnit = fx.toUsd(1.0, accountCurrency);
        return usd == null || usdPerUnit == null || usdPerUnit == 0 ? null : usd / usdPerUnit;
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }

    /** Opaque trade cursor: the last item's time and id, base64url. */
    record Cursor(long epochMillis, String id) {

        static Cursor of(T212Fill fill) {
            return new Cursor(fill.executedAt().toEpochMilli(), fill.id());
        }

        String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((epochMillis + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String cursor) {
            if (cursor == null || cursor.isBlank()) {
                return null;
            }
            try {
                String text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                int bar = text.indexOf('|');
                return new Cursor(Long.parseLong(text.substring(0, bar)), text.substring(bar + 1));
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "invalid cursor");
            }
        }

        /** True if {@code fill} comes after this cursor in newest-first order. */
        boolean isBefore(T212Fill fill) {
            long at = fill.executedAt().toEpochMilli();
            return at < epochMillis || (at == epochMillis && fill.id().compareTo(id) < 0);
        }
    }
}
