package ru.sink_q.ppltrades.price;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class ObservationPipelineTest {
    public static void main(String[] args) throws Exception {
        utf8AndServer413SplitInOrder();
        failedSuffixSurvivesRestart();
        retrySingleReportWithoutOptionalFields();
        permanentFailuresDoNotBlockValidSuffix();
        outageAndRecoveryRespectAllLimits();
        saturatedQueueWarningsAreAggregated();
        officialAddressesShareBacklog();
        scanDuplicatesAndDurableBinding();
        versionedAcknowledgements();
        largeOutboxAndLegacyImport();
        partialLegacyMigrationPreservesBackup();
        legacyEntryLimitPreservesBackup();
        staleDispatchIsDenied();
        listingPageBounds();
        adjacentChunksMustBeLoaded();
        initialBarrelPacketWithZeroState();
        System.out.println("ObservationPipelineTest: OK");
    }

    private static void officialAddressesShareBacklog() throws Exception {
        Path dir = Files.createTempDirectory("ppl-alias");
        try {
            var limits = new ReportOutbox.Limits(5, 100_000, 100_000, 2, 3000);
            var file = dir.resolve("legacy.json");
            var box = new ReportOutbox(file, "scans", limits, true);
            box.add("play.pepeland.net", "player", report(1));
            box.add("alt2.pepeland.net", "other", report(2));
            box.add("play.pepeland.net.example", "player", report(3));
            var foreign = report(4);
            foreign.addProperty("world", "other");
            box.add("play.pepeland.net", "player", foreign);
            box.add("alt2.pepeland.net", "player", report(5));
            box.sync();
            var restored = new ReportOutbox(file, "scans", limits, true);
            restored.load(5);
            check(restored.atCapacity(), "pause the scanner before refusing a record");
            var batch = restored.prefix("alt2.pepeland.net", "player", "abc"::equals, 50);
            check(batch.stream().map(ObservationPipelineTest::id).toList().equals(List.of("r1", "r5")),
                    "aliases must keep FIFO order, world and account isolation");
            check(ids(restored, "play.pepeland.net.example").equals(List.of("r3")), "untrusted suffix");
            restored.acknowledge(batch);
            check(restored.atCapacity(), "settling records still reserve disk space");
            restored.sync();
            check(!restored.atCapacity() && restored.size() == 3, "resume scanning after durable ack");
        } finally {
            cleanup(dir);
        }
    }

    private static void saturatedQueueWarningsAreAggregated() throws Exception {
        Path dir = Files.createTempDirectory("ppl-overflow-warning");
        try {
            var limits = new ReportOutbox.Limits(1, 100_000, 100_000, 2, 3000);
            var queue = new ReportOutbox(dir.resolve("legacy.json"), "spool", limits, false);
            check(queue.add("server", "player", report(1)) == ReportOutbox.Admission.STORED, "initial admission");
            check(queue.add("server", "player", report(2)) == ReportOutbox.Admission.FULL, "saturated admission");
            check(queue.drainOverflowWarning(0) == 1, "first warning must be immediate");
            for (int tick = 0; tick < 100; tick++) {
                queue.add("server", "player", report(3 + tick));
                check(queue.drainOverflowWarning(tick + 1L) == 0, "overflow warning was emitted every tick");
            }
            long due = ReportOutbox.OVERFLOW_WARNING_INTERVAL_NS;
            check(queue.drainOverflowWarning(due) == 100 && queue.drainOverflowWarning(due + 1) == 0,
                    "suppressed warning counts must be aggregated, not lost or repeated");
            check(queue.size() == 1, "warning suppression changed accepted observations");
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    private static void initialBarrelPacketWithZeroState() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Inventory inventory = new Inventory(null, new EntityEquipment());
        ChestMenu incoming = ChestMenu.threeRows(12, inventory);
        ChestMenu other = ChestMenu.threeRows(12, inventory);
        incoming.initializeContents(0, java.util.Collections.nCopies(incoming.slots.size(), ItemStack.EMPTY), ItemStack.EMPTY);
        var waiting = new BarrelCollector.Pending(incoming, new BlockPos(28, 3, -43), null);
        check(waiting.stillOpen(incoming, null) && !waiting.stillOpen(other, null)
                        && !waiting.stillOpen(null, null),
                "Auxiliary screen init must preserve only the original open menu, not a reused ID");
        check(incoming.getStateId() == 0 && waiting.matches(incoming, null, 12),
                "The full initial packet must trigger capture even with state ID zero");
        check(!waiting.matches(incoming, null, 13) && !waiting.matches(other, null, 12)
                        && !waiting.matches(null, null, 12),
                "Packets for another container, a reused menu ID, or a closed menu must not trigger capture");
    }

    private static void utf8AndServer413SplitInOrder() throws Exception {
        var all = new ArrayList<JsonObject>();
        for (int i = 0; i < 50; i++) {
            var r = report(i);
            var signs = new JsonArray();
            // Fewer than 65,536 Java chars, more than 65,536 UTF-8 bytes.
            for (int j = 0; j < 20; j++) {
                signs.add("П".repeat(55));
            }
            r.add("signs", signs);
            all.add(r);
        }
        var acked = new ArrayList<JsonObject>();
        var transmitted = new ArrayList<String>();
        boolean sent = ReportBatch.send(all, reports -> PriceApi.serializeBatchBody("test", "server", reports), body -> {
            int bytes = body.getBytes(StandardCharsets.UTF_8).length;
            check(bytes <= ReportBatch.MAX_BYTES, "A locally oversized payload was transmitted");
            if (bytes > 20_000) {
                return ReportBatch.Outcome.TOO_LARGE;
            }
            for (var entry : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("reports")) {
                transmitted.add(entry.getAsJsonObject().get("observationId").getAsString());
            }
            return ReportBatch.Outcome.ACCEPTED;
        }, acked::addAll);
        check(sent && acked.equals(all), "Splits must acknowledge the original FIFO records only");
        check(transmitted.equals(all.stream().map(r -> r.get("observationId").getAsString()).toList()),
                "The wire order and IDs must survive splitting");
    }

    private static void retrySingleReportWithoutOptionalFields() throws Exception {
        var ack = new ArrayList<String>();
        check(ReportBatch.send(List.of("r1"), rows -> "r1 with preview", List::getFirst,
                body -> body.equals("r1") ? ReportBatch.Outcome.ACCEPTED : ReportBatch.Outcome.TOO_LARGE,
                ack::addAll) && ack.equals(List.of("r1")), "A 413 should retry one report without optional fields");
    }

    private static void failedSuffixSurvivesRestart() throws Exception {
        Path dir = Files.createTempDirectory("ppl-outbox-retry");
        try {
            var box = outbox(dir);
            for (int i = 1; i <= 3; i++) box.add("server", "player", report(i));
            var first = box.prefix("server", "player", r -> true, 2);
            box.sync();
            check(!ReportBatch.send(first, rows -> rows.size() == 2 ? "split" : id(rows.getFirst()), body -> {
                if (body.equals("split")) return ReportBatch.Outcome.TOO_LARGE;
                return body.equals("r1") ? ReportBatch.Outcome.ACCEPTED : ReportBatch.Outcome.STOP;
            }, box::acknowledge), "Failure of the second half must stop delivery");
            box.add("server", "player", report(4));
            box.add("other", "player", report(5));
            box.sync();
            var restarted = outbox(dir);
            restarted.load(2000);
            check(ids(restarted, "server").equals(List.of("r2", "r3", "r4")), "Failed prefix must remain first on restart");
            check(ids(restarted, "other").equals(List.of("r5")), "Observation migrated to a different server");
            check(restarted.prefix("server", "someone-else", r -> true, 1).isEmpty(),
                    "Observation migrated to a different account");
            // Merely selecting a batch never removes it, even if the client shuts down mid-send.
            restarted.prefix("server", "player", r -> true, 1);
            restarted.sync();
            var inFlight = outbox(dir);
            inFlight.load(2000);
            check(ids(inFlight, "server").equals(List.of("r2", "r3", "r4")), "Borrowing lost a pending observation");
        } finally {
            cleanup(dir);
        }
    }

    private static void largeOutboxAndLegacyImport() throws Exception {
        Path dir = Files.createTempDirectory("ppl-outbox-size");
        try {
            JsonObject old = report(-1);
            old.remove("observationId");
            QueueJson.write(dir.resolve("legacy.json"), List.of(old), 2000);
            var box = outbox(dir);
            box.load(2000);
            for (int i = 1; i <= 155; i++) {
                var r = report(i);
                r.addProperty("mapPreview", "A".repeat(30_000));
                box.add("server", "player", r);
            }
            box.sync();
            var restored = outbox(dir);
            restored.load(2000);
            check(restored.size() == 156 && ids(restored, "server").equals(ids(box, "server")),
                    "A backlog larger than the former whole-file limit did not round-trip");
            check(!Files.exists(dir.resolve("legacy.json")), "Migrated records would be loaded again");
        } finally {
            cleanup(dir);
        }
    }

    private static void partialLegacyMigrationPreservesBackup() throws Exception {
        Path dir = Files.createTempDirectory("ppl-outbox-partial");
        try {
            Path legacy = dir.resolve("legacy.json");
            var original = List.of(report(1), report(2), report(3), report(4));
            QueueJson.write(legacy, original, 10);
            Path previousBackup = dir.resolve("legacy.json.overflow-backup");
            Files.writeString(previousBackup, "keep this older backup");

            var limits = new ReportOutbox.Limits(2, 100_000, 100_000, 2, 3000);
            var box = new ReportOutbox(legacy, "spool", limits, false);
            box.load(10);
            check(!Files.exists(legacy), "A partially imported legacy file remained on the auto-import path");
            check(ids(box, "server").equals(List.of("r1", "r2")) && box.drainOverflow() == 2,
                    "Legacy overflow did not retain only the fitting FIFO prefix");
            check(Files.readString(previousBackup).equals("keep this older backup"),
                    "A previous recovery backup was overwritten");
            Path backup = dir.resolve("legacy.json.overflow-backup-1");
            check(Files.exists(backup) && QueueJson.read(backup, 10).stream()
                            .map(entry -> entry.get("observationId").getAsString()).toList()
                            .equals(List.of("r1", "r2", "r3", "r4")),
                    "The complete legacy source was not preserved in a distinct backup");

            var restarted = new ReportOutbox(legacy, "spool", limits, false);
            restarted.load(10);
            check(ids(restarted, "server").equals(List.of("r1", "r2")),
                    "Restart repeated a partial legacy import");
        } finally {
            cleanup(dir);
        }
    }

    private static void legacyEntryLimitPreservesBackup() throws Exception {
        Path dir = Files.createTempDirectory("ppl-outbox-legacy-limit");
        try {
            Path legacy = dir.resolve("legacy.json");
            QueueJson.write(legacy, List.of(report(1), report(2), report(3)), 10);
            var limits = new ReportOutbox.Limits(10, 100_000, 100_000, 2, 3000);
            var box = new ReportOutbox(legacy, "spool", limits, false);
            box.load(2);
            check(box.drainOverflow() == 1, "The QueueJson entry limit did not report truncated legacy data");
            check(!Files.exists(legacy) && ids(box, "server").equals(List.of("r1", "r2")),
                    "A maxEntries-limited migration did not preserve the imported prefix");
            Path backup = dir.resolve("legacy.json.overflow-backup");
            check(QueueJson.read(backup, 10).stream()
                            .map(entry -> entry.get("observationId").getAsString()).toList()
                            .equals(List.of("r1", "r2", "r3")),
                    "Legacy entries beyond maxEntries were not preserved");

            var restarted = new ReportOutbox(legacy, "spool", limits, false);
            restarted.load(10);
            check(ids(restarted, "server").equals(List.of("r1", "r2")),
                    "The backup was auto-imported after restart");
        } finally {
            cleanup(dir);
        }
    }

    private static void staleDispatchIsDenied() {
        var gate = new CollectionGate();
        Object first = new Object();
        gate.update(first, "a");
        var queued = gate.ticket();
        check(gate.allows(queued, true) && !gate.allows(queued, false), "Current consent must be enforced at dispatch");
        gate.invalidate(); // Save settings; even a quick re-opt-in must not revive the old task.
        gate.update(first, "a");
        check(!gate.allows(queued, true), "A pre-opt-out dispatch was revived");
        queued = gate.ticket();
        gate.update(new Object(), "a");
        check(!gate.allows(queued, true), "A disconnected dispatch was revived");
        queued = gate.ticket();
        gate.update(queued.connection(), "b");
        check(!gate.allows(queued, true), "A previous-world dispatch was revived");
    }

    private static void permanentFailuresDoNotBlockValidSuffix() throws Exception {
        var a = new ArrayList<String>();
        var r = new ArrayList<String>();
        var badRecord = "{\"error\":\"invalid request\",\"details\":[\"body.reports.0.item: invalid\"]}";
        for (int status : new int[]{401, 403, 429, 500, 503}) {
            check(ReportBatch.classify(status, badRecord, "reports") == ReportBatch.Outcome.STOP,
                    "A retryable or account-level failure must not discard observations");
        }
        check(ReportBatch.classify(400, "{\"error\":\"server not allowed\"}", "reports") == ReportBatch.Outcome.STOP,
                "A server-wide rejection is not a malformed observation");
        check(ReportBatch.classify(422, "{\"detail\":[{\"loc\":[\"body\",\"reports\",0,\"item\"]}]}", "reports")
                == ReportBatch.Outcome.INVALID, "Native FastAPI validation must be understood");
        check(ReportBatch.send(List.of("first", "bad", "large", "last"),
                xs -> xs.contains("large") ? "П".repeat(ReportBatch.MAX_BYTES) : String.join(",", xs),
                xs -> "П".repeat(ReportBatch.MAX_BYTES),
                body -> body.contains("bad") ? ReportBatch.classify(400, badRecord, "reports") : ReportBatch.Outcome.ACCEPTED, a::addAll,
                (id, kind) -> r.add(id + ":" + kind)), "Permanent rejects should not stop delivery");
        check(a.equals(List.of("first", "last")) && r.equals(List.of("bad:INVALID", "large:TOO_LARGE")),
                "Only known-bad singletons should be rejected");
    }

    private static void outageAndRecoveryRespectAllLimits() throws Exception {
        Path dir = Files.createTempDirectory("ppl-outbox-limits");
        try {
            var limits = new ReportOutbox.Limits(4, 4000, 9000, 2, 3000);
            var box = new ReportOutbox(dir.resolve("legacy.json"), "outbox", limits, false);
            var large = report(1);
            large.addProperty("mapPreview", "s".repeat(1800));
            check(box.add("server", "player", large) == ReportOutbox.Admission.STORED, "Initial record refused");
            for (int i = 2; i < 200; i++) {
                var next = report(i);
                next.addProperty("mapPreview", "s".repeat(1800));
                box.add("server", "player", next);
            }
            check(box.size() == 1 && box.drainOverflow() == 198, "Estimated heap budget silently exceeded");
            box.sync();
            var onDisk = dir.resolve("outbox");
            try (var files = Files.list(onDisk)) {
                check(files.count() == 1, "Outage grew the spool on disk");
            }
            var diskOnly = new ReportOutbox(dir.resolve("other.json"), "disk", new ReportOutbox.Limits(10, 3000, 1_000_000, 2, 3000), false);
            check(diskOnly.add("server", "player", large) == ReportOutbox.Admission.STORED
                    && diskOnly.add("server", "player", large) == ReportOutbox.Admission.FULL, "Disk budget not enforced");
            var countOnly = new ReportOutbox(dir.resolve("other.json"), "count", new ReportOutbox.Limits(2, 1_000_000, 1_000_000, 2, 3000), false);
            countOnly.add("server", "player", report(1));
            countOnly.add("server", "player", report(2));
            check(countOnly.add("server", "player", report(3)) == ReportOutbox.Admission.FULL, "Count budget not enforced");

            // Seed a pre-limit spool and start recovery while another thread stages a capture.
            for (int i = 2; i <= 30; i++) {
                var envelope = new JsonObject();
                envelope.addProperty("server", "server");
                envelope.addProperty("account", "player");
                envelope.add("report", report(i));
                Files.writeString(onDisk.resolve(String.format(java.util.Locale.ROOT, "%019d.json", i)), envelope.toString());
            }
            var recovered = new ReportOutbox(dir.resolve("legacy.json"), "outbox", limits, false);
            recovered.beginRecovery();
            try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                var early = pool.submit(() -> recovered.add("server", "player", report(31)));
                check(early.get() == ReportOutbox.Admission.STORED && ids(recovered, "server").isEmpty(),
                        "Startup captures must not jump ahead of recovered files");
                pool.submit(() -> { recovered.load(2000); return null; }).get();
            }
            check(ids(recovered, "server").equals(List.of("r1", "r2", "r3", "r4")), "Recovery did not preserve the oldest fitting prefix");
            check(recovered.drainOverflow() == 27, "Recovery did not account for displaced records");
            try (var files = Files.list(onDisk.resolve("rejected"))) {
                check(files.count() == 2, "Diagnostic count budget not enforced");
            }
            var first = recovered.prefix("server", "player", world -> true, 1).getFirst();
            recovered.reject(first, "test rejection");
            recovered.sync();
            try (var files = Files.list(onDisk.resolve("rejected"))) {
                long bytes = 0;
                for (Path path : files.toList()) bytes += Files.size(path);
                check(bytes <= limits.rejectedBytes(), "Diagnostic byte budget not enforced");
            }
            var again = new ReportOutbox(dir.resolve("legacy.json"), "outbox", limits, false);
            again.load(2000);
            check(!ids(again, "server").contains("r1"), "A quarantined observation was requeued on restart");
        } finally {
            cleanup(dir);
        }
    }

    private static void scanDuplicatesAndDurableBinding() throws Exception {
        Path dir = Files.createTempDirectory("ppl-outbox-clock");
        try {
            long at = 1_750_000_000_000L;
            var box = new ReportOutbox(dir.resolve("legacy.json"), "scans", ReportOutbox.DEFAULT_LIMITS, true);
            var scan = report(4);
            ObservationId.stamp(scan, at);
            box.add("server", "player", scan);
            var copy = scan.deepCopy();
            var otherId = new JsonObject();
            ObservationId.stamp(otherId, at);
            copy.add("observationId", otherId.get("observationId"));
            check(box.add("server", "player", copy) == ReportOutbox.Admission.COALESCED, "The same capture was stored twice");
            copy.addProperty("withdrawn", true);
            ObservationId.stamp(copy, at + 1000);
            check(box.add("server", "player", copy) == ReportOutbox.Admission.STORED, "A withdrawal was coalesced away");
            box.add("server", "player", report(5));
            box.sync();
            String firstWindow = "aaaaaaaa" + "X".repeat(20);
            var ready = box.bind(box.prefix("server", "player", world -> true, 10), firstWindow);
            var boundIds = ready.stream().map(ObservationPipelineTest::id).toList();
            check(boundIds.get(0).startsWith("v3-aaaaaaaa") && boundIds.get(2).equals("r5"),
                    "A delivery window must bind drafts, not persisted legacy IDs");
            for (int i = 0; i < 2; i++) {
                var aged = ready.get(i).report().deepCopy();
                ObservationId.encodeAge(aged, at + (i == 0 ? 1 : -1) * 30L * 86400_000);
                check(aged.get("ageMs").getAsLong() < 60_000 && !aged.has("observedAtMs"),
                        "Skewed client wall clocks must not affect live capture age");
            }
            box.sync();
            var restart = new ReportOutbox(dir.resolve("legacy.json"), "scans", ReportOutbox.DEFAULT_LIMITS, true);
            restart.load(2000);
            var rebound = restart.bind(restart.prefix("server", "player", world -> true, 10),
                    "bbbbbbbb" + "Y".repeat(20));
            check(boundIds.equals(rebound.stream().map(ObservationPipelineTest::id).toList()),
                    "An upload must keep the same ID/window after restart or retries");
        } finally {
            cleanup(dir);
        }
    }

    private static void versionedAcknowledgements() throws Exception {
        Path dir = Files.createTempDirectory("ppl-outbox-ack");
        try {
            var box = outbox(dir);
            for (int i = 1; i <= 4; i++) box.add("server", "player", report(i));
            box.sync();
            String processed = "{\"observationId\":\"r1\",\"outcome\":\"processed\"}";
            for (String invalid : List.of("{}", "{\"accepted\":4}", "{broken", ack(processed),
                    ack(processed + "," + processed), ack(processed.replace("r1", "unknown")),
                    ack(processed).replace("\"ackVersion\":1", "\"ackVersion\":2"),
                    ack(processed.replace("\"processed\"", "\"retry\"")),
                    ack(processed.replace("\"processed\"", "\"retry\",\"outcome\":\"processed\"")))) {
                check(!flushAcknowledged(box, invalid) && ids(box, "server").equals(List.of("r1", "r2", "r3", "r4")),
                        "Missing, malformed or unexpected acknowledgements must not settle any entries");
            }
            check(!flushAcknowledged(box, ack(processed + """
                    ,{"observationId":"r2","outcome":"retry","reason":"try_later"}
                    ,{"observationId":"r3","outcome":"rejected","reason":"world_not_allowed"}
                    ,{"observationId":"r4","outcome":"duplicate"}
                    """)), "One retry must keep the send incomplete");
            box.sync();
            var restarted = outbox(dir);
            restarted.load(2000);
            check(ids(restarted, "server").equals(List.of("r2")), "Known outcomes should survive restart independently");
            try (var files = Files.list(dir.resolve("outbox/rejected"))) {
                check(files.anyMatch(file -> file.getFileName().toString().contains("world-not-allowed")),
                        "Permanent rejects must retain a diagnostic, not count as delivered");
            }
            check(flushAcknowledged(restarted, ack("{\"observationId\":\"r2\",\"outcome\":\"duplicate\"}"))
                    && restarted.size() == 0, "Duplicate is a successful receipt even after a lost response");
        } finally {
            cleanup(dir);
        }
    }

    private static String ack(String entries) { return "{\"ackVersion\":1,\"outcomes\":[" + entries + "]}"; }

    private static boolean flushAcknowledged(ReportOutbox box, String response) throws Exception {
        return ReportBatch.sendVersioned(box.prefix("server", "player", world -> true, 10), ObservationPipelineTest::id,
                "reports", entries -> PriceApi.serializeBatchBody("test", "server", entries.stream().map(ReportOutbox.Entry::report).toList()),
                null, body -> new ReportBatch.Response(200, response), box::acknowledge, box::reject);
    }

    private static void listingPageBounds() {
        var seen = new ArrayList<String>();
        JsonObject first = page("next");
        first.add("signListings", new JsonArray());
        JsonObject full = ListingPages.load("redstone", 2, 600, cursor -> {
            seen.add(cursor == null ? "first" : cursor);
            return cursor == null ? first : page(null);
        });
        check(seen.equals(List.of("first", "next")) && PriceApi.listingsComplete(full)
                && full.getAsJsonArray("listings").size() == 2, "Cursor was not followed");
        var capped = ListingPages.load("redstone", 1, 200, cursor -> first);
        check(!PriceApi.listingsComplete(capped) && capped.getAsJsonArray("listings").size() == 1,
                "A page limit cannot imply complete stock");
        var failed = ListingPages.load("redstone", 3, 600, cursor -> cursor == null ? first : null);
        check(!PriceApi.listingsComplete(failed), "A later network failure cannot imply complete stock");
        var loop = ListingPages.load("redstone", 3, 600, cursor -> first);
        check(!PriceApi.listingsComplete(loop), "A repeated cursor cannot imply complete stock");
    }

    private static void adjacentChunksMustBeLoaded() {
        BlockPos atEdge = new BlockPos(15, 64, 15);
        check(!SignScanner.allSignChunksLoaded(atEdge, p -> p.getX() < 16), "Unloaded signs must not be invalidated");
        check(SignScanner.allSignChunksLoaded(atEdge, p -> true), "All sides are loaded");
    }

    private static JsonObject page(String next) {
        JsonObject page = new JsonObject();
        var lots = new JsonArray();
        lots.add(new JsonObject());
        page.add("listings", lots);
        if (next != null) page.addProperty("nextCursor", next);
        return page;
    }

    private static ReportOutbox outbox(Path dir) {
        return new ReportOutbox(dir.resolve("legacy.json"), "outbox");
    }

    private static String id(ReportOutbox.Entry entry) {
        return entry.report().get("observationId").getAsString();
    }

    private static List<String> ids(ReportOutbox box, String server) {
        return box.prefix(server, "player", r -> true, 2000).stream().map(ObservationPipelineTest::id).toList();
    }

    private static JsonObject report(int index) {
        var r = new JsonObject();
        r.addProperty("x", index);
        r.addProperty("world", "abc");
        r.addProperty("observationId", "r" + index);
        return r;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void cleanup(Path dir) throws Exception {
        try (var files = Files.walk(dir)) {
            for (Path path : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
