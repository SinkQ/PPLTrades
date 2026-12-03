package ru.sink_q.ppltrades.price;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.List;

/** Разбор signListings: лоты по одной табличке, без остатка. */
public final class SignListingsTest {
    public static void main(String[] args) {
        long now = 1_800_000_000L;
        check(SignListings.parse(null, now).isEmpty(), "null response");
        check(SignListings.parse(json("{\"listings\":[]}"), now).isEmpty(), "missing field is empty");

        List<SignListings.Entry> got = SignListings.parse(json("""
                {"signListings":[
                  {"dimension":"minecraft:overworld","world":"abc","x":10,"y":64,"z":-5,"price":0.0078125,
                   "maxStack":64,"signs":[["Редстоун","2 ст - 1 алм","","§aMrGrand434"]],"lastSeen":%d,
                   "stockUnknown":true,"packSize":128,"packPrice":1,"signIndex":0},
                  {"x":1,"y":2,"z":3,"price":-1,"lastSeen":%d,"signs":[["a"]]},
                  {"x":1,"y":2,"z":3,"price":2,"lastSeen":5,"signs":[["a"]]},
                  "junk",
                  {"x":7,"y":8,"z":9,"price":3,"lastSeen":%d,"signs":[["x"],["Кирка","1 шт - 3 алм","Steve & Alex"]],
                   "signIndex":1}
                ]}""".formatted(now - 60, now, now)), now);
        check(got.size() == 2, "bad entries are skipped: " + got);
        SignListings.Entry first = got.getFirst();
        check(first.x() == 10 && first.world().equals("abc") && first.packSize() == 128, "fields: " + first);
        check(first.seller().equals("aMrGrand434") || first.seller().equals("MrGrand434"), "seller: " + first.seller());
        check(first.sign().equals("Редстоун / 2 ст - 1 алм"), "sign text: " + first.sign());
        SignListings.Entry second = got.get(1);
        check(second.seller().equals("Steve & Alex") && second.sign().equals("Кирка / 1 шт - 3 алм"),
                "signIndex and co-owners: " + second);
        check(second.packSize() == 0 && second.world().isEmpty(), "optional fields: " + second);
        System.out.println("SignListingsTest: OK");
    }

    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
