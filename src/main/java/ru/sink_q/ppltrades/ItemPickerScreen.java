package ru.sink_q.ppltrades;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import ru.sink_q.ppltrades.ItemPickerCatalog.Category;
import ru.sink_q.ppltrades.ItemPickerCatalog.Entry;
import ru.sink_q.ppltrades.ItemPickerGallery.Art;
import ru.sink_q.ppltrades.ItemPickerGallery.Lot;
import ru.sink_q.ppltrades.ItemPickerGallery.MapSet;
import ru.sink_q.ppltrades.ItemPickerGallery.TypeFilter;
import ru.sink_q.ppltrades.ItemPickerLayout.Gallery;
import ru.sink_q.ppltrades.ItemPickerLayout.Grid;
import ru.sink_q.ppltrades.ItemPickerLayout.Rect;
import ru.sink_q.ppltrades.ItemPickerLayout.Results;
import ru.sink_q.ppltrades.ItemPickerLayout.TileGrid;
import ru.sink_q.ppltrades.ItemPickerLayout.Viewport;
import ru.sink_q.ppltrades.price.ItemVariants;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.exchange.ExchangeScreen;
import ru.sink_q.ppltrades.exchange.ExchangeWalletScreen;
import ru.sink_q.ppltrades.sign.SignSearchWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;

public final class ItemPickerScreen extends Screen {
    private static final ItemPickerCatalog.CategoryIcons CATEGORY_ICONS = new ItemPickerCatalog.CategoryIcons();
    private static final ItemPickerHistory HISTORY = new ItemPickerHistory(
            FabricLoader.getInstance().getConfigDir().resolve("ppltrades-recent-items.json"));
    private static final int ICON_SIZE = 11;
    private static final int ICON_STEP = 4;
    private static final int LABEL_INSET = 26;
    private static final int SINGLE_ICON_LABEL_INSET = 20;

    private static String lastQuery = "";
    private static boolean lastPricedOnly;

    private final Screen parent;
    private final List<PickerButton> categoryButtons = new ArrayList<>();
    private Category category = Category.ALL;
    private List<Entry> catalog;
    private List<Entry> shown = List.of();
    private List<ItemStack> recent = List.of();
    private List<ItemStack> favorites = List.of();
    private Map<Category, List<ItemStack>> icons;
    private Set<String> priceKeys = Set.of();
    private Set<String> favoriteItems = Set.of();

    private ItemPickerLayout layout;
    private TradeEditBox search;
    private PickerButton clear;
    private PickerButton price;
    private PickerButton toggle;
    private PickerButton barrels;
    private PickerButton exchange;
    private PickerButton wallet;
    private final ItemStack diamondIcon = new ItemStack(Items.DIAMOND);
    private String exchangeBalance;
    private PickerButton settings;
    /** Создаётся с экраном: до привязки компонентов предметов статический ItemStack ломает запуск. */
    private final ItemStack barrelIcon = new ItemStack(Items.BARREL);
    private final ItemStack settingsIcon = new ItemStack(Items.COMPARATOR);
    private final ItemStack mapIcon = new ItemStack(Items.FILLED_MAP);
    private final ItemStack favoriteIcon = new ItemStack(Items.NETHER_STAR);
    private final GalleryTextures galleryTextures = new GalleryTextures();
    private final Map<String, Lot> galleryLots = new LinkedHashMap<>();
    private List<Art> galleryArts = List.of();
    private List<Art> galleryShown = List.of();
    private TypeFilter galleryTypeFilter = TypeFilter.ALL;
    private final List<PickerButton> galleryFilters = new ArrayList<>();
    private String galleryCursor;
    private int galleryPages;
    /** Хотя бы одна страница получена. */
    private boolean galleryLoaded;
    private boolean galleryLoading;
    private boolean galleryFailed;
    /** Растёт при закрытии экрана: ответы на старые запросы отбрасываются. */
    private int galleryGeneration;
    private boolean categoryMenuOpen;
    private Runnable pending;
    private int scroll;
    private int dragOffset = -1;
    private Component count;
    private boolean stackedHeading;
    private int headingHeight;

    public ItemPickerScreen(Screen parent) {
        super(text("title"));
        this.parent = parent;
    }

    @Override
    public void added() {
        super.added();
        SignSearchWorld.clear();
    }

