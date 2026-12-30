package ru.sink_q.ppltrades.price;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.world.level.material.MapColor;
import ru.sink_q.ppltrades.PpltradesConfig;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Checks the local map preview encoding and size-safe report serialization. */
public final class MapPreviewTest {
    public static void main(String[] args) throws Exception {
        run();
    }

    static void run() throws Exception {
        if (!new PpltradesConfig().uploadMapPreviews) {
            throw new AssertionError("New installations should upload public map previews by default");
        }
        testPreviewEncoding();
        testBatchPreviewsSurviveSplit();
        testDisabledPreviewStripping();
    }

    private static void testPreviewEncoding() throws Exception {
        byte[] colors = new byte[MapPreview.SIZE * MapPreview.SIZE];
        java.util.Arrays.fill(colors, (byte) 4);
        colors[0] = 8;

        String encoded = MapPreview.encodeLockedColors(colors, true);
        if (encoded == null || encoded.length() > MapPreview.MAX_BASE64_CHARS
                || !encoded.matches("[A-Za-z0-9+/]*={0,2}")) {
            throw new AssertionError("Expected a bounded standard-base64 preview");
        }
        byte[] png = Base64.getDecoder().decode(encoded);
        var image = ImageIO.read(new ByteArrayInputStream(png));
        if (image == null || image.getWidth() != 128 || image.getHeight() != 128
                || image.getRGB(0, 0) != MapColor.getColorFromPackedId(8)
                || image.getRGB(1, 0) != MapColor.getColorFromPackedId(4)) {
            throw new AssertionError("Unexpected map preview PNG dimensions or colors");
        }
        if (MapPreview.encodeLockedColors(colors, false) != null
                || MapPreview.encodeLockedColors(new byte[colors.length], true) != null
                || MapPreview.encodeLockedColors(new byte[colors.length - 1], true) != null) {
            throw new AssertionError("Unlocked, blank, or malformed map colors must be omitted");
        }
    }

    private static void testBatchPreviewsSurviveSplit() throws Exception {
        List<JsonObject> reports = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            JsonObject report = new JsonObject();
            report.addProperty("item", "filled_map");
            report.addProperty("mapPreview", "A".repeat(MapPreview.MAX_BASE64_CHARS));
            JsonObject mapSet = new JsonObject();
            mapSet.addProperty("kind", "shulker");
            mapSet.addProperty("count", i + 1);
            report.add("mapSet", mapSet);
            report.add("slots", JsonParser.parseString("""
                    [{"slot":0,"item":"shulker_box","count":1,"contents":[{"item":"filled_map","count":%d}]}]
                    """.formatted(i + 1)));
            reports.add(report);
        }

        PpltradesConfig config = PpltradesConfig.get();
        boolean oldUploadMapPreviews = config.uploadMapPreviews;
        List<String> sentBodies = new ArrayList<>();
        List<JsonObject> acknowledged = new ArrayList<>();
        try {
            config.uploadMapPreviews = true;
            String fullBody = PriceApi.serializeBatchBody("test", "server", reports);
            if (fullBody.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= ReportBatch.MAX_BYTES) {
                throw new AssertionError("Fixture should require ordered batch splitting");
            }
            boolean sent = ReportBatch.send(reports,
                    batch -> PriceApi.serializeBatchBody("test", "server", batch),
                    body -> {
                        if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > ReportBatch.MAX_BYTES) {
                            throw new AssertionError("ReportBatch sent an oversized body");
                        }
                        sentBodies.add(body);
                        return ReportBatch.Outcome.ACCEPTED;
                    }, acknowledged::addAll);
            if (!sent || acknowledged.size() != reports.size()) {
                throw new AssertionError("All reports should be acknowledged after splitting");
            }
        } finally {
            config.uploadMapPreviews = oldUploadMapPreviews;
        }
        for (JsonObject report : reports) {
            if (!report.has("mapPreview") || !report.has("mapSet")) {
                throw new AssertionError("Serialization must not mutate queued map data");
            }
        }
        long transmittedPreviews = 0;
        for (String body : sentBodies) {
            JsonArray serializedReports = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("reports");
            transmittedPreviews += serializedReports.asList().stream()
                    .filter(report -> report.getAsJsonObject().has("mapPreview")).count();
            if (serializedReports.asList().stream().anyMatch(report -> !report.getAsJsonObject().has("mapSet"))) {
                throw new AssertionError("Batch compaction discarded mapSet");
            }
            for (var entry : serializedReports) {
                var report = entry.getAsJsonObject();
                var contents = report.getAsJsonArray("slots").get(0).getAsJsonObject().getAsJsonArray("contents");
                if (!contents.get(0).getAsJsonObject().get("count").equals(report.getAsJsonObject("mapSet").get("count"))) {
                    throw new AssertionError("Map set lost its matching inventory");
                }
            }
        }
        if (transmittedPreviews != reports.size()) {
            throw new AssertionError("Batch splitting or compaction lost map previews");
        }
    }

    private static void testDisabledPreviewStripping() {
        PpltradesConfig config = PpltradesConfig.get();
        boolean oldCollectPrices = config.collectPrices;
        boolean oldUploadMapPreviews = config.uploadMapPreviews;
        JsonObject report = new JsonObject();
        report.addProperty("item", "filled_map");
        report.addProperty("count", 1);
        report.addProperty("mapPreview", "encoded-preview");
        try {
            config.collectPrices = true;
            config.uploadMapPreviews = false;
            assertPreviewOmittedButReportKept(report);

            config.uploadMapPreviews = true;
            config.collectPrices = false;
            assertPreviewOmittedButReportKept(report);
        } finally {
            config.collectPrices = oldCollectPrices;
            config.uploadMapPreviews = oldUploadMapPreviews;
        }
    }

    private static void assertPreviewOmittedButReportKept(JsonObject queuedReport) {
        String body = PriceApi.serializeBatchBody("test", "server", List.of(queuedReport));
        JsonObject sentReport = JsonParser.parseString(body).getAsJsonObject()
                .getAsJsonArray("reports").get(0).getAsJsonObject();
        if (sentReport.has("mapPreview") || !"filled_map".equals(sentReport.get("item").getAsString())
                || sentReport.get("count").getAsInt() != 1 || !queuedReport.has("mapPreview")) {
            throw new AssertionError("Disabled map previews should be omitted without dropping or mutating the queued report");
        }
    }
}
