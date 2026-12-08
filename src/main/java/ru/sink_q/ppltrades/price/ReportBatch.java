package ru.sink_q.ppltrades.price;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonParser;
import java.util.function.Function;

/** Send smaller prefixes in order, and acknowledge each only after its own successful response. */
final class ReportBatch {
    static final int MAX_BYTES = 65_536;

    enum Outcome { ACCEPTED, TOO_LARGE, INVALID, STOP }

    record Response(int status, String body) {}

    @FunctionalInterface
    interface VersionedSender {
        Response send(String body) throws Exception;
    }

    @FunctionalInterface
    interface Sender {
        Outcome send(String body) throws Exception;
    }

    @FunctionalInterface
    private interface PrefixSender<T> {
        Outcome send(List<T> entries, String body) throws Exception;
    }

    private ReportBatch() {}

    static <T> boolean send(List<T> entries, Function<List<T>, String> encode, Sender sender,
                            Consumer<List<T>> acknowledge) throws Exception {
        return send(entries, encode, null, sender, acknowledge);
    }

    static <T> boolean send(List<T> entries, Function<List<T>, String> encode, Function<List<T>, String> compact,
                            Sender sender, Consumer<List<T>> acknowledge) throws Exception {
        return send(entries, encode, compact, sender, acknowledge, null);
    }

    static <T> boolean send(List<T> entries, Function<List<T>, String> encode, Function<List<T>, String> compact,
                            Sender sender, Consumer<List<T>> acknowledge, BiConsumer<T, Outcome> reject) throws Exception {
        return sendPrefix(entries, encode, compact, (batch, body) -> sender.send(body), acknowledge, reject);
    }

    private static <T> boolean sendPrefix(List<T> entries, Function<List<T>, String> encode, Function<List<T>, String> compact,
                                            PrefixSender<T> sender, Consumer<List<T>> acknowledge,
                                            BiConsumer<T, Outcome> reject) throws Exception {
        String body = encode.apply(entries);
        Outcome result = transmit(entries, body, sender);
        if (result == Outcome.TOO_LARGE && entries.size() == 1 && compact != null) {
            String smaller = compact.apply(entries);
            if (!smaller.equals(body)) {
                result = transmit(entries, smaller, sender);
            }
        }
        if (result == Outcome.ACCEPTED) {
            acknowledge.accept(entries);
            return true;
        }
        if (result == Outcome.TOO_LARGE || result == Outcome.INVALID) {
            if (entries.size() == 1) {
                if (reject == null) return false;
                reject.accept(entries.getFirst(), result);
                return true;
            }
            int middle = entries.size() / 2;
            return sendPrefix(entries.subList(0, middle), encode, compact, sender, acknowledge, reject)
                    && sendPrefix(entries.subList(middle, entries.size()), encode, compact, sender, acknowledge, reject);
        }
        return false;
    }

    static <T> boolean sendVersioned(List<T> entries, Function<T, String> id, String field,
                                     Function<List<T>, String> encode, Function<List<T>, String> compact,
                                     VersionedSender sender, Consumer<List<T>> acknowledge,
                                     BiConsumer<T, String> reject) throws Exception {
        // Re-use byte-aware prefix splitting. Only the versioned settlement code sees HTTP 200.
        return sendPrefix(entries, encode, compact, (prefix, body) -> {
            var response = sender.send(body);
            if (response.status() != 200) return classify(response.status(), response.body(), field);
            var expected = new HashSet<String>();
            for (T entry : prefix) expected.add(id.apply(entry));
            var outcomes = acknowledgements(response.body(), expected);
            if (outcomes == null) return Outcome.STOP;
            var accepted = new ArrayList<T>();
            boolean retry = false;
            for (T entry : prefix) {
                var receipt = outcomes.get(id.apply(entry));
                switch (receipt.outcome()) {
                    case "processed", "duplicate" -> accepted.add(entry);
                    case "rejected" -> reject.accept(entry, receipt.reason());
                    case "retry" -> retry = true;
                    default -> throw new IllegalStateException("unexpected acknowledgement outcome");
                }
            }
            if (!accepted.isEmpty()) acknowledge.accept(accepted);
            return retry ? Outcome.STOP : Outcome.ACCEPTED;
        }, ignored -> {}, (entry, kind) -> reject.accept(entry,
                kind == Outcome.TOO_LARGE ? "too_large" : "invalid_observation"));
    }