    @Override
    protected void init() {
        layout = ItemPickerLayout.forScreen(width, height, font.lineHeight);
        categoryMenuOpen = false;
        dragOffset = -1;
        categoryButtons.clear();
        if (catalog == null || catalog.isEmpty()) {
            catalog = buildCatalog();
            icons = CATEGORY_ICONS.get(catalog, new Random());
        }
        recent = HISTORY.items(registryContext());
        priceKeys = PriceApi.priceKeys();
        favoriteItems = Set.copyOf(PpltradesConfig.get().favoriteItems);
        favorites = favoriteStacks(PpltradesConfig.get().favoriteItems);
        refilter(false);

        Component closeLabel = Component.translatable("ppltrades.config.close");
        addButton(layout.close(), closeLabel, Control.CLOSE, null, this::onClose).setTooltip(Tooltip.create(closeLabel));
        Component barrelsLabel = text("my_barrels");
        Component exchangeLabel = text("exchange");
        exchangeBalance = walletShown() ? ExchangeScreen.entryBalance() : "—";
        var actions = headerActions();
        barrels = addButton(actions.barrels(),
                barrelsLabel, Control.BARRELS, null,
                () -> minecraft.gui.setScreen(new ru.sink_q.ppltrades.shop.ShopScreen(this)));
        barrels.setTooltip(Tooltip.create(Component.translatable("ppltrades.picker.my_barrels.tooltip",
                ru.sink_q.ppltrades.shop.ShopScreen.keyName())));
        exchange = addButton(actions.exchange(), exchangeLabel, Control.EXCHANGE, null, () -> {
            if (exchangeShown() && exchange.active && ExchangeScreen.entryOpen()) minecraft.gui.setScreen(new ExchangeScreen(this));
        });
        wallet = addButton(actions.wallet(), Component.translatable("ppltrades.spot.wallet"), Control.WALLET, null,
                () -> minecraft.gui.setScreen(new ExchangeWalletScreen(this)));
        Component settingsLabel = text("settings");
        settings = addButton(actions.settings(), settingsLabel, Control.SETTINGS, null,
                () -> minecraft.gui.setScreen(new ru.sink_q.ppltrades.compat.modmenu.PpltradesConfigScreen(this)));
        settings.setTooltip(Tooltip.create(settingsLabel));
        updateExchangeButton();
        Rect field = layout.search();
        Component searchLabel = text("search");
        search = new TradeEditBox(font, field.x(), field.y(), field.width(), field.height(), searchLabel);
        search.setHint(searchLabel.copy().withColor(MUTED));
        search.setMaxLength(64);
        search.setValue(lastQuery);
        search.setResponder(query -> {
            lastQuery = query;
            refilter(true);
        });
        addRenderableWidget(search);
        clear = addButton(layout.clear(), text("clear"), Control.CLEAR, null, () -> {
            search.setValue("");
            setInitialFocus(search);
        });
        clear.setTooltip(Tooltip.create(text("clear")));
        price = addButton(layout.price(), text("priced"), Control.PRICE, null, () -> {
            lastPricedOnly = !lastPricedOnly;
            refilter(true);
        });
        price.setTooltip(Tooltip.create(text("filter.tooltip")));
        galleryFilters.clear();
        Rect bar = layout.price();
        int left = bar.x();
        for (TypeFilter type : TypeFilter.values()) {
            Component label = text("gallery.filter." + type.name().toLowerCase(java.util.Locale.ROOT));
            int right = switch (type) {
                case ALL -> bar.x() + bar.width() / 4;
                case SINGLES -> bar.x() + bar.width() * 2 / 3;
                case SETS -> bar.right() + 2;
            };
            var filter = addButton(new Rect(left, bar.y(), right - left - 2, bar.height()),
                    label, Control.FILTER, null, () -> {
                        galleryTypeFilter = type;
                        refilter(true);
                    });
            if (font.width(label) > filter.getWidth() - 4) filter.setTooltip(Tooltip.create(label));
            galleryFilters.add(filter);
            left = right;
        }
        updateModeControls();

        toggle = layout.compact()
                ? addButton(layout.categoryToggle(), category.label(), Control.TOGGLE, null, () -> showCategoryMenu(true))
                : null;
        if (toggle != null) {
            toggle.setTooltip(Tooltip.create(category.label()));
        }
        Category[] categories = Category.values();
        for (int i = 0; i < categories.length; i++) {
            Category target = categories[i];
            PickerButton button = addButton(layout.categories().get(i), target.label(), Control.CATEGORY, target,
                    () -> selectCategory(target));
            button.setTooltip(Tooltip.create(target.label()));
            button.visible = !layout.compact();
            categoryButtons.add(button);
        }
        setInitialFocus(search);
    }

    private PickerButton addButton(Rect bounds, Component label, Control control, Category target, Runnable action) {
        return addRenderableWidget(new PickerButton(bounds, label, control, target, () -> pending = action));
    }

    private void selectCategory(Category target) {
        if (category != target) {
            category = target;
            refilter(true);
            updateModeControls();
        }
        if (categoryMenuOpen) {
            toggle.setMessage(category.label());
            toggle.setTooltip(Tooltip.create(category.label()));
            showCategoryMenu(false);
        }
    }

    /** В «Галерее» фильтр цен не нужен, а поиск идёт по названиям артов. */
    private void updateModeControls() {
        boolean gallery = gallery();
        price.visible = !gallery && !categoryMenuOpen;
        for (var filter : galleryFilters) filter.visible = gallery && !categoryMenuOpen;
        search.setHint(text(gallery ? "gallery.search" : "search").copy().withColor(MUTED));
        if (gallery && !galleryLoaded) {
            requestGallery(true);
        }
    }

    private boolean gallery() {
        return category == Category.GALLERY;
    }

    private void showCategoryMenu(boolean open) {
        categoryMenuOpen = open;
        search.visible = !open;
        clear.visible = !open;
        price.visible = !open && !gallery();
        for (var filter : galleryFilters) filter.visible = !open && gallery();
        toggle.visible = !open;
        for (PickerButton button : categoryButtons) {
            button.visible = open;
        }
        setInitialFocus(open ? categoryButtons.get(category.ordinal()) : toggle);
    }

    private HolderLookup.Provider registryContext() {
        if (minecraft.level != null) {
            return minecraft.level.registryAccess();
        }
        var connection = minecraft.getConnection();
        return connection == null ? null : connection.registryAccess();
    }

    private List<Entry> buildCatalog() {
        if (minecraft.level != null) {
            try {
                var features = minecraft.level.enabledFeatures();
                CreativeModeTabs.tryRebuildTabContents(features, false, minecraft.level.registryAccess());
                Collection<ItemStack> creative = CreativeModeTabs.searchTab().getDisplayItems();
                if (!creative.isEmpty()) {
                    List<ItemStack> stacks = new ArrayList<>(creative);
                    Set<Item> listed = creative.stream().map(ItemStack::getItem).collect(Collectors.toSet());
                    availableItems()
                            .filter(item -> item.isEnabled(features) && !listed.contains(item))
                            .filter(ItemPickerCatalog::includeSupplementalSearchItem)
                            .map(Item::getDefaultInstance).forEach(stacks::add);
                    return ItemPickerCatalog.entries(stacks);
                }
            } catch (RuntimeException failure) {
                Ppltrades.LOGGER.warn("Не удалось получить предметы творческого режима", failure);
            }
        }
        return ItemPickerCatalog.entries(availableItems()
                .filter(item -> item != Items.AIR).map(Item::getDefaultInstance).toList());
    }

