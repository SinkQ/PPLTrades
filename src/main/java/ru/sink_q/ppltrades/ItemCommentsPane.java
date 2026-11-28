package ru.sink_q.ppltrades;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Util;
import ru.sink_q.ppltrades.price.PriceApi;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Лента обсуждения конкретного товара. Все изменения интерфейса — в игровом потоке. */
final class ItemCommentsPane {
    private static final int MAX_TEXT = 280;
    private static final int PAGE_SIZE = 30;
    private static final int MAX_COMMENTS = PAGE_SIZE * 6;
    private static final int TEXT = 0xFFE6E6E6;
    private static final int MUTED = 0xFFA0A0A0;
    private static final int ACCENT = 0xFF53DCCE;
    private static final int ERROR = 0xFFFF8585;
    private static final int FLAG_SIZE = 16;
    private static final Pattern NICK = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    private record ReportTarget(String source, long id) {}

    private record Card(long id, String source, UUID author, String nick, long createdAt, List<FormattedCharSequence> lines) {
        int height() {
            return Math.max(31, 19 + lines.size() * 10);
        }
    }

    private static final class Notice {
        private static final int VERSION = 1;
        private static final int MAX_BYTES = 256;
        private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("ppltrades-comments-notice.json");
        private static boolean confirmed = read();

        private static boolean read() {
            try {
                String source = PrivateJsonFiles.readIfExists(FILE, MAX_BYTES);
                return source != null && new JsonPrimitive(VERSION).equals(
                        JsonParser.parseString(source).getAsJsonObject().get("confirmedVersion"));
            } catch (IOException | RuntimeException ignored) {
                return false;
            }
        }

        private static void confirm() {
            confirmed = true;
            try {
                PrivateJsonFiles.write(FILE, MAX_BYTES, writer -> writer.write("{\"confirmedVersion\":" + VERSION + "}"));
            } catch (IOException ignored) {
                Ppltrades.LOGGER.warn("Не удалось сохранить подтверждение предупреждения о комментариях");
            }
        }
    }

    private final String key;
    private final List<Card> cards = new ArrayList<>();
    private final Map<UUID, CompletableFuture<Identifier>> heads = new HashMap<>();
    private final Set<ReportTarget> reported = new HashSet<>();
    private Font font;
    private EditBox input;
    private Button send, refresh, older, confirm;
    private List<FormattedCharSequence> noticeLines = List.of();
    private String draft = "";
    private String feedback;
    private boolean feedbackError, visible, loaded, loading, sending, loadFailed;
    private Long nextBefore;
    private int left, width, top, composerY, scroll;

    ItemCommentsPane(String key) {
        this.key = key;
    }

    void init(Font font, Consumer<AbstractWidget> add) {
        this.font = font;
        input = new EditBox(font, 0, 0, 50, 18, label("hint"));
        input.setMaxLength(MAX_TEXT * 2);
        input.setHint(label("hint"));
        input.setValue(draft);
        input.setResponder(value -> {
            draft = value;
            feedback = null;
            updateControls();
        });
        send = Button.builder(label("send"), b -> submit()).bounds(0, 0, 80, 18).build();
        refresh = Button.builder(label("refresh"), b -> load(null)).bounds(0, 0, 70, 16).build();
        older = Button.builder(label("more"), b -> {
            if (nextBefore != null) {
                load(nextBefore);
            }
        }).bounds(0, 0, 58, 16).build();
        confirm = Button.builder(label("confirm"), b -> {
            Notice.confirm();
            updateControls();
            load(null);
        }).bounds(0, 0, 108, 20).build();
        add.accept(input);
        add.accept(send);
        add.accept(refresh);
        add.accept(older);
        add.accept(confirm);
    }

    void layout(boolean show, int x, int w, int tabsY, int bottom) {
        left = x;
        width = w;
        top = tabsY + 22;
        composerY = bottom - 24;
        visible = show;
        if (!show) {
            input.setFocused(false);
        }
        input.setX(x);
        input.setY(composerY);
        input.setWidth(w - 86);
        send.setX(x + w - 80);
        send.setY(composerY);
        refresh.setX(x + w - 70);
        refresh.setY(tabsY);
        older.setX(x + w - 134);
        older.setY(tabsY);
        if (show && key != null && !Notice.confirmed) {
            noticeLines = font.split(label("notice"), w - 16);
            confirm.setX(x + (w - confirm.getWidth()) / 2);
            confirm.setY(Math.min(composerY, top + 23 + noticeLines.size() * 10));
        }
        updateControls();
        if (show && !loaded && !loadFailed) {
            load(null);
        }
    }

