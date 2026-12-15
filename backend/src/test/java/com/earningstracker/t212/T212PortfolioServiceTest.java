package com.earningstracker.t212;

import static com.earningstracker.provider.ProviderTestSupport.JSON;
import static com.earningstracker.provider.ProviderTestSupport.body;
import static com.earningstracker.provider.ProviderTestSupport.fixture;
import static com.earningstracker.provider.ProviderTestSupport.json;
import static com.earningstracker.provider.t212.T212TestSupport.API_KEY;
import static com.earningstracker.provider.t212.T212TestSupport.API_SECRET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.earningstracker.cache.InMemoryDocumentStore;
import com.earningstracker.fx.FxService;
import com.earningstracker.provider.ProviderTestSupport.Routes;
import com.earningstracker.provider.t212.T212Client;
import com.earningstracker.provider.t212.T212Environment;
import com.earningstracker.provider.t212.T212TestSupport;
import com.earningstracker.provider.t212.T212TestSupport.MutableClock;
import com.earningstracker.provider.t212.T212TestSupport.RecordingSleeper;
import com.earningstracker.cache.TieredCache.Cached;
import com.earningstracker.market.Quote;
import com.earningstracker.service.ProfileService;
import com.earningstracker.service.QuoteService;
import com.earningstracker.web.dto.T212Dtos;
import com.earningstracker.web.error.ApiException;
import com.earningstracker.web.error.ErrorCode;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Over the synced fixtures: AAPL bought 10 for 1,656 and sold 5 for 900 (Trading 212 realized 90.50, FX fee 1.35),
 * AZN.L bought for 1,400 (stamp duty ≈ 7.00), an NVDA split, an AAPL dividend of 2.10, a deposit of 5,000, a
 * withdrawal of 200 and 1.20 interest. Live: AAPL open (unrealized −92), account unrealized 400.
 */
class T212PortfolioServiceTest {

    private static final String UID = "uid-1";

    private final MockWebServer server = new MockWebServer();
    private final Routes routes = new Routes();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-10-02T10:00:00Z"));
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private T212ConnectionService connection;
    private T212PortfolioService portfolio;
    private T212SyncService sync;
    private T212SnapshotStore snapshots;
    private T212LiveService live;
    private T212StateStore states;
    private T212Encryption encryption;
    private T212GroupService groups;
    private final QuoteService quotes = mock(QuoteService.class);
    private final FxService fx = mock(FxService.class);

    @BeforeEach
    void start() throws Exception {
        server.setDispatcher(routes);
        server.start();
        T212Properties properties = T212TestSupport.properties(server.url("/").toString().replaceAll("/$", ""));
        routes.on("/api/v0/equity/account/summary", json("t212/account-summary.json"))
                .on("/api/v0/equity/positions", json("t212/positions.json"))
                .on("/api/v0/equity/history/orders", request -> json(request.getUrl().queryParameter("cursor") == null
                        ? "t212/orders-page1.json" : "t212/orders-page2.json"))
                .on("/api/v0/equity/history/dividends", json("t212/dividends.json"))
                .on("/api/v0/equity/history/transactions", json("t212/transactions.json"));
        InMemoryDocumentStore store = new InMemoryDocumentStore();
        encryption = new T212Encryption(properties);
        T212Client client = new T212Client(properties, JSON, clock, new RecordingSleeper(clock));
        states = new T212StateStore(store);
        snapshots = new T212SnapshotStore(store);
        T212DataStore data = new T212DataStore(store);
        T212SyncTracker tracker = new T212SyncTracker();
        connection = new T212ConnectionService(client, new T212CredentialStore(store, encryption, clock), states, data,
                tracker, encryption, properties, clock);
        sync = new T212SyncService(client, connection, states, data, tracker, executor, clock);
        ProfileService profiles = mock(ProfileService.class);
        given(profiles.logos(any())).willReturn(Map.of("AAPL", "https://logos.example/aapl.png"));
        given(quotes.quote("AAPL")).willReturn(new Cached<>(
                Quote.of("AAPL", 170.0, 172.0, "USD", clock.instant()), clock.instant(), false));
        given(fx.toUsd(any(), any())).willAnswer(call -> switch ((String) call.getArgument(1)) {
            case "EUR" -> (Double) call.getArgument(0) * 1.10;
            case "USD" -> call.getArgument(0);
            default -> null;
        });
        live = new T212LiveService(client, connection, properties, clock);
        T212GroupStore groupStore = new T212GroupStore(store);
        portfolio = new T212PortfolioService(connection, data, live,
                new T212PieService(client, connection, clock), profiles, quotes, fx, snapshots,
                new T212Logos(url -> url.equals(T212Logos.url("AAPL_US_EQ"))), groupStore, clock);
        groups = new T212GroupService(portfolio, connection, groupStore, clock);

        connection.connect(UID, new T212Dtos.CredentialsRequest(API_KEY, API_SECRET, T212Environment.DEMO));
        sync.runNow(UID).orElseThrow();
    }

    @AfterEach
    void stop() {
        executor.close();
        server.close();
    }

    private static final String PIE_POSITION = """
            [{ "instrument": { "ticker": "AAPL_US_EQ", "name": "Apple", "currency": "USD" }, "quantity": 10,
               "quantityInPies": 4, "averagePricePaid": 180.0, "currentPrice": 170.0,
               "walletImpact": { "currentValue": 1564.0, "totalCost": 1656.0, "unrealizedProfitLoss": -92.0 } }]
            """;