    private static Stream<Item> availableItems() {
        // Before registry synchronization, some item holders may not yet have their default components.
        return BuiltInRegistries.ITEM.listElements()
                .filter(Holder.Reference::areComponentsBound).map(Holder.Reference::value);
    }

    private ItemPickerLayout.HeaderActions headerActions() {
        int numberWidth = "0".equals(exchangeBalance) || "—".equals(exchangeBalance) ? 0 : font.width(exchangeBalance);
        return layout.headerActions(numberWidth, font.width(text("exchange")) + 30, font.width(text("my_barrels")) + 30,
                titleX() + font.width(title), walletShown(), exchangeShown());
    }

    private static boolean exchangeShown() {
        return PpltradesConfig.get().exchangeEnabled;
    }

    private static boolean walletShown() {
        return PpltradesConfig.get().walletEnabled;
    }

    /** Both buttons switched off: the picker must not poll the exchange at all. */
    private static boolean exchangeEntryShown() {
        return exchangeShown() || walletShown();
    }

    private void updateExchangeButton() {
        // entryOpen also refreshes the wallet balance, so it runs whenever either button is shown.
        boolean open = exchangeEntryShown() && ExchangeScreen.entryOpen();
        exchange.active = exchangeShown() && open;
        exchangeBalance = walletShown() ? ExchangeScreen.entryBalance() : "—";
        exchange.visible = exchangeShown();
        wallet.visible = walletShown();
        var actions = headerActions();
        settings.placeHeader(actions.settings());
        wallet.placeHeader(actions.wallet());
        exchange.placeHeader(actions.exchange());
        barrels.placeHeader(actions.barrels());
        exchange.setTooltip(Tooltip.create(text(exchange.active ? "exchange.tooltip" : "exchange.closed")));
        wallet.setTooltip(Tooltip.create(Component.translatable("ppltrades.spot.wallet.hint")
                .append("\n").append(text("exchange.available", exchangeBalance).copy().withColor(ACCENT_TEXT))));
    }

    @Override
    public void tick() {
        super.tick();
        if (exchangeEntryShown()) {
            boolean open = ExchangeScreen.entryOpen(); // throttled; keeps the wallet balance from expiring
            if (exchange.active != (exchangeShown() && open)
                    || walletShown() && !ExchangeScreen.entryBalance().equals(exchangeBalance)) {
                updateExchangeButton();
            }
        }
        Set<String> snapshot = PriceApi.priceKeys();
        if (snapshot != priceKeys) {
            boolean changed = !snapshot.equals(priceKeys);
            priceKeys = snapshot;
            if (changed) {
                refilter(false);
            }
        }
        List<ItemStack> history = HISTORY.items(registryContext());
        if (history != recent) {
            recent = history;
            scroll = viewport().scroll();
        }
        if (gallery() && !categoryMenuOpen) {
            if (!galleryLoaded) {
                requestGallery(true);
            } else if (lastQuery.isBlank()) {
                // Докручено до конца — подгружаем следующую страницу, как лента на сайте.
                Gallery position = galleryPosition();
                if (position.scroll() >= position.maxScroll() - position.tiles().tileHeight()) {
                    requestGallery(true);
                }
            }
        }
    }

    private void refilter(boolean resetScroll) {
        if (gallery()) {
            galleryShown = ItemPickerGallery.filter(galleryArts, lastQuery,
                    text("gallery.untitled").getString(), galleryTypeFilter);
            count = Component.translatable("ppltrades.picker.subtitle", galleryShown.size(), galleryArts.size());
        } else {
            shown = ItemPickerCatalog.filter(catalog, category, lastQuery, lastPricedOnly, priceKeys);
            count = Component.translatable("ppltrades.picker.subtitle", shown.size(), catalog.size());
        }
        stackedHeading = font.width(category.label()) + font.width(count) + 16 > layout.contentWidth();
        headingHeight = (stackedHeading ? 2 : 1) * font.lineHeight + 8;
        scroll = gallery() ? galleryPosition(resetScroll ? 0 : scroll).scroll()
                : results(resetScroll ? 0 : scroll).scroll();
    }

    // --- Галерея ----------------------------------------------------------------------------------

    /**
     * Первая страница или следующая по курсору. Автоматический запрос ({@code auto}) не повторяется после ошибки:
     * для этого есть кнопка «Повторить».
     */
    private void requestGallery(boolean auto) {
        if (galleryLoading || auto && galleryFailed || galleryLoaded && !galleryHasMore()) {
            return;
        }
        String cursor = galleryLoaded ? galleryCursor : null;
        int generation = galleryGeneration;
        galleryLoading = true;
        galleryFailed = false;
        PriceApi.fetchJson(ItemPickerGallery.request(cursor), json -> {
            if (generation != galleryGeneration) {
                return;
            }
            galleryLoading = false;
            ItemPickerGallery.Page page = ItemPickerGallery.parse(json);
            if (page == null) {
                galleryFailed = true;
                refilter(false);
                return;
            }
            galleryLoaded = true;
            galleryPages++;
            ItemPickerGallery.append(galleryLots, page.lots());
            String next = page.nextCursor();
            // Повтор курсора означал бы бесконечную ленту одних и тех же лотов.
            galleryCursor = next == null || next.equals(cursor) || galleryLots.size() >= ItemPickerGallery.MAX_LOTS
                    ? null : next;
            galleryArts = ItemPickerGallery.group(galleryLots.values());
            refilter(false);
        });
    }

    private boolean galleryHasMore() {
        return galleryLoaded && galleryCursor != null && galleryPages < ItemPickerGallery.MAX_PAGES
                && galleryLots.size() < ItemPickerGallery.MAX_LOTS;
    }

