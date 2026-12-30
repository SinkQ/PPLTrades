package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URI;
import java.util.List;
import java.util.Objects;

/** Focused checks for real-spot money conversion, payload units, and market/account decoding. */
public final class SpotExchangeTest {
    private SpotExchangeTest() {
    }

    public static void main(String[] args) {
        String origin = "https://trade-beta.example";
        var rows = SpotExchangeData.withdrawals(JsonParser.parseString("""
                {"withdrawals":[{"id":2,"diamonds":8,"status":"ready"},
                  {"id":1,"diamonds":4,"status":"completed"},{"id":3,"diamonds":-1,"status":"ready"}]}
                """).getAsJsonObject());
        equal(2, rows.size());
        check(WalletNotifier.changed(List.of(), rows.getFirst()), "ready while offline");
        check(!WalletNotifier.changed(List.of(), rows.getLast()), "old payouts are silent");
        check(!WalletNotifier.changed(rows, rows.getFirst()), "do not repeat unchanged status");
        var reserved = new SpotExchangeData.Withdrawal(2, 8, "reserved");
        equal(300_000L, WalletNotifier.pollDelay(List.of()));
        equal(300_000L, WalletNotifier.pollDelay(List.of(rows.getLast())));
        equal(30_000L, WalletNotifier.pollDelay(List.of(reserved)));
        equal(30_000L, WalletNotifier.pollDelay(rows));
        var office = new WalletNotifier.OfficeCheck(origin, 1000L, true);
        check(office.fresh(origin, 900_999L), "reuse background config for 15 minutes");
        check(!office.fresh(origin, 901_000L), "expire background config");
        check(!office.fresh("https://other.example", 1001L), "never reuse another origin's flag");
        check(WalletNotifier.changed(List.of(reserved), rows.getFirst()), "ready after reservation");
        check(WalletNotifier.changed(rows, new SpotExchangeData.Withdrawal(2, 8, "completed")), "pickup");
        check(WalletNotifier.changed(List.of(reserved), new SpotExchangeData.Withdrawal(2, 8, "cancelled")), "refund");
        JsonObject pickerAccount = JsonParser.parseString("""
                {"uuid":"player","unitsPerDiamond":100,"diamonds":{"available":12345,"reserved":500}}
                """).getAsJsonObject();
        equal("123.45", SpotExchangeData.availableDiamonds(pickerAccount, "player"));
        check(!SpotExchangeData.wallet(pickerAccount, "player").enabled(), "missing permissions");
        pickerAccount.addProperty("officeWallet", true);
        check(SpotExchangeData.wallet(pickerAccount, "player").enabled(), "office works before exchange launch");
        pickerAccount.remove("officeWallet");
        pickerAccount.addProperty("allowed", true);
        pickerAccount.addProperty("exchangeEnabled", true);
        var funds = pickerAccount.getAsJsonObject("diamonds");
        funds.addProperty("withdrawableDiamonds", 999);
        equal(123L, SpotExchangeData.wallet(pickerAccount, "player").withdrawable());
        funds.addProperty("withdrawableDiamonds", 17);
        equal(17L, SpotExchangeData.wallet(pickerAccount, "player").withdrawable());
        funds.addProperty("withdrawableDiamonds", 1.5);
        equal(0L, SpotExchangeData.wallet(pickerAccount, "player").withdrawable());
        equal(null, SpotExchangeData.availableDiamonds(pickerAccount, "other"));
        equal(null, SpotExchangeData.availableDiamonds(null, "player"));
        pickerAccount.getAsJsonObject("diamonds").addProperty("available", 0);
        equal("0", SpotExchangeData.availableDiamonds(pickerAccount, "player"));
        check(ExchangeScreen.closedResponse(404, null), "pre-launch proxy hides the exchange");
        check(!ExchangeScreen.closedResponse(503, null), "outage is not a scheduled closure");
        JsonObject flags = new JsonObject();
        check(!ExchangeScreen.spotEnabled(null), "missing response must not open the market");
        flags.addProperty("spotPilot", true);
        check(!ExchangeScreen.spotEnabled(flags), "missing enable flag must not open the market");
        flags.addProperty("exchangeEnabled", "true");
        check(!ExchangeScreen.spotEnabled(flags), "do not coerce strings into trading permissions");
        flags.addProperty("exchangeEnabled", false);
        check(ExchangeScreen.closedResponse(200, flags), "disabled exchange requires no launch date");
        flags.addProperty("exchangeEnabled", true);
        check(ExchangeScreen.spotEnabled(flags), "both explicit flags enable spot");
        check(!ExchangeScreen.closedResponse(200, flags), "server can open spot without a client update");
        flags.addProperty("spotPilot", false);
        check(ExchangeScreen.closedResponse(200, flags), "do not trade on a non-spot backend");
        equal(1234L, SpotExchangeOrder.priceUnits("12.34"));
        equal(1200L, SpotExchangeOrder.priceUnits("12"));
        equal(1L, SpotExchangeOrder.priceUnits("0.01"));
        equal(null, SpotExchangeOrder.priceUnits("0"));
        equal(null, SpotExchangeOrder.priceUnits("-1"));
        equal(null, SpotExchangeOrder.priceUnits("1.001"));
        equal(null, SpotExchangeOrder.priceUnits("1e2"));
        equal("12.34", SpotExchangeOrder.diamonds(1234));

        JsonObject instrumentsJson = JsonParser.parseString("""
                {"instruments":[{"symbol":"YLW","name":"Yellow","status":"active","tickSize":5,
                  "lotSize":2,"minQty":2,"maxQty":100,"minNotional":100,"maxNotional":100000,
                  "marketSlippageBps":400,"markPrice":1000}]}
                """).getAsJsonObject();
        SpotExchangeData.Instrument instrument = SpotExchangeData.instruments(instrumentsJson).getFirst();
        equal(400, instrument.marketSlippageBps());
        equal(4L, SpotExchangeOrder.quantity("4", instrument));
        equal(null, SpotExchangeOrder.quantity("3", instrument));
        equal(null, SpotExchangeOrder.quantity("0", instrument));
        check(SpotExchangeOrder.validLimit(instrument, 2, 1000), "valid tick/notional");
        check(!SpotExchangeOrder.validLimit(instrument, 2, 1001), "off tick");
        check(!SpotExchangeOrder.validLimit(instrument, 2, 10), "below minimum notional");

        JsonObject limit = SpotExchangeOrder.order("YLW", "buy", false, 4, 1234L, 400, "test-1");
        equal("limit", limit.get("type").getAsString());
        equal(4L, limit.get("quantity").getAsLong());
        equal(1234L, limit.get("price").getAsLong());
        check(!limit.has("margin"), "spot order must not opt in to margin");
        JsonObject market = SpotExchangeOrder.order("YLW", "sell", true, 2, null, 400, "test-2");
        equal("market", market.get("type").getAsString());
        equal(400, market.get("maxSlippageBps").getAsInt());
        check(!market.has("price"), "market order has no limit price");
        check(!market.has("margin"), "market order must not opt in to margin");
        JsonObject previewBody = SpotExchangeOrder.order("YLW", "buy", true, 4, null, 400, "preview-1");
        SpotExchangeOrder.PreviewTicket previewTicket = SpotExchangeOrder.previewTicket(
                origin, "0123456789abcdef0123456789abcdef", "YLW", previewBody);
        JsonObject previewRequest = previewTicket.previewBody();
        check(!previewRequest.has("clientOrderId"), "preview is read-only and has no idempotency key");
        JsonObject previewJson = JsonParser.parseString("""
                {"symbol":"YLW","side":"buy","type":"market","quantity":4,
                 "filledQuantity":2,"remainingQuantity":2,"remainingAction":"rest","averagePrice":1234,
                 "estimatedNotional":2468,"estimatedFee":2,"estimatedTotal":2470,
                 "reserveRequired":2470,"reserveAsset":"diamonds","executable":true,"blockReason":null}
                """).getAsJsonObject();
        SpotExchangeOrder.Preview preview = SpotExchangeOrder.preview(previewJson, previewRequest);
        check(preview != null && preview.executable(), "valid authoritative preview");
        equal(2L, preview.filledQuantity());
        equal(1234L, preview.averagePrice());
        equal(2L, preview.remainingQuantity());
        JsonObject blocked = JsonParser.parseString("""
                {"symbol":"YLW","side":"buy","type":"market","quantity":4,
                 "filledQuantity":0,"remainingQuantity":4,"remainingAction":"cancel","averagePrice":null,
                 "estimatedNotional":0,"estimatedFee":0,"estimatedTotal":0,
                 "reserveRequired":0,"reserveAsset":"diamonds","executable":false,"blockReason":"no_liquidity"}
                """).getAsJsonObject();
        check(SpotExchangeOrder.preview(blocked, previewRequest) != null
                && !SpotExchangeOrder.preview(blocked, previewRequest).executable(), "blocked quote is not executable");
        JsonObject substituted = previewJson.deepCopy();
        substituted.addProperty("symbol", "RED");
        equal(null, SpotExchangeOrder.preview(substituted, previewRequest));
        JsonObject primaryMarket = JsonParser.parseString("""
                {"primarySale":{"id":17,"campaignId":4,"symbol":"YLW","name":"Yellow",
                  "startsAt":1700000000,"endsAt":1700003600,"price":1234,"quantity":20,"sold":5,
                  "perPlayerLimit":6,"status":"open","phase":"active","enabled":true}}
                """).getAsJsonObject();
        PrimaryPurchase.Sale primarySale = PrimaryPurchase.saleFromMarket(primaryMarket);
        check(primarySale != null && primarySale.active(), "active primary sale is parsed");
        equal(15L, primarySale.remaining());
        PrimaryPurchase.PreviewTicket primaryPreview = PrimaryPurchase.previewTicket(
                origin, "0123456789abcdef0123456789abcdef", primarySale, 4);
        equal(17L, primarySale.id());
        equal("YLW", primarySale.symbol());
        equal(4L, primaryPreview.body().get("quantity").getAsLong());
        equal(1, primaryPreview.body().size());
        PrimaryPurchase.Quote primaryQuote = PrimaryPurchase.quote(JsonParser.parseString("""
                {"quantity":4,"price":1234,"fee":10,"total":4946}
                """).getAsJsonObject(), primaryPreview);
        check(primaryQuote != null, "exact server quote accepted");
        equal(10L, primaryQuote.fee());
        equal(4946L, primaryQuote.total());
        equal(null, PrimaryPurchase.quote(JsonParser.parseString("""
                {"quantity":4,"price":1234,"fee":10,"total":4945}
                """).getAsJsonObject(), primaryPreview));
        equal(null, PrimaryPurchase.quote(JsonParser.parseString("""
                {"quantity":4,"price":1235,"fee":10,"total":4950}
                """).getAsJsonObject(), primaryPreview));
        equal(null, PrimaryPurchase.saleFromMarket(JsonParser.parseString("""
                {"primarySale":{"id":17,"symbol":"YLW","price":1234,"quantity":20,"sold":5,
                  "perPlayerLimit":6,"status":"open","phase":"active","enabled":"true"}}
                """).getAsJsonObject()));
        PrimaryPurchase.PendingTicket primaryPending =
                PrimaryPurchase.pendingTicket(primaryPreview, "primary-retry-1");
        equal(origin, primaryPending.origin());
        equal("0123456789abcdef0123456789abcdef", primaryPending.account());
        equal("/v1/exchange/offerings/17/buy", primaryPending.path());
        equal(4L, primaryPending.quantity());
        equal("primary-retry-1", primaryPending.clientOrderId());
        equal(2, primaryPending.body().size());
        JsonObject primaryRetryBody = primaryPending.body();
        primaryRetryBody.addProperty("quantity", 99);
        equal(4L, primaryPending.body().get("quantity").getAsLong());
        equal(PrimaryPurchase.SubmissionResult.AMBIGUOUS,
                PrimaryPurchase.submissionResult(0, null, primaryPending));
        equal(PrimaryPurchase.SubmissionResult.AMBIGUOUS,
                PrimaryPurchase.submissionResult(503, JsonParser.parseString("{}").getAsJsonObject(), primaryPending));
        equal(PrimaryPurchase.SubmissionResult.REJECTED,
                PrimaryPurchase.submissionResult(409, null, primaryPending));
        JsonObject primaryAccepted = JsonParser.parseString("""
                {"duplicate":false,"order":{"id":8,"clientOrderId":"primary-retry-1","symbol":"YLW",
                  "side":"buy","type":"limit","quantity":4,"filled":4,"remaining":0,"status":"filled"},"trades":[]}
                """).getAsJsonObject();
        equal(PrimaryPurchase.SubmissionResult.ACCEPTED,
                PrimaryPurchase.submissionResult(200, primaryAccepted, primaryPending));
        JsonObject primaryWrongId = primaryAccepted.deepCopy();
        primaryWrongId.getAsJsonObject("order").addProperty("clientOrderId", "other");
        equal(PrimaryPurchase.SubmissionResult.AMBIGUOUS,
                PrimaryPurchase.submissionResult(200, primaryWrongId, primaryPending));
        check(PrimaryPurchase.historyContains(JsonParser.parseString("""
                {"orders":[{"clientOrderId":"primary-retry-1","symbol":"YLW","side":"buy","quantity":4}]}
                """).getAsJsonObject(), primaryPending), "primary retry reconciles exact order history");
        check(!PrimaryPurchase.historyContains(JsonParser.parseString("""
                {"orders":[{"clientOrderId":"primary-retry-1","symbol":"YLW","side":"buy","quantity":5}]}
                """).getAsJsonObject(), primaryPending), "primary history must match the fixed quantity");
        equal(URI.create("https://trade-beta.example/#/exchange?symbol=RED"),
                SpotExchangeOrder.exchangeUri(origin, "RED"));
        equal(null, SpotExchangeOrder.exchangeUri("https://user:pass@example.org", "RED"));
        equal(null, SpotExchangeOrder.exchangeUri(origin, "RED?x=1"));

        String account = "0123456789abcdef0123456789abcdef";
        JsonObject submittedBody = SpotExchangeOrder.order("YLW", "buy", false, 4, 1234L, 400, "pending-1");
        SpotExchangeOrder.PendingTicket ticket =
                SpotExchangeOrder.pendingTicket("https://pilot.example", account, submittedBody);
        submittedBody.addProperty("quantity", 99);
        equal("https://pilot.example", ticket.origin());
        equal("/v1/exchange/orders", ticket.path());
        equal(account, ticket.expectedAccount());
        equal("pending-1", ticket.clientOrderId());
        equal(4L, ticket.body().get("quantity").getAsLong());
        ticket.body().addProperty("quantity", 88);
        equal(4L, ticket.body().get("quantity").getAsLong());

        equal(SpotExchangeOrder.SubmissionResult.AMBIGUOUS,
                SpotExchangeOrder.submissionResult(0, null, ticket));
        equal(SpotExchangeOrder.SubmissionResult.AMBIGUOUS,
                SpotExchangeOrder.submissionResult(503, JsonParser.parseString("{}").getAsJsonObject(), ticket));
        equal(SpotExchangeOrder.SubmissionResult.AMBIGUOUS,
                SpotExchangeOrder.submissionResult(200, JsonParser.parseString("{}").getAsJsonObject(), ticket));
        equal(SpotExchangeOrder.SubmissionResult.AMBIGUOUS,
                SpotExchangeOrder.submissionResult(200,
                        JsonParser.parseString("{\"order\":{\"id\":4,\"clientOrderId\":\"other\"}}").getAsJsonObject(),
                        ticket));
        equal(SpotExchangeOrder.SubmissionResult.ACCEPTED,
                SpotExchangeOrder.submissionResult(200,
                        JsonParser.parseString("{\"order\":{\"id\":4,\"clientOrderId\":\"pending-1\"}}").getAsJsonObject(),
                        ticket));
        equal(SpotExchangeOrder.SubmissionResult.REJECTED, SpotExchangeOrder.submissionResult(429, null, ticket));
        JsonObject priorOrders = JsonParser.parseString("""
                {"orders":[{"id":4,"clientOrderId":"previous"},{"id":5,"clientOrderId":"pending-1"}]}
                """).getAsJsonObject();
        check(SpotExchangeOrder.validOrderHistory(priorOrders), "valid own-order history");
        check(SpotExchangeOrder.historyContains(priorOrders, ticket), "history reconciles exact client id");
        check(!SpotExchangeOrder.historyContains(JsonParser.parseString("{\"orders\":[]}").getAsJsonObject(), ticket),
                "nonmatching history leaves ticket unresolved");
        check(!SpotExchangeOrder.validOrderHistory(JsonParser.parseString("{}").getAsJsonObject()),
                "malformed history is not treated as reconciliation");

        JsonObject response = JsonParser.parseString("""
                {"exchangeEnabled":true,
                 "instrument":{"symbol":"YLW","name":"Yellow","status":"active","tickSize":5,
                   "lotSize":2,"minQty":2,"maxQty":100,"minNotional":100,"maxNotional":100000,
                   "marketSlippageBps":400,"markPrice":1000},
                 "ticker":{"last":1010,"bestBid":1000,"bestAsk":1020},
                  "book":{"bids":[{"price":1000,"quantity":4,"orders":2}],
                    "asks":[{"price":1020,"quantity":6,"orders":3}]},
                  "trades":[{"id":11,"price":1010,"quantity":3,"takerSide":"buy","createdAt":1700000000}],
                  "account":{"allowed":true,"diamonds":{"available":1234,"reserved":200},
                    "holdings":[{"symbol":"YLW","available":8,"reserved":2},
                      {"symbol":"RED","available":3,"reserved":1}],
                   "openOrders":[{"id":7,"side":"buy","type":"limit","price":990,
                     "quantity":4,"remaining":2,"status":"open"}]}}
                """).getAsJsonObject();
        SpotExchangeData.Snapshot snapshot = SpotExchangeData.snapshot(response);
        check(snapshot != null && snapshot.exchangeEnabled() && snapshot.accountAllowed(), "snapshot exchange/account flags");
        check(!snapshot.primarySale(), "old payloads keep ordinary spot trading");
        JsonObject inOffering = response.deepCopy();
        inOffering.add("primarySale", JsonParser.parseString("{\"status\":\"open\"}"));
        check(SpotExchangeData.snapshot(inOffering).primarySale(), "primary-only market is flagged for website link");
        equal(1010L, snapshot.last());
        equal(1234L, snapshot.diamondsAvailable());
        equal(8L, snapshot.holdingAvailable());
        equal(2, snapshot.holdings().size());
        equal("RED", snapshot.holdings().get(1).symbol());
        equal(1L, snapshot.holdings().get(1).reserved());
        equal(1000L, snapshot.bids().getFirst().price());
        equal(7L, snapshot.openOrders().getFirst().id());
        equal("YLW", snapshot.openOrders().getFirst().symbol());
        equal(11L, snapshot.trades().getFirst().id());
        equal("buy", snapshot.trades().getFirst().side());
        check(SpotExchangeData.validReceipt(JsonParser.parseString("""
                {"id":8,"filled":2,"averagePrice":1234,"feesPaid":2,"filledNotional":2468,
                 "remaining":2,"status":"partially_filled","cancelReason":null}
                """).getAsJsonObject()), "complete accepted-order receipt");
        check(!SpotExchangeData.validReceipt(JsonParser.parseString("""
                {"id":8,"clientOrderId":"missing-receipt"}
                """).getAsJsonObject()), "incomplete acknowledgement is not shown as a detailed receipt");
        var candles = SpotExchangeData.candles(JsonParser.parseString("""
                {"symbol":"YLW","interval":"5m","candles":[
                  {"t":1700000000,"o":1000,"h":1050,"l":990,"c":1010,"v":15}]}
                """).getAsJsonObject(), "YLW", "5m");
        equal(1, candles.size());
        equal(1700000000L, candles.getFirst().time());
        equal(1050L, candles.getFirst().high());
        equal(15L, candles.getFirst().volume());
        equal(List.of(), SpotExchangeData.candles(JsonParser.parseString("""
                {"symbol":"OTHER","candles":[{"t":1,"o":1,"h":2,"l":0,"c":1,"v":1}]}
                """).getAsJsonObject(), "YLW", "5m"));
        equal(List.of(), SpotExchangeData.candles(JsonParser.parseString("""
                {"symbol":"YLW","candles":[{"t":1,"o":100,"h":90,"l":95,"c":98,"v":1}]}
                """).getAsJsonObject(), "YLW", "5m"));
        equal(List.of(), SpotExchangeData.candles(JsonParser.parseString("""
                {"symbol":"YLW","interval":"1m","candles":[{"t":1,"o":100,"h":110,"l":95,"c":100,"v":1}]}
                """).getAsJsonObject(), "YLW", "5m"));
        System.out.println("Spot exchange checks passed.");
    }

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private static void check(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
