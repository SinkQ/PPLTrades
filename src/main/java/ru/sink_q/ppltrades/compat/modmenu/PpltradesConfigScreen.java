package ru.sink_q.ppltrades.compat.modmenu;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.TooltipHandler;
import ru.sink_q.ppltrades.TradeCategories;
import ru.sink_q.ppltrades.compat.litematica.LitematicaMixinPlugin;
import ru.sink_q.ppltrades.price.PriceStats;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static ru.sink_q.ppltrades.compat.modmenu.ConfigDraft.*;

public final class PpltradesConfigScreen extends Screen {
    // Neutral surfaces match the website; teal is reserved for actions and state.
    // The shell remains translucent without sacrificing contrast over a bright world.
    private static final int PANEL = 0xEB0B0B0C;
    private static final int SURFACE = 0xFF161618;
    static final int BORDER = 0xFF303035;
    static final int BORDER_HOVER = 0xFF57575F;
    static final int ROW_BORDER = 0xFF252529;
    private static final int TEXT = 0xFFEDEDEF;
    private static final int MUTED = 0xFFA8A8B1;
    private static final int DISABLED_TITLE = 0xFF9898A2;
    private static final int DISABLED_TEXT = 0xFF85858F;
    private static final int DISABLED_BORDER = 0xFF29292E;
    private static final int ACCENT = 0xFF2DD4BF;
    private static final int ACCENT_TEXT = 0xFF5EEAD4;
    static final int FOCUS = 0xFF70E8D8;
    private static final int ERROR = 0xFFFF9E9E;
    private static final int NOTE = 0xFFFFD27F;
    private static final int WARNING_SURFACE = 0xFF1C171B;
    private static final int WARNING_BORDER = 0xFF76515A;
    private static final int PRIMARY_HOVER = 0xFF5EEAD4;
    private static final int ACCENT_INK = 0xFF04201C;
    private static final int BUTTON_HEIGHT = 20;
    private static final int TITLE_LINE_SPACING = 4;
    private static final int CLOSE_SIZE = BUTTON_HEIGHT;
    private static final int HEADER_HEIGHT = 36;
    private static final int STACKED_HEADER_HEIGHT = 64;
    private static final int GAP = 8;
    private static final int INSET = 12;
    private static final int SIDEBAR_INSET = 8;
    private static final int PREVIEW = 206;
    private static final int PREVIEW_TEXT_TOP = 36;
    private static final int PREVIEW_NOTE_GAP = 8;
    private static final int MAX_WIDTH = 656;
    private static final int MAX_HEIGHT = 340;
    private static final int PICKER_PADDING = 29;
    private static final int MIRRORS_PER_PAGE = 24;
    private static final int SAMPLE_STACK_SIZE = 64;
    private static final String SAMPLE_ITEM = "redstone_block";
    private static final Component SAMPLE_NAME = Component.translatable("block.minecraft." + SAMPLE_ITEM);
    private static final Identifier SAMPLE_TEXTURE = Identifier.withDefaultNamespace("textures/block/" + SAMPLE_ITEM + ".png");

    private static final PriceStats.Trend SAMPLE_RECENT = new PriceStats.Trend(
            new PriceStats(.13, .24, .21, 8), new PriceStats(.12, .18, .17, 6));
    private static final Map<PriceStats.Window, PriceStats.Trend> SAMPLE_PRICES = Map.of(
            PriceStats.Window.HOUR, SAMPLE_RECENT,
            PriceStats.Window.DAY, SAMPLE_RECENT,
            PriceStats.Window.WEEK, new PriceStats.Trend(
                    new PriceStats(.08, .21, .18, 24), new PriceStats(.10, .25, .23, 19)));

    private record Field(Setting<?> setting, int index, boolean name) {}

    private record Option(Component label, Runnable action) {}

    record Layout(int left, int right, int top, int bottom, int bodyTop, int sidebarButtonWidth,
                  int listRight, boolean narrow, boolean sidePreview) {
        static Layout forScreen(int width, int height, int tabLabelWidth, boolean prices) {
            int panelWidth = Math.min(MAX_WIDTH, width - 20);
            int panelHeight = Math.min(MAX_HEIGHT, height - (height < 140 ? 4 : 20));
            int left = (width - panelWidth) / 2;
            int right = left + panelWidth;
            int top = (height - panelHeight) / 2;
            boolean narrow = panelWidth < 590 || panelHeight < 205;
            int sidebarButtonWidth = narrow ? 0 : Math.min(tabLabelWidth + 20, panelWidth / 4);
            // A preview should never squeeze the actual settings into a sliver.
            int settingsWidth = panelWidth - sidebarButtonWidth - 2 * SIDEBAR_INSET - 2
                    - INSET - PREVIEW - GAP;
            boolean sidePreview = prices && !narrow && settingsWidth >= 260;
            int listRight = sidePreview ? right - INSET - PREVIEW - GAP : right - 1;
            return new Layout(left, right, top, top + panelHeight,
                    top + (narrow ? STACKED_HEADER_HEIGHT : HEADER_HEIGHT),
                    sidebarButtonWidth, listRight, narrow, sidePreview);
        }

        int bodyBottom() {
            return bottom - 1;
        }

        int sidebarButtonX() {
            return left + 1 + SIDEBAR_INSET;
        }

        int listLeft() {
            return narrow ? left + 1 : sidebarButtonX() + sidebarButtonWidth + SIDEBAR_INSET + 1;
        }

        int popupHeight(int contentHeight) {
            return Math.min(contentHeight, bottom - top - 2);
        }

        int dropdownY(int anchorTop, int anchorBottom, int height) {
            int below = anchorBottom + 2;
            return below + height <= bodyBottom() ? below : Math.max(top + 1, anchorTop - height - 2);
        }
    }

    record ControlBounds(int x, int y, int width) {
        int right() {
            return x + width;
        }
    }