    /** Строка состояния под плитками или null. */
    private Component galleryStatus() {
        if (galleryLoading) {
            return text(galleryLoaded ? "gallery.loading_more" : "gallery.loading");
        }
        if (galleryFailed) {
            return text("gallery.error");
        }
        if (!galleryLoaded) {
            return text("gallery.loading");
        }
        if (galleryArts.isEmpty()) {
            return text(galleryHasMore() ? "gallery.empty_page" : "gallery.empty");
        }
        if (galleryShown.isEmpty()) {
            return text("empty");
        }
        if (!galleryHasMore() && galleryLots.size() >= ItemPickerGallery.MAX_LOTS) {
            return text("gallery.limit");
        }
        return null;
    }

    /** Подпись кнопки под плитками («Повторить» или «Показать ещё») или null. */
    private Component galleryAction() {
        if (galleryLoading) {
            return null;
        }
        if (galleryFailed) {
            return text("gallery.retry");
        }
        return galleryHasMore() ? text("gallery.more") : null;
    }

    private int galleryFooterHeight() {
        boolean status = galleryStatus() != null;
        boolean action = galleryAction() != null;
        return (status ? font.lineHeight : 0) + (action ? (status ? 4 : 0) + CONTROL_HEIGHT : 0);
    }

    private Gallery galleryPosition() {
        return galleryPosition(scroll);
    }

    private Gallery galleryPosition(int offset) {
        return layout.positionGallery(galleryShown.size(), font.lineHeight, headingHeight, galleryFooterHeight(),
                offset);
    }

    private Rect galleryButton(Gallery position, Component label) {
        Rect footer = position.footer();
        int width = Math.min(footer.width(), font.width(label) + 24);
        return new Rect(footer.x() + (footer.width() - width) / 2, footer.bottom() - CONTROL_HEIGHT,
                width, CONTROL_HEIGHT);
    }

    private Viewport viewport() {
        return gallery() ? galleryPosition() : results();
    }

    private void drawGallery(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        galleryTextures.frame();
        Gallery position = galleryPosition();
        Rect clip = position.clip();
        int x = position.textX();
        g.enableScissor(clip.x(), clip.y(), clip.right(), clip.bottom());
        drawHeading(g, x, position.headingY());

        TileGrid tiles = position.tiles();
        int hover = tiles.hit(clip, mouseX, mouseY);
        for (int i = tiles.firstVisible(clip); i < tiles.endVisible(clip); i++) {
            drawArt(g, galleryShown.get(i), tiles.cell(i), tiles.image(), i == hover);
        }

        Rect footer = position.footer();
        Component status = galleryStatus();
        if (status != null) {
            g.text(font, fit(status, footer.width()), footer.x(), footer.y(), galleryFailed ? ERROR : MUTED, false);
        }
        Component action = galleryAction();
        if (action != null) {
            Rect button = galleryButton(position, action);
            boolean hovered = button.contains(mouseX, mouseY) && clip.contains(mouseX, mouseY);
            var colors = buttonColors(ButtonStyle.STANDARD, false, hovered, true, false);
            paintButton(g, button.x(), button.y(), button.width(), button.height(), ButtonStyle.STANDARD, colors, false);
            String label = fit(action, button.width() - 8);
            g.text(font, label, button.x() + (button.width() - font.width(label)) / 2,
                    button.y() + (button.height() - font.lineHeight + 1) / 2, colors.text(), false);
        }
        g.disableScissor();

        if (position.maxScroll() > 0) {
            Rect track = position.track();
            Rect thumb = position.thumb();
            scrollbar(g, thumb.x(), track.y(), track.bottom(), thumb.y(), thumb.height(),
                    dragOffset >= 0 || track.contains(mouseX, mouseY));
        }
        if (hover >= 0) {
            g.setComponentTooltipForNextFrame(font, artTooltip(galleryShown.get(hover)), mouseX, mouseY);
        }
    }

    private void drawArt(GuiGraphicsExtractor g, Art art, Rect cell, int size, boolean hovered) {
        boolean highlighted = BarrelHighlight.isShown(lotPos(art.cheapest()));
        surface(g, cell.x(), cell.y(), cell.width(), cell.height(), hovered ? highlightFill(false, true) : SURFACE,
                highlighted ? ACCENT : hovered ? BORDER_HOVER : ROW_BORDER);
        int imageX = cell.x() + (cell.width() - size) / 2;
        int imageY = cell.y() + 4;
        Identifier texture = galleryTextures.get(art.image());
        if (texture != null) {
            g.blit(texture, imageX, imageY, imageX + size, imageY + size, 0, 1, 0, 1);
        } else {
            g.fill(imageX, imageY, imageX + size, imageY + size, 0xFF101012);
            g.item(mapIcon, imageX + (size - 16) / 2, imageY + (size - 16) / 2);
        }
        int textX = cell.x() + 4;
        int textWidth = cell.width() - 8;
        int y = imageY + size + 4;
        g.text(font, fit(artTitle(art), textWidth), textX, y, TEXT, false);
        y += font.lineHeight + 1;
        g.text(font, fit(artPrice(art), textWidth), textX, y, ACCENT_TEXT, false);
        y += font.lineHeight + 1;
        Component detail = art.mapSet() == null
                ? Component.translatable("ppltrades.picker.gallery.lots", art.lots()) : artSetSummary(art.mapSet());
        g.text(font, fit(detail, textWidth), textX, y, art.mapSet() == null ? MUTED : ACCENT_TEXT, false);
        if (art.mapSet() != null) {
            Component badge = text("gallery.set.badge");
            int badgeWidth = Math.min(size - 4, font.width(badge) + 8);
            int badgeHeight = Math.min(size - 4, font.lineHeight + 4);
            int badgeX = imageX + 2;
            int badgeY = imageY + 2;
            surface(g, badgeX, badgeY, badgeWidth, badgeHeight, 0xE61B2F2B, ACCENT);
            String label = fit(badge, badgeWidth - 6);
            g.text(font, label, badgeX + (badgeWidth - font.width(label)) / 2,
                    badgeY + (badgeHeight - font.lineHeight) / 2, ACCENT_TEXT, false);
        }
    }