    private void updateControls() {
        if (send == null) {
            return;
        }
        boolean feedVisible = visible && Notice.confirmed;
        confirm.visible = visible && !feedVisible && key != null;
        confirm.active = confirm.visible;
        input.visible = send.visible = refresh.visible = feedVisible;
        older.visible = feedVisible && nextBefore != null && cards.size() < MAX_COMMENTS;
        refresh.active = feedVisible && key != null && !loading && !sending;
        older.active = refresh.active;
        input.setEditable(key != null && !sending);
        send.active = feedVisible && key != null && !loading && !sending && validText(draft.strip());
    }

    private void load(Long before) {
        if (!visible || !Notice.confirmed || key == null || loading || sending) {
            return;
        }
        loading = true;
        loadFailed = false;
        feedback = null;
        updateControls();
        PriceApi.fetchComments(key, before, (source, json) -> {
            loading = false;
            try {
                if (source == null || json == null || !key.equals(string(json, "key"))) {
                    throw new IllegalArgumentException();
                }
                var items = json.getAsJsonArray("comments");
                if (items.size() > PAGE_SIZE) {
                    throw new IllegalArgumentException();
                }
                var page = new ArrayList<Card>();
                long previous = before == null ? Long.MAX_VALUE : before;
                for (JsonElement element : items) {
                    Card card = parse(source, element);
                    if (card.id() >= previous) {
                        throw new IllegalArgumentException();
                    }
                    previous = card.id();
                    page.add(card);
                }
                var cursor = json.get("nextBefore");
                Long next = cursor == null || cursor.isJsonNull() ? null : positive(cursor);
                if (next != null && (page.isEmpty() || next != previous)) {
                    throw new IllegalArgumentException();
                }
                if (before == null) {
                    cards.clear();
                    scroll = 0;
                }
                cards.addAll(page.subList(0, Math.min(page.size(), MAX_COMMENTS - cards.size())));
                nextBefore = next;
                loaded = true;
            } catch (RuntimeException e) {
                loadFailed = true;
            }
            updateControls();
        });
    }

    boolean submitFocused() {
        if (visible && Notice.confirmed && input.isFocused()) {
            submit();
            return true;
        }
        return false;
    }

    private void submit() {
        if (!send.active) {
            return;
        }
        sending = true;
        updateControls();
        PriceApi.postComment(key, draft.strip(), (status, json) -> {
            sending = false;
            Card posted = null;
            if (status == 201 && json != null) {
                try {
                    posted = parse(null, json.get("comment"));
                } catch (RuntimeException ignored) {
                    // Keep the draft if the server response cannot confirm the comment.
                }
            }
            if (posted != null) {
                if (cards.isEmpty() || posted.id() > cards.getFirst().id()) {
                    cards.addFirst(posted);
                    if (cards.size() > MAX_COMMENTS) {
                        cards.removeLast();
                    }
                }
                input.setValue("");
                scroll = 0;
                feedbackError = false;
                feedback = "posted";
                if (!loaded) {
                    load(null);
                }
            } else {
                feedbackError = true;
                feedback = switch (status) {
                    case 401 -> "auth";
                    case 403 -> "forbidden";
                    case 429 -> "slow";
                    case 400 -> "invalid";
                    case 422 -> json != null && new JsonPrimitive("comment_blocked").equals(json.get("error"))
                            ? "blocked" : "invalid";
                    default -> "post_failed";
                };
            }
            updateControls();
        });
    }

    private Card parse(String source, JsonElement element) {
        JsonObject object = element.getAsJsonObject();
        String uuid = string(object, "uuid");
        String nick = string(object, "nickname");
        String text = string(object, "text");
        if (!UUID_TEXT.matcher(uuid).matches() || !NICK.matcher(nick).matches() || !validText(text)) {
            throw new IllegalArgumentException();
        }
        if (uuid.length() == 32) {
            uuid = uuid.substring(0, 8) + "-" + uuid.substring(8, 12) + "-" + uuid.substring(12, 16)
                    + "-" + uuid.substring(16, 20) + "-" + uuid.substring(20);
        }
        return new Card(positive(object.get("id")), source, UUID.fromString(uuid), nick, positive(object.get("createdAt")),
                font.split(Component.literal(text.replace('\u00a7', '\uFFFD')), width - 42));
    }

