package ru.sink_q.ppltrades.price;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ru.sink_q.ppltrades.PepeLand;
import ru.sink_q.ppltrades.PrivateJsonFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Ordered, bounded spool. Pending entries hold compact JSON, not decoded object trees. */
final class ReportOutbox {
    private static final Gson GSON = new Gson();
    private static final Pattern FILE = Pattern.compile("[0-9]{19}\\.json");
    private static final int MAX_RECORD_BYTES = 256 * 1024;
    private static final int RECOVERY_BUFFER_BYTES = 1024 * 1024;
    private static final int BORROW_BYTES = 256 * 1024;
    static final long OVERFLOW_WARNING_INTERVAL_NS = java.util.concurrent.TimeUnit.MINUTES.toNanos(1);
    static final Limits DEFAULT_LIMITS = new Limits(2_000, 24 * 1024 * 1024, 32 * 1024 * 1024, 64, 2 * 1024 * 1024);

    record Limits(int count, long diskBytes, long retainedBytes, int rejectedCount, long rejectedBytes) {}
    enum Admission { STORED, COALESCED, FULL, TOO_LARGE }
    record Entry(long number, String server, String account, JsonObject report) {}
    private record ScanPlace(String server, String account, String world, String dimension, int x, int y, int z) {}
    private record Payload(String server, String account, String id, String world, String json, int bytes,
                           ScanPlace place, long capture, long fingerprint) {
        long retainedBytes() {
            // Compact strings retain at most two bytes per UTF-16 code unit. Budget
            // duplicated metadata, indexes, and JVM objects separately as well.
            return 2L * bytes + 896;
        }
        JsonObject envelope() { return JsonParser.parseString(json).getAsJsonObject(); }
    }
    private record Settlement(Payload payload, String reason) {}

    private final Path legacy;
    private final Path directory;
    private final Path diagnostics;
    final AtomicBoolean syncScheduled = new AtomicBoolean();
    private final Object disk = new Object();
    private final Limits limits;
    private final boolean coalesceScans;
    private final TreeMap<Long, Payload> pending = new TreeMap<>();
    private final LinkedHashMap<Long, Payload> unwritten = new LinkedHashMap<>();
    private final LinkedHashMap<Long, Settlement> settling = new LinkedHashMap<>();
    private final HashMap<ScanPlace, Long> latestScan = new HashMap<>();
    private final List<Payload> early = new ArrayList<>();
    private int earlyBytes;
    private long diskBytes;
    private long retainedBytes;
    private long sequence;
    private long overflow;
    private boolean overflowWarned;
    private long lastOverflowWarningNs;
    private boolean recovering;
    private boolean recoveryFailed;

    ReportOutbox(Path legacy, String spoolName) {
        this(legacy, spoolName, DEFAULT_LIMITS, "ppltrades-sign-outbox".equals(spoolName));
    }

    ReportOutbox(Path legacy, String spoolName, Limits limits, boolean coalesceScans) {
        this.legacy = legacy;
        this.limits = limits;
        this.coalesceScans = coalesceScans;
        directory = legacy.resolveSibling(spoolName);
        diagnostics = directory.resolve("rejected");
    }

    synchronized void beginRecovery() { recovering = true; }
    synchronized boolean recovering() { return recovering; }
    synchronized boolean atCapacity() {
        return recovering || pending.size() + settling.size() >= limits.count()
                || diskBytes >= limits.diskBytes() || retainedBytes >= limits.retainedBytes();
    }
    synchronized long drainOverflow() {
        long count = overflow;
        overflow = 0;
        return count;
    }

    /** Report the first refusal immediately, and aggregate subsequent refusals. */
    synchronized long drainOverflowWarning(long nowNs) {
        if (overflow == 0 || (overflowWarned && nowNs - lastOverflowWarningNs < OVERFLOW_WARNING_INTERVAL_NS)) {
            return 0;
        }
        overflowWarned = true;
        lastOverflowWarningNs = nowNs;
        return drainOverflow();
    }