    record HeaderLayout(ControlBounds close, ControlBounds search, ControlBounds apply,
                        ControlBounds tabs, int titleWidth) {
        static HeaderLayout forLayout(Layout layout, int applyLabelWidth, int tabLabelWidth) {
            int left = layout.left() + INSET;
            int right = layout.right() - INSET;
            int innerWidth = right - left;
            int y = layout.top() + (HEADER_HEIGHT - BUTTON_HEIGHT) / 2;
            int applyWidth = Math.min(applyLabelWidth + 20, innerWidth / 3);
            ControlBounds close = new ControlBounds(left, y, CLOSE_SIZE);
            ControlBounds apply = new ControlBounds(right - applyWidth, y, applyWidth);
            ControlBounds tabs = null;
            ControlBounds search;
            if (layout.narrow()) {
                int secondY = layout.top() + HEADER_HEIGHT;
                int tabWidth = Math.min(tabLabelWidth + PICKER_PADDING, (innerWidth - GAP) / 2);
                tabs = new ControlBounds(left, secondY, tabWidth);
                search = new ControlBounds(tabs.right() + GAP, secondY, innerWidth - tabWidth - GAP);
            } else {
                int searchWidth = Math.min(208, innerWidth / 3);
                search = new ControlBounds(apply.x() - GAP - searchWidth, y, searchWidth);
            }
            int titleRight = (layout.narrow() ? apply.x() : search.x()) - GAP;
            return new HeaderLayout(close, search, apply, tabs, Math.max(1, titleRight - close.right() - GAP));
        }
    }

    record SettingLayout(int controlX, int controlWidth, int resetX, int resetWidth, int titleWidth, boolean inline) {
        static SettingLayout forRow(int left, int width, int titleWidth, int preferredControlWidth, int resetWidth) {
            resetWidth = Math.min(resetWidth, Math.max(20, (width - GAP) / 2));
            int controlWidth = Math.min(preferredControlWidth, Math.max(20, width - resetWidth - GAP));
            int resetX = left + width - resetWidth;
            int controlX = resetX - GAP - controlWidth;
            int availableTitleWidth = controlX - left - GAP;
            boolean inline = titleWidth <= availableTitleWidth;
            return new SettingLayout(controlX, controlWidth, resetX, resetWidth,
                    inline ? availableTitleWidth : width, inline);
        }
    }

    private enum ButtonStyle { STANDARD, PRIMARY, NAV, RESET, CLOSE, DANGER, OPTION }

    private final Screen parent;
    private final ConfigDraft draft;
    private final Map<Field, AbstractWidget> fields = new HashMap<>();
    private final List<Runnable> rowUpdates = new ArrayList<>();
    private Map<Field, Component> errors = Map.of();
    private List<Component> previewLines = List.of();
    private Component previewNote;
    private boolean compactPreview;

    private Tab tab = Tab.PRICES;
    private String query = "";
    private boolean previewOpen;
    private Layout layout;
    private HeaderLayout header;
    private double settingsScroll;
    private SettingsList list;
    private SettingsList sidePreview;
    private int mirrorPage;
    private MenuButton previousMirrorPage;
    private MenuButton nextMirrorPage;
    private EditBox search;
    private MenuButton closeButton;
    private MenuButton applyButton;
    private MenuButton tabButton;
    private SettingsList popup;
    private MenuButton popupAnchor;
    private boolean confirmingExit;
    private boolean saveFailed;
    private boolean keyboardFocus;
    private Runnable pending;

    public PpltradesConfigScreen(Screen parent) {
        super(text("title"));
        this.parent = parent;
        draft = new ConfigDraft(PpltradesConfig.get());
    }

    @Override
    protected void init() {
        int tabLabelWidth = Arrays.stream(Tab.values()).mapToInt(target -> font.width(text(target.key)))
                .max().orElseThrow();
        layout = Layout.forScreen(width, height, tabLabelWidth, tab == Tab.PRICES);
        updatePreview();

        buildHeader();
        buildNavigation();
        list = addRenderableWidget(new SettingsList(font, layout.listLeft(), layout.bodyTop(),
                layout.listRight() - layout.listLeft(), Math.max(1, layout.bodyBottom() - layout.bodyTop()), title));
        sidePreview = null;
        if (layout.sidePreview()) {
            int columnLeft = layout.listRight() + GAP / 2 + 1;
            int columnRight = layout.right() - 1;
            int columnWidth = columnRight - columnLeft;
            int cardWidth = Math.min(PREVIEW, columnWidth - 2 * GAP);
            int cardX = columnLeft + (columnWidth - cardWidth) / 2;
            int viewportHeight = layout.bodyBottom() - layout.bodyTop();
            sidePreview = addRenderableWidget(new SettingsList(font, columnLeft, layout.bodyTop(),
                    columnWidth, viewportHeight, text("preview"), 0, 12, 8, true));
            sidePreview.paint(() -> previewHeight(cardWidth), (g, x, y, w) -> drawPreview(g, cardX, y, cardWidth));
            sidePreview.relayout();
        }
        buildSettings(settingsScroll);
    }

    private void buildHeader() {
        Component applyLabel = text("apply");
        int tabLabelWidth = Arrays.stream(Tab.values()).mapToInt(target -> font.width(text(target.key)))
                .max().orElseThrow();
        header = HeaderLayout.forLayout(layout, font.width(applyLabel), tabLabelWidth);
        Component closeLabel = text("close");
        closeButton = addRenderableWidget(button(header.close().x(), header.close().y(), header.close().width(),
                closeLabel, ButtonStyle.CLOSE, this::onClose));
        closeButton.setTooltip(Tooltip.create(closeLabel));

        applyButton = addRenderableWidget(button(header.apply().x(), header.apply().y(), header.apply().width(),
                applyLabel, true, () -> apply(false)));
        search = edit(header.search().x(), header.search().y(), header.search().width(),
                text("search"), query, 160, value -> {
                    query = value;
                    buildSettings(0);
                });
        addRenderableWidget(search);
    }

    private void buildNavigation() {
        if (layout.narrow()) {
            tabButton = addRenderableWidget(button(header.tabs().x(), header.tabs().y(),
                    header.tabs().width(), text(tab.key), ButtonStyle.NAV, this::openTabDropdown));
            tabButton.dropdown = true;
            tabButton.selected = true;
            tabButton.setTooltip(Tooltip.create(text(tab.key)));
        } else {
            int y = layout.bodyTop() + 12;
            for (Tab target : Tab.values()) {
                MenuButton button = button(layout.sidebarButtonX(), y, layout.sidebarButtonWidth(), text(target.key),
                        ButtonStyle.NAV, () -> showTab(target));
                button.selected = tab == target;
                if (button.selected) {
                    tabButton = button;
                }
                addRenderableWidget(button);
                y += BUTTON_HEIGHT + GAP;
            }
        }
    }

