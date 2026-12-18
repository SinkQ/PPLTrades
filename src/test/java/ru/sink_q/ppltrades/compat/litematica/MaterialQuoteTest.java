package ru.sink_q.ppltrades.compat.litematica;

import com.google.gson.JsonParser;

/** Focused standalone checks for material requirement, quote, and stock parsing. */
public final class MaterialQuoteTest {
    public static void main(String[] args) {
        check(MaterialQuote.needed(12, 4, 0, 1) == 4, "multiplier one uses missing count");
        check(MaterialQuote.needed(12, 4, 3, 1) == 1, "inventory is subtracted from missing");
        check(MaterialQuote.needed(12, 4, 20, 1) == 0, "requirement is clamped at zero");
        check(MaterialQuote.needed(12, 4, 3, 2) == 21, "larger multiplier scales total");
        check(MaterialQuote.needed(Integer.MAX_VALUE, 0, Integer.MAX_VALUE, Integer.MAX_VALUE)
                        == (long) Integer.MAX_VALUE * Integer.MAX_VALUE - Integer.MAX_VALUE,
                "multiplication uses long arithmetic");

        MaterialQuote priced = new MaterialQuote(5, 2.5, 4L);
        check(priced.cost() == 12.5, "quote cost");
        check(priced.shortage(5), "known nonempty stock below needed");
        check(!new MaterialQuote(4, 1.0, 4L).shortage(4), "enough stock is not a shortage");
        check(new MaterialQuote(4, 1.0, 4L).shortage(8), "equivalent rows share reported supply");
        check(new MaterialQuote(1, null, 0L).cost() == 0, "missing price costs zero");
        check(new MaterialQuote(1, null, 0L).shortage(1), "known zero reported stock is a shortage");
        check(!new MaterialQuote(1, 1.0, null).shortage(1), "unknown stock is not a shortage");
        check(!new MaterialQuote(0, 1.0, 0L).shortage(4), "covered rows are not flagged");

        check(parse("{\"listings\":[]}").equals(0L), "valid empty response is zero observed stock");
        check(parse("""
                {"listings":[{"count":576,"signs":[["Губки Аренда","64.шт - 1.АБ/ч"]]}, {"count":27}]}
                """).equals(27L), "Rental stock cannot be purchased as building supplies");
        check(parse("{\"listings\":[{\"count\":64},{\"count\":17}]}").equals(81L),
                "stock sums reported counts");
        check(parse("{\"listings\":[{\"count\":100000}]}").equals(100000L),
                "maximum reported count accepted");
        check(parse("{\"listings\":[{\"count\":\"2\"}]}") == null, "string count rejected");
        check(parse("{\"listings\":[{\"count\":1.5}]}") == null, "fractional count rejected");
        check(parse("{\"listings\":[{\"count\":0}]}") == null, "zero listing count rejected");
        check(parse("{\"listings\":[{\"count\":100001}]}") == null, "out-of-range count rejected");
        check(parse("{\"listings\":[null]}") == null, "malformed listing rejected");
        check(MaterialMarket.parseStock(null) == null, "network failure remains unknown");
        check(MaterialMarket.parseStock(JsonParser.parseString("{}").getAsJsonObject()) == null,
                "missing listings is malformed, not sold out");
        check(MaterialMarket.parseStock(JsonParser.parseString("{\"listings\":{}}").getAsJsonObject()) == null,
                "wrong listings type is malformed");
        var snapshot = MaterialMarket.parseSnapshot(JsonParser.parseString("""
                {"listings":[
                  {"count":96,"price":0.015625,"packSize":64,"packPrice":1,"world":"abc",
                   "dimension":"minecraft:overworld","x":1,"y":65,"z":-2,
                   "signIndex":1,"signs":[["not the offer"],["Стекло","стак — 1 алм"]]},
                  {"count":10},
                  {"count":64,"price":0.03125,"packSize":64,"packPrice":1}
                ]}
                """).getAsJsonObject());
        check(snapshot != null && snapshot.stock() == 170 && snapshot.unknownTerms()
                        && snapshot.lots().size() == 1, "invalid or old offers preserve stock but not exact terms");
        var lot = snapshot.lots().getFirst();
        check(lot.packSize() == 64 && lot.packPrice() == 1 && lot.x() == 1
                        && lot.world().equals("abc")
                        && lot.sign().equals(java.util.List.of("Стекло", "стак — 1 алм", "", "")),
                "pack and matched sign are taken from the same listing");
        check(PurchasePlan.choose(4, snapshot.lots()).cost() == 1, "four glass still cost a whole stack");

        MaterialMarket.tick(java.util.Collections.singletonList(null));
        MaterialMarket.clear();
        System.out.println("MaterialQuoteTest: OK");
    }

    private static Long parse(String json) {
        return MaterialMarket.parseStock(JsonParser.parseString(json).getAsJsonObject());
    }

    private static void check(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }
}