    /** Scan a pre-limit spool in the I/O worker, retaining only a bounded FIFO prefix. */
    void load(int legacyLimit) throws IOException {
        synchronized (disk) {
            var recovered = new TreeMap<Long, Payload>();
            long maximum = 0;
            boolean failed = false;
            long bytes = 0;
            long memory = 0;
            long rejected = 0;
            // Opening/visiting the directory can fail before the high-water sequence
            // is known. In that case do not resume writes into unexamined files.
            boolean scanned = false;
            var migrated = new ArrayList<Payload>();
            boolean hadLegacy = false;
            boolean partialLegacy = false;
            try {
                if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                    checkDirectory(directory);
                    try (var files = Files.newDirectoryStream(directory, f -> FILE.matcher(f.getFileName().toString()).matches())) {
                        for (Path path : files) {
                            long number;
                            try {
                                number = Long.parseLong(path.getFileName().toString().substring(0, 19));
                            } catch (NumberFormatException ignored) {
                                failed = true;
                                continue;
                            }
                            maximum = Math.max(maximum, number);
                            try {
                                String raw = PrivateJsonFiles.readIfExists(path, MAX_RECORD_BYTES);
                                if (raw == null) continue;
                                JsonObject data = QueueJson.parseRecord(raw);
                                Payload item = payload(text(data, "server"), text(data, "account"), data.getAsJsonObject("report"));
                                if (item.bytes() > MAX_RECORD_BYTES) throw new IOException("record too large");
                                recovered.put(number, new Payload(item.server(), item.account(), item.id(), item.world(), item.json(),
                                        Math.max(item.bytes(), raw.getBytes(StandardCharsets.UTF_8).length), item.place(),
                                        item.capture(), item.fingerprint()));
                                bytes += recovered.get(number).bytes();
                                memory += recovered.get(number).retainedBytes();
                            } catch (IOException | RuntimeException bad) {
                                failed = true;
                                rejected++;
                                quarantine(path);
                            }
                            while (recovered.size() > limits.count() || bytes > limits.diskBytes() || memory > limits.retainedBytes()) {
                                var last = recovered.pollLastEntry();
                                bytes -= last.getValue().bytes();
                                memory -= last.getValue().retainedBytes();
                                rejected++;
                                quarantine(path(last.getKey()));
                            }
                        }
                    }
                }
                scanned = true;
                var known = new HashSet<String>();
                recovered.values().forEach(p -> known.add(p.id()));
                int[] index = {0};
                long[] available = {limits.diskBytes() - bytes, limits.retainedBytes() - memory};
                long[] legacyOverflow = {0};
                try {
                    QueueJson.LegacyRead legacyRead = QueueJson.forEachRecord(legacy, legacyLimit, report -> {
                        int entryIndex = index[0]++;
                        if (text(report, "observationId").isEmpty()) {
                            String source = "legacy:" + entryIndex + ":" + report;
                            report.addProperty("observationId", UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString());
                        }
                        if (!known.add(text(report, "observationId"))) return;
                        var item = payload("", "", report);
                        if (item.bytes() > MAX_RECORD_BYTES || item.bytes() > available[0] || item.retainedBytes() > available[1]
                                || recovered.size() + migrated.size() >= limits.count()) {
                            legacyOverflow[0]++;
                            return;
                        }
                        available[0] -= item.bytes();
                        available[1] -= item.retainedBytes();
                        migrated.add(item);
                    });
                    hadLegacy = legacyRead.exists();
                    partialLegacy = legacyRead.truncatedEntries() > 0;
                    rejected += legacyRead.truncatedEntries();
                } finally {
                    rejected += legacyOverflow[0];
                    partialLegacy |= legacyOverflow[0] > 0;
                }
            } finally {
                synchronized (this) {
                    sequence = Math.max(sequence, maximum);
                    recovered.forEach(this::restore);
                    overflow += rejected;
                    if (scanned) {
                        migrated.forEach(this::admit);
                        early.forEach(this::admit);
                    } else {
                        recoveryFailed = true;
                        overflow += early.size();
                    }
                    early.clear();
                    earlyBytes = 0;
                    recovering = false;
                }
            }
            if (hadLegacy) {
                sync();
                if (partialLegacy) preserveLegacyBackup();
                else PrivateJsonFiles.delete(legacy);
            }
            if (failed) throw new IOException("some outbox records could not be recovered");
        }
    }

    Admission add(String server, String account, JsonObject report) {
        if (text(report, "observationId").isEmpty()) {
            report = report.deepCopy();
            long captured = number(report, "observedAtMs", System.currentTimeMillis());
            ObservationId.stamp(report, captured);
        }
        Payload item = payload(server, account, report);
        synchronized (this) {
            if (recoveryFailed) {
                overflow++;
                return Admission.FULL;
            }
            if (item.bytes() > MAX_RECORD_BYTES) {
                overflow++;
                return Admission.TOO_LARGE;
            }
            if (recovering) {
                if (early.size() >= 128 || earlyBytes + item.retainedBytes() > RECOVERY_BUFFER_BYTES) {
                    overflow++;
                    return Admission.FULL;
                }
                early.add(item);
                earlyBytes += (int) item.retainedBytes();
                return Admission.STORED;
            }
            return admit(item);
        }
    }

    private Admission admit(Payload item) {
        if (item.place() != null) {
            Payload before = pending.get(latestScan.getOrDefault(item.place(), 0L));
            // An identical later scan can refresh evidence or supersede a foreign observation.
            // Coalesce only the exact same capture, and never search across a later transition.
            if (before != null && item.capture() == before.capture() && item.fingerprint() == before.fingerprint()
                    && sameScan(before, item)) return Admission.COALESCED;
        }
        if (sequence == Long.MAX_VALUE || item.bytes() > MAX_RECORD_BYTES || pending.size() + settling.size() >= limits.count()
                || diskBytes + item.bytes() > limits.diskBytes()
                || retainedBytes + item.retainedBytes() > limits.retainedBytes()) {
            overflow++;
            return Admission.FULL;
        }
        long next = ++sequence;
        restore(next, item);
        unwritten.put(next, item);
        return Admission.STORED;
    }

    private void restore(long number, Payload p) {
        pending.put(number, p);
        if (p.place() != null) latestScan.put(p.place(), number);
        diskBytes += p.bytes();
        retainedBytes += p.retainedBytes();
    }

    List<Entry> prefix(String server, String account, Predicate<String> allowedWorld, int limit) {
        var selected = new ArrayList<Map.Entry<Long, Payload>>();
        // Existing spool files retain the original login address. All official entry
        // points share the same backend; account and world checks still apply.
        boolean official = PepeLand.isOfficialAddress(server);
        var aliases = new HashMap<String, Boolean>();
        synchronized (this) {
            if (recovering || recoveryFailed || limit <= 0) return List.of();
            int bytes = 0;
            for (var it = pending.entrySet().iterator(); it.hasNext();) {
                var row = it.next();
                Payload p = row.getValue();
                long id = row.getKey(); // TreeMap can replace a node's key when removing it
                if ((!p.server().isEmpty() && !p.server().equals(server)
                        && !(official && aliases.computeIfAbsent(p.server(), PepeLand::isOfficialAddress)))
                        || (!p.account().isEmpty() && !p.account().equals(account))
                        || !allowedWorld.test(p.world())) continue;
                if (!selected.isEmpty() && bytes + p.bytes() > BORROW_BYTES) break;
                selected.add(Map.entry(id, p));
                bytes += p.bytes();
                if (selected.size() == limit) break;
            }
        }
        return selected.stream().map(row -> {
            Payload p = row.getValue();
            return new Entry(row.getKey(), p.server(), p.account(), p.envelope().getAsJsonObject("report"));
        }).toList();
    }

    /** Bind drafts once and persist the bound IDs before making any HTTP request containing them. */
    List<Entry> bind(List<Entry> entries, String window) {
        synchronized (disk) {
            synchronized (this) {
                var ready = new ArrayList<Entry>(entries.size());
                for (Entry entry : entries) {
                    Payload before = pending.get(entry.number());
                    if (before == null) throw new IllegalStateException("observation no longer pending");
                    JsonObject report = before.envelope().getAsJsonObject("report");
                    if (ObservationId.draft(before.id())) {
                        report.addProperty("observationId", ObservationId.bind(before.id(), window));
                        Payload after = payload(entry.server(), entry.account(), report);
                        if (after.bytes() < before.bytes()) {
                            after = new Payload(after.server(), after.account(), after.id(), after.world(), after.json(),
                                    before.bytes(), after.place(), after.capture(), after.fingerprint());
                        }
                        pending.put(entry.number(), after);
                        unwritten.put(entry.number(), after);
                        diskBytes += after.bytes() - before.bytes();
                        retainedBytes += after.retainedBytes() - before.retainedBytes();
                    }
                    ready.add(new Entry(entry.number(), entry.server(), entry.account(), report));
                }
                return ready;
            }
        }
    }

    synchronized int size() { return pending.size() + early.size(); }
    synchronized boolean needsSync() { return !unwritten.isEmpty() || !settling.isEmpty(); }

    synchronized void acknowledge(List<Entry> sent) {
        for (Entry entry : sent) finish(entry, null);
    }

    synchronized void reject(Entry entry, String reason) { finish(entry, reason); }

    private void finish(Entry entry, String reason) {
        Payload p = pending.remove(entry.number());
        if (p != null) settle(entry.number(), p, reason);
    }

    private void settle(long number, Payload p, String reason) {
        if (p.place() != null) latestScan.remove(p.place(), number);
        unwritten.remove(number);
        // Keep its reservation until the file is actually removed/moved. Disk I/O failure
        // must never let acknowledged files or unsettled rejections grow without bounds.
        settling.put(number, new Settlement(p, reason));
    }

    void sync() throws IOException {
        synchronized (disk) {
            List<java.util.Map.Entry<Long, Payload>> writes;
            List<java.util.Map.Entry<Long, Settlement>> deletes;
            synchronized (this) {
                if (recovering) return;
                writes = List.copyOf(unwritten.entrySet());
                deletes = List.copyOf(settling.entrySet());
            }
            if (writes.isEmpty() && deletes.isEmpty()) return;
            checkDirectory(directory);
            for (var next : deletes) {
                long id = next.getKey();
                Settlement finalState = next.getValue();
                Path file = path(id);
                if (finalState.reason() == null) {
                    PrivateJsonFiles.delete(file);
                } else {
                    if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) write(file, finalState.payload());
                    quarantine(file, finalState.reason());
                }
                synchronized (this) {
                    settling.remove(id);
                    diskBytes -= finalState.payload().bytes();
                    retainedBytes -= finalState.payload().retainedBytes();
                }
            }
            for (var next : writes) {
                long id = next.getKey();
                synchronized (this) {
                    if (!unwritten.containsKey(id)) continue;
                }
                write(path(id), next.getValue());
                synchronized (this) { unwritten.remove(id); }
            }
        }
    }

    private void quarantine(Path file) throws IOException { quarantine(file, "recovery overflow or invalid record"); }

    /** Keep an incomplete import recoverable, but move it away from the auto-import path. */
    private void preserveLegacyBackup() throws IOException {
        String base = legacy.getFileName() + ".overflow-backup";
        for (long suffix = 0; ; suffix++) {
            String name = suffix == 0 ? base : base + "-" + suffix;
            try {
                // Deliberately omit REPLACE_EXISTING: an older manual-recovery copy is immutable.
                Files.move(legacy, legacy.resolveSibling(name));
                return;
            } catch (FileAlreadyExistsException alreadySaved) {
                // Pick the next name rather than replacing an earlier backup.
            }
        }
    }

    private void quarantine(Path file, String reason) throws IOException {
        checkDirectory(diagnostics);
        long size = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).size();
        if (limits.rejectedCount() == 0 || size > limits.rejectedBytes()) {
            PrivateJsonFiles.delete(file);
            return;
        }
        // Normalize the directory on each rare rejection; newer entries displace older ones.
        var records = new ArrayList<Path>();
        long total = 0;
        try (var stream = Files.newDirectoryStream(diagnostics, "*.json")) {
            for (Path p : stream) {
                records.add(p);
                total += Files.size(p);
            }
        }
        records.sort(java.util.Comparator.comparing(p -> p.getFileName().toString()));
        for (int i = 0; records.size() - i >= limits.rejectedCount() || total + size > limits.rejectedBytes(); i++) {
            Path oldest = records.get(i);
            total -= Files.size(oldest);
            PrivateJsonFiles.delete(oldest);
        }
        String label = reason.replaceAll("[^A-Za-z0-9]+", "-");
        Path target = diagnostics.resolve(String.format(Locale.ROOT, "%019d-%s-%s",
                System.currentTimeMillis(), UUID.randomUUID().toString().substring(0, 8), label + "-" + file.getFileName()));
        try {
            Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(file, target); // same spool, no copy/delete fallback
        }
    }

    private Payload payload(String server, String account, JsonObject report) {
        String id = text(report, "observationId");
        if (id.isEmpty() || id.length() > 64 || server.length() > 255 || account.length() > 36) {
            throw new IllegalArgumentException("invalid outbox metadata");
        }
        var data = new JsonObject();
        data.addProperty("server", server);
        data.addProperty("account", account);
        data.add("report", report);
        String json = GSON.toJson(data);
        long capture = number(report, "observedAtMs", -1);
        ScanPlace place = !coalesceScans || capture < 0 ? null : new ScanPlace(server, account, text(report, "world"),
                text(report, "dimension"), (int) number(report, "x", 0), (int) number(report, "y", 0), (int) number(report, "z", 0));
        long fingerprint = 0;
        if (place != null) {
            for (var e : report.entrySet()) {
                if (!"observationId".equals(e.getKey())) fingerprint += e.hashCode();
            }
        }
        return new Payload(server, account, id, text(report, "world"), json, json.getBytes(StandardCharsets.UTF_8).length, place, capture, fingerprint);
    }

    private static boolean sameScan(Payload previous, Payload next) {
        var a = previous.envelope().getAsJsonObject("report");
        var b = next.envelope().getAsJsonObject("report");
        a.remove("observationId");
        b.remove("observationId");
        return a.equals(b);
    }

    private static String text(JsonObject data, String field) {
        var element = data.get(field);
        return element instanceof com.google.gson.JsonPrimitive p && p.isString() ? p.getAsString() : "";
    }

    private static long number(JsonObject data, String field, long fallback) {
        var element = data.get(field);
        return element instanceof com.google.gson.JsonPrimitive p && p.isNumber() ? p.getAsLong() : fallback;
    }

    private static void write(Path file, Payload p) throws IOException {
        PrivateJsonFiles.write(file, MAX_RECORD_BYTES, writer -> writer.write(p.json()));
    }

    private static void checkDirectory(Path path) throws IOException {
        Files.createDirectories(path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("invalid outbox directory");
    }

    private Path path(long number) { return directory.resolve(String.format(Locale.ROOT, "%019d.json", number)); }
}