    @Test
    void holdingsListOpenPositionsWithTheirUnrealizedResult() {
        T212Dtos.HoldingList h = portfolio.holdings(UID);

        assertThat(h.accountCurrency()).isEqualTo("EUR");
        assertThat(h.piesAvailable()).isTrue();
        assertThat(h.items()).singleElement().satisfies(item -> {
            assertThat(item.kind()).isEqualTo("POSITION");
            assertThat(item.position().t212Ticker()).isEqualTo("AAPL_US_EQ");
            assertThat(item.position().symbol()).isEqualTo("AAPL");
            assertThat(item.position().logoUrl()).isEqualTo(T212Logos.url("AAPL_US_EQ"));
            assertThat(item.position().quantity()).isEqualTo(10);
            assertThat(item.position().value()).isEqualTo(1564.0);
            assertThat(item.position().pnl()).isEqualTo(-92.0);
            assertThat(item.position().pnlPct()).isEqualTo(-5.56); // −92 ÷ 1,656
        });
        assertThat(routes.requests("/api/v0/equity/pies")).isEmpty();
    }

    @Test
    void allocationGivesSharesWithoutQuoting() {
        T212Dtos.Allocation a = portfolio.allocation(UID);

        assertThat(a.total()).isEqualTo(1564.0);
        assertThat(a.items()).singleElement().satisfies(item -> {
            assertThat(item.t212Ticker()).isEqualTo("AAPL_US_EQ");
            assertThat(item.value()).isEqualTo(1564.0);
            assertThat(item.weightPct()).isEqualTo(100.0);
        });
        verifyNoInteractions(quotes);
    }

    @Test
    void historyKeepsTheLastPointOfEachDayWithNetDepositsUpToThen() {
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-07-31T10:00:00Z"), 5100));
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-08-02T10:00:00Z"), 4900));
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-08-02T15:00:00Z"), 4950));

        T212Dtos.History all = portfolio.history(UID, T212PortfolioService.HistoryRange.ALL,
                T212PortfolioService.HistoryInterval.D1);

        assertThat(all.range()).isEqualTo("ALL");
        assertThat(all.points()).containsExactly(
                new T212Dtos.HistoryPoint(Instant.parse("2026-07-31T10:00:00Z"), 5100.0, 5000.0, 100.0),
                new T212Dtos.HistoryPoint(Instant.parse("2026-08-02T15:00:00Z"), 4950.0, 4800.0, 150.0));
        assertThat(portfolio.history(UID, T212PortfolioService.HistoryRange.M1,
                T212PortfolioService.HistoryInterval.H1).points()).isEmpty();
    }

    @Test
    void historyIntervalsBucketInPragueTime() {
        // 2026-10-02 in Prague is UTC+2: 06:00Z = 08:00, 07:45Z = 09:45, 08:15Z = 10:15.
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-10-02T06:00:00Z"), 1));
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-10-02T07:45:00Z"), 2));
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-10-02T08:15:00Z"), 3));

        assertThat(portfolio.history(UID, T212PortfolioService.HistoryRange.D1,
                T212PortfolioService.HistoryInterval.H1).points()).extracting(T212Dtos.HistoryPoint::value)
                .containsExactly(1.0, 2.0, 3.0);
        assertThat(portfolio.history(UID, T212PortfolioService.HistoryRange.W1,
                T212PortfolioService.HistoryInterval.H4).points()).extracting(T212Dtos.HistoryPoint::value)
                .containsExactly(3.0); // 08:00–12:00
        assertThat(T212PortfolioService.HistoryRange.D1.offers(T212PortfolioService.HistoryInterval.D1)).isFalse();
        assertThat(T212PortfolioService.HistoryRange.D1.offers(T212PortfolioService.HistoryInterval.M1)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.W1.offers(T212PortfolioService.HistoryInterval.M1)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.M1.offers(T212PortfolioService.HistoryInterval.M1)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.M3.offers(T212PortfolioService.HistoryInterval.M1)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.Y1.offers(T212PortfolioService.HistoryInterval.M1)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.ALL.offers(T212PortfolioService.HistoryInterval.M1)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.D1.offers(T212PortfolioService.HistoryInterval.M5)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.Y1.offers(T212PortfolioService.HistoryInterval.M5)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.Y1.offers(T212PortfolioService.HistoryInterval.MO6)).isTrue();
        assertThat(T212PortfolioService.HistoryRange.Y1.offers(T212PortfolioService.HistoryInterval.Y1)).isFalse();
        assertThat(T212PortfolioService.HistoryRange.M1.offers(T212PortfolioService.HistoryInterval.MO1)).isFalse();
        assertThat(T212PortfolioService.HistoryRange.ALL.offers(T212PortfolioService.HistoryInterval.Y1)).isTrue();
        assertThat(portfolio.history(UID, T212PortfolioService.HistoryRange.ALL,
                T212PortfolioService.HistoryInterval.MO1).points()).extracting(T212Dtos.HistoryPoint::value)
                .containsExactly(3.0);
    }