    private void buildSettings(double scroll) {
        updateErrors();
        list.reset();
        fields.clear();
        rowUpdates.clear();
        list.label(() -> saveFailed ? text("save_error") : null, ERROR);
        String filter = query.strip().toLowerCase(Locale.ROOT);
        boolean searching = !filter.isEmpty();
        if (!searching && tab == Tab.SIGNS) {
            list.label(text("sign_search.description"), MUTED);
            list.space(5);
        }
        if (!searching && tab == Tab.PRICES && !layout.sidePreview()) {
            list.controls(25, button(list.left(), 0, list.innerWidth(),
                    text(previewOpen ? "hide_preview" : "show_preview"), false, () -> {
                        previewOpen = !previewOpen;
                        buildSettings(0);
                        focus(null, list.children().getFirst());
                    }));
            if (previewOpen) {
                list.paint(() -> previewHeight(list.innerWidth()), this::drawPreview);
                list.space(5);
            }
        }
        boolean showLitematicaStatus = searching
                ? SETTINGS.stream().anyMatch(setting -> setting.tab() == Tab.LITEMATICA && matches(setting, filter))
                : tab == Tab.LITEMATICA;
        if (showLitematicaStatus && !LitematicaMixinPlugin.supported()) {
            var loader = FabricLoader.getInstance();
            String reason = !loader.isModLoaded("litematica") ? "litematica_missing"
                    : !loader.isModLoaded("malilib") ? "malilib_missing" : "litematica_version";
            list.label(text(reason), NOTE);
            list.rule();
        }

        String previousGroup = null;
        boolean any = false;
        for (Setting<?> setting : SETTINGS) {
            if (searching ? !matches(setting, filter) : setting.tab() != tab) {
                continue;
            }
            String group = searching ? "tab." + setting.tab().key : setting.group();
            if (!group.equals(previousGroup)) {
                if (any) {
                    list.space(9);
                }
                if (!group.isEmpty()) {
                    Component section = (searching ? text(setting.tab().key) : text("group." + group))
                            .copy().withStyle(ChatFormatting.BOLD);
                    list.paint(() -> font.split(section, Math.max(1, list.innerWidth())).size() * 11 + 10,
                            (g, x, y, w) -> {
                        int lineY = y + 2;
                        for (var line : font.split(section, Math.max(1, w))) {
                            g.text(font, line, x, lineY, MUTED, false);
                            lineY += 11;
                        }
                        int ruleX = x + font.width(section) + GAP;
                        if (ruleX < x + w) {
                            g.fill(ruleX, y + 6, x + w, y + 7, ROW_BORDER);
                        }
                    });
                }
            } else {
                list.rule();
            }
            buildSetting(setting);
            previousGroup = group;
            any = true;
        }
        if (!any) {
            list.label(text("no_results"), MUTED);
        }
        refreshButtons();
        list.relayout();
        list.setScrollAmount(scroll);
    }

    private static boolean matches(Setting<?> setting, String query) {
        String label = setting.title().getString() + " " + text(setting.tab().key).getString()
                + (setting.group().isEmpty() ? "" : " " + text("group." + setting.group()).getString());
        String searchable = label.toLowerCase(Locale.ROOT);
        return Arrays.stream(query.split("\\s+")).allMatch(searchable::contains);
    }

    private <T> void buildSetting(Setting<T> setting) {
        int inset = setting == REPORT_BUYOUT || setting == MAP_PREVIEWS ? 12 : 0;
        int x = list.left() + inset;
        int rowWidth = list.innerWidth() - inset;
        int reset = resetWidth();
        Field field = new Field(setting, -1, false);
        Supplier<Component> description = () -> {
            Component explanation = text(setting.key() + ".tooltip");
            if (setting == ADDRESS) {
                return text("restart").copy().withColor(NOTE).append(" · ")
                        .append(explanation.copy().withColor(MUTED));
            }
            return draft.editable(setting) ? explanation : explanation.copy().withColor(DISABLED_TEXT);
        };

        if (setting == ALIASES || setting == MIRRORS || setting.choices().isEmpty()) {
            addSettingTitle(setting, inset);
            list.label(description, MUTED, inset);
            list.space(4);
            if (setting == ALIASES) {
                buildAliases();
            } else if (setting == MIRRORS) {
                buildMirrors();
            } else {
                Setting<String> input = setting == ADDRESS ? ADDRESS : PROXY;
                EditBox box = edit(x, 0, rowWidth - reset - GAP, input.title(), draft.value(input),
                        32767, value -> update(input, value));
                fields.put(field, box);
                list.controls(26, box, resetButton(setting, x + rowWidth - reset));
                fieldError(field);
            }
            return;
        }

        boolean toggle = setting.choices().getFirst() instanceof Boolean;
        int labelWidth = setting.choices().stream().map(setting.label()).mapToInt(font::width).max().orElseThrow();
        int preferredWidth = Math.max(toggle ? 60 : 112, labelWidth + (toggle ? 32 : PICKER_PADDING));
        SettingLayout row = SettingLayout.forRow(x, rowWidth, font.width(setting.title()), preferredWidth, reset);
        if (!row.inline()) {
            addSettingTitle(setting, inset);
        }
        MenuButton control = button(row.controlX(), 0, row.controlWidth(), setting.title(), false, () -> {
            if (toggle) {
                int current = setting.choices().indexOf(draft.value(setting));
                update(setting, setting.choices().get(1 - current));
            } else {
                openChoices(setting, (MenuButton) fields.get(field));
            }
        });
        control.toggle = toggle;
        control.dropdown = !toggle;
        control.narration = () -> setting.title().copy().append(" · ").append(control.getMessage());
        rowUpdates.add(() -> {
            control.active = draft.editable(setting);
            control.dimmed = !control.active;
            control.setMessage(setting.label().apply(draft.value(setting)));
            control.selected = toggle && Boolean.TRUE.equals(draft.value(setting));
        });
        fields.put(field, control);
        list.controls(26, row.inline() ? (g, lx, y, w) ->
                drawSettingTitle(g, setting, lx + inset, y + 6, row.titleWidth())
                : null, control, resetButton(setting, row.resetX(), row.resetWidth()));
        list.label(description, MUTED, inset);
    }

    private void addSettingTitle(Setting<?> setting, int inset) {
        Component label = setting.title();
        int titleWidth = Math.max(1, list.innerWidth() - inset);
        int titleHeight = font.split(label, titleWidth).size() * (font.lineHeight + TITLE_LINE_SPACING) + 3;
        list.paint(() -> titleHeight, (g, x, y, w) -> drawSettingTitle(g, setting, x + inset, y + 1, titleWidth));
    }