    private record Receipt(String outcome, String reason) {}

    /** Validate the entire acknowledgement before touching any outbox entry. */
    private static HashMap<String, Receipt> acknowledgements(String body, HashSet<String> expected) {
        try (var json = new JsonReader(new StringReader(body))) {
            json.setStrictness(Strictness.STRICT);
            var read = new HashMap<String, Receipt>();
            var fields = new HashSet<String>();
            json.beginObject();
            while (json.hasNext()) {
                String field = json.nextName();
                if (!fields.add(field)) return null;
                switch (field) {
                    case "ackVersion" -> {
                        if (json.peek() != JsonToken.NUMBER || !"1".equals(json.nextString())) return null;
                    }
                    case "outcomes" -> {
                        json.beginArray();
                        while (json.hasNext()) {
                            json.beginObject();
                            var data = new HashMap<String, String>();
                            while (json.hasNext()) {
                                String name = json.nextName();
                                if (json.peek() != JsonToken.STRING || data.put(name, json.nextString()) != null) return null;
                            }
                            json.endObject();
                            String id = data.get("observationId"), outcome = data.get("outcome"), reason = data.get("reason");
                            if (!expected.contains(id) || outcome == null) return null;
                            boolean valid = switch (outcome) {
                                case "processed", "duplicate" -> reason == null;
                                case "rejected", "retry" -> reason != null && reason.matches("[a-z][a-z0-9_]{0,63}");
                                default -> false;
                            };
                            if (!valid || read.put(id, new Receipt(outcome, reason)) != null) return null;
                        }
                        json.endArray();
                    }
                    default -> json.skipValue(); // e.g. shop and sample counters
                }
            }
            json.endObject();
            return fields.contains("ackVersion") && read.keySet().equals(expected)
                    && json.peek() == JsonToken.END_DOCUMENT ? read : null;
        } catch (RuntimeException | java.io.IOException ignored) {
            return null;
        }
    }

    /** Classify only explicit per-observation validation failures, never a generic 4xx. */
    static Outcome classify(int status, String body, String field) {
        if (status == 413) return Outcome.TOO_LARGE;
        if (status != 400 && status != 422) return Outcome.STOP;
        try {
            var response = JsonParser.parseString(body).getAsJsonObject();
            if (response.get("details") instanceof JsonArray details && !details.isEmpty()) {
                // The native API uses strings such as body.reports.0.count. If even one
                // error concerns the batch envelope, do not quarantine its valid records.
                String prefix = "body." + field + ".";
                for (var entry : details) {
                    if (!(entry instanceof JsonPrimitive p) || !p.isString() || !p.getAsString().startsWith(prefix)
                            || !p.getAsString().substring(prefix.length()).matches("[0-9]+[.:][\\s\\S]*")) {
                        return Outcome.STOP;
                    }
                }
                return Outcome.INVALID;
            }
            // Older FastAPI deployments can return Pydantic's native validation-error shape.
            if (status == 422 && response.get("detail") instanceof JsonArray details && !details.isEmpty()) {
                for (var entry : details) {
                    if (!(entry instanceof JsonObject issue) || !(issue.get("loc") instanceof JsonArray loc)
                            || loc.size() < 3 || !"body".equals(loc.get(0).getAsString())
                            || !field.equals(loc.get(1).getAsString()) || !(loc.get(2) instanceof JsonPrimitive p)
                            || !p.isNumber()) return Outcome.STOP;
                }
                return Outcome.INVALID;
            }
        } catch (RuntimeException ignored) {
            // A proxy page or an unknown envelope is not proof of a bad observation.
        }
        return Outcome.STOP;
    }

    private static <T> Outcome transmit(List<T> entries, String body, PrefixSender<T> sender) throws Exception {
        return body.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES ? Outcome.TOO_LARGE : sender.send(entries, body);
    }
}