    @Test
    void closeIntervalKeepsTheValueAtEachUsClose() {
        // November: New York is UTC-5, so the close is 21:00Z. Fri 6th, Mon 9th, Tue 10th.
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-11-06T20:59:00Z"), 1));
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-11-06T21:00:00Z"), 2)); // Friday's close
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-11-07T12:00:00Z"), 3)); // weekend: Monday
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-11-09T20:59:00Z"), 4)); // Monday's close
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-11-10T00:13:00Z"), 5)); // after: Tuesday

        assertThat(portfolio.history(UID, T212PortfolioService.HistoryRange.ALL,
                T212PortfolioService.HistoryInterval.CLOSE).points()).extracting(T212Dtos.HistoryPoint::value)
                .containsExactly(2.0, 4.0, 5.0);
        assertThat(T212PortfolioService.sessionClose(Instant.parse("2026-11-09T21:00:00Z")))
                .isEqualTo(Instant.parse("2026-11-09T21:00:00Z"));
        assertThat(T212PortfolioService.sessionClose(Instant.parse("2026-11-06T21:00:01Z")))
                .isEqualTo(Instant.parse("2026-11-09T21:00:00Z"));
        assertThat(T212PortfolioService.HistoryInterval.parse("close"))
                .contains(T212PortfolioService.HistoryInterval.CLOSE);
        assertThat(T212PortfolioService.HistoryRange.D1.offers(T212PortfolioService.HistoryInterval.CLOSE)).isFalse();
    }

    @Test
    void snapshotJobStoresTheAccountValueAtTheJobTime() {
        Map<String, Object> stats = new com.earningstracker.jobs.T212SnapshotJob(live, snapshots, states, encryption,
                clock).run();

        assertThat(stats).containsEntry("stored", 1).containsEntry("skipped", 0);
        assertThat(portfolio.history(UID, T212PortfolioService.HistoryRange.D1,
                T212PortfolioService.HistoryInterval.M15).points()).singleElement()
                .satisfies(p -> {
                    assertThat(p.at()).isEqualTo(clock.instant());
                    assertThat(p.value()).isEqualTo(10450.25);
                    assertThat(p.profit()).isEqualTo(10450.25 - 4800);
                });
        assertThat(snapshots.points(UID).getFirst().cash()).isEqualTo(950.25);
    }

    @Test
    void snapshotJobDoesNotStoreAnUnchangedValueAgain() {
        var job = new com.earningstracker.jobs.T212SnapshotJob(live, snapshots, states, encryption, clock);
        job.run();

        assertThat(job.run()).containsEntry("stored", 0).containsEntry("unchanged", 1);
        assertThat(snapshots.points(UID)).hasSize(1);
    }

    @Test
    void dayChangesGiveTodaysChangeByTicker() {
        assertThat(portfolio.dayChanges(UID).changes()).containsExactly(entry("AAPL_US_EQ", -1.16)); // 170 after 172
    }

    @Test
    void dayChangesWithAMinimumValueKeepPositionsWorthThatManyDollars() {
        // AAPL is worth 1,564 EUR = 1,720.40 USD.
        assertThat(portfolio.dayChanges(UID, 1720.0).changes()).containsOnlyKeys("AAPL_US_EQ");
        assertThat(portfolio.dayChanges(UID, 1721.0).changes()).isEmpty();
    }

    @Test
    void dayChangesWithAMinimumValueHaveNoLimitOf24() {
        StringBuilder positions = new StringBuilder("[");
        for (char c = 'A'; c <= 'Z'; c++) {
            positions.append(c == 'A' ? "" : ",").append("""
                    {"instrument":{"ticker":"Q%s_US_EQ","name":"Q%s","currency":"USD"},"quantity":1,\
                    "averagePricePaid":10,"currentPrice":10,"walletImpact":{"currency":"EUR","currentValue":%d,\
                    "totalCost":10,"unrealizedProfitLoss":0}}""".formatted(c, c, 100 + c));
        }
        routes.on("/api/v0/equity/positions", body(200, positions.append("]").toString()));
        given(quotes.quote(org.mockito.ArgumentMatchers.startsWith("Q"))).willAnswer(call -> new Cached<>(
                Quote.of(call.getArgument(0), 11.0, 10.0, "USD", clock.instant()), clock.instant(), false));

        assertThat(portfolio.dayChanges(UID).changes()).hasSize(24);
        assertThat(portfolio.dayChanges(UID, 5.0).changes()).hasSize(26);
        // QA_US_EQ is the smallest: 165 EUR = 181.50 USD.
        assertThat(portfolio.dayChanges(UID, 182.0).changes()).hasSize(25).doesNotContainKey("QA_US_EQ");
    }

    @Test
    void dayChangesLeaveOutAStaleQuote() {
        Instant lastTrade = clock.instant().minus(java.time.Duration.ofDays(30));
        given(quotes.quote("AAPL")).willReturn(new Cached<>(Quote.of("AAPL", 172.0, 172.0, "USD", lastTrade),
                clock.instant(), false));

        assertThat(portfolio.dayChanges(UID).changes()).isEmpty();
    }

    @Test
    void dayChangesLeaveOutAFailedQuote() {
        given(quotes.quote("AAPL")).willThrow(new IllegalStateException("down"));

        assertThat(portfolio.dayChanges(UID).changes()).isEmpty();
    }