    private void drawSettingTitle(GuiGraphicsExtractor g, Setting<?> setting, int x, int y, int width) {
        int color = draft.editable(setting) ? TEXT : DISABLED_TITLE;
        if (setting == REPORT_BUYOUT || setting == MAP_PREVIEWS) {
            g.fill(x - 9, y + 1, x - 8, y + 6, DISABLED_TITLE);
            g.fill(x - 9, y + 5, x - 4, y + 6, DISABLED_TITLE);
        }
        boolean changed = draft.changed(setting);
        for (FormattedCharSequence line : font.split(setting.title(), width)) {
            g.text(font, line, x, y, color, false);
            if (changed) {
                int underlineY = y + font.lineHeight + 2;
                g.fill(x, underlineY, x + font.width(line), underlineY + 1, ACCENT);
            }
            y += font.lineHeight + TITLE_LINE_SPACING;
        }
    }

    private int resetWidth() {
        return font.width(text("defaults")) + 16;
    }

    private MenuButton resetButton(Setting<?> setting, int x) {
        return resetButton(setting, x, resetWidth());
    }

    private MenuButton resetButton(Setting<?> setting, int x, int width) {
        MenuButton button = button(x, 0, width, text("defaults"), ButtonStyle.RESET, () -> {
            draft.defaults(setting);
            edited();
            reenterSetting(setting);
        });
        button.narration = () -> setting.title().copy().append(" · ").append(text("defaults"));
        rowUpdates.add(() -> {
            button.dimmed = !draft.editable(setting);
            button.active = !button.dimmed && !draft.value(setting).equals(draft.defaultValue(setting));
        });
        return button;
    }

    private void buildAliases() {
        List<AliasRow> rows = draft.value(ALIASES);
        int x = list.left(), w = list.innerWidth();
        int input = (w - 24 - GAP * 2) / 2;
        if (!rows.isEmpty()) {
            list.paint(() -> 12, (g, lx, y, lw) -> {
                g.text(font, text("aliases.item_id"), lx, y, MUTED, false);
                g.text(font, text("aliases.name"), lx + input + GAP, y, MUTED, false);
            });
        }
        for (int i = 0; i < rows.size(); i++) {
            int index = i;
            AliasRow row = rows.get(i);
            Field idField = new Field(ALIASES, i, false);
            Field nameField = new Field(ALIASES, i, true);
            EditBox id = edit(x, 0, input, text("aliases.item_id"), row.id(),
                    1024, value -> changeAlias(index, old -> new AliasRow(value, old.name())));
            EditBox name = edit(x + input + GAP, 0, input, text("aliases.name"), row.name(),
                    1024, value -> changeAlias(index, old -> new AliasRow(old.id(), value)));
            fields.put(idField, id);
            fields.put(nameField, name);
            fields.putIfAbsent(new Field(ALIASES, -1, false), id);
            MenuButton remove = button(x + w - 24, 0, 24, Component.literal("×"), false, () -> {
                replaceList(ALIASES, values -> values.remove(index));
                focusAfterListEdit(ALIASES, index);
            });
            remove.narration = () -> text("remove_row", index + 1);
            list.controls(24, id, name, remove);
            fieldError(idField);
            fieldError(nameField);
        }
        addListActions(ALIASES, rows.size(), new AliasRow("", ""));
    }

    private void changeAlias(int index, UnaryOperator<AliasRow> change) {
        replaceList(ALIASES, rows -> rows.set(index, change.apply(rows.get(index))));
    }

    private void buildMirrors() {
        List<String> rows = draft.value(MIRRORS);
        int x = list.left(), w = list.innerWidth();
        int first = mirrorPage * MIRRORS_PER_PAGE;
        int end = Math.min(first + MIRRORS_PER_PAGE, rows.size());
        if (rows.size() > MIRRORS_PER_PAGE) {
            buildMirrorPages(rows.size());
        }
        for (int i = first; i < end; i++) {
            int index = i;
            Field field = new Field(MIRRORS, i, false);
            Component order = Component.literal((index + 1) + ".");
            int numberWidth = font.width(order) + 4;
            EditBox address = edit(x + numberWidth, 0, w - 72 - numberWidth, text("mirror_row", i + 1), rows.get(i),
                    32767, value -> replaceList(MIRRORS, values -> values.set(index, value)));
            address.setHint(Component.literal("https://"));
            fields.put(field, address);
            fields.putIfAbsent(new Field(MIRRORS, -1, false), address);
            MenuButton up = mirrorMove(x + w - 68, index, -1, index > 0);
            MenuButton down = mirrorMove(x + w - 45, index, 1, index + 1 < rows.size());
            MenuButton remove = button(x + w - 22, 0, 22, Component.literal("×"), false, () -> {
                replaceList(MIRRORS, values -> values.remove(index));
                focusAfterListEdit(MIRRORS, index);
            });
            remove.narration = () -> text("remove_row", index + 1);
            list.controls(24, (g, lx, y, lw) -> g.text(font, order, lx, y + 7, MUTED, false),
                    address, up, down, remove);
            fieldError(field);
        }
        addListActions(MIRRORS, rows.size(), "");
    }

    private void buildMirrorPages(int rowCount) {
        int pageCount = (rowCount + MIRRORS_PER_PAGE - 1) / MIRRORS_PER_PAGE;
        int x = list.left(), w = list.innerWidth();
        previousMirrorPage = mirrorPageButton(x, -1, mirrorPage > 0);
        nextMirrorPage = mirrorPageButton(x + w - 24, 1, mirrorPage + 1 < pageCount);
        Component pageNumber = text("mirrors.page", mirrorPage + 1, pageCount);
        list.controls(25, (g, lx, y, lw) -> g.text(font, pageNumber,
                lx + (lw - font.width(pageNumber)) / 2, y + 7, MUTED, false), previousMirrorPage, nextMirrorPage);
    }

    private MenuButton mirrorPageButton(int x, int step, boolean enabled) {
        MenuButton button = button(x, 0, 24, Component.literal(step < 0 ? "‹" : "›"), false, () -> {
            mirrorPage += step;
            buildSettings(list.scrollAmount());
            MenuButton same = step < 0 ? previousMirrorPage : nextMirrorPage;
            MenuButton other = step < 0 ? nextMirrorPage : previousMirrorPage;
            focus(null, same.active ? same : other);
        });
        button.active = enabled;
        button.narration = () -> text(step < 0 ? "mirrors.previous_page" : "mirrors.next_page");
        return button;
    }

    private MenuButton mirrorMove(int x, int index, int step, boolean enabled) {
        boolean up = step < 0;
        MenuButton button = button(x, 0, 22, Component.literal(up ? "↑" : "↓"), false, () -> {
            replaceList(MIRRORS, rows -> java.util.Collections.swap(rows, index, index + step));
            focusAfterListEdit(MIRRORS, index + step);
        });
        button.active = enabled;
        button.narration = () -> text(up ? "move_up" : "move_down", index + 1);
        return button;
    }