    private Component artTitle(Art art) {
        return art.title() == null ? text("gallery.untitled") : Component.literal(art.title());
    }

    private Component artPrice(Art art) {
        Component price = PriceDisplay.withUnit(art.price(), PpltradesConfig.get().priceCurrency);
        if (art.mapSet() != null) {
            return text("gallery.set.price", price);
        }
        return art.lots() > 1 ? Component.translatable("ppltrades.picker.gallery.from", price) : price;
    }

    private Component artSetSummary(MapSet mapSet) {
        int n = mapSet.count();
        String form = n % 100 >= 11 && n % 100 <= 14 ? "many"
                : n % 10 == 1 ? "one" : n % 10 >= 2 && n % 10 <= 4 ? "few" : "many";
        if (!minecraft.getLanguageManager().getSelected().equals("ru_ru")) form = n == 1 ? "one" : "many";
        return text("gallery.set.summary." + form, mapSetKind(mapSet), n);
    }

    private Component mapSetKind(MapSet mapSet) {
        return text("gallery.set.kind." + mapSet.kind());
    }

    private List<Component> artTooltip(Art art) {
        Lot lot = art.cheapest();
        List<Component> lines = new ArrayList<>();
        lines.add(artTitle(art));
        lines.add(Component.translatable("ppltrades.picker.gallery.tooltip.price", artPrice(art)).withColor(ACCENT_TEXT));
        lines.add(Component.translatable("ppltrades.picker.gallery.tooltip.lots", art.lots()).withColor(MUTED));
        if (art.mapSet() != null) {
            lines.add(text("gallery.set.tooltip.kind", mapSetKind(art.mapSet())).copy().withColor(ACCENT_TEXT));
            lines.add(text("gallery.set.tooltip.count", art.mapSet().count()).copy().withColor(MUTED));
        }
        if (lot.seller() != null) {
            lines.add(Component.translatable("ppltrades.picker.gallery.tooltip.seller", lot.seller()).withColor(MUTED));
        }
        lines.add(Component.translatable("ppltrades.picker.gallery.tooltip.coords", lot.coords()).withColor(MUTED));
        lines.add(text(inLotWorld(lot) ? "gallery.tooltip.click" : "gallery.tooltip.copy").copy().withColor(MUTED));
        return lines;
    }

    private static BlockPos lotPos(Lot lot) {
        return new BlockPos(lot.x(), lot.y(), lot.z());
    }

    private boolean inLotWorld(Lot lot) {
        return BarrelHighlight.inCurrentWorld(lot.world(), lot.dimension());
    }

    /** ЛКМ по арту: подсветить самую дешёвую бочку и скопировать координаты, как в списке лотов. */
    private void clickArt(Art art) {
        Lot lot = art.cheapest();
        BlockPos pos = lotPos(lot);
        Component message;
        if (!inLotWorld(lot)) {
            minecraft.keyboardHandler.setClipboard(lot.coords());
            message = Component.translatable("ppltrades.info.lot_copied", lot.coords());
        } else if (BarrelHighlight.isShown(pos)) {
            BarrelHighlight.clear();
            message = Component.translatable("ppltrades.info.highlight_cleared");
        } else {
            minecraft.keyboardHandler.setClipboard(lot.coords());
            BarrelHighlight.show(pos, Component.translatable("ppltrades.info.highlighted", lot.coords()));
            return;
        }
        if (minecraft.player != null) {
            minecraft.player.sendOverlayMessage(message);
        }
    }