    @Test
    void holdingsSplitAPositionBetweenAPieAndTheRest() {
        routes.on("/api/v0/equity/positions", body(200, PIE_POSITION))
                .on("/api/v0/equity/pies", body(200, """
                        [{ "id": 7, "cash": 3.5, "result": { "priceAvgValue": 650.0, "priceAvgInvestedValue": 600.0,
                           "priceAvgResult": 50.0, "priceAvgResultCoef": 0.08333 } }]
                        """))
                .on("/api/v0/equity/pies/7", body(200, """
                        { "settings": { "id": 7, "name": "Tech" },
                          "instruments": [{ "ticker": "AAPL_US_EQ", "ownedQuantity": 4,
                            "result": { "priceAvgValue": 650.0, "priceAvgResult": 50.0,
                                        "priceAvgResultCoef": 0.08333 } }] }
                        """));

        T212Dtos.HoldingList h = portfolio.holdings(UID);

        assertThat(h.piesAvailable()).isTrue();
        assertThat(h.items()).extracting(T212Dtos.Holding::kind).containsExactly("POSITION", "PIE");
        T212Dtos.HoldingPosition outside = h.items().getFirst().position();
        assertThat(outside.quantity()).isEqualTo(6);
        assertThat(outside.value()).isEqualTo(938.4); // 6 of 10 shares
        assertThat(outside.pnl()).isEqualTo(-55.2);
        T212Dtos.Pie pie = h.items().get(1).pie();
        assertThat(pie.id()).isEqualTo(7L);
        assertThat(pie.name()).isEqualTo("Tech");
        assertThat(pie.value()).isEqualTo(653.5); // 650 invested + 3.5 uninvested cash, as Trading 212 shows it
        assertThat(pie.pnl()).isEqualTo(50.0);
        assertThat(pie.pnlPct()).isEqualTo(8.33);
        assertThat(pie.positions()).singleElement().satisfies(p -> {
            assertThat(p.name()).isEqualTo("Apple");
            assertThat(p.quantity()).isEqualTo(4);
            assertThat(p.value()).isEqualTo(650.0);
        });

        portfolio.holdings(UID);
        assertThat(routes.requests("/api/v0/equity/pies/7")).hasSize(1); // reused, not fetched again
    }

    @Test
    void holdingsGroupThePiePartWhenPiesCannotBeRead() {
        routes.on("/api/v0/equity/positions", body(200, PIE_POSITION))
                .on("/api/v0/equity/pies", body(403, "{}"));

        T212Dtos.HoldingList h = portfolio.holdings(UID);

        assertThat(h.piesAvailable()).isFalse();
        T212Dtos.Pie pie = h.items().get(1).pie();
        assertThat(pie.id()).isNull();
        assertThat(pie.name()).isNull();
        assertThat(pie.value()).isEqualTo(625.6); // 4 of 10 shares
        assertThat(pie.pnl()).isEqualTo(-36.8);
        assertThat(pie.positions()).singleElement().extracting(T212Dtos.HoldingPosition::quantity).isEqualTo(4.0);
        assertThat(connection.status(UID).credentialsValid()).isTrue(); // a pie failure is not a bad key
    }

    @Test
    void allTimeSummaryAddsUnrealizedAndAPercentage() {
        T212Dtos.Summary s = portfolio.summary(UID, T212Period.ALL_TIME);

        assertThat(s.accountCurrency()).isEqualTo("EUR");
        assertThat(s.totalValue()).isEqualTo(10450.25);
        assertThat(s.cash()).isEqualTo(950.25);
        assertThat(s.invested()).isEqualTo(9100.0);
        assertThat(s.realizedPnl()).isEqualTo(90.5);
        assertThat(s.dividends()).isEqualTo(2.1);
        assertThat(s.fees()).isEqualTo(8.35);
        assertThat(s.unrealizedPnl()).isEqualTo(400.0);
        assertThat(s.includesUnrealized()).isTrue();
        assertThat(s.totalPnl()).isEqualTo(484.25); // 90.50 + 2.10 − 8.35 + 400
        assertThat(s.totalPnlPct()).isEqualTo(15.85); // ÷ 3,056 bought
        assertThat(s.rateOfReturnPct()).isEqualTo(113.99); // 5,000 in March, 200 out in August, 10,450.25 now
        assertThat(s.deposits()).isEqualTo(5000);
        assertThat(s.withdrawals()).isEqualTo(200);
        assertThat(s.netDeposits()).isEqualTo(4800);
        assertThat(s.interest()).isEqualTo(1.2);
        assertThat(s.tradeCount()).isEqualTo(3);
        assertThat(s.best().t212Ticker()).isEqualTo("NVDA_US_EQ"); // 0
        assertThat(s.worst().t212Ticker()).isEqualTo("AZNl_EQ"); // −7
        assertThat(s.stale()).isFalse();
        assertThat(s.syncState()).isEqualTo("IDLE");
        assertThat(s.asOf()).isEqualTo(clock.instant());
        assertThat(s.todayPnl()).isNull(); // no stored value from before today
        assertThat(s.todayPnlPct()).isNull();
    }