    private <T> void addListActions(Setting<List<T>> setting, int index, T empty) {
        Component label = text(setting.key() + ".add");
        int addWidth = Math.min(list.innerWidth() - resetWidth() - GAP, font.width(label) + 20);
        MenuButton add = button(list.left(), 0, addWidth, label, false, () -> {
            replaceList(setting, rows -> rows.add(empty));
            focusAfterListEdit(setting, index);
        });
        fields.putIfAbsent(new Field(setting, -1, false), add);
        list.controls(25, add, resetButton(setting, add.getRight() + GAP));
    }

    private <T> void replaceList(Setting<List<T>> setting, Consumer<List<T>> change) {
        List<T> rows = new ArrayList<>(draft.value(setting));
        change.accept(rows);
        update(setting, List.copyOf(rows));
    }

    private void focusAfterListEdit(Setting<?> setting, int index) {
        if (setting == MIRRORS) {
            index = Math.min(index, draft.value(MIRRORS).size() - 1);
            mirrorPage = Math.max(0, index) / MIRRORS_PER_PAGE;
        }
        buildSettings(list.scrollAmount());
        AbstractWidget previous = fields.get(new Field(setting, index - 1, false));
        focus(new Field(setting, index, false), previous != null ? previous : fields.get(new Field(setting, -1, false)));
    }

    private void fieldError(Field field) {
        list.label(() -> errors.get(field), ERROR);
        AbstractWidget widget = fields.get(field);
        rowUpdates.add(() -> {
            Component message = errors.get(field);
            widget.setTooltip(message == null ? null : Tooltip.create(message));
        });
    }

    private <T> void update(Setting<T> setting, T value) {
        draft.set(setting, value);
        edited();
    }

    private void edited() {
        saveFailed = false;
        updateErrors();
        updatePreview();
        refreshButtons();
        list.relayout();
        if (sidePreview != null) {
            sidePreview.relayout();
        }
    }

    private void updateErrors() {
        int lastMirror = Math.max(0, draft.value(MIRRORS).size() - 1);
        mirrorPage = Math.min(mirrorPage, lastMirror / MIRRORS_PER_PAGE);
        int first = mirrorPage * MIRRORS_PER_PAGE;
        errors = new HashMap<>();
        for (FieldError error : draft.errors(first, first + MIRRORS_PER_PAGE)) {
            errors.put(new Field(error.setting(), error.index(), error.name()), error.message());
        }
    }

    private void refreshButtons() {
        rowUpdates.forEach(Runnable::run);
        applyButton.active = draft.dirty();
    }

    private void openTabDropdown() {
        List<Option> options = Arrays.stream(Tab.values())
                .filter(target -> target != tab)
                .map(target -> new Option(text(target.key), () -> showTab(target))).toList();
        openDropdown(tabButton, options);
    }

    private <T> void openChoices(Setting<T> setting, MenuButton anchor) {
        T selected = draft.value(setting);
        List<Option> options = setting.choices().stream()
                .filter(option -> !option.equals(selected))
                .map(option -> new Option(setting.label().apply(option), () -> update(setting, option))).toList();
        openDropdown(anchor, options);
    }

    private void openDropdown(MenuButton anchor, List<Option> options) {
        int contentHeight = BUTTON_HEIGHT * options.size() + 2;
        int h = layout.popupHeight(contentHeight);
        boolean scroll = h < contentHeight;
        int labelWidth = options.stream().map(Option::label).mapToInt(font::width).max().orElse(0);
        int w = Math.min(layout.right() - layout.left() - 2,
                Math.max(anchor.getWidth(), labelWidth + (scroll ? 24 : 16)));
        int x = Math.min(anchor.getX(), layout.right() - w - 1);
        int y = layout.dropdownY(anchor.getY(), anchor.getBottom(), h);
        popupAnchor = anchor;
        popup = addWidget(new SettingsList(font, x, y, w, h, anchor.getMessage(), 1, 0, 2, scroll));
        for (Option option : options) {
            popup.controls(BUTTON_HEIGHT,
                    button(popup.left(), 0, popup.innerWidth(), option.label(), ButtonStyle.OPTION, () -> {
                        closePopup();
                        option.action().run();
                    }));
        }
        popup.relayout();
        if (keyboardFocus) {
            focusPopup(popup.children().getFirst());
        } else {
            setFocused(popup);
        }
    }

    private void openExitDialog() {
        int w = Math.min(304, layout.right() - layout.left() - 24);
        int x = layout.left() + (layout.right() - layout.left() - w) / 2;
        Component heading = text("exit.title");
        Component warning = text("exit.message");
        int inset = 16;
        int messageHeight = font.split(warning, w - 2 * inset).size() * 11 + 2;
        int contentHeight = 12 + 20 + messageHeight + 8 + 26 * 3 + 8;
        int h = layout.popupHeight(contentHeight);
        int y = layout.top() + (layout.bottom() - layout.top() - h) / 2;
        popupAnchor = closeButton;
        confirmingExit = true;
        popup = addWidget(new SettingsList(font, x, y, w, h, heading, inset, 12, 8, h < contentHeight));
        popup.paint(() -> 20, (g, lx, ly, width) -> g.text(font, heading, lx, ly, TEXT, false));
        popup.label(warning, MUTED);
        popup.space(8);
        popup.controls(26, button(popup.left(), 0, popup.innerWidth(), text("apply_exit"), true, () -> apply(true)));
        MenuButton continueEditing = button(popup.left(), 0, popup.innerWidth(), text("keep_editing"),
                false, this::closePopup);
        popup.controls(26, continueEditing);
        popup.controls(26, button(popup.left(), 0, popup.innerWidth(), text("discard_exit"), ButtonStyle.DANGER,
                () -> minecraft.gui.setScreen(parent)));
        popup.relayout();
        focusPopup(continueEditing);
    }

    private void focusPopup(GuiEventListener control) {
        changeFocus(ComponentPath.path(control, popup, this));
    }

    private void closePopup() {
        if (popup == null) {
            return;
        }
        clearFocus();
        setDragging(false);
        removeWidget(popup);
        MenuButton anchor = popupAnchor;
        popup = null;
        popupAnchor = null;
        confirmingExit = false;
        if (anchor.active) {
            if (list.children().contains(anchor)) {
                focus(null, anchor);
            } else {
                setInitialFocus(anchor);
            }
        } else {
            setInitialFocus(closeButton);
        }
    }

    private void showTab(Tab target) {
        tab = target;
        query = "";
        settingsScroll = 0;
        reopen();
        setInitialFocus(tabButton);
    }

