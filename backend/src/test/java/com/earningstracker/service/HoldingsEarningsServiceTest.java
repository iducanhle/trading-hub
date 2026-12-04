package com.earningstracker.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;

import com.earningstracker.cache.TieredCache.Cached;
import com.earningstracker.fx.FxService;
import com.earningstracker.market.EarningsReport;
import com.earningstracker.market.ReportTime;
import com.earningstracker.t212.T212PortfolioService;
import com.earningstracker.web.dto.T212Dtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HoldingsEarningsServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");
    private static final String UID = "uid-1";

    private final T212PortfolioService portfolio = mock(T212PortfolioService.class);
    private final EarningsService earnings = mock(EarningsService.class);
    private final ProfileService profiles = mock(ProfileService.class);
    private final FxService fx = mock(FxService.class);
    private final ExecutorService executor = mock(ExecutorService.class);
    private final HoldingsEarningsService service = new HoldingsEarningsService(portfolio, earnings, profiles, fx,
            executor, Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void setUp() {
        given(profiles.stored(any())).willReturn(Optional.empty());
        // 1 EUR = 1.10 USD, 1 CZK = 0.044 USD: 1000 CZK = 40 EUR.
        given(fx.toUsd(any(), any())).willAnswer(invocation -> {
            double amount = invocation.getArgument(0);
            return switch (invocation.<String>getArgument(1)) {
                case "EUR" -> amount * 1.10;
                case "CZK" -> amount * 0.044;
                default -> null;
            };
        });
        willAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).given(executor).execute(any());
    }

    private static T212Dtos.AllocationItem item(String ticker, String symbol, double value) {
        return new T212Dtos.AllocationItem(ticker, symbol, symbol == null ? ticker : symbol + " Inc.", null, value,
                0, null);
    }

    private static EarningsReport report(String symbol, String date, Double epsActual) {
        return new EarningsReport(symbol, LocalDate.parse(date), ReportTime.AMC, null, 1, 2027, "USD", 1.0, epsActual,
                null, null, true);
    }

    private void holding(T212Dtos.AllocationItem... items) {
        given(portfolio.allocation(UID))
                .willReturn(new T212Dtos.Allocation("EUR", 0, List.of(items), NOW, false));
    }

    @Test
    void leavesOutPositionsWorth1000CzkOrLessAndDoesNotLoadThem() {
        holding(item("AAPL_US_EQ", "AAPL", 1500), item("MSFT_US_EQ", "MSFT", 39), item("NVDA_US_EQ", "NVDA", 41));
        stored("AAPL", NOW, report("AAPL", "2027-01-29", null));
        given(earnings.stored("MSFT")).willReturn(Optional.empty());
        stored("NVDA", NOW, report("NVDA", "2027-02-25", null));

        T212Dtos.HoldingsEarnings result = service.holdingsEarnings(UID);

        assertThat(result.items()).extracting(T212Dtos.HoldingEarnings::symbol).containsExactly("AAPL", "NVDA");
        verify(earnings, never()).reports("MSFT");
    }

    @Test
    void aCzkAccountComparesDirectlyAndAMissingRateKeepsThePosition() {
        given(portfolio.allocation(UID)).willReturn(new T212Dtos.Allocation("CZK", 0,
                List.of(item("AAPL_US_EQ", "AAPL", 1000), item("MSFT_US_EQ", "MSFT", 1001)), NOW, false));
        stored("AAPL", NOW);
        stored("MSFT", NOW);
        assertThat(service.holdingsEarnings(UID).items()).extracting(T212Dtos.HoldingEarnings::symbol)
                .containsExactly("MSFT");

        given(portfolio.allocation(UID)).willReturn(new T212Dtos.Allocation("SEK", 0,
                List.of(item("AAPL_US_EQ", "AAPL", 1)), NOW, false));
        assertThat(service.holdingsEarnings(UID).items()).hasSize(1);
    }

    private void stored(String symbol, Instant fetchedAt, EarningsReport... reports) {
        given(earnings.stored(symbol)).willReturn(Optional.of(new Cached<>(List.of(reports), fetchedAt, false)));
    }

    @Test
    void listsTheNextReportOfEachHeldStockSoonestFirstFromStoredDataOnly() {
        holding(item("AAPL_US_EQ", "AAPL", 1500), item("MSFT_US_EQ", "MSFT", 300), item("NVDA_US_EQ", "NVDA", 9000),
                item("VUSAl_EQ", null, 4000));
        stored("AAPL", NOW, report("AAPL", "2026-10-30", 1.6), report("AAPL", "2027-01-29", null));
        stored("MSFT", NOW, report("MSFT", "2027-01-20", null));
        stored("NVDA", NOW, report("NVDA", "2026-11-19", 0.8));

        T212Dtos.HoldingsEarnings result = service.holdingsEarnings(UID);

        assertThat(result.accountCurrency()).isEqualTo("EUR");
        assertThat(result.items()).extracting(T212Dtos.HoldingEarnings::symbol)
                .containsExactly("MSFT", "AAPL", "NVDA");
        assertThat(result.items().get(1).next().date()).isEqualTo(LocalDate.parse("2027-01-29"));
        assertThat(result.items().get(2).next()).isNull();
        verify(earnings, never()).reports(any());
    }

    @Test
    void loadsMissingAndOldDatelessStocksInTheBackground() {
        holding(item("AAPL_US_EQ", "AAPL", 1500), item("MSFT_US_EQ", "MSFT", 300), item("NVDA_US_EQ", "NVDA", 900));
        given(earnings.stored("AAPL")).willReturn(Optional.empty());
        stored("MSFT", NOW.minus(Duration.ofDays(2)), report("MSFT", "2026-10-20", 1.0));
        stored("NVDA", NOW.minus(Duration.ofHours(2)), report("NVDA", "2026-11-19", 0.8));

        service.holdingsEarnings(UID);

        verify(earnings).reports("AAPL");
        verify(earnings).reports("MSFT");
        verify(earnings, never()).reports("NVDA");
    }
}