    @Test
    void todayComparesTheLiveValueWithTheLastStoredValueAtThePreviousUsClose() {
        // Now is Friday 2026-10-02 10:00Z, so the previous close is Thursday 16:00 New York = 20:00Z.
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-10-01T19:00:00Z"), 10000));
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-10-01T21:59:00Z"), 10200)); // after hours
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-10-02T06:00:00Z"), 10300));

        T212Dtos.Summary s = portfolio.summary(UID, T212Period.ALL_TIME);

        assertThat(s.todayPnl()).isEqualTo(450.25); // 10,450.25 − 10,000
        assertThat(s.todayPnlPct()).isEqualTo(4.5);
    }

    @Test
    void thePreviousCloseIsTheUsCloseOfTheTradingDayBefore() {
        // Tuesday afternoon in Prague: Monday's close (EST, 21:00Z).
        assertThat(T212PortfolioService.previousClose(Instant.parse("2026-11-03T16:00:00Z")))
                .isEqualTo(Instant.parse("2026-11-02T21:00:00Z"));
        // Tuesday evening after the close: still Monday's. After Prague midnight (still Tuesday in New York):
        // Tuesday's, so today starts from the last close.
        assertThat(T212PortfolioService.previousClose(Instant.parse("2026-11-03T22:30:00Z")))
                .isEqualTo(Instant.parse("2026-11-02T21:00:00Z"));
        assertThat(T212PortfolioService.previousClose(Instant.parse("2026-11-03T23:30:00Z")))
                .isEqualTo(Instant.parse("2026-11-03T21:00:00Z"));
        // Monday morning: Friday's. Saturday and Sunday: Thursday's (the change of Friday).
        assertThat(T212PortfolioService.previousClose(Instant.parse("2026-11-02T08:00:00Z")))
                .isEqualTo(Instant.parse("2026-10-30T20:00:00Z"));
        assertThat(T212PortfolioService.previousClose(Instant.parse("2026-10-31T12:00:00Z")))
                .isEqualTo(Instant.parse("2026-10-29T20:00:00Z"));
        // Monday 04:00 in Prague (Sunday in New York): Monday already, so Friday's.
        assertThat(T212PortfolioService.previousClose(Instant.parse("2026-11-02T03:00:00Z")))
                .isEqualTo(Instant.parse("2026-10-30T20:00:00Z"));
    }

    @Test
    void aWithdrawalCountsFromWhenItLeftTheCashNotWhenItWasProcessed() {
        // The 200 withdrawal is processed on 2026-08-01 12:00Z, but the cash fell by 200 on 31 July.
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-07-30T10:00:00Z"), 5100, 1000.0));
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-07-31T09:00:00Z"), 4900, 800.0));

        assertThat(portfolio.history(UID, T212PortfolioService.HistoryRange.ALL,
                T212PortfolioService.HistoryInterval.D1).points()).containsExactly(
                new T212Dtos.HistoryPoint(Instant.parse("2026-07-30T10:00:00Z"), 5100.0, 5000.0, 100.0),
                new T212Dtos.HistoryPoint(Instant.parse("2026-07-31T09:00:00Z"), 4900.0, 4800.0, 100.0));
        // The base value already lacks the 200, so it is not added back.
        assertThat(portfolio.summary(UID, T212Period.ALL_TIME).todayPnl()).isEqualTo(5550.25); // 10,450.25 − 4,900
    }

    @Test
    void todayLeavesOutDepositsAndWithdrawalsSinceTheBaseValue() {
        snapshots.add(UID, new T212SnapshotStore.Point(Instant.parse("2026-07-31T10:00:00Z"), 5100));

        T212Dtos.Summary s = portfolio.summary(UID, T212Period.ALL_TIME);

        assertThat(s.todayPnl()).isEqualTo(5550.25); // 10,450.25 − 5,100 + the 200 withdrawn in August
    }

    @Test
    void aPeriodSummaryLeavesUnrealizedOutAndHasNoPercentage() {
        T212Dtos.Summary s = portfolio.summary(UID, T212Period.of(LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 9, 30), "Europe/Prague"));