    private void showSetting(Setting<?> setting, int index, boolean name) {
        closePopup();
        tab = setting.tab();
        query = "";
        settingsScroll = 0;
        if (setting == MIRRORS) {
            mirrorPage = Math.max(0, index) / MIRRORS_PER_PAGE;
        }
        reopen();
        focus(new Field(setting, index, name), fields.get(new Field(setting, -1, false)));
    }

    private void reenterSetting(Setting<?> setting) {
        buildSettings(list.scrollAmount());
        focus(new Field(setting, -1, false), null);
    }

    private void focus(Field field, GuiEventListener fallback) {
        var control = field == null ? fallback : fields.getOrDefault(field,
                fallback instanceof AbstractWidget widget ? widget : null);
        if (control != null) {
            changeFocus(ComponentPath.path(control, list, this));
            if (field != null && control instanceof AbstractWidget widget && errors.containsKey(field)) {
                int messageHeight = font.split(errors.get(field), list.innerWidth()).size() * 11 + 5;
                list.reveal(widget, messageHeight);
            }
        }
    }

    private void reopen() {
        clearFocus();
        clearWidgets();
        init();
    }

    @Override
    protected void repositionElements() {
        closePopup();
        settingsScroll = list.scrollAmount();
        super.repositionElements();
    }

    private void apply(boolean exit) {
        FieldError first = draft.firstBlockingError();
        if (first != null) {
            showSetting(first.setting(), first.index(), first.name());
            return;
        }
        boolean refreshPrices;
        try {
            refreshPrices = draft.save();
        } catch (IOException | RuntimeException failure) {
            Ppltrades.LOGGER.error("Could not save PPLTrades settings ({})", failure.getClass().getSimpleName());
            saveFailed = true;
            closePopup();
            list.relayout();
            list.setScrollAmount(0);
            return;
        }
        if (refreshPrices) {
            Ppltrades.refreshVisiblePrices();
        }
        if (exit) {
            minecraft.gui.setScreen(parent);
            return;
        }
        saveFailed = false;
        buildSettings(list.scrollAmount());
    }

    @Override
    public void onClose() {
        if (popup != null) {
            closePopup();
        } else if (draft.dirty()) {
            openExitDialog();
        } else {
            minecraft.gui.setScreen(parent);
        }
    }

    // Rebuild after the native handler finishes assigning focus to the pressed widget.
    private boolean finishInput(boolean handled) {
        if (pending != null) {
            Runnable action = pending;
            pending = null;
            action.run();
        }
        return handled;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        keyboardFocus = false;
        if (popup == null) {
            boolean handled = super.mouseClicked(event, doubleClick);
            if (!handled) {
                clearFocus();
            }
            return finishInput(handled);
        }
        if (popup.mouseClicked(event, doubleClick)) {
            setFocused(popup);
            setDragging(true);
            return finishInput(true);
        }
        if (!insidePopup(event.x(), event.y())) {
            closePopup();
        }
        return true;
    }

    private boolean insidePopup(double x, double y) {
        return popup.isMouseOver(x, y);
    }

    @Override
    public void afterMouseMove() {
        keyboardFocus = false;
        super.afterMouseMove();
    }

    @Override
    public boolean mouseScrolled(double x, double y, double dx, double dy) {
        keyboardFocus = false;
        if (popup != null) {
            if (insidePopup(x, y) || confirmingExit) {
                popup.mouseScrolled(x, y, dx, dy);
                return true;
            }
            closePopup();
        }
        return super.mouseScrolled(x, y, dx, dy);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        keyboardFocus = true;
        int key = event.key();
        if (popup != null) {
            if (key == InputConstants.KEY_ESCAPE) {
                closePopup();
                return true;
            }
            if (key == InputConstants.KEY_TAB && !confirmingExit) {
                closePopup();
                return finishInput(super.keyPressed(event));
            }
            if (key == InputConstants.KEY_UP || key == InputConstants.KEY_DOWN || key == InputConstants.KEY_TAB) {
                movePopupFocus(key == InputConstants.KEY_UP || (key == InputConstants.KEY_TAB && event.hasShiftDown()));
                return true;
            }
            return finishInput(popup.keyPressed(event));
        }
        if (key == InputConstants.KEY_F && event.hasControlDown()) {
            setInitialFocus(search);
            return true;
        }
        return finishInput(super.keyPressed(event));
    }

    private void movePopupFocus(boolean backwards) {
        var choices = popup.children();
        GuiEventListener current = popup.getFocused();
        int index = choices.indexOf(current);
        int next = index < 0 ? (backwards ? choices.size() - 1 : 0)
                : Math.floorMod(index + (backwards ? -1 : 1), choices.size());
        focusPopup(choices.get(next));
    }

    private EditBox edit(int x, int y, int width, Component label, String value, int max, Consumer<String> edited) {
        EditBox box = new MenuEditBox(font, x, y, width, label);
        box.setMaxLength(Math.max(max, value.length()));
        box.setHint(label.copy().withColor(MUTED));
        box.setValue(value);
        box.setResponder(edited);
        return box;
    }

    private MenuButton button(int x, int y, int width, Component label, boolean accent, Runnable action) {
        return button(x, y, width, label, accent ? ButtonStyle.PRIMARY : ButtonStyle.STANDARD, action);
    }

