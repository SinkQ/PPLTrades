package ru.sink_q.ppltrades.price;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.HashSet;

/** Combine bounded cursor pages; do not turn a cap or a failed later page into a full market. */
final class ListingPages {
    private static final int MAX_CURSOR = 1024;
    interface Loader { JsonObject load(String cursor) throws Exception; }

    private ListingPages() {}

    static JsonObject load(String key, int maxPages, int maxLots, Loader loader) {
        JsonObject result = null;
        JsonArray all = new JsonArray();
        String cursor = null;
        var visited = new HashSet<String>();
        for (int page = 0; page < maxPages; page++) {
            JsonObject response;
            try {
                response = loader.load(cursor);
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                break;
            }
            if (response == null || !(response.get("listings") instanceof JsonArray lots)
                    || !validKey(response.get("key"), key)) {
                break;
            }
            if (result == null) {
                result = new JsonObject();
                result.add("listings", all);
                result.add("signListings", response.get("signListings"));
                result.add("signListingsPartial", response.get("signListingsPartial"));
                result.addProperty("complete", false);
            }
            int take = Math.min(maxLots - all.size(), lots.size());
            for (int i = 0; i < take; i++) {
                all.add(lots.get(i));
            }
            if (take < lots.size()) {
                break;
            }
            JsonElement next = response.get("nextCursor");
            if (next == null || next.isJsonNull()) {
                result.addProperty("complete", true);
                break;
            }
            if (!(next instanceof JsonPrimitive p) || !p.isString() || p.getAsString().isBlank()
                    || p.getAsString().length() > MAX_CURSOR || all.size() >= maxLots) {
                break;
            }
            cursor = p.getAsString();
            if (!visited.add(cursor)) {
                break;
            }
        }
        return result;
    }

    private static boolean validKey(JsonElement field, String key) {
        return field == null || field instanceof JsonPrimitive p && p.isString() && key.equals(p.getAsString());
    }
}