    private boolean galleryClicked(MouseButtonEvent event) {
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }
        Gallery position = galleryPosition();
        if (!position.clip().contains(event.x(), event.y())) {
            return false;
        }
        int index = position.tiles().hit(position.clip(), event.x(), event.y());
        if (index >= 0) {
            clickArt(galleryShown.get(index));
            return true;
        }
        Component action = galleryAction();
        if (action != null && galleryButton(position, action).contains(event.x(), event.y())) {
            requestGallery(false);
            refilter(false);
            return true;
        }
        return false;
    }

    @Override
    public void removed() {
        super.removed();
        // Текстуры живут, пока открыт экран; при возвращении картинки декодируются заново.
        galleryTextures.close();
        galleryGeneration++;
        galleryLoading = false;
    }

    private Results results() {
        return results(scroll);
    }

    private Results results(int offset) {
        return layout.positionResults(recent.size(), favorites.size(), shown.size(), font.lineHeight, headingHeight, offset);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        if (minecraft.level == null) {
            super.extractBackground(g, mouseX, mouseY, partialTick);
        }
        Rect bounds = layout.panel();
        panel(g, bounds.x(), bounds.y(), bounds.width(), bounds.height(), layout.bodyTop());
        if (!categoryMenuOpen) {
            Rect viewport = layout.results();
            if (layout.stacked()) {
                g.fill(viewport.x(), viewport.y() - 1, viewport.right(), viewport.y(), ROW_BORDER);
            } else {
                g.fill(bounds.x() + 1, viewport.y(), viewport.x() - 1, viewport.bottom(), SIDEBAR);
                g.fill(viewport.x() - 1, viewport.y(), viewport.x(), viewport.bottom(), ROW_BORDER);
            }
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        Rect close = layout.close();
        g.text(font, fit(title, Math.max(0, settings.getX() - 6 - titleX())), titleX(),
                close.y() + (close.height() - font.lineHeight) / 2, TEXT, false);
        if (categoryMenuOpen || layout.results().height() == 0) {
            return;
        }
        if (gallery()) {
            drawGallery(g, mouseX, mouseY);
            return;
        }

        Results position = results();
        Rect clip = position.clip();
        int x = position.textX();
        g.enableScissor(clip.x(), clip.y(), clip.right(), clip.bottom());
        g.text(font, text("recent"), x, position.historyTitleY(), TEXT, false);
        if (recent.isEmpty()) {
            g.text(font, text("recent.empty"), x, position.history().y(), MUTED, false);
        } else {
            drawGrid(g, position.history(), clip, recent::get,
                    i -> hasPrice(ItemVariants.priceKey(recent.get(i))),
                    i -> isFavorite(recent.get(i)), mouseX, mouseY);
        }

        g.text(font, text("favorites"), x, position.favoritesTitleY(), TEXT, false);
        if (favorites.isEmpty()) {
            g.text(font, text("favorites.empty"), x, position.favorites().y(), MUTED, false);
        } else {
            drawGrid(g, position.favorites(), clip, favorites::get,
                    i -> hasPrice(ItemVariants.priceKey(favorites.get(i))),
                    i -> isFavorite(favorites.get(i)), mouseX, mouseY);
        }

        drawHeading(g, x, position.categoryTitleY());
        if (shown.isEmpty()) {
            g.text(font, text("empty"), x, position.items().y(), MUTED, false);
        } else {
            drawGrid(g, position.items(), clip, i -> shown.get(i).stack(),
                    i -> shown.get(i).hasPrice(priceKeys),
                    i -> isFavorite(shown.get(i).stack()), mouseX, mouseY);
        }
        g.disableScissor();

        if (position.maxScroll() > 0) {
            Rect track = position.track();
            Rect thumb = position.thumb();
            scrollbar(g, thumb.x(), track.y(), track.bottom(), thumb.y(), thumb.height(),
                    dragOffset >= 0 || track.contains(mouseX, mouseY));
        }
        ItemStack hovered = stackAt(position, mouseX, mouseY);
        if (!hovered.isEmpty()) {
            List<Component> tooltip = new ArrayList<>(Screen.getTooltipFromItem(minecraft, hovered));
            tooltip.add(text(isFavorite(hovered) ? "favorite.remove_hint" : "favorite.add_hint")
                    .copy().withColor(MUTED));
            g.setComponentTooltipForNextFrame(font, tooltip, mouseX, mouseY);
        }
    }

    private void drawHeading(GuiGraphicsExtractor g, int x, int y) {
        surface(g, x, y, layout.contentWidth(), headingHeight, SURFACE, ROW_BORDER);
        int labelWidth = stackedHeading ? layout.contentWidth() - 12
                : layout.contentWidth() - font.width(count) - 16;
        String heading = fit(category.label(), Math.max(1, labelWidth));
        g.text(font, heading, x + 6, y + 4, TEXT, false);
        g.text(font, count, x + layout.contentWidth() - font.width(count) - 6,
                y + 4 + (stackedHeading ? font.lineHeight : 0), MUTED, false);
    }

    private void drawGrid(GuiGraphicsExtractor g, Grid grid, Rect clip, IntFunction<ItemStack> stackAt,
                          IntPredicate priced, IntPredicate favorite, int mouseX, int mouseY) {
        int hover = grid.hit(clip, mouseX, mouseY);
        for (int i = grid.firstVisible(clip); i < grid.endVisible(clip); i++) {
            Rect cell = grid.cell(i);
            boolean hovered = i == hover;
            boolean hasPrice = priced.test(i);
            fill(g, cell, hasPrice || hovered ? highlightFill(hasPrice, hovered) : SURFACE);
            g.item(stackAt.apply(i), cell.x() + (cell.width() - 16) / 2, cell.y() + (cell.height() - 16) / 2);
            if (favorite.test(i)) {
                drawFavoriteMarker(g, cell);
            }
        }
    }

    private void drawFavoriteMarker(GuiGraphicsExtractor g, Rect cell) {
        g.fill(cell.right() - 9, cell.y(), cell.right(), cell.y() + 9, 0xC0101012);
        g.pose().pushMatrix();
        g.pose().translate(cell.right() - 9, cell.y() + 1);
        g.pose().scale(0.5f);
        g.item(favoriteIcon, 0, 0);
        g.pose().popMatrix();
    }

    private boolean isFavorite(ItemStack stack) {
        return !stack.isEmpty() && favoriteItems.contains(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
    }

    private static List<ItemStack> favoriteStacks(List<String> favoriteIds) {
        List<ItemStack> stacks = new ArrayList<>();
        for (String id : PpltradesConfig.limitedFavoriteItems(favoriteIds)) {
            Identifier identifier = Identifier.tryParse(id);
            Item item = identifier == null ? null : BuiltInRegistries.ITEM.getOptional(identifier).orElse(null);
            if (item != null) {
                ItemStack stack = item.getDefaultInstance();
                if (ItemPickerCatalog.allowed(stack)) {
                    stacks.add(stack);
                }
            }
        }
        return List.copyOf(stacks);
    }

    private void toggleFavorite(ItemStack stack) {
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        List<String> next = new ArrayList<>(PpltradesConfig.limitedFavoriteItems(PpltradesConfig.get().favoriteItems));
        boolean added = !favoriteItems.contains(id);
        if (added && next.size() >= PpltradesConfig.MAX_FAVORITE_ITEMS) {
            if (minecraft.player != null) {
                minecraft.player.sendOverlayMessage(text("favorite.limit", PpltradesConfig.MAX_FAVORITE_ITEMS));
            }
            return;
        }
        next.removeIf(id::equals);
        if (added) {
            next.add(id);
        }
        try {
            PpltradesConfig updated = PpltradesConfig.applyChanges(config -> config.favoriteItems = List.copyOf(next));
            favoriteItems = Set.copyOf(updated.favoriteItems);
            favorites = favoriteStacks(updated.favoriteItems);
            refilter(true);
            if (minecraft.player != null) {
                minecraft.player.sendOverlayMessage(text(added ? "favorite.added" : "favorite.removed",
                        stack.getHoverName()));
            }
        } catch (IOException failure) {
            Ppltrades.LOGGER.error("Не удалось сохранить избранное PPLTrades", failure);
            if (minecraft.player != null) {
                minecraft.player.sendOverlayMessage(text("favorite.save_failed"));
            }
        }
    }

    private int titleX() {
        return layout.close().right() + 8;
    }

    private boolean hasPrice(String key) {
        return key != null && priceKeys.contains(key);
    }

    private ItemStack stackAt(Results position, double x, double y) {
        int historyIndex = position.history().hit(position.clip(), x, y);
        if (historyIndex >= 0) {
            return recent.get(historyIndex);
        }
        int favoriteIndex = position.favorites().hit(position.clip(), x, y);
        if (favoriteIndex >= 0) {
            return favorites.get(favoriteIndex);
        }
        int itemIndex = position.items().hit(position.clip(), x, y);
        return itemIndex >= 0 ? shown.get(itemIndex).stack() : ItemStack.EMPTY;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (finishInput(super.mouseClicked(event, doubleClick))) {
            return true;
        }
        if (categoryMenuOpen) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                showCategoryMenu(false);
            }
            return true;
        }
        Viewport view = viewport();
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT
                && view.maxScroll() > 0 && view.track().contains(event.x(), event.y())) {
            dragOffset = event.y() >= view.thumb().y() && event.y() < view.thumb().bottom()
                    ? (int) event.y() - view.thumb().y() : view.thumb().height() / 2;
            dragThumb(view, event.y());
            return true;
        }
        if (gallery()) {
            return galleryClicked(event);
        }
        Results position = results();
        ItemStack stack = stackAt(position, event.x(), event.y());
        if (stack.isEmpty()) {
            return false;
        }
        var context = registryContext();
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && minecraft.hasShiftDown()) {
            toggleFavorite(stack);
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            HISTORY.record(stack, context);
            recent = HISTORY.items(context);
            if (scroll > 0) {
                // Keep the same result row in view if opening the card enlarged the history section.
                int previousItemsY = position.items().y() + position.scroll();
                scroll = results(scroll + results(0).items().y() - previousItemsY).scroll();
            }
            minecraft.gui.setScreen(new ItemInfoScreen(this, stack.copy()));
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
            SignSearch.search(stack, () -> {
                HISTORY.record(stack, context);
                SignSearch.returnToWorld(this);
            });
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        Viewport position = viewport();
        if (!categoryMenuOpen && layout.results().contains(mouseX, mouseY)
                && scrollY != 0 && position.maxScroll() > 0) {
            int row = position instanceof Gallery art
                    ? Math.max(ItemPickerLayout.PITCH, art.tiles().pitch() / 2) : ItemPickerLayout.PITCH;
            int step = minecraft.hasShiftDown() ? layout.results().height() : row;
            scroll = Math.clamp(scroll - (int) Math.signum(scrollY) * step, 0, position.maxScroll());
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double deltaX, double deltaY) {
        if (dragOffset >= 0 && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            dragThumb(viewport(), event.y());
            return true;
        }
        return super.mouseDragged(event, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (dragOffset >= 0 && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            dragOffset = -1;
            return true;
        }
        return super.mouseReleased(event);
    }

    private void dragThumb(Viewport position, double y) {
        int travel = position.track().height() - position.thumb().height();
        if (travel > 0) {
            double fraction = (y - dragOffset - position.track().y()) / travel;
            scroll = (int) Math.round(Math.clamp(fraction, 0, 1) * position.maxScroll());
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (categoryMenuOpen && event.key() == InputConstants.KEY_ESCAPE) {
            showCategoryMenu(false);
            return true;
        }
        return finishInput(super.keyPressed(event));
    }

    private boolean finishInput(boolean handled) {
        if (pending != null) {
            Runnable action = pending;
            pending = null;
            action.run();
            return true;
        }
        return handled;
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private String fit(Component label, int availableWidth) {
        return TextFit.plain(font, label, availableWidth);
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("ppltrades.picker." + key, args);
    }

    private static void fill(GuiGraphicsExtractor g, Rect rect, int color) {
        g.fill(rect.x(), rect.y(), rect.right(), rect.bottom(), color);
    }

    private enum Control {
        CLOSE, CLEAR, PRICE, FILTER, TOGGLE, CATEGORY, BARRELS, EXCHANGE, WALLET, SETTINGS
    }

    private record CategoryLabel(List<FormattedCharSequence> lines, float scale) {
    }

    private CategoryLabel layoutCategoryLabel(Category target, Component label, Rect bounds) {
        int available = Math.max(1, bounds.width() - categoryLabelInset(target) - 3);
        List<FormattedCharSequence> lines = font.split(label, available);
        if (lines.size() > 2 || !wordsFit(label, available)) {
            label = target.shortLabel();
            lines = font.split(label, available);
        }
        if (target == Category.GALLERY
                && (lines.size() > 2 || !wordsFit(label, available)
                || lines.size() * font.lineHeight > bounds.height() - 2)) {
            return new CategoryLabel(List.of(Component.literal(fit(label, available)).getVisualOrderText()), 1f);
        }
        if (lines.size() > 2 || !wordsFit(label, available) || lines.size() * font.lineHeight > bounds.height() - 2) {
            float scale = Math.min(available / (float) Math.max(1, font.width(label)),
                    (bounds.height() - 2) / (float) font.lineHeight);
            return new CategoryLabel(List.of(label.getVisualOrderText()), Math.min(1f, scale));
        }
        return new CategoryLabel(lines, 1f);
    }

    private boolean wordsFit(Component label, int width) {
        for (String word : label.getString().split(" ")) {
            if (font.width(word) > width) {
                return false;
            }
        }
        return true;
    }

    private static int categoryLabelInset(Category target) {
        return target == Category.GALLERY
                ? SINGLE_ICON_LABEL_INSET : LABEL_INSET;
    }

    private final class PickerButton extends Button {
        private final Control control;
        private final Category target;
        private final CategoryLabel categoryLabel;

        PickerButton(Rect bounds, Component label, Control control, Category target, Runnable action) {
            super(bounds.x(), bounds.y(), bounds.width(), bounds.height(), label, ignored -> action.run(), DEFAULT_NARRATION);
            this.control = control;
            this.target = target;
            this.categoryLabel = target == null ? null : layoutCategoryLabel(target, label, bounds);
        }

        void placeHeader(Rect bounds) {
            setX(bounds.x());
            setWidth(bounds.width());
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
            boolean selected = control == Control.PRICE ? lastPricedOnly
                    : control == Control.FILTER ? galleryFilters.get(galleryTypeFilter.ordinal()) == this
                    : target != null && target == category;
            ButtonStyle style = switch (control) {
                case CLOSE -> ButtonStyle.CLOSE;
                case CLEAR -> ButtonStyle.RESET;
                case FILTER -> ButtonStyle.TAB;
                case CATEGORY, TOGGLE -> ButtonStyle.NAV;
                case PRICE, BARRELS, EXCHANGE, WALLET, SETTINGS -> ButtonStyle.STANDARD;
            };
            boolean marked = control == Control.TOGGLE || selected;
            var colors = buttonColors(style, marked, isHovered(), active, false);
            paintButton(g, getX(), getY(), getWidth(), getHeight(), style, colors,
                    active && isFocused() && minecraft.getLastInputType().isKeyboard());
            int color = colors.text();
            int y = getY() + (getHeight() - font.lineHeight + 1) / 2;
            switch (control) {
                case CLOSE, CLEAR -> closeIcon(g, getX(), getY(), getWidth(), getHeight(), color);
                case FILTER -> {
                    String label = fit(getMessage(), getWidth() - 4);
                    g.text(font, label, getX() + (getWidth() - font.width(label)) / 2, y, color, false);
                }
                case PRICE -> {
                    toggle(g, getX() + 6, getY() + (getHeight() - 8) / 2, selected, active);
                    g.text(font, fit(getMessage(), getWidth() - 31), getX() + 27, y, color, false);
                }
                case TOGGLE -> {
                    int available = getWidth() - 22;
                    Component label = font.width(getMessage()) <= available ? getMessage() : category.shortLabel();
                    g.text(font, fit(label, available), getX() + 7, y, color, false);
                    for (int dx = -3; dx <= 3; dx++) {
                        g.fill(getRight() - 10 + dx, y + 5 - Math.abs(dx),
                                getRight() - 9 + dx, y + 6 - Math.abs(dx), color);
                    }
                }
                case CATEGORY -> drawCategory(g, color);
                case SETTINGS -> g.item(settingsIcon, getX() + (getWidth() - 16) / 2, getY() + (getHeight() - 16) / 2);
                case WALLET -> {
                    boolean iconOnly = getWidth() <= getHeight();
                    int x = iconOnly ? getX() + (getWidth() - 16) / 2 : getX() + 3;
                    g.item(diamondIcon, x, getY() + (getHeight() - 16) / 2);
                    if (!iconOnly) g.text(font, exchangeBalance, getRight() - 5 - font.width(exchangeBalance), y, ACCENT_TEXT, false);
                }
                case EXCHANGE -> {
                    boolean iconOnly = getWidth() <= getHeight();
                    if (!active && iconOnly) {
                        int cx = getX() + getWidth() / 2;
                        g.fill(cx - 4, y + 3, cx + 4, y + 9, WARN);
                        g.fill(cx - 3, y - 1, cx + 3, y, WARN);
                        g.fill(cx - 3, y, cx - 2, y + 3, WARN);
                        g.fill(cx + 2, y, cx + 3, y + 3, WARN);
                        break;
                    }
                    int x = iconOnly ? getX() + (getWidth() - 11) / 2 : getX() + 7;
                    int bottom = getY() + (getHeight() + 10) / 2;
                    g.fill(x, bottom - 4, x + 3, bottom, color);
                    g.fill(x + 4, bottom - 7, x + 7, bottom, color);
                    g.fill(x + 8, bottom - 10, x + 11, bottom, color);
                    if (!iconOnly) {
                        g.text(font, fit(getMessage(), getWidth() - 26), getX() + 23, y, color, false);
                    }
                }
                case BARRELS -> {
                    boolean iconOnly = getWidth() <= getHeight();
                    int iconX = iconOnly ? getX() + (getWidth() - 16) / 2 : getX() + 4;
                    g.item(barrelIcon, iconX, getY() + (getHeight() - 16) / 2);
                    if (!iconOnly) {
                        g.text(font, fit(getMessage(), getWidth() - 26), getX() + 23, y, color, false);
                    }
                }
            }
        }

        private void drawCategory(GuiGraphicsExtractor g, int color) {
            g.enableScissor(getX() + 3, getY() + 1, getRight() - 1, getBottom() - 1);
            List<ItemStack> examples = target == Category.GALLERY ? List.of(mapIcon) : icons.get(target);
            for (int i = 0; i < examples.size(); i++) {
                g.pose().pushMatrix();
                g.pose().translate(getX() + 4 + i * ICON_STEP, getY() + (getHeight() - ICON_SIZE) / 2);
                g.pose().scale(ICON_SIZE / 16f);
                g.item(examples.get(i), 0, 0);
                g.pose().popMatrix();
            }

            float textHeight = categoryLabel.lines().size() * font.lineHeight * categoryLabel.scale();
            g.pose().pushMatrix();
            g.pose().translate(getX() + categoryLabelInset(target),
                    getY() + Math.round((getHeight() - textHeight) / 2));
            g.pose().scale(categoryLabel.scale());
            int y = 0;
            for (FormattedCharSequence line : categoryLabel.lines()) {
                g.text(font, line, 0, y, color, false);
                y += font.lineHeight;
            }
            g.pose().popMatrix();
            g.disableScissor();
        }
    }
}