    private MenuButton button(int x, int y, int width, Component label, ButtonStyle style, Runnable action) {
        return new MenuButton(x, y, width, label, style, () -> pending = action);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
        // Keep the panorama/title-menu backdrop when there is no world, but do
        // not let Screen's in-world dim layer obscure the scene behind this panel.
        if (minecraft.level == null) {
            super.extractBackground(g, mouseX, mouseY, tick);
        }
        surface(g, layout.left(), layout.top(), layout.right() - layout.left(),
                layout.bottom() - layout.top(), PANEL, BORDER);
        g.fill(layout.left() + 1, layout.top() + 2, layout.right() - 1, layout.bodyTop() - 1, 0x50101012);
        g.fill(layout.left() + 1, layout.bodyTop() - 1, layout.right() - 1, layout.bodyTop(), BORDER);
        if (!layout.narrow()) {
            g.fill(layout.left() + 1, layout.bodyTop(), layout.listLeft() - 1, layout.bodyBottom(), 0x281C1C1F);
            g.fill(layout.listLeft() - 1, layout.bodyTop(), layout.listLeft(), layout.bodyBottom(), ROW_BORDER);
        }
        if (layout.sidePreview()) {
            int dividerX = layout.listRight() + GAP / 2;
            g.fill(dividerX, layout.bodyTop() + 12, dividerX + 1, layout.bodyBottom() - 12, ROW_BORDER);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
        super.extractRenderState(g, popup == null ? mouseX : -1, popup == null ? mouseY : -1, tick);
        int titleX = closeButton.getRight() + GAP;
        g.enableScissor(titleX, layout.top() + 1, titleX + header.titleWidth(), layout.top() + HEADER_HEIGHT);
        g.text(font, title.copy().withStyle(ChatFormatting.BOLD), titleX,
                closeButton.getY() + (BUTTON_HEIGHT - font.lineHeight + 1) / 2, TEXT, false);
        g.disableScissor();
        if (popup != null) {
            drawPopup(g, mouseX, mouseY, tick);
        }
    }

    private void drawPopup(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
        int x = popup.getX(), y = popup.getY();
        g.nextStratum();
        if (confirmingExit) {
            g.fill(layout.left(), layout.top(), layout.right(), layout.bottom(), 0x85000000);
        }
        surface(g, x - 2, y + 2, popup.getWidth() + 4, popup.getHeight(), 0x60000000, 0x00000000);
        surface(g, x, y, popup.getWidth(), popup.getHeight(),
                confirmingExit ? WARNING_SURFACE : SURFACE, confirmingExit ? WARNING_BORDER : BORDER);
        popup.extractRenderState(g, mouseX, mouseY, tick);
    }

    private void updatePreview() {
        PpltradesConfig config = draft.previewConfig();
        previewNote = previewNote(config.tooltipTrigger);
        compactPreview = config.priceLayout == PpltradesConfig.PriceLayout.COMPACT;
        List<Component> lines = new ArrayList<>();
        if (config.showCategory) {
            var entry = TradeCategories.get(SAMPLE_ITEM);
            lines.add(TooltipHandler.categoryLine(entry == null ? null : entry.categoryId()));
        }
        TooltipHandler.appendPriceLines(SAMPLE_STACK_SIZE, lines, config, SAMPLE_PRICES);
        previewLines = lines;
    }

    static Component previewNote(PpltradesConfig.TooltipTrigger trigger) {
        return trigger == PpltradesConfig.TooltipTrigger.ALWAYS ? text("preview.always")
                : text("preview.held", TRIGGER.label().apply(trigger));
    }

    private void drawPreview(GuiGraphicsExtractor g, int x, int y, int w) {
        int headingY = y;
        for (var line : font.split(text("preview"), Math.max(1, w))) {
            g.text(font, line, x, headingY, MUTED, false);
            headingY += 11;
        }
        y += previewHeadingHeight(w);
        int cardHeight = previewCardHeight(w);
        surface(g, x, y, w, cardHeight, SURFACE, BORDER);
        int itemX = x + 8;
        g.blit(RenderPipelines.GUI_TEXTURED, SAMPLE_TEXTURE, itemX, y + 8, 0, 0, 16, 16, 16, 16);
        g.enableScissor(itemX + 22, y + 2, x + w - 7, y + 28);
        g.text(font, SAMPLE_NAME, itemX + 22, y + 12, TEXT, false);
        g.disableScissor();
        g.fill(x + 8, y + 29, x + w - 8, y + 30, ROW_BORDER);
        drawPreviewPrices(g, x, y + PREVIEW_TEXT_TOP, w);
        int noteY = y + cardHeight + PREVIEW_NOTE_GAP;
        for (FormattedCharSequence line : font.split(previewNote, w - 14)) {
            g.text(font, line, x + 7, noteY, MUTED, false);
            noteY += 11;
        }
    }

    private void drawPreviewPrices(GuiGraphicsExtractor g, int x, int y, int w) {
        if (compactPreview) {
            int lineY = y;
            for (Component line : previewLines) {
                for (var wrapped : font.split(line, w - 14)) {
                    g.text(font, wrapped, x + 7, lineY, TEXT, false);
                    lineY += 10;
                }
            }
            return;
        }
        int textWidth = previewLines.stream().mapToInt(font::width).max().orElse(1);
        float scale = Math.min(1f, (w - 14) / (float) Math.max(1, textWidth));
        g.pose().pushMatrix();
        g.pose().translate(x + (w - textWidth * scale) / 2, y);
        g.pose().scale(scale);
        for (int i = 0; i < previewLines.size(); i++) {
            g.text(font, previewLines.get(i), 0, i * 10, TEXT, false);
        }
        g.pose().popMatrix();
    }

    private int previewHeight(int width) {
        return previewHeadingHeight(width) + previewCardHeight(width) + PREVIEW_NOTE_GAP
                + 11 * font.split(previewNote, Math.max(1, width - 14)).size();
    }

    private int previewHeadingHeight(int width) {
        return 11 * font.split(text("preview"), Math.max(1, width)).size() + 8;
    }

    private int previewCardHeight(int width) {
        int lineCount = compactPreview
                ? previewLines.stream().mapToInt(line -> font.split(line, width - 14).size()).sum()
                : previewLines.size();
        return PREVIEW_TEXT_TOP + lineCount * 10 + 8;
    }

    private static void roundedFill(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        if (w < 5 || h < 5) {
            g.fill(x, y, x + w, y + h, color);
            return;
        }
        // Disjoint strips avoid doubling the opacity of translucent surfaces.
        g.fill(x + 2, y, x + w - 2, y + 1, color);
        g.fill(x + 1, y + 1, x + w - 1, y + 2, color);
        g.fill(x, y + 2, x + w, y + h - 2, color);
        g.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, color);
        g.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
    }

    private static void roundedOutline(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        if (w < 5 || h < 5) {
            g.outline(x, y, w, h, color);
            return;
        }
        g.fill(x + 2, y, x + w - 2, y + 1, color);
        g.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
        g.fill(x, y + 2, x + 1, y + h - 2, color);
        g.fill(x + w - 1, y + 2, x + w, y + h - 2, color);
        g.fill(x + 1, y + 1, x + 2, y + 2, color);
        g.fill(x + w - 2, y + 1, x + w - 1, y + 2, color);
        g.fill(x + 1, y + h - 2, x + 2, y + h - 1, color);
        g.fill(x + w - 2, y + h - 2, x + w - 1, y + h - 1, color);
    }

    private static void surface(GuiGraphicsExtractor g, int x, int y, int w, int h, int fill, int border) {
        roundedFill(g, x, y, w, h, fill);
        if ((border >>> 24) != 0) {
            roundedOutline(g, x, y, w, h, border);
        }
    }

    static final class MenuEditBox extends EditBox {
        MenuEditBox(Font font, int x, int y, int width, Component label) {
            super(font, x, y, width, BUTTON_HEIGHT, label);
            setTextColor(TEXT);
            setTextColorUneditable(DISABLED_TEXT);
            setTextShadow(false);
        }

