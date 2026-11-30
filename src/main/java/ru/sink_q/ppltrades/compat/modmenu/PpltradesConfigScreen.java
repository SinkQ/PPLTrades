package ru.sink_q.ppltrades.compat.modmenu;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.ComponentPath;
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
    private static final int PANEL = 0xFF121216;
    private static final int SURFACE = 0xFF1B1C22;
    static final int BORDER = 0xFF35353B;
    private static final int TEXT = 0xFFE6E6E6;
    private static final int MUTED = 0xFFAAAAAF;
    private static final int DISABLED_TITLE = 0xFF777780;
    private static final int DISABLED_TEXT = 0xFF686871;
    private static final int DISABLED_BORDER = 0xFF292930;
    private static final int ACCENT = 0xFF2DD4BF;
    static final int FOCUS = 0xFFFFEDA5;
    private static final int ERROR = 0xFFFF9E9E;
    private static final int NOTE = 0xFFFFD27F;
    private static final int WARNING_SURFACE = 0xFF201C23;
    private static final int WARNING_BORDER = 0xFF64404B;
    private static final int PRIMARY_FILL = 0xFF185955;
    private static final int PRIMARY_HOVER = 0xFF216964;
    private static final int PRIMARY_BORDER = 0xFF2E9086;
    private static final int WHITE = 0xFFFFFFFF;
    private static final int BUTTON_HEIGHT = 20;
    private static final int TITLE_LINE_SPACING = 4;
    private static final int CLOSE_SIZE = 13;
    private static final int HEADER_HEIGHT = 30;
    private static final int STACKED_HEADER_HEIGHT = 73;
    private static final int GAP = 8;
    private static final int INSET = 12;
    private static final int SIDEBAR_INSET = 5;
    private static final int PREVIEW = 206;
    private static final int PREVIEW_TEXT_TOP = 30;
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
            boolean sidePreview = prices && !narrow;
            int sidebarButtonWidth = narrow ? 0 : Math.min(tabLabelWidth + 14, panelWidth / 4);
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

    private enum ButtonStyle { STANDARD, PRIMARY, CLOSE, DANGER, OPTION }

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
        buildNavigation(tabLabelWidth);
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
                    columnWidth, viewportHeight, text("preview"), 0, 8, 8, true));
            sidePreview.paint(() -> previewHeight(cardWidth), (g, x, y, w) -> {
                int offset = Math.max(0, (viewportHeight - 16 - previewHeight(cardWidth)) / 2);
                drawPreview(g, cardX, y + offset, cardWidth);
            });
            sidePreview.relayout();
        }
        buildSettings(settingsScroll);
    }

    private void buildHeader() {
        Component closeLabel = text("close");
        closeButton = addRenderableWidget(button(layout.left() + INSET, layout.top() + (HEADER_HEIGHT - CLOSE_SIZE) / 2,
                CLOSE_SIZE,
                closeLabel, ButtonStyle.CLOSE, this::onClose));
        closeButton.setTooltip(Tooltip.create(closeLabel));

        Component applyLabel = text("apply");
        int applyWidth = font.width(applyLabel) + 20;
        int actionY = layout.top() + (layout.narrow() ? 24 : (HEADER_HEIGHT - BUTTON_HEIGHT) / 2);
        int applyX = layout.narrow() ? layout.left() + INSET : layout.right() - INSET - 208 - GAP - applyWidth;
        applyButton = addRenderableWidget(button(applyX, actionY, applyWidth, applyLabel, true, () -> apply(false)));
        int searchX = applyButton.getRight() + GAP;
        search = edit(searchX, actionY, layout.right() - searchX - INSET,
                text("search"), query, 160, value -> {
                    query = value;
                    buildSettings(0);
                });
        addRenderableWidget(search);
    }

    private void buildNavigation(int tabLabelWidth) {
        if (layout.narrow()) {
            int pickerWidth = Math.min(tabLabelWidth + PICKER_PADDING, layout.right() - layout.left() - 2 * INSET);
            tabButton = addRenderableWidget(button(layout.left() + INSET, layout.bodyTop() - 24,
                    pickerWidth, text(tab.key), false, this::openTabDropdown));
            tabButton.dropdown = true;
        } else {
            int y = layout.bodyTop() + 8;
            for (Tab target : Tab.values()) {
                MenuButton button = button(layout.sidebarButtonX(), y, layout.sidebarButtonWidth(), text(target.key), false,
                        () -> showTab(target));
                button.selected = tab == target;
                if (button.selected) {
                    tabButton = button;
                }
                addRenderableWidget(button);
                y += BUTTON_HEIGHT + 5;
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
        if (!searching && tab == Tab.PRICES && layout.narrow()) {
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
                    Component section = searching ? text(setting.tab().key) : text("group." + group);
                    list.paint(() -> 24, (g, x, y, w) -> {
                        g.fill(x, y, x + w, y + 17, SURFACE);
                        g.fill(x, y, x + 2, y + 17, BORDER);
                        g.text(font, section, x + 8, y + 4, TEXT, false);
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
        int inset = setting == REPORT_BUYOUT ? 12 : 0;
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
        int controlWidth = Math.min(rowWidth - reset - GAP, labelWidth + (toggle ? 20 : PICKER_PADDING));
        int actionsWidth = controlWidth + GAP + reset;
        int titleWidth = font.width(setting.title());
        boolean inline = titleWidth + 2 * GAP + actionsWidth <= rowWidth;
        int controlX = inline ? x + titleWidth + 2 * GAP : x;
        if (!inline) {
            addSettingTitle(setting, inset);
        }
        MenuButton control = button(controlX, 0, controlWidth, setting.title(), false, () -> {
            if (toggle) {
                int current = setting.choices().indexOf(draft.value(setting));
                update(setting, setting.choices().get(1 - current));
            } else {
                openChoices(setting, (MenuButton) fields.get(field));
            }
        });
        control.dropdown = !toggle;
        control.narration = () -> setting.title().copy().append(" · ").append(control.getMessage());
        rowUpdates.add(() -> {
            control.active = draft.editable(setting);
            control.dimmed = !control.active;
            control.setMessage(setting.label().apply(draft.value(setting)));
            control.selected = toggle && Boolean.TRUE.equals(draft.value(setting));
        });
        fields.put(field, control);
        list.controls(27, inline ? (g, lx, y, w) -> drawSettingTitle(g, setting, lx + inset, y + 6, w - inset)
                : null, control, resetButton(setting, controlX + controlWidth + GAP));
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
        if (setting == REPORT_BUYOUT) {
            g.fill(x - 10, y + 3, x - 5, y + 6, color);
            g.fill(x - 9, y + 2, x - 6, y + 7, color);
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
        return font.width(text("defaults")) + 12;
    }

    private MenuButton resetButton(Setting<?> setting, int x) {
        MenuButton button = button(x, 0, resetWidth(), text("defaults"), false, () -> {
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
        EditBox box = new EditBox(font, x, y, width, BUTTON_HEIGHT, label);
        box.setMaxLength(Math.max(max, value.length()));
        box.setHint(label);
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
        super.extractBackground(g, mouseX, mouseY, tick);
        g.fill(layout.left(), layout.top(), layout.right(), layout.bottom(), PANEL);
        g.outline(layout.left(), layout.top(), layout.right() - layout.left(),
                layout.bottom() - layout.top(), BORDER);
        g.fill(layout.left() + 1, layout.bodyTop() - 1, layout.right() - 1, layout.bodyTop(), BORDER);
        if (!layout.narrow()) {
            g.fill(layout.listLeft() - 1, layout.bodyTop(), layout.listLeft(), layout.bodyBottom(), BORDER);
        }
        if (layout.sidePreview()) {
            int dividerX = layout.listRight() + GAP / 2;
            g.fill(dividerX, layout.bodyTop(), dividerX + 1, layout.bodyBottom(), BORDER);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
        super.extractRenderState(g, popup == null ? mouseX : -1, popup == null ? mouseY : -1, tick);
        g.text(font, title, closeButton.getRight() + GAP, layout.top() + (HEADER_HEIGHT - font.lineHeight) / 2,
                TEXT, false);
        if (search != null && search.isFocused()) {
            g.outline(search.getX() - 1, search.getY() - 1, search.getWidth() + 2, search.getHeight() + 2, FOCUS);
        }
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
        g.fill(x, y, popup.getRight(), popup.getBottom(), confirmingExit ? WARNING_SURFACE : SURFACE);
        g.outline(x, y, popup.getWidth(), popup.getHeight(), confirmingExit ? WARNING_BORDER : BORDER);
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
        int cardHeight = previewCardHeight(w);
        g.fill(x, y, x + w, y + cardHeight, 0xFF19191E);
        g.outline(x, y, w, cardHeight, BORDER);
        int itemX = x + Math.max(7, (w - 22 - font.width(SAMPLE_NAME)) / 2);
        g.blit(RenderPipelines.GUI_TEXTURED, SAMPLE_TEXTURE, itemX, y + 8, 0, 0, 16, 16, 16, 16);
        g.text(font, SAMPLE_NAME, itemX + 22, y + 12, TEXT, false);
        drawPreviewPrices(g, x, y + PREVIEW_TEXT_TOP, w);
        int noteY = y + cardHeight + PREVIEW_NOTE_GAP;
        for (FormattedCharSequence line : font.split(previewNote, w - 14)) {
            g.text(font, line, x + (w - font.width(line)) / 2, noteY, MUTED, false);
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
        return previewCardHeight(width) + PREVIEW_NOTE_GAP + 11 * font.split(previewNote, width - 14).size();
    }

    private int previewCardHeight(int width) {
        int lineCount = compactPreview
                ? previewLines.stream().mapToInt(line -> font.split(line, width - 14).size()).sum()
                : previewLines.size();
        return (lineCount == 0 ? 0 : 4) + PREVIEW_TEXT_TOP + lineCount * 10;
    }

    final class MenuButton extends Button {
        private final ButtonStyle style;
        private boolean selected;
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
                case PRIMARY -> highlighted ? PRIMARY_HOVER : PRIMARY_FILL;
                case CLOSE -> highlighted ? 0xFF34343A : PANEL;
                case DANGER -> highlighted ? 0xFF352931 : 0xFF28232B;
                case OPTION -> highlighted ? 0xFF2A3B3D : SURFACE;
                case STANDARD -> selected ? (highlighted ? 0xFF245650 : 0xFF193A37)
                        : (highlighted ? 0xFF36363E : 0xFF24242B);
            };
            if (!active) {
                fill = dimmed ? 0xFF151519 : 0xFF19191E;
            }
            int color = !active ? (dimmed ? DISABLED_TEXT : 0xFF92929A) : switch (style) {
                case PRIMARY, CLOSE -> WHITE;
                case DANGER -> 0xFFF1CACF;
                default -> selected ? 0xFF79EEE0 : TEXT;
            };
            g.fill(getX(), getY(), getRight(), getBottom(), fill);
            if (style == ButtonStyle.OPTION) {
                g.fill(getX(), getBottom() - 1, getRight(), getBottom(), BORDER);
            } else {
                int border = switch (style) {
                    case CLOSE -> WHITE;
                    case DANGER -> WARNING_BORDER;
                    case PRIMARY -> active ? PRIMARY_BORDER : BORDER;
                    default -> BORDER;
                };
                g.outline(getX(), getY(), getWidth(), getHeight(), dimmed ? DISABLED_BORDER : border);
            }
            if (active && keyboardFocus && isFocused()) {
                g.outline(getX(), getY(), getWidth(), getHeight(), FOCUS);
            }
            if (active && selected) {
                g.fill(getX() + 1, getY() + 1, getX() + 3, getBottom() - 1, ACCENT);
            }
            if (style == ButtonStyle.CLOSE) {
                int x = getX() + (getWidth() - 5) / 2;
                int y = getY() + (getHeight() - 5) / 2;
                for (int i = 0; i < 5; i++) {
                    g.fill(x + i, y + i, x + i + 1, y + i + 1, color);
                    g.fill(x + 4 - i, y + i, x + 5 - i, y + i + 1, color);
                }
                return;
            }
            int labelWidth = font.width(getMessage());
            int labelY = getY() + (getHeight() - font.lineHeight + 1) / 2;
            if (dropdown || style == ButtonStyle.OPTION) {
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
                    g.fill(x + i, step, x + i + 1, step + 1, active ? WHITE : MUTED);
                }
            }
        }
    }
}
