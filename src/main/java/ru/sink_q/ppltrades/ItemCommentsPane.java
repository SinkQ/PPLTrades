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
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Util;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.ItemInfoLayout.CommentLayout;
import ru.sink_q.ppltrades.ItemInfoLayout.Rect;
import ru.sink_q.ppltrades.ItemInfoLayout.Scroll;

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

import static ru.sink_q.ppltrades.TradeScreenTheme.*;

/** Лента обсуждения конкретного товара. Все изменения интерфейса — в игровом потоке. */
final class ItemCommentsPane {
    private static final int MAX_TEXT = 280;
    private static final int PAGE_SIZE = 30;
    private static final int MAX_COMMENTS = PAGE_SIZE * 6;
    private static final int FLAG_SIZE = 16;
    private static final Pattern NICK = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    private record ReportTarget(String source, long id) {}

    record Card(long id, String source, UUID author, String nick, long createdAt, String text,
                List<FormattedCharSequence> lines) {
        Card wrap(Font font, int width) {
            return new Card(id, source, author, nick, createdAt, text, font.split(Component.literal(text), width));
        }

        int height(int line) {
            return Math.max(31, 19 + lines.size() * line);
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
    private TradeEditBox input;
    private TradeScreenButton send, refresh, older, confirm;
    private List<FormattedCharSequence> noticeLines = List.of();
    private String draft = "";
    private String feedback;
    private boolean feedbackError, visible, loaded, loading, sending, loadFailed;
    private Long nextBefore;
    private String feedSource;
    private CommentLayout layout;
    private int wrapWidth = -1;
    private int scroll;
    private int noticeScroll;

    ItemCommentsPane(String key) {
        this.key = key;
    }

    void init(Font font, Consumer<AbstractWidget> add) {
        this.font = font;
        wrapWidth = -1;
        input = new TradeEditBox(font, 0, 0, 50, 18, label("hint"));
        input.setMaxLength(MAX_TEXT * 2);
        input.setHint(label("hint").copy().withColor(MUTED));
        input.setValue(draft());
        input.setResponder(this::setDraft);
        send = button("send", ButtonStyle.PRIMARY, this::submit);
        refresh = button("refresh", ButtonStyle.STANDARD, () -> load(null));
        older = button("more", ButtonStyle.STANDARD, () -> {
            if (nextBefore != null) {
                load(nextBefore);
            }
        });
        confirm = button("confirm", ButtonStyle.PRIMARY, () -> {
            Notice.confirm();
            updateControls();
            load(null);
        });
        add.accept(input);
        add.accept(send);
        add.accept(refresh);
        add.accept(older);
        add.accept(confirm);
    }

    private TradeScreenButton button(String name, ButtonStyle style, Runnable action) {
        Component text = label(name);
        TradeScreenButton button = new TradeScreenButton(font, text, style, action);
        button.setTooltip(Tooltip.create(text));
        return button;
    }

    String draft() {
        return draft;
    }

    void setDraft(String value) {
        draft = value;
        feedback = null;
        updateControls();
    }

    void layout(boolean show, Rect pane) {
        visible = show;
        layout = CommentLayout.fit(pane, font.lineHeight, controlWidth("send"), controlWidth("refresh"),
                controlWidth("more"), controlWidth("confirm"));
        int nextWidth = Math.max(1, ItemInfoLayout.scrollContent(layout.feed()).width() - 38);
        if (nextWidth != wrapWidth) {
            wrapWidth = nextWidth;
            cards.replaceAll(card -> card.wrap(font, wrapWidth));
            noticeLines = font.split(label("notice"), Math.max(1, pane.width() - 20));
        }
        input.setX(layout.input().x());
        input.setY(layout.input().y());
        input.setWidth(layout.input().width());
        input.setHeight(layout.input().height());
        scroll = feedScroll().offset();
        noticeScroll = noticeScroll().offset();
        updateControls();
        if (show && !loaded && !loadFailed) {
            load(null);
        }
    }

    private int controlWidth(String key) {
        return font.width(label(key)) + 14;
    }

    private void updateControls() {
        if (layout == null || send == null) {
            return;
        }
        boolean feedVisible = visible && key != null && Notice.confirmed;
        confirm.place(layout.confirm(), visible && !feedVisible && key != null);
        confirm.active = confirm.visible;
        input.visible = feedVisible && layout.input().height() > 0 && layout.input().width() > 0;
        send.place(layout.send(), feedVisible);
        refresh.place(layout.refresh(), feedVisible);
        older.place(layout.older(), feedVisible && nextBefore != null && cards.size() < MAX_COMMENTS);
        refresh.active = refresh.visible && !loading && !sending;
        older.active = older.visible && !loading && !sending;
        input.active = input.visible;
        input.setEditable(input.visible && !sending);
        send.active = send.visible && !loading && !sending && validText(draft().strip());
    }

    private void load(Long before) {
        if (!visible || key == null || !Notice.confirmed || loading || sending) {
            return;
        }
        loading = true;
        loadFailed = false;
        feedback = null;
        updateControls();
        PriceApi.fetchComments(key, before, before == null ? null : feedSource, (source, json) -> {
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
                    feedSource = source;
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
        if (input.visible && input.isFocused()) {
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
        PriceApi.postComment(key, draft().strip(), (status, json) -> {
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
                text.replace('\u00a7', '\uFFFD'), List.of()).wrap(font, wrapWidth);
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

    private int lineStep() {
        return font.lineHeight + 1;
    }

    private Scroll feedScroll() {
        return new Scroll(ItemInfoLayout.scrollContent(layout.feed()),
                cards.stream().mapToInt(card -> card.height(lineStep())).sum(), scroll);
    }

    private Scroll noticeScroll() {
        Rect pane = Rect.edges(layout.feed().x(), layout.refresh().y(), layout.feed().right(), layout.confirm().y() - 4);
        return new Scroll(ItemInfoLayout.scrollContent(pane), 24 + noticeLines.size() * lineStep(), noticeScroll);
    }

    boolean mouseScrolled(double x, double y, double delta) {
        if (!visible || key == null || delta == 0) {
            return false;
        }
        boolean feed = Notice.confirmed;
        Scroll view = feed ? feedScroll() : noticeScroll();
        if (!view.clip().contains(x, y)) {
            return false;
        }
        int step = Math.min(25, Math.max(1, view.clip().height() - 2));
        int next = Math.clamp(view.offset() - (int) Math.signum(delta) * step, 0, view.limit());
        if (feed) {
            scroll = next;
        } else {
            noticeScroll = next;
        }
        return true;
    }

    boolean mouseClicked(MouseButtonEvent event, Screen parent) {
        if (!visible || key == null || !Notice.confirmed || event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }
        Card card = flagUnder(feedScroll(), event.x(), event.y());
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

    private int flagX(Rect clip) {
        return clip.right() - FLAG_SIZE - 5;
    }

    private Card flagUnder(Scroll view, double x, double y) {
        Rect clip = view.clip();
        int flagX = flagX(clip);
        if (!clip.contains(x, y) || x < flagX || x >= flagX + FLAG_SIZE) {
            return null;
        }
        int row = view.y(0);
        for (Card card : cards) {
            if (row + 2 > y) {
                break;
            }
            if (y < row + 2 + FLAG_SIZE && canReport(card)) {
                return card;
            }
            row += card.height(lineStep());
        }
        return null;
    }

    void draw(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        if (key == null) {
            Rect bounds = layout.refresh();
            g.text(font, TradeScreenButton.elide(font, label("unsupported"), layout.input().width() + layout.send().width()),
                    bounds.x(), bounds.y(), MUTED, false);
            return;
        }
        if (!Notice.confirmed) {
            drawNotice(g);
            return;
        }
        drawStatus(g, mouseX, mouseY);
        Scroll view = feedScroll();
        Rect clip = view.clip();
        if (clip.height() == 0) {
            return;
        }
        g.enableScissor(clip.x(), clip.y(), clip.right(), clip.bottom());
        Card hover = flagUnder(view, mouseX, mouseY);
        try {
            if (cards.isEmpty()) {
                String state = loading ? "loading" : loadFailed ? "load_failed" : "empty";
                g.text(font, TradeScreenButton.elide(font, label(state), clip.width()), clip.x(), clip.y() + 2, MUTED, false);
            } else {
                int y = view.y(0);
                long now = System.currentTimeMillis() / 1000;
                for (Card card : cards) {
                    int height = card.height(lineStep());
                    if (y >= clip.bottom()) {
                        break;
                    }
                    if (y + height > clip.y()) {
                        drawCard(g, clip, card, y, height, Math.max(0, now - card.createdAt()), card == hover);
                    }
                    y += height;
                }
            }
        } finally {
            g.disableScissor();
        }
        drawThumb(g, view);
        if (hover != null) {
            var target = new ReportTarget(hover.source(), hover.id());
            var tip = label(reported.contains(target) ? "report_sent" : "report");
            g.setTooltipForNextFrame(List.of(tip.getVisualOrderText()), mouseX, mouseY);
        }
    }

    private void drawStatus(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        String status = sending ? "sending" : feedback != null ? feedback
                : loadFailed && !cards.isEmpty() ? "load_failed" : loading && !cards.isEmpty() ? "loading"
                : PriceApi.commentsPreview() ? "local" : "identity";
        int color = !sending && (feedback != null ? feedbackError : loadFailed) ? ERROR : MUTED;
        String trimmed = draft().strip();
        int length = trimmed.codePointCount(0, trimmed.length());
        String counter = length + "/" + MAX_TEXT;
        Rect bounds = layout.status();
        int counterX = bounds.right() - font.width(counter) - 1;
        Component message = label(status);
        int available = counterX - bounds.x() - 6;
        if (bounds.height() > 0) {
            g.text(font, TradeScreenButton.elide(font, message, available), bounds.x(), bounds.y(), color, false);
            g.text(font, counter, counterX, bounds.y(), length > MAX_TEXT ? ERROR : MUTED, false);
        }
        if (bounds.contains(mouseX, mouseY) && font.width(message) > available
                || bounds.height() == 0 && layout.input().contains(mouseX, mouseY)) {
            g.setTooltipForNextFrame(font.split(message, Math.max(1, bounds.width())), mouseX, mouseY);
        }
    }

    private void drawNotice(GuiGraphicsExtractor g) {
        Scroll view = noticeScroll();
        Rect clip = view.clip();
        if (clip.height() == 0) {
            return;
        }
        surface(g, clip.x(), clip.y(), clip.width(), clip.height(), SURFACE, ROW_BORDER);
        g.enableScissor(clip.x(), clip.y(), clip.right(), clip.bottom());
        try {
            g.text(font, TradeScreenButton.elide(font, label("moderation"), clip.width() - 16),
                    clip.x() + 8, view.y(5), ACCENT_TEXT, false);
            int y = view.y(17);
            for (FormattedCharSequence line : noticeLines) {
                g.text(font, line, clip.x() + 8, y, TEXT, false);
                y += lineStep();
            }
        } finally {
            g.disableScissor();
        }
        drawThumb(g, view);
    }

    private static void drawThumb(GuiGraphicsExtractor g, Scroll view) {
        if (view.limit() > 0) {
            Rect thumb = view.thumb();
            scrollbar(g, thumb.x(), view.clip().y(), view.clip().bottom(), thumb.y(), thumb.height(), false);
        }
    }

    private void drawCard(GuiGraphicsExtractor g, Rect clip, Card card, int y, int height, long age, boolean hover) {
        int left = clip.x();
        surface(g, left, y, clip.width(), height - 3, SURFACE, ROW_BORDER);
        Identifier fallback = DefaultPlayerSkin.get(card.author()).body().texturePath();
        Identifier texture = heads.computeIfAbsent(card.author(), id -> skin(id, fallback)).getNow(fallback);
        g.blit(RenderPipelines.GUI_TEXTURED, texture, left + 5, y + 5, 8, 8, 18, 18, 8, 8, 64, 64);
        g.blit(RenderPipelines.GUI_TEXTURED, texture, left + 5, y + 5, 40, 8, 18, 18, 8, 8, 64, 64);
        Component time = ItemInfoScreen.ago(age);
        int timeRight = clip.right() - 6;
        if (canReport(card)) {
            int fx = flagX(clip), fy = y + 2;
            boolean sent = reported.contains(new ReportTarget(card.source(), card.id()));
            int color = sent ? ACCENT : hover ? TEXT : MUTED;
            if (hover) {
                g.fill(fx, fy, fx + FLAG_SIZE, fy + FLAG_SIZE, BORDER);
            }
            g.fill(fx + 4, fy + 3, fx + 5, fy + 14, color);
            g.fill(fx + 5, fy + 3, fx + 11, fy + 8, color);
            g.fill(fx + 11, fy + 4, fx + 13, fy + 7, color);
            timeRight = fx - 5;
        }
        int timeX = timeRight - font.width(time);
        String nick = TradeScreenButton.elide(font, Component.literal(card.nick()), timeX - left - 35);
        g.text(font, nick, left + 30, y + 4, ACCENT_TEXT, false);
        g.text(font, time, timeX, y + 4, MUTED, false);
        int lineY = y + 16;
        for (FormattedCharSequence line : card.lines()) {
            g.text(font, line, left + 30, lineY, TEXT, false);
            lineY += lineStep();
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
