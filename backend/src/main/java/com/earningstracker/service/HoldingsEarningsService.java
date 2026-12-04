package com.earningstracker.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

import com.earningstracker.cache.TieredCache.Cached;
import com.earningstracker.fx.FxService;
import com.earningstracker.market.EarningsReport;
import com.earningstracker.market.Symbols;
import com.earningstracker.t212.T212PortfolioService;
import com.earningstracker.web.dto.T212Dtos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The next earnings report of every stock held now on Trading 212, in one response. Positions worth
 * {@value #MIN_VALUE} {@value #MIN_VALUE_CURRENCY} or less are left out (converted from the account currency; kept
 * when no rate is available). Like the followed list it reads
 * stored earnings only, so the request never waits for (or gets rate limited by) the providers. Held stocks whose
 * earnings were never loaded, or that have no upcoming date and were last loaded over a day ago, are loaded in the
 * background one after another, so they show up on a later request.
 */
@Service
public class HoldingsEarningsService {

    /** Matches the earnings cache's own refresh age. */
    static final Duration REFRESH_AFTER = Duration.ofDays(1);
    /** Positions worth this much or less are too small to list. */
    static final double MIN_VALUE = 1000;
    static final String MIN_VALUE_CURRENCY = "CZK";
    private static final Logger log = LoggerFactory.getLogger(HoldingsEarningsService.class);

    private final T212PortfolioService portfolio;
    private final EarningsService earnings;
    private final ProfileService profiles;
    private final FxService fx;
    private final ExecutorService executor;
    private final Clock clock;
    /** Users with a background load running: one at a time each. */
    private final Set<String> loading = ConcurrentHashMap.newKeySet();

    public HoldingsEarningsService(T212PortfolioService portfolio, EarningsService earnings, ProfileService profiles,
            FxService fx, ExecutorService executor, Clock clock) {
        this.portfolio = portfolio;
        this.earnings = earnings;
        this.profiles = profiles;
        this.fx = fx;
        this.executor = executor;
        this.clock = clock;
    }

    public T212Dtos.HoldingsEarnings holdingsEarnings(String uid) {
        T212Dtos.Allocation allocation = portfolio.allocation(uid);
        List<T212Dtos.HoldingEarnings> items = new ArrayList<>();
        List<String> toLoad = new ArrayList<>();
        for (T212Dtos.AllocationItem item : allocation.items()) {
            String symbol = item.symbol();
            if (symbol == null) {
                continue; // not mapped to a stock: no earnings to look up
            }
            if (isSmall(item.value(), allocation.accountCurrency())) {
                continue;
            }
            LocalDate today = LocalDate.now(clock.withZone(Symbols.sessionExchange(symbol).zone()));
            Optional<Cached<List<EarningsReport>>> stored = earnings.stored(symbol);
            Optional<EarningsReport> next = stored.flatMap(s -> s.value().stream()
                    .filter(r -> r.date() != null && !r.date().isBefore(today) && r.epsActual() == null)
                    .min(Comparator.comparing(EarningsReport::date)));
            if (stored.isEmpty() || (next.isEmpty() && isOld(stored.get().fetchedAt()))) {
                toLoad.add(symbol);
            }
            Optional<StockProfile> profile = profiles.stored(symbol);
            items.add(new T212Dtos.HoldingEarnings(item.t212Ticker(), symbol, item.name(), item.logoUrl(), item.value(),
                    next.map(r -> DtoMapper.event(symbol, item.name(),
                            profile.map(p -> p.exchange().displayName()).orElse(null),
                            item.logoUrl() != null ? item.logoUrl() : profile.map(StockProfile::logoUrl).orElse(null),
                            profile.map(StockProfile::marketCapUsd).orElse(null), r)).orElse(null)));
        }
        items.sort(Comparator
                .comparing((T212Dtos.HoldingEarnings h) -> h.next() == null ? null : h.next().date(),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(T212Dtos.HoldingEarnings::value, Comparator.reverseOrder()));
        loadInBackground(uid, toLoad);
        return new T212Dtos.HoldingsEarnings(allocation.accountCurrency(), items, allocation.asOf(),
                allocation.stale());
    }

    /** Whether a value in {@code currency} is {@value #MIN_VALUE} {@value #MIN_VALUE_CURRENCY} or less. */
    private boolean isSmall(double value, String currency) {
        if (MIN_VALUE_CURRENCY.equals(currency)) {
            return value <= MIN_VALUE;
        }
        Double usd = fx.toUsd(value, currency);
        Double usdPerUnit = fx.toUsd(1.0, MIN_VALUE_CURRENCY);
        return usd != null && usdPerUnit != null && usdPerUnit > 0 && usd / usdPerUnit <= MIN_VALUE;
    }

    private boolean isOld(Instant fetchedAt) {
        return fetchedAt == null || fetchedAt.isBefore(clock.instant().minus(REFRESH_AFTER));
    }

    /** One symbol after another, so a large portfolio doesn't hit the providers' rate limits all at once. */
    private void loadInBackground(String uid, List<String> symbols) {
        if (symbols.isEmpty() || !loading.add(uid)) {
            return;
        }
        executor.execute(() -> {
            try {
                for (String symbol : symbols) {
                    try {
                        earnings.reports(symbol);
                    } catch (RuntimeException e) {
                        log.info("Background earnings load for {} failed: {}", symbol, e.getMessage());
                    }
                }
            } finally {
                loading.remove(uid);
            }
        });
    }
}
