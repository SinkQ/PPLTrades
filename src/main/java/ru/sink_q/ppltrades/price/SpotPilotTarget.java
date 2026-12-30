package ru.sink_q.ppltrades.price;

import ru.sink_q.ppltrades.PpltradesConfig;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Pin the public exchange independently of user-configured price servers and mirrors. */
final class SpotPilotTarget {
    static final String PROPERTY = "ppltrades.spotPilotOrigin";
    static final String FILE = "ppltrades-spot-pilot.txt";
    private static final int MAX_BYTES = 512;

    private SpotPilotTarget() {}

    static String configured(Path configDir, String override) {
        if (override != null) {
            return normalize(override);
        }
        Path file = configDir.resolve(FILE);
        if (Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return PpltradesConfig.DEFAULT_API_URL;
        }
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        try (var stream = Files.newInputStream(file)) {
            byte[] data = stream.readNBytes(MAX_BYTES + 1);
            return data.length <= MAX_BYTES ? normalize(new String(data, StandardCharsets.UTF_8)) : "";
        } catch (IOException | SecurityException ignored) {
            return "";
        }
    }

    static String normalize(String value) {
        if (value == null || value.length() > MAX_BYTES) {
            return "";
        }
        try {
            URI origin = URI.create(value.strip());
            String host = origin.getHost();
            int port = origin.getPort();
            if (!"https".equalsIgnoreCase(origin.getScheme()) || host == null
                    || !host.matches("[A-Za-z0-9.-]+") || host.endsWith(".") || port == 0 || port > 65535
                    || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                    || origin.getRawFragment() != null
                    || !(origin.getRawPath().isEmpty() || "/".equals(origin.getRawPath()))) {
                return "";
            }
            String canonical = "https://" + host.toLowerCase(Locale.ROOT) + (port < 0 || port == 443 ? "" : ":" + port);
            if (PpltradesConfig.DEFAULT_API_URL.equalsIgnoreCase(canonical)
                    || PpltradesConfig.BUILTIN_MIRROR_URLS.contains(canonical)) {
                return "";
            }
            return canonical;
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    static boolean allows(String path, boolean write) {
        if (path == null) {
            return false;
        }
        if (write) {
            return "/v1/exchange/wallet/withdrawals".equals(path)
                    || "/v1/exchange/wallet/deposit-notices".equals(path)
                    || path.matches("/v1/exchange/offerings/[1-9][0-9]{0,15}/(preview|buy)")
                    || "/v1/exchange/preview".equals(path) || "/v1/exchange/orders".equals(path)
                    || path.matches("/v1/exchange/orders/[1-9][0-9]{0,15}/cancel");
        }
        return "/v1/config".equals(path) || "/v1/exchange/wallet".equals(path)
                || "/v1/exchange/instruments".equals(path)
                || "/v1/exchange/account".equals(path)
                || path.matches("/v1/exchange/market\\?symbol=[A-Z][A-Z0-9]{1,7}(&depth=[1-9][0-9]?)?")
                || path.matches("/v1/exchange/candles\\?symbol=[A-Z][A-Z0-9]{1,7}"
                        + "(&interval=(1m|5m|1h|1d))?(&limit=([1-9][0-9]{0,2}))?")
                || path.matches("/v1/exchange/orders(\\?limit=(?:[1-9][0-9]?|100))?");
    }

    static boolean publicRead(String path) {
        return "/v1/config".equals(path) || "/v1/exchange/instruments".equals(path)
                || (path != null && path.startsWith("/v1/exchange/candles?"));
    }
}