    private static long positive(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException();
        }
        long n = value.getAsBigDecimal().longValueExact();
        if (n <= 0) {
            throw new IllegalArgumentException();
        }
        return n;
    }

    private static String string(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException();
        }
        return value.getAsString();
    }

    private static boolean validText(String text) {
        return !text.isBlank() && text.length() <= MAX_TEXT * 2
                && text.codePointCount(0, text.length()) <= MAX_TEXT
                && text.codePoints().noneMatch(c -> Character.isISOControl(c)
                || Character.getType(c) == Character.LINE_SEPARATOR
                || Character.getType(c) == Character.PARAGRAPH_SEPARATOR);
    }

    private int feedBottom() {
        return composerY - 15;
    }

    private int totalHeight() {
        return cards.stream().mapToInt(Card::height).sum();
    }

    private int scrollLimit() {
        return Math.max(0, totalHeight() - Math.max(0, feedBottom() - top));
    }

    boolean mouseScrolled(double x, double y, double delta) {
        if (!visible || !Notice.confirmed || x < left || x >= left + width || y < top || y >= feedBottom() || delta == 0) {
            return false;
        }
        scroll = Math.clamp(scroll - (int) Math.signum(delta) * 25, 0, scrollLimit());
        return true;
    }

    boolean mouseClicked(MouseButtonEvent event, Screen parent) {
        if (!visible || !Notice.confirmed || event.button() != InputConstants.MOUSE_BUTTON_LEFT
                || event.y() < top || event.y() >= feedBottom()) {
            return false;
        }
        Card card = flagUnder(event.x(), event.y());
        if (card == null) {
            return false;
        }
        ReportTarget target = new ReportTarget(card.source(), card.id());
        if (!reported.contains(target)) {
            Minecraft.getInstance().gui.setScreen(new CommentReportScreen(
                    parent, card.nick(), target.source(), target.id(), () -> {
                        reported.add(target);
                        feedback = "report_sent";
                        feedbackError = false;
                    }));
        }
        return true;
    }

    private boolean canReport(Card card) {
        return card.source() != null && !card.author().equals(Minecraft.getInstance().getUser().getProfileId());
    }

    private int flagX() {
        return left + width - FLAG_SIZE - 8;
    }

    private Card flagUnder(double x, double y) {
        if (x < flagX() || x >= flagX() + FLAG_SIZE || y < top || y >= feedBottom()) {
            return null;
        }
        int row = top - Math.clamp(scroll, 0, scrollLimit());
        for (Card card : cards) {
            if (row + 2 > y) {
                break;
            }
            if (y < row + 2 + FLAG_SIZE && canReport(card)) {
                return card;
            }
            row += card.height();
        }
        return null;
    }

    void draw(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        if (key == null) {
            g.centeredText(font, label("unsupported"), left + width / 2, top + 12, MUTED);
            return;
        }
        if (!Notice.confirmed) {
            drawNotice(g);
            return;
        }
        String status = sending ? "sending" : feedback != null ? feedback
                : loadFailed && !cards.isEmpty() ? "load_failed" : loading && !cards.isEmpty() ? "loading"
                : PriceApi.commentsPreview() ? "local" : "identity";
        int color = !sending && (feedback != null ? feedbackError : loadFailed) ? ERROR : MUTED;
        String trimmed = draft.strip();
        int length = trimmed.codePointCount(0, trimmed.length());
        String counter = length + "/" + MAX_TEXT;
        int counterX = left + width - font.width(counter) - 1;
        g.text(font, font.plainSubstrByWidth(label(status).getString(), counterX - left - 7),
                left + 1, composerY - 11, color, false);
        g.text(font, counter, counterX, composerY - 11, length > MAX_TEXT ? ERROR : MUTED, false);
        int bottom = feedBottom();
        if (bottom <= top) {
            return;
        }
        if (cards.isEmpty()) {
            String state = loading ? "loading" : loadFailed ? "load_failed" : "empty";
            g.centeredText(font, label(state), left + width / 2, top + Math.min(12, (bottom - top) / 2), MUTED);
            return;
        }
        scroll = Math.clamp(scroll, 0, scrollLimit());
        Card hover = flagUnder(mouseX, mouseY);
        g.enableScissor(left, top, left + width, bottom);
        try {
            int y = top - scroll;
            long now = System.currentTimeMillis() / 1000;
            for (Card card : cards) {
                int height = card.height();
                if (y >= bottom) {
                    break;
                }
                if (y + height > top) {
                    drawCard(g, card, y, height, Math.max(0, now - card.createdAt()), card == hover);
                }
                y += height;
            }
        } finally {
            g.disableScissor();
        }
        int total = totalHeight();
        int visibleHeight = bottom - top;
        if (total > visibleHeight) {
            int thumb = Math.max(8, visibleHeight * visibleHeight / total);
            int y = top + (visibleHeight - thumb) * scroll / scrollLimit();
            g.fill(left + width - 2, y, left + width, y + thumb, 0x8053DCCE);
        }
        if (hover != null) {
            var target = new ReportTarget(hover.source(), hover.id());
            var tip = label(reported.contains(target) ? "report_sent" : "report");
            g.setTooltipForNextFrame(List.of(tip.getVisualOrderText()), mouseX, mouseY);
        }
    }

    private void drawNotice(GuiGraphicsExtractor g) {
        int bottom = confirm.getY() - 4;
        if (bottom <= top) {
            return;
        }
        g.fill(left, top, left + width, bottom, 0xB0202027);
        g.fill(left, top, left + 2, bottom, ACCENT);
        g.enableScissor(left + 3, top, left + width, bottom);
        try {
            g.text(font, label("moderation"), left + 8, top + 5, ACCENT, false);
            int y = top + 17;
            for (FormattedCharSequence line : noticeLines) {
                g.text(font, line, left + 8, y, TEXT, false);
                y += 10;
            }
        } finally {
            g.disableScissor();
        }
    }

    private void drawCard(GuiGraphicsExtractor g, Card card, int y, int height, long age, boolean hover) {
        g.fill(left, y, left + width - 4, y + height - 3, 0x4D28282E);
        Identifier fallback = DefaultPlayerSkin.get(card.author()).body().texturePath();
        Identifier texture = heads.computeIfAbsent(card.author(), id -> skin(id, fallback)).getNow(fallback);
        g.blit(RenderPipelines.GUI_TEXTURED, texture, left + 5, y + 5, 8, 8, 18, 18, 8, 8, 64, 64);
        g.blit(RenderPipelines.GUI_TEXTURED, texture, left + 5, y + 5, 40, 8, 18, 18, 8, 8, 64, 64);
        g.text(font, card.nick(), left + 30, y + 5, ACCENT, false);
        Component time = ItemInfoScreen.ago(age);
        int timeRight = left + width - 9;
        if (canReport(card)) {
            int fx = flagX(), fy = y + 2;
            boolean sent = reported.contains(new ReportTarget(card.source(), card.id()));
            int color = sent ? ACCENT : hover ? TEXT : MUTED;
            if (hover) {
                g.fill(fx, fy, fx + FLAG_SIZE, fy + FLAG_SIZE, 0x555A5A65);
            }
            // Simple pixel flag. Its hitbox is larger than the pictogram.
            g.fill(fx + 4, fy + 3, fx + 5, fy + 14, color);
            g.fill(fx + 5, fy + 3, fx + 11, fy + 8, color);
            g.fill(fx + 11, fy + 4, fx + 13, fy + 7, color);
            timeRight = fx - 5;
        }
        g.text(font, time, timeRight - font.width(time), y + 5, MUTED, false);
        int lineY = y + 16;
        for (FormattedCharSequence line : card.lines()) {
            g.text(font, line, left + 30, lineY, TEXT, false);
            lineY += 10;
        }
    }

    private static CompletableFuture<Identifier> skin(UUID id, Identifier fallback) {
        Minecraft mc = Minecraft.getInstance();
        return CompletableFuture.supplyAsync(() -> mc.services().profileResolver().fetchById(id), Util.backgroundExecutor())
                .thenCompose(profile -> profile.map(mc.getSkinManager()::get)
                        .orElseGet(() -> CompletableFuture.completedFuture(java.util.Optional.empty())))
                .thenApply(skin -> skin.map(s -> s.body().texturePath()).orElse(fallback))
                .exceptionally(error -> fallback);
    }

    private static Component label(String key) {
        return Component.translatable("ppltrades.comments." + key);
    }
}
