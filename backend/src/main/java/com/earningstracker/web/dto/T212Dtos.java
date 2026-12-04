package com.earningstracker.web.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.earningstracker.provider.t212.T212Environment;

/** Trading 212 response and request bodies, named as in docs/CONTRACT.md. */
public final class T212Dtos {

    private T212Dtos() {
    }

    public record Error(String code, String message) {
    }

    public record Status(boolean connected, T212Environment environment, String keyHint, String accountCurrency,
            Boolean credentialsValid, Instant connectedAt, String syncState, Instant syncStartedAt,
            Instant lastSyncAt, Error lastError, String serverIpHint) {
    }

    public record InstrumentRef(String t212Ticker, String symbol, String name, String logoUrl, double totalPnl) {
    }

    public record Summary(LocalDate from, LocalDate to, String tz, String accountCurrency, Double totalValue,
            Double cash, Double invested, Double currentValue, Double unrealizedPnl, double realizedPnl,
            double dividends, double fees, double interest, double deposits, double withdrawals, double netDeposits,
            int tradeCount, double totalPnl, boolean includesUnrealized, Double totalPnlPct, Double rateOfReturnPct,
            Double todayPnl, Double todayPnlPct, InstrumentRef best, InstrumentRef worst, String syncState,
            Instant lastSyncAt, Instant asOf, boolean stale) {
    }

    public record Amounts(double quantity, double value) {
    }

    public record Instrument(String t212Ticker, String symbol, String name, String isin, String logoUrl,
            String instrumentCurrency, String status, double quantity, Double averageCost, Double currentPrice,
            Double value, Double costBasis, Amounts bought, Amounts sold, double realizedPnl, double dividends,
            double fees, Double unrealizedPnl, double totalPnl, Double totalPnlPct, int tradeCount,
            Instant firstTradeAt, Instant lastTradeAt) {
    }

    public record InstrumentList(LocalDate from, LocalDate to, String tz, String accountCurrency,
            List<Instrument> items, Instant asOf, boolean stale) {
    }

    /** An open position, or the part of it outside pies, or one instrument of a pie. */
    public record HoldingPosition(String t212Ticker, String symbol, String name, String logoUrl, double quantity,
            Double value, Double pnl, Double pnlPct) {
    }

    /** {@code id} and {@code name} are null when the pies could not be read and the positions were grouped. */
    public record Pie(Long id, String name, Double value, Double pnl, Double pnlPct, List<HoldingPosition> positions) {
    }

    /** {@code kind} PIE carries {@code pie}, POSITION carries {@code position}. */
    public record Holding(String kind, Pie pie, HoldingPosition position) {
    }

    /** One instrument held now (inside and outside pies together). */
    public record AllocationItem(String t212Ticker, String symbol, String name, String logoUrl, double value,
            double weightPct, Double pnlPct) {
    }

    public record Allocation(String accountCurrency, double total, List<AllocationItem> items, Instant asOf,
            boolean stale) {
    }

    /** One instrument held now with its next earnings report ({@code next} null when none is known yet). */
    public record HoldingEarnings(String t212Ticker, String symbol, String name, String logoUrl, double value,
            Dtos.EarningsEvent next) {
    }

    /** Items with a report first (soonest first), then those without one; each group by value, largest first. */
    public record HoldingsEarnings(String accountCurrency, List<HoldingEarnings> items, Instant asOf,
            boolean stale) {
    }

    /**
     * The account value at one stored moment. {@code netDeposits} are deposits minus withdrawals up to then (null
     * when one could not be converted to the account currency); {@code profit} = value − netDeposits.
     */
    public record HistoryPoint(Instant at, double value, Double netDeposits, Double profit) {
    }

    public record History(String range, String interval, String accountCurrency, List<HistoryPoint> points,
            Instant asOf, boolean stale) {
    }

    /** Today's price change in percent by Trading 212 ticker; positions without one are left out. */
    public record DayChanges(Map<String, Double> changes, Instant asOf, boolean stale) {
    }

    public record HoldingList(String accountCurrency, List<Holding> items, boolean piesAvailable, Instant asOf,
            boolean stale) {
    }

