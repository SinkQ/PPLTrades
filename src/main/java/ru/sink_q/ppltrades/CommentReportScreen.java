package ru.sink_q.ppltrades;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.price.PriceApi;

/** Select a reason and explicitly confirm sending a complaint. */
final class CommentReportScreen extends Screen {
    private enum Reason {
        WORDS("prohibited_words"), HARASSMENT("harassment"), SPAM("spam"), OTHER("other");

        final String api;

        Reason(String api) {
            this.api = api;
        }
    }

    private final Screen parent;
    private final String source;
    private final long commentId;
    private final Runnable onReported;
    private final Button[] choices = new Button[Reason.values().length];
    private Button submit;
    private Reason selected;
    private boolean sending;
    private String status;
    private int x, y, panelWidth;

    CommentReportScreen(Screen parent, String author, String source, long commentId, Runnable onReported) {
        super(Component.translatable("ppltrades.comments.report.title", author));
        this.parent = parent;
        this.source = source;
        this.commentId = commentId;
        this.onReported = onReported;
    }

    @Override
    protected void init() {
        panelWidth = Math.min(width - 16, 272);
        x = (width - panelWidth) / 2;
        y = Math.max(4, (height - 174) / 2);
        for (Reason reason : Reason.values()) {
            choices[reason.ordinal()] = addRenderableWidget(Button.builder(label("reason." + reason.api), b -> {
                selected = reason;
                status = null;
                updateButtons();
            }).bounds(x + 12, y + 39 + reason.ordinal() * 21, panelWidth - 24, 18).build());
        }
        int half = (panelWidth - 30) / 2;
        submit = addRenderableWidget(Button.builder(label("submit"), b -> send())
                .bounds(x + 12, y + 143, half, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), b -> onClose())
                .bounds(x + 18 + half, y + 143, half, 20).build());
        updateButtons();
    }

    private void updateButtons() {
        submit.active = selected != null && !sending;
        for (Reason reason : Reason.values()) {
            Button choice = choices[reason.ordinal()];
            choice.active = !sending;
            Component text = label("reason." + reason.api);
            choice.setMessage(selected == reason ? Component.literal("✓ ").append(text).withStyle(ChatFormatting.AQUA) : text);
        }
    }

    private void send() {
        if (selected == null || sending) {
            return;
        }
        sending = true;
        status = "sending";
        updateButtons();
        PriceApi.reportComment(source, commentId, selected.api, code -> {
            sending = false;
            if (code == 200) {
                onReported.run();
                if (minecraft.gui.screen() == this) {
                    onClose();
                }
                return;
            }
            status = switch (code) {
                case 404 -> "gone";
                case 429 -> "slow";
                default -> "failed";
            };
            updateButtons();
        });
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(g, mouseX, mouseY, partialTick);
        g.fill(x, y, x + panelWidth, y + 174, 0xED151519);
        g.outline(x, y, panelWidth, 174, 0xFF414147);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        g.centeredText(font, title, width / 2, y + 10, 0xFFE6E6E6);
        g.centeredText(font, label("choose"), width / 2, y + 25, 0xFFA0A0A0);
        if (status != null) {
            g.centeredText(font, label(status), width / 2, y + 127, sending ? 0xFFA0A0A0 : 0xFFFF8585);
        }
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private static Component label(String part) {
        return Component.translatable("ppltrades.comments.report." + part);
    }
}
