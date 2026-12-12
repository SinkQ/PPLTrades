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
        testBatchPreviewTrimming();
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

    private static void testBatchPreviewTrimming() {
        List<JsonObject> reports = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            JsonObject report = new JsonObject();
            report.addProperty("item", "filled_map");
            report.addProperty("mapPreview", "A".repeat(MapPreview.MAX_BASE64_CHARS));
            reports.add(report);
        }

        PpltradesConfig config = PpltradesConfig.get();
        boolean oldUploadMapPreviews = config.uploadMapPreviews;
        String body;
        try {
            config.uploadMapPreviews = true;
            body = PriceApi.serializeBatchBody("test", "server", reports);
        } finally {
            config.uploadMapPreviews = oldUploadMapPreviews;
        }
        if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65_536) {
            throw new AssertionError("Serialized report batch exceeds the HTTP body limit");
        }
        for (JsonObject report : reports) {
            if (!report.has("mapPreview")) {
                throw new AssertionError("Serializing must not mutate the queued report");
            }
        }
        JsonArray serializedReports = com.google.gson.JsonParser.parseString(body)
                .getAsJsonObject().getAsJsonArray("reports");
        long remaining = serializedReports.asList().stream()
                .filter(report -> report.getAsJsonObject().has("mapPreview")).count();
        if (remaining == 0 || remaining >= reports.size()) {
            throw new AssertionError("Expected only the previews needed to be trimmed");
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