        assertThat(s.from()).isEqualTo(LocalDate.of(2026, 9, 1));
        assertThat(s.tz()).isEqualTo("Europe/Prague");
        assertThat(s.realizedPnl()).isEqualTo(90.5);
        assertThat(s.fees()).isEqualTo(1.35);
        assertThat(s.dividends()).isZero();
        assertThat(s.interest()).isEqualTo(1.2);
        assertThat(s.unrealizedPnl()).isEqualTo(400.0); // shown, as of now
        assertThat(s.includesUnrealized()).isFalse();
        assertThat(s.totalPnl()).isEqualTo(89.15);
        assertThat(s.totalPnlPct()).isNull();
        assertThat(s.rateOfReturnPct()).isNull();
        assertThat(s.best().t212Ticker()).isEqualTo("AAPL_US_EQ");
        assertThat(s.worst()).isNull(); // only one instrument in the period
    }

    @Test
    void instrumentsCarryLiveValuesSymbolsAndLogos() {
        T212Dtos.InstrumentList list = portfolio.instruments(UID, T212Period.ALL_TIME,
                T212PortfolioService.StatusFilter.ALL);

        assertThat(list.items()).extracting(T212Dtos.Instrument::t212Ticker)
                .containsExactly("NVDA_US_EQ", "AAPL_US_EQ", "AZNl_EQ"); // by total P/L, highest first
        T212Dtos.Instrument aapl = list.items().get(1);
        assertThat(aapl.symbol()).isEqualTo("AAPL");
        assertThat(aapl.name()).isEqualTo("Apple");
        assertThat(aapl.logoUrl()).isEqualTo(T212Logos.url("AAPL_US_EQ"));
        assertThat(aapl.status()).isEqualTo("OPEN");
        assertThat(aapl.quantity()).isEqualTo(10);
        assertThat(aapl.averageCost()).isEqualTo(180.0);
        assertThat(aapl.currentPrice()).isEqualTo(170.0);
        assertThat(aapl.unrealizedPnl()).isEqualTo(-92.0);
        assertThat(aapl.totalPnl()).isEqualTo(-0.75); // 90.50 + 2.10 − 1.35 − 92
        assertThat(aapl.totalPnlPct()).isEqualTo(-0.05);
        assertThat(aapl.instrumentCurrency()).isEqualTo("USD");

        T212Dtos.Instrument azn = list.items().get(2);
        assertThat(azn.symbol()).isEqualTo("AZN.L");
        assertThat(azn.instrumentCurrency()).isEqualTo("GBP");
        assertThat(azn.logoUrl()).isEqualTo("https://assets.parqet.com/logos/symbol/AZN.L?format=png&size=128");
        assertThat(azn.status()).isEqualTo("CLOSED"); // not among the live positions
        assertThat(azn.averageCost()).isNull();

        assertThat(portfolio.instruments(UID, T212Period.ALL_TIME, T212PortfolioService.StatusFilter.OPEN).items())
                .extracting(T212Dtos.Instrument::t212Ticker).containsExactly("AAPL_US_EQ");
        assertThat(portfolio.instruments(UID, T212Period.of(LocalDate.of(2026, 9, 1), null, "UTC"),
                T212PortfolioService.StatusFilter.ALL).items()).extracting(T212Dtos.Instrument::t212Ticker)
                .containsExactly("AAPL_US_EQ");
    }

    @Test
    void instrumentDetailHasTheTimelineWithPositions() {
        T212Dtos.InstrumentDetail detail = portfolio.instrument(UID, "AAPL_US_EQ");

        assertThat(detail.trades()).extracting(T212Dtos.DetailTrade::side, T212Dtos.DetailTrade::positionAfter)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("SELL", 5.0),
                        org.assertj.core.groups.Tuple.tuple("BUY", 10.0));
        assertThat(detail.trades().getFirst().realizedPnl()).isEqualTo(90.5);
        assertThat(detail.dividends()).extracting(T212Dtos.Dividend::id).containsExactly("div-1");
        assertThat(detail.instrument().firstTradeAt()).isEqualTo(Instant.parse("2026-03-02T15:31:00Z"));

        assertThatThrownBy(() -> portfolio.instrument(UID, "TSLA_US_EQ")).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    void tradesPageNewestFirstWithACursor() {
        T212Dtos.TradePage first = portfolio.trades(UID, T212Period.ALL_TIME, null, Set.of(), null, 2);
        assertThat(first.items()).extracting(T212Dtos.Trade::id).containsExactly("1003-2003", "1001-2001");
        assertThat(first.nextCursor()).isNotNull();

        T212Dtos.TradePage second = portfolio.trades(UID, T212Period.ALL_TIME, null, Set.of(), first.nextCursor(), 2);
        assertThat(second.items()).extracting(T212Dtos.Trade::id).containsExactly("900-901", "1000-2000");
        assertThat(second.nextCursor()).isNull();

        assertThat(portfolio.trades(UID, T212Period.ALL_TIME, T212PortfolioService.SideFilter.SELL, Set.of(), null, 50)
                .items()).extracting(T212Dtos.Trade::id).containsExactly("1003-2003");
        assertThat(portfolio.trades(UID, T212Period.ALL_TIME, null, Set.of("AZNl_EQ"), null, 50).items())
                .singleElement().satisfies(t -> {
                    assertThat(t.price()).isEqualTo(120.0);
                    assertThat(t.priceCurrency()).isEqualTo("GBP");
                    assertThat(t.realizedPnl()).isNull();
                });
        assertThatThrownBy(() -> portfolio.trades(UID, T212Period.ALL_TIME, null, Set.of(), "%%%", 2))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void dividendsAndTransactionsWithTotals() {
        T212Dtos.DividendList dividends = portfolio.dividends(UID, T212Period.ALL_TIME, null);
        assertThat(dividends.total()).isEqualTo(2.1);
        assertThat(dividends.items().getFirst().symbol()).isEqualTo("AAPL");

        T212Dtos.TransactionList transactions = portfolio.transactions(UID, T212Period.ALL_TIME, "DEPOSIT");
        assertThat(transactions.items()).extracting(T212Dtos.Transaction::id).containsExactly("tx-1");
        assertThat(transactions.totals()).isEqualTo(new T212Dtos.TransactionTotals(5000, 200, 0, 1.2));
    }

    @Test
    void whenTrading212IsDownStoredDataIsServedWithoutLiveValues() {
        routes.on("/api/v0/equity/account/summary", body(503, "{}"));

        T212Dtos.Summary none = portfolio.summary(UID, T212Period.ALL_TIME);
        assertThat(none.stale()).isTrue();
        assertThat(none.totalValue()).isNull();
        assertThat(none.unrealizedPnl()).isNull();
        assertThat(none.includesUnrealized()).isFalse();
        assertThat(none.realizedPnl()).isEqualTo(90.5);
        assertThat(none.totalPnl()).isEqualTo(84.25); // without unrealized
        // Without positions, "open" follows the history: AAPL and AZN still held, NVDA from the split
        assertThat(portfolio.instruments(UID, T212Period.ALL_TIME, T212PortfolioService.StatusFilter.OPEN).items())
                .hasSize(3);

        routes.on("/api/v0/equity/account/summary", json("t212/account-summary.json"));
        clock.advance(Duration.ofMinutes(5));
        assertThat(portfolio.summary(UID, T212Period.ALL_TIME).stale()).isFalse();

        routes.on("/api/v0/equity/account/summary", body(503, "{}"));
        clock.advance(Duration.ofMinutes(5)); // past the live cache
        T212Dtos.Summary stale = portfolio.summary(UID, T212Period.ALL_TIME);
        assertThat(stale.stale()).isTrue();
        assertThat(stale.unrealizedPnl()).isEqualTo(400.0); // the last good copy
    }

    @Test
    void foreignCurrencyTransactionsAreConvertedForTheTotals() {
        routes.on("/api/v0/equity/history/transactions", body(200, fixture("t212/transactions.json").replace(
                "\"items\": [", "\"items\": [ { \"reference\": \"tx-usd\", \"type\": \"DEPOSIT\", \"amount\": 110, "
                        + "\"currency\": \"USD\", \"dateTime\": \"2026-09-30T12:00:00Z\" },")));
        sync.runNow(UID).orElseThrow();

        T212Dtos.TransactionList list = portfolio.transactions(UID, T212Period.ALL_TIME, null);
        assertThat(list.totals().deposits()).isEqualTo(5100); // 110 USD = 100 EUR at 1.10
        assertThat(list.items().getFirst().currency()).isEqualTo("USD"); // the item keeps its own currency
        assertThat(portfolio.summary(UID, T212Period.ALL_TIME).netDeposits()).isEqualTo(4900);
    }

    @Test
    void tradesSettledInAnotherCurrencyAreConvertedAtTheRateOfTheirDay() {
        routes.on("/api/v0/equity/history/orders", request -> request.getUrl().queryParameter("cursor") == null
                ? body(200, fixture("t212/orders-page1.json").replace("\"currency\": \"EUR\", \"fxRate\": 0.9",
                        "\"currency\": \"USD\", \"fxRate\": 1"))
                : json("t212/orders-page2.json"));
        given(fx.rateOn("USD", "EUR", LocalDate.of(2026, 9, 20))).willReturn(0.8);
        sync.runNow(UID).orElseThrow(); // the stored fill is rewritten with its currency

        T212Dtos.Trade sell = portfolio.trades(UID, T212Period.ALL_TIME, T212PortfolioService.SideFilter.SELL,
                Set.of(), null, 50).items().getFirst();
        assertThat(sell.value()).isCloseTo(720.0, within(1e-9)); // 900 USD at 0.8
        assertThat(sell.realizedPnl()).isEqualTo(72.4); // 90.5 USD
        assertThat(sell.original()).isEqualTo(new T212Dtos.Original("USD", 900.0, 1.35, 0.0, 90.5, 0.8));
        assertThat(portfolio.summary(UID, T212Period.ALL_TIME).realizedPnl()).isEqualTo(72.4);
        assertThat(portfolio.trades(UID, T212Period.ALL_TIME, T212PortfolioService.SideFilter.BUY, Set.of(), null, 50)
                .items()).allSatisfy(t -> assertThat(t.original()).isNull());
    }

    @Test
    void notConnectedIs409() {
        assertThatThrownBy(() -> portfolio.summary("someone-else", T212Period.ALL_TIME))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.T212_NOT_CONNECTED));
    }

    // ---- groups ----

    @Test
    void aGroupHoldsItsSharesAtItsOwnAveragePrice() {
        T212Dtos.Group created = groups.create(UID, "  Long term ");
        assertThat(created.name()).isEqualTo("Long term");
        assertThat(created.value()).isZero();
        assertThat(created.holdings()).isEmpty();

        groups.assign(UID, java.util.List.of("1000-2000", "1003-2003"), created.id());

        T212Dtos.GroupList list = groups.list(UID);
        T212Dtos.Group group = list.items().getFirst();
        assertThat(group.tradeCount()).isEqualTo(2);
        assertThat(group.bought()).isEqualTo(1656.0);
        assertThat(group.sold()).isEqualTo(900.0);
        // Average 165.60; the sell's proceeds before the 1.35 fee are 901.35, its cost 5 × 165.60 = 828.
        assertThat(group.realizedPnl()).isEqualTo(73.35);
        assertThat(group.fees()).isEqualTo(1.35);
        assertThat(group.invested()).isEqualTo(828.0);
        // Live: 10 shares worth 1,564, so 156.40 each.
        assertThat(group.value()).isEqualTo(782.0);
        assertThat(group.unrealizedPnl()).isEqualTo(-46.0);
        assertThat(group.totalPnl()).isEqualTo(26.0);
        assertThat(group.totalPnlPct()).isEqualTo(1.57);
        assertThat(group.holdings()).singleElement().satisfies(h -> {
            assertThat(h.t212Ticker()).isEqualTo("AAPL_US_EQ");
            assertThat(h.quantity()).isEqualTo(5.0);
            assertThat(h.unrealizedPnlPct()).isEqualTo(-5.56);
            assertThat(h.logoUrl()).isNotNull();
        });
        // The other 5 live shares are in no group, at the position's average cost.
        assertThat(list.ungrouped().value()).isEqualTo(782.0);
        assertThat(list.ungrouped().holdings()).singleElement().satisfies(h -> {
            assertThat(h.quantity()).isEqualTo(5.0);
            assertThat(h.invested()).isEqualTo(828.0);
        });

        T212Dtos.GroupDetail detail = groups.detail(UID, created.id());
        assertThat(detail.trades()).extracting(T212Dtos.GroupTrade::id).containsExactly("1003-2003", "1000-2000");
        assertThat(detail.trades().getFirst().groupRealizedPnl()).isEqualTo(73.35);
        assertThat(detail.trades().getFirst().realizedPnl()).isEqualTo(90.5);
        assertThat(portfolio.trades(UID, T212Period.ALL_TIME, null, Set.of(), null, 10).items())
                .extracting(T212Dtos.Trade::groupId).containsExactly(created.id(), null, null, created.id());
    }

    @Test
    void assigningMovesATradeAndNullTakesItOut() {
        String a = groups.create(UID, "A").id();
        String b = groups.create(UID, "B").id();
        groups.assign(UID, java.util.List.of("1000-2000"), a);
        groups.assign(UID, java.util.List.of("1000-2000"), b);
        assertThat(groups.detail(UID, a).group().tradeCount()).isZero();
        assertThat(groups.detail(UID, b).group().tradeCount()).isEqualTo(1);

        groups.assign(UID, java.util.List.of("1000-2000"), null);
        assertThat(groups.detail(UID, b).group().tradeCount()).isZero();
    }

    @Test
    void aSellWithoutItsBuysIsAllowedAndReported() {
        String id = groups.create(UID, "Swing").id();
        groups.assign(UID, java.util.List.of("1003-2003"), id);

        T212Dtos.GroupDetail detail = groups.detail(UID, id);
        assertThat(detail.group().oversold()).singleElement().satisfies(o -> {
            assertThat(o.t212Ticker()).isEqualTo("AAPL_US_EQ");
            assertThat(o.name()).isEqualTo("Apple");
            assertThat(o.missing()).isEqualTo(5.0);
        });
        assertThat(detail.trades()).singleElement().satisfies(t -> {
            assertThat(t.oversold()).isTrue();
            // No shares with a cost in the group yet: Trading 212's own result counts.
            assertThat(t.groupRealizedPnl()).isEqualTo(90.5);
        });

        groups.assign(UID, java.util.List.of("1000-2000"), id);
        detail = groups.detail(UID, id);
        assertThat(detail.group().oversold()).isEmpty();
        assertThat(detail.trades()).noneMatch(T212Dtos.GroupTrade::oversold);
        assertThat(detail.group().realizedPnl()).isEqualTo(73.35);
    }

    @Test
    void onlyKnownTradesCanBeAssigned() {
        String id = groups.create(UID, "G").id();
        assertThatThrownBy(() -> groups.assign(UID, java.util.List.of("900-901"), id))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.BAD_REQUEST));
        assertThatThrownBy(() -> groups.assign(UID, java.util.List.of("nope"), id))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.BAD_REQUEST));
        assertThatThrownBy(() -> groups.assign(UID, java.util.List.of("1000-2000"), "missing"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    void groupsCanBeRenamedAndDeleted() {
        String id = groups.create(UID, "Old").id();
        groups.assign(UID, java.util.List.of("1000-2000"), id);
        assertThat(groups.rename(UID, id, "New").name()).isEqualTo("New");
        assertThatThrownBy(() -> groups.rename(UID, id, " "))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.BAD_REQUEST));
        assertThatThrownBy(() -> groups.create(UID, "x".repeat(41))).isInstanceOf(ApiException.class);

        // A group with trades cannot be deleted; once they are taken out, it can.
        assertThatThrownBy(() -> groups.delete(UID, id))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.T212_GROUP_NOT_EMPTY));
        assertThat(groups.list(UID).items()).hasSize(1);
        groups.assign(UID, java.util.List.of("1000-2000"), null);

        groups.delete(UID, id);
        assertThat(groups.list(UID).items()).isEmpty();
        assertThat(portfolio.trades(UID, T212Period.ALL_TIME, null, Set.of(), null, 10).items())
                .extracting(T212Dtos.Trade::groupId).containsOnlyNulls();
        assertThatThrownBy(() -> groups.delete(UID, id))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    void groupsWithoutLiveValuesKeepTheStoredFigures() {
        String id = groups.create(UID, "G").id();
        groups.assign(UID, java.util.List.of("1000-2000"), id);
        routes.on("/api/v0/equity/account/summary", body(503, "{}"));
        live.forget(UID);

        T212Dtos.GroupList list = groups.list(UID);
        assertThat(list.stale()).isTrue();
        assertThat(list.items().getFirst().invested()).isEqualTo(1656.0);
        assertThat(list.items().getFirst().value()).isNull();
        assertThat(list.items().getFirst().unrealizedPnl()).isNull();
        assertThat(list.ungrouped().value()).isNull();
    }
}
