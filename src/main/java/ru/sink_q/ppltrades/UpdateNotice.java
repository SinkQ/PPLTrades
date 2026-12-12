package ru.sink_q.ppltrades;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.SemanticVersion;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;

import java.net.URI;
import java.util.regex.Pattern;

/**
 * Сообщение в чате о новой версии мода. Номер версии отдаёт сервер цен в /v1/config,
 * а ссылка на обновление задана в клиенте и не зависит от ответа сервера.
 * Показывается один раз за запуск игры для каждой новой версии.
 */
public final class UpdateNotice {
    private static final Pattern LATEST_VERSION_CHARS = Pattern.compile("[A-Za-z0-9.+-]{1,64}");
    static final URI GITHUB_RELEASES = URI.create("https://github.com/SinkQ/PPLTrades/releases/latest");
    private static String notifiedVersion;

    private UpdateNotice() {
    }

    /** Вызывается из сетевого потока после загрузки /v1/config. */
    public static void onConfig(String latestVersion) {
        if (!isValidLatestVersion(latestVersion)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (!PpltradesConfig.get().notifyUpdates || latestVersion.equals(notifiedVersion)
                    || !isNewer(latestVersion, currentVersion()) || mc.player == null) {
                return;
            }
            notifiedVersion = latestVersion;
            Component link = Component.translatable("ppltrades.update.download").withStyle(style -> style
                    .withColor(ChatFormatting.AQUA)
                    .withUnderlined(true)
                    .withClickEvent(new ClickEvent.OpenUrl(GITHUB_RELEASES))
                    .withHoverEvent(new HoverEvent.ShowText(Component.literal(GITHUB_RELEASES.toString()))));
            mc.player.sendSystemMessage(Component.translatable("ppltrades.update.available",
                            Component.literal(latestVersion).withStyle(ChatFormatting.WHITE),
                            Component.literal(currentVersion()).withStyle(ChatFormatting.GRAY))
                    .withStyle(ChatFormatting.GOLD)
                    .append(Component.literal(" "))
                    .append(link));
        });
    }

    static boolean isValidLatestVersion(String version) {
        return version != null && LATEST_VERSION_CHARS.matcher(version).matches();
    }

    static boolean isNewer(String latest, String current) {
        try {
            // строго semver: Version.parse принял бы любую строку и сравнил её как текст
            return SemanticVersion.parse(latest).compareTo(SemanticVersion.parse(current)) > 0;
        } catch (Exception e) {
            return false; // непонятная версия — лучше промолчать, чем звать обновляться зря
        }
    }

    static String currentVersion() {
        return FabricLoader.getInstance().getModContainer(Ppltrades.MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("0");
    }
}