    public record Trade(String id, Instant executedAt, String t212Ticker, String symbol, String name, String side,
            String kind, double quantity, Double price, String priceCurrency, double value, double fees, double taxes,
            Double fxRate, Double realizedPnl, String orderType, Original original, String groupId) {
    }

    /**
     * The money of a trade or dividend as it settled, when that was not in the account currency (multi-currency
     * accounts); the main amounts are then converted at {@code rate} (account currency per unit, the close of the
     * trade day).
     */
    public record Original(String currency, double value, Double fees, Double taxes, Double realizedPnl,
            Double rate) {
    }

    /** A trade in the instrument detail: {@code T212Trade & { positionAfter }}. */
    public record DetailTrade(String id, Instant executedAt, String t212Ticker, String symbol, String name,
            String side, String kind, double quantity, Double price, String priceCurrency, double value, double fees,
            double taxes, Double fxRate, Double realizedPnl, String orderType, Original original, String groupId,
            double positionAfter) {
    }

    /** A trade in a group: {@code T212Trade & { groupRealizedPnl }}. */
    public record GroupTrade(String id, Instant executedAt, String t212Ticker, String symbol, String name,
            String side, String kind, double quantity, Double price, String priceCurrency, double value, double fees,
            double taxes, Double fxRate, Double realizedPnl, String orderType, Original original, String groupId,
            Double groupRealizedPnl, boolean oversold) {
    }

    /**
     * A stock the group sells more of than it holds: {@code missing} shares have no buy in the group;
     * {@code missingValue} is their part of the sells' value, in the account currency.
     */
    public record OversoldStock(String t212Ticker, String symbol, String name, double missing,
            double missingValue) {
    }

    public record GroupHolding(String t212Ticker, String symbol, String name, String logoUrl, double quantity,
            double invested, Double value, Double unrealizedPnl, Double unrealizedPnlPct) {
    }

    public record Group(String id, String name, Instant createdAt, int tradeCount, double bought, double sold,
            double invested, Double value, double realizedPnl, double fees, Double unrealizedPnl, double totalPnl,
            Double totalPnlPct, List<GroupHolding> holdings, List<OversoldStock> oversold) {
    }

    public record Ungrouped(Double value, List<GroupHolding> holdings) {
    }

    public record GroupList(String accountCurrency, List<Group> items, Ungrouped ungrouped, Instant asOf,
            boolean stale) {
    }

    public record GroupDetail(String accountCurrency, Group group, List<GroupTrade> trades, Instant asOf,
            boolean stale) {
    }

    /** {@code POST /api/t212/groups} and {@code PATCH /api/t212/groups/{id}}. */
    public record GroupNameRequest(String name) {
    }

    /** {@code PUT /api/t212/trades/group}; {@code groupId} null takes the trades out of any group. */
    public record AssignRequest(List<String> tradeIds, String groupId) {
    }

    public record TradePage(List<Trade> items, String nextCursor, String accountCurrency, Instant asOf,
            boolean stale) {
    }

    public record Dividend(String id, Instant paidAt, String t212Ticker, String symbol, String name, double quantity,
            double amount, Double grossPerShare, String grossPerShareCurrency, String type, Original original) {
    }

    public record InstrumentDetail(String accountCurrency, Instrument instrument, List<DetailTrade> trades,
            List<Dividend> dividends, Instant asOf, boolean stale) {
    }

    public record DividendList(LocalDate from, LocalDate to, String tz, String accountCurrency, double total,
            List<Dividend> items, Instant asOf, boolean stale) {
    }

    public record Transaction(String id, Instant at, String type, double amount, String currency) {
    }

    public record TransactionTotals(double deposits, double withdrawals, double fees, double interest) {
    }

    public record TransactionList(LocalDate from, LocalDate to, String tz, String accountCurrency,
            TransactionTotals totals, List<Transaction> items, Instant asOf, boolean stale) {
    }

    /** {@code PUT /api/t212/credentials}. {@link #toString()} hides the key and secret. */
    public record CredentialsRequest(String apiKey, String apiSecret, T212Environment environment) {

        @Override
        public String toString() {
            return "CredentialsRequest[environment=" + environment + "]";
        }
    }
}