        @Override
        public boolean isBordered() {
            // Suppress the vanilla sprite, not EditBox's native bordered text
            // geometry: its backing field still centres/insets text and hit testing.
            return false;
        }

        @Override
        public int getInnerWidth() {
            return Math.max(1, getWidth() - 8);
        }

        @Override
        public void extractWidgetRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
            surface(g, getX(), getY(), getWidth(), getHeight(), 0xFF101012,
                    isFocused() ? FOCUS : isHovered() ? BORDER_HOVER : BORDER);
            g.enableScissor(getX() + 4, getY() + 2, getRight() - 4, getBottom() - 2);
            super.extractWidgetRenderState(g, mouseX, mouseY, tick);
            g.disableScissor();
        }
    }

    final class MenuButton extends Button {
        private final ButtonStyle style;
        private boolean selected;
        private boolean toggle;
        private boolean dropdown;
        private boolean dimmed;
        private Supplier<Component> narration;

        MenuButton(int x, int y, int width, Component label, ButtonStyle style, Runnable action) {
            super(x, y, width, style == ButtonStyle.CLOSE ? CLOSE_SIZE : BUTTON_HEIGHT,
                    label, ignored -> action.run(), DEFAULT_NARRATION);
            this.style = style;
            narration = this::getMessage;
        }

        @Override
        protected net.minecraft.network.chat.MutableComponent createNarrationMessage() {
            return wrapDefaultNarrationMessage(narration.get());
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
            boolean highlighted = isHovered();
            int fill = switch (style) {
                case PRIMARY -> highlighted ? PRIMARY_HOVER : ACCENT;
                case NAV -> selected ? (highlighted ? PRIMARY_HOVER : ACCENT)
                        : (highlighted ? 0xFF26262A : 0x001C1C1F);
                case RESET -> highlighted ? 0xFF26262A : 0x401C1C1F;
                case CLOSE -> highlighted ? 0xFF38242B : 0xFF1C1C1F;
                case DANGER -> highlighted ? 0xFF3A2930 : 0xFF2A2227;
                case OPTION -> highlighted ? 0xFF26262A : SURFACE;
                case STANDARD -> selected ? (highlighted ? 0xFF1C3A34 : 0xFF142B27)
                        : (highlighted ? 0xFF26262A : 0xFF1C1C1F);
            };
            if (!active) {
                fill = dimmed ? 0xFF151519 : 0xFF19191E;
            }
            int color = !active ? (dimmed ? DISABLED_TEXT : 0xFF92929A) : switch (style) {
                case PRIMARY -> ACCENT_INK;
                case NAV -> selected ? ACCENT_INK : highlighted ? TEXT : MUTED;
                case RESET -> highlighted ? TEXT : MUTED;
                case CLOSE -> highlighted ? 0xFFFFB4BF : TEXT;
                case DANGER -> 0xFFF1CACF;
                default -> selected ? ACCENT_TEXT : TEXT;
            };
            int border = switch (style) {
                case NAV -> selected ? ACCENT : fill;
                case DANGER -> WARNING_BORDER;
                case PRIMARY -> active ? ACCENT : BORDER;
                case RESET -> highlighted ? BORDER_HOVER : ROW_BORDER;
                case CLOSE -> highlighted ? WARNING_BORDER : BORDER;
                default -> highlighted ? BORDER_HOVER : BORDER;
            };
            if (dimmed) {
                border = DISABLED_BORDER;
            }
            if (active && keyboardFocus && isFocused()) {
                border = FOCUS;
            }
            if (style == ButtonStyle.OPTION) {
                g.fill(getX(), getY(), getRight(), getBottom(), fill);
                if (active && keyboardFocus && isFocused()) {
                    g.outline(getX(), getY(), getWidth(), getHeight(), FOCUS);
                }
            } else {
                surface(g, getX(), getY(), getWidth(), getHeight(), fill, border);
            }
            if (active && keyboardFocus && isFocused() && style != ButtonStyle.OPTION) {
                roundedOutline(g, getX() - 2, getY() - 2, getWidth() + 4, getHeight() + 4, FOCUS);
            }
            if (style == ButtonStyle.CLOSE) {
                int size = 8;
                int x = getX() + (getWidth() - size) / 2;
                int y = getY() + (getHeight() - size) / 2;
                for (int i = 0; i < size - 1; i++) {
                    int opposite = size - 2 - i;
                    g.fill(x + i, y + i, x + i + 2, y + i + 2, color);
                    g.fill(x + opposite, y + i, x + opposite + 2, y + i + 2, color);
                }
                return;
            }
            int labelWidth = font.width(getMessage());
            int labelY = getY() + (getHeight() - font.lineHeight + 1) / 2;
            if (toggle) {
                int trackX = getX() + 6;
                int trackY = getY() + (getHeight() - 8) / 2;
                roundedFill(g, trackX, trackY, 16, 8, active && selected ? ACCENT : 0xFF62626C);
                roundedFill(g, trackX + (selected ? 10 : 2), trackY + 2, 4, 4,
                        active && selected ? ACCENT_INK : TEXT);
                g.enableScissor(getX() + 27, getY() + 1, getRight() - 3, getBottom() - 1);
                g.text(font, getMessage(), getX() + 27 + (getWidth() - 31 - labelWidth) / 2, labelY, color, false);
                g.disableScissor();
            } else if (dropdown || style == ButtonStyle.OPTION || style == ButtonStyle.NAV) {
                int textRight = getRight() - (dropdown ? 21 : 6);
                g.enableScissor(getX() + 2, getY() + 1, textRight, getBottom() - 1);
                g.text(font, getMessage(), getX() + 8, labelY, color, false);
                g.disableScissor();
            } else if (style == ButtonStyle.PRIMARY || labelWidth <= getWidth() - 10) {
                g.enableScissor(getX() + 3, getY() + 1, getRight() - 3, getBottom() - 1);
                g.text(font, getMessage(), getX() + (getWidth() - labelWidth) / 2, labelY, color, false);
                g.disableScissor();
            } else {
                extractScrollingStringOverContents(g.textRendererForWidget(this,
                        GuiGraphicsExtractor.HoveredTextEffects.NONE), getMessage().copy().withColor(color), 5);
            }
            if (dropdown) {
                int x = getRight() - 12;
                int y = labelY + (font.lineHeight - 4) / 2;
                for (int i = -3; i <= 3; i++) {
                    int step = y + 3 - Math.abs(i);
                    g.fill(x + i, step, x + i + 1, step + 1, color);
                }
            }
        }
    }
}
