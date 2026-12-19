package ru.sink_q.ppltrades.sign;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import ru.sink_q.ppltrades.BarrelHudHighlight;
import ru.sink_q.ppltrades.GuiMeshAssertions;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.PpltradesConfig.PriceUnit;
import ru.sink_q.ppltrades.PriceDisplay;
import ru.sink_q.ppltrades.TradeCategories;
import ru.sink_q.ppltrades.price.ItemVariants;
import ru.sink_q.ppltrades.price.PriceApi;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class SignSearchWorldTest {
    private static final List<String> BLANK = List.of("", "", "", "");
    private static BlockState oak;
    private static BlockState barrelState;
    private static final ChunkPos CENTER = new ChunkPos(0, 0);
    private static final BlockPos CAMERA_BLOCK = new BlockPos(0, 60, 0);
    private static final BarrelContents EMPTY = BarrelContents.UNOBSERVED;
    private static HolderLookup.Provider registries;
    private static ItemNameIndex names;

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        registerBeforeItemComponents();
        oak = Blocks.OAK_WALL_SIGN.defaultBlockState();
        barrelState = Blocks.BARREL.defaultBlockState();
        bind(Items.STONE, 64);
        bind(Items.COBBLESTONE, 64);
        bind(Items.SNOWBALL, 16);
        bind(Items.IRON_SWORD, 1);
        bind(Items.GOLDEN_APPLE, 64);
        bind(Items.DIAMOND, 64);
        bind(Items.DIAMOND_BLOCK, 64);
        bind(Items.POTION, 1);
        bind(Items.ENCHANTED_BOOK, 1);
        bind(Items.REDSTONE, 64);
        bind(Items.REDSTONE_BLOCK, 64);
        registries = VanillaRegistries.createWorldLookup();
        blocks();
        matching();
        pricesWithoutService();
        bookOffers();
        lifecycleAndRender();
        categoryBeam();
        beamGlassOcclusion();
        itemSearchUsesMatchingOffer();
        redstoneBlockOffer();
        stockAndRanking();
        mixedSearchNavigation();
        navigation();
        scannerBudget();
        scanDeadline();
        scanningWhileMoving();
        cachesRejectedSigns();
        changingFastutilChunk();
    }

    private static void registerBeforeItemComponents() {
        var diamond = Items.DIAMOND.builtInRegistryHolder();
        expect(!diamond.areComponentsBound(), "startup fixture must leave item components unbound");
        SignSearchWorld.register();
        expect(SignSearchRenderer.OUTLINE_PIPELINE != null, "renderer can initialize before item components load");
        expect(!diamond.areComponentsBound(), "search registration must work before item components load");
    }

    private static void bind(Item item, int maxStack) {
        item.builtInRegistryHolder().bindComponents(DataComponentMap.builder()
                .set(DataComponents.MAX_STACK_SIZE, maxStack).build());
    }

    private static void blocks() {
        BlockPos sign = new BlockPos(4, 70, 5);
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockState state = oak.setValue(WallSignBlock.FACING, direction);
            BlockPos barrel = sign.relative(direction.getOpposite());
            equal(barrel, SignSearchWorld.attachedBarrel(sign, state, p -> p.equals(barrel) ? barrelState : null),
                    "attachment " + direction);
            equal(null, SignSearchWorld.attachedBarrel(sign, state,
                    p -> p.equals(sign.relative(direction)) ? barrelState : Blocks.STONE.defaultBlockState()),
                    "barrel beside a sign on an unrelated wall");
            equal(null, SignSearchWorld.attachedBarrel(sign, state, p -> null), "unloaded support");
        }
        for (var block : List.of(Blocks.OAK_SIGN, Blocks.BIRCH_WALL_SIGN, Blocks.OAK_WALL_HANGING_SIGN)) {
            equal(null, SignSearchWorld.attachedBarrel(sign, block.defaultBlockState(), p -> barrelState),
                    "exact sign type " + block);
        }
        equal(null, SignSearchWorld.attachedBarrel(sign, oak, p -> Blocks.CHEST.defaultBlockState()),
                "exact support type");
    }

    private static void matching() {
        equal(null, SignSearchSession.text(" \u2003 "), "empty Unicode query");
        var text = SignSearchSession.text("лишнее\u2003БЕРЁЗА [x+]");
        expect(text.test("Дикая бере\u0308за") && text.test("литерал [x+]") && !text.test("xxx x+"),
                "free text is literal, Unicode-normalized and matches any word");
        var mask = SignSearchSession.mask("(?iuU)(?<!\\p{L})редстоун\\s+блок(?!\\p{L})");
        var back = List.of("РЕДСТОУН", "БЛОК", "1 ст - 3 алм", "");
        expect(SignSearchSession.matchesSide(mask, back), "wrapped match on a single side");
        expect(!SignSearchSession.matchesSide(mask, List.of("редстоун"))
                && !SignSearchSession.matchesSide(mask, List.of("блок")), "partial titles must not match");
        expect(!SignSearchSession.matchesSide(SignSearchSession.mask(".*"), BLANK), "blank sides must not match");
    }

    private static void itemSearchUsesMatchingOffer() {
        var fixture = new Fixture();
        var sign = new BlockPos(0, 60, 10);
        var otherProduct = new BlockPos(1, 60, 10);
        fixture.supports.put(sign.north(), barrelState);
        fixture.supports.put(otherProduct.north(), barrelState);
        var cobblestone = List.of("Cobblestone", "1 ст - 1 алм");
        fixture.sign(sign, Direction.SOUTH, List.of("Stone"), List.of("Stone", "1 cтк - 7 алм"));
        fixture.sign(otherProduct, Direction.SOUTH, cobblestone, BLANK);
        fixture.session.start(fixture.world, SignSearchSession.mask("(?i)stone"), new ItemStack(Items.STONE));
        fixture.tick(PriceUnit.AUTO);
        equal(List.of(sign), fixture.session.snapshot(fixture.world).stream().map(SignSearchSession.Marker::pos).toList(),
                "the selected item excludes other products that match the mask");
        equal("7", fixture.label(sign).price(), "a priced reverse offer beats an unpriced front");
        fixture.tick(PriceUnit.SHULKER);
        equal(1728, fixture.label(sign).quantity(), "upstream shulker unit works for world-search prices");
        fixture.sign(sign, Direction.SOUTH, cobblestone, List.of("Stone", "1 ст - 7 алм"));
        fixture.cycle();
        equal("7", fixture.label(sign).price(), "a different front-side product cannot hide the right back-side offer");
        fixture.sign(sign, Direction.SOUTH, List.of("Stone", "1 ст - 9 алм", "", "Alex"),
                List.of("Stone", "1 ст - 7 алм", "", "Alex"));
        fixture.session.start(fixture.world, SignSearchSession.mask("(?i)stone"), new ItemStack(Items.STONE),
                (pos, price, owner, stock) -> pos.equals(sign.north()) && price * 64 <= 7 && "Alex".equals(owner));
        fixture.tick(PriceUnit.STACK);
        equal("7", fixture.label(sign).price(), "filter each side before choosing the priced side");
        fixture.sign(sign, Direction.SOUTH, List.of("Stone", "1 ст - 9 алм", "", "Alex"), BLANK);
        fixture.cycle();
        expect(fixture.session.snapshot(fixture.world).isEmpty(), "edited sign no longer meets price limit");
    }

    private static void categoryBeam() {
        TradeCategories.load();
        expect(!PriceApi.hasConfig(), "fixture runs without the price server config");
        expect(TradeCategoryBeam.supportsWorld("cc13cfb228a19c15"), "recognize PepeLand 11 trading before config arrives");
        expect(!TradeCategoryBeam.supportsWorld("3977d239eae99c6a"), "the PepeLand lobby has no category entrances");
        expect(!TradeCategoryBeam.supportsWorld(null), "no category entrances outside a recognized world");
        var stone = new ItemStack(Items.STONE);
        var mask = SignSearchSession.mask("(?i)stone");
        var beam = TradeCategoryBeam.forEntry(TradeCategories.get(stone));
        equal(new Vec3(0, 0, -29), beam.origin(), "blocks entrance from the item category");
        var position = beam.origin();
        var far = position.add(0, 0, 35);
        var near = position.add(0, 0, 20);
        var fixture = new Fixture();
        var session = fixture.session;
        session.start(fixture.world, mask, stone);
        equal(null, session.updateCategoryBeam(fixture.world, position.add(0, 0, 65)), "bound the activation range");
        equal(beam, session.updateCategoryBeam(fixture.world, far), "show the beam before the scanner runs");
        equal(List.of(), session.visibleCategoryBeams(fixture.world, far), "begin at zero opacity");
        fixture.nanos = 1_000_000_000L;
        equal(List.of(beam.withOpacity(0.5F)), session.visibleCategoryBeams(fixture.world, far), "fade in halfway after a second");
        equal(null, session.updateCategoryBeam(fixture.world, near), "emit the appearance sound once");
        fixture.nanos = 2_000_000_000L;
        equal(List.of(beam), session.visibleCategoryBeams(fixture.world, near), "reach full opacity after two seconds");
        var outside = position.add(0, 0, 64.001);
        var boundary = position.add(0, 0, 64);
        equal(List.of(), session.visibleCategoryBeams(fixture.world, outside), "an active beam vanishes outside its range");
        equal(null, session.updateCategoryBeam(fixture.world, boundary), "re-entering the range does not replay the sound");
        equal(List.of(beam), session.visibleCategoryBeams(fixture.world, boundary), "an active beam is visible on the boundary");
        equal(null, session.updateCategoryBeam(fixture.world, position.add(0, 0, 10)), "reaching the beam has no sound");
        equal(List.of(beam), session.visibleCategoryBeams(fixture.world, near), "begin fading without an opacity jump");
        fixture.nanos = 3_000_000_000L;
        equal(List.of(beam.withOpacity(0.5F)), session.visibleCategoryBeams(fixture.world, near), "fade out halfway after a second");
        fixture.nanos = 4_000_000_000L;
        equal(List.of(), session.visibleCategoryBeams(fixture.world, near), "remove the reached beam after two seconds");
        equal(null, session.updateCategoryBeam(fixture.world, near), "do not reactivate within the same search");

        session.start(fixture.world, mask, stone);
        var sign = CAMERA_BLOCK.south();
        fixture.supports.put(sign.north(), barrelState);
        fixture.sign(sign, Direction.SOUTH, List.of("Stone", "1 ст - 1 алм"), BLANK);
        fixture.tick(PriceUnit.AUTO);
        equal(1, session.snapshot(fixture.world).size(), "fixture has an already discovered matching sign");
        equal(beam, session.updateCategoryBeam(fixture.world, position.add(0, 0, 64)),
                "matching signs do not delay the beam until the player gets closer");
        fixture.nanos = 5_000_000_000L;
        session.clear();
        equal(List.of(beam.withOpacity(0.5F)), session.visibleCategoryBeams(fixture.world, near),
                "clearing a search mid-appearance starts fading from its current opacity");
        equal(List.of(), session.visibleCategoryBeams(fixture.world, outside), "a cleared beam's fade respects the range");
        fixture.nanos = 6_000_000_000L;
        equal(List.of(beam.withOpacity(0.25F)), session.visibleCategoryBeams(fixture.world, near), "the cleared beam keeps fading");
        session.start(fixture.world, mask, stone);
        equal(beam, session.updateCategoryBeam(fixture.world, near), "new search can reactivate the fading beam");
        equal(List.of(beam.withOpacity(0.25F)), session.visibleCategoryBeams(fixture.world, near),
                "searching the same category reverses the fade without an opacity jump");

        var queryNames = new ItemNameIndex(Map.of("stone", List.of("Камень", "общий"),
                "enchanted_book@mending=1", List.of("Починка I", "общий")));
        equal(beam, TradeCategoryBeam.forQuery("камень", queryNames), "exact localized item query");
        var books = TradeCategoryBeam.forQuery("Починка I", queryNames);
        equal(new Vec3(-26, -1, -26), books.origin(), "an exact enchantment query leads to the book entrance");
        equal(null, TradeCategoryBeam.forQuery("общий", queryNames), "an ambiguous query has no category");
        var worldNames = SignNames.searchIndex(registries, Map.of());
        equal(books, TradeCategoryBeam.forQuery("Efficiency I", worldNames),
                "the actual search index recognizes the displayed name of a level-one book");
        equal(books, TradeCategoryBeam.forQuery("efficiency 1", worldNames),
                "the actual search index recognizes a level-one book with an Arabic numeral");
        equal(books, TradeCategoryBeam.forQuery("Efficiency V", worldNames),
                "the actual search index recognizes English books with Roman numerals");
        equal(null, TradeCategoryBeam.forQuery("Stone I", worldNames),
                "the level fallback does not reinterpret non-book names");

        fixture.nanos = 8_000_000_000L;
        session.start(fixture.world, mask);
        session.setCategoryBeam(books);
        equal(books, session.updateCategoryBeam(fixture.world, near), "show the newly searched category");
        fixture.nanos = 9_000_000_000L;
        expect(session.visibleCategoryBeams(fixture.world, near).containsAll(List.of(beam.withOpacity(0.5F), books.withOpacity(0.5F))),
                "a different category fades in while the previous one fades out");
        session.changeWorld(new Object());
        equal(List.of(), session.visibleCategoryBeams(fixture.world, near), "world changes clear both beam animations");
    }

    private static void beamGlassOcclusion() {
        var left = new Vec3(-2, -2, 4);
        var right = new Vec3(2, -2, 4);
        checkGlassShadow(Vec3.ZERO, left, right, 4, List.of(
                new AABB(-0.72, -0.4, 1.5, -0.25, 0.6, 2),
                new AABB(0.35, -0.125, 1.2, 0.475, 1.9, 2.3)));
        checkGlassShadow(Vec3.ZERO, left, right, 4, List.of(new AABB(-1, -2, 5, 1, 2, 6)));
        checkGlassShadow(Vec3.ZERO, left, right, 4, List.of(new AABB(-0.8, -0.7, 3.8, 0.4, 0.9, 4.5)));
        checkGlassShadow(new Vec3(2.3, 11, -3.4), left, right, 18, List.of(
                new AABB(-2, 7, 0, 2, 8, 2), new AABB(-1.0625, 3, 2, -0.9375, 7, 3)));
        var fullCover = new BeamGlassOcclusion(Vec3.ZERO);
        fullCover.add(new AABB(-2, -2, 1, 2, 2, 2));
        equal(List.of(), fullCover.visibleSide(left, right, 4), "a wide window hides the whole face behind it");

        var fragmented = new BeamGlassOcclusion(Vec3.ZERO);
        for (int i = 0; i < BeamGlassOcclusion.MAX_GLASS_BOXES; i++) {
            double y = 0.025 + 0.02 * i;
            expect(fragmented.add(new AABB(-2, y, 2, 2, y + 0.008, 2.001)), "fit a pane within the box limit");
        }
        expect(!fragmented.add(new AABB(-2, -2, 1, 2, 8, 2)), "ignore boxes beyond the occluder limit");
        var visible = fragmented.visibleSide(left, right, 16);
        expect(!visible.isEmpty() && visible.size() <= BeamGlassOcclusion.MAX_FACE_POLYGONS,
                "many disjoint shadows must leave a bounded mesh");
        expect(visible.stream().noneMatch(polygon -> containsBeamPoint(polygon, 0.5, 2.06)),
                "the bounded mesh still hides the first pane's shadow");
    }

    private static void checkGlassShadow(Vec3 eye, Vec3 left, Vec3 right, double height, List<AABB> glass) {
        var occlusion = new BeamGlassOcclusion(eye);
        glass.forEach(occlusion::add);
        var visible = occlusion.visibleSide(left, right, height);
        for (int x = 0; x < 41; x++) {
            for (int y = 0; y < 41; y++) {
                double u = (x + 0.43) / 41;
                double v = (y + 0.37) * height / 41;
                Vec3 point = left.lerp(right, u).add(0, v, 0);
                boolean obstructed = glass.stream().anyMatch(box -> box.clip(eye, point).isPresent());
                boolean drawn = visible.stream().anyMatch(polygon -> containsBeamPoint(polygon, u, v));
                equal(!obstructed, drawn, "beam mask agrees with block shape ray at " + point);
            }
        }
    }

    private static boolean containsBeamPoint(List<BeamGlassOcclusion.Point> polygon, double u, double height) {
        var previous = polygon.getLast();
        for (var point : polygon) {
            double cross = (point.u() - previous.u()) * (height - previous.height())
                    - (point.height() - previous.height()) * (u - previous.u());
            if (cross > 1.0e-8) {
                return false;
            }
            previous = point;
        }
        return true;
    }

    private static void redstoneBlockOffer() {
        var fixture = new Fixture();
        var block = new BlockPos(0, 60, 10);
        var dust = block.east();
        fixture.supports.put(block.north(), barrelState);
        fixture.supports.put(dust.north(), barrelState);
        fixture.sign(block, Direction.SOUTH, List.of("Редстоун", "8 бл - 1 алм"), BLANK);
        fixture.sign(dust, Direction.SOUTH, List.of("Редстоун", "2 ст - 1 алм"), BLANK);
        var mask = SignSearchSession.mask("(?iu)редстоун");
        fixture.session.start(fixture.world, mask, new ItemStack(Items.REDSTONE_BLOCK));
        fixture.tick(PriceUnit.AUTO);
        var markers = fixture.session.snapshot(fixture.world);
        equal(List.of(block), markers.stream().map(SignSearchSession.Marker::pos).toList(), "blocks search keeps the block lot");
        expect(fixture.label(block).item().is(Items.REDSTONE_BLOCK), "the quantity of blocks identifies the item");
        equal(8, resolve(List.of("Редстоун", "8 бл - 1 алм"), EMPTY).packSize(), "eight blocks, not eight stacks");
        var blockPrice = SignOfferParser.parse(List.of("8 бл - 1 алм"));
        equal("redstone_block", SignProduct.dealKey("Редстоун", blockPrice, names, EMPTY, key -> 0.0),
                "the deal panel applies the same item disambiguation");
        fixture.session.start(fixture.world, mask, new ItemStack(Items.REDSTONE));
        fixture.tick(PriceUnit.AUTO);
        equal(List.of(dust), fixture.session.snapshot(fixture.world).stream().map(SignSearchSession.Marker::pos).toList(),
                "ordinary redstone is still recognized and does not match the block lot");
    }

    private static void pricesWithoutService() {
        PpltradesConfig config = PpltradesConfig.get();
        config.apiUrl = "";
        config.collectPrices = false;
        config.signHints = false;
        config.signSearchAliases = Map.of("minecraft:stone", List.of("серый товар"));
        names = SignNames.searchIndex(registries, config.signSearchAliases);
        expect(names.size() > 0, "offline item-name index");

        price("Stone", "1 ст - 3 алм", EMPTY, PriceUnit.AUTO, "3", 64);
        price("серый товар", "3 diamonds / stack", EMPTY, PriceUnit.AUTO, "3", 64);
        price("Snowball", "стак - 2 алмаза", EMPTY, PriceUnit.AUTO, "2", 16);
        price("Iron Sword", "1 стак - 3 алм", EMPTY, PriceUnit.STACK, "3", 1);
        for (PriceUnit mode : PriceUnit.values()) {
            price("Iron Sword", "2 шт - 1 алм", EMPTY, mode, "0,5", 1);
        }
        price("Stone", "32 шт - 40 алм", EMPTY, PriceUnit.AUTO, "1,25", 1);
        price("Stone", "32 шт - 40 алм", EMPTY, PriceUnit.STACK, "80", 64);
        price("Stone", "40 алм - 32 шт", EMPTY, PriceUnit.PIECE, "1,25", 1);
        price("Stone", "64 - 80 алм", EMPTY, PriceUnit.PIECE, "1,25", 1);
        price("Stone", "64 шт - 63 алм", EMPTY, PriceUnit.AUTO, "63", 64);
        price("Stone", "64 шт - 64 алм", EMPTY, PriceUnit.AUTO, "1", 1);
        price("Stone", "64 шт - 80 алм", EMPTY, PriceUnit.AUTO, "1,25", 1);
        price("Stone", "1 шт - 1 аб", EMPTY, PriceUnit.AUTO, "9", 1);
        price("Stone", "3 алм", EMPTY, PriceUnit.PIECE, "3", 1);

        var observed = BarrelContents.read(new SimpleContainer(new ItemStack(Items.STONE, 32),
                new ItemStack(Items.STONE, 32), new ItemStack(Items.STONE, 10),
                new ItemStack(Items.GOLDEN_APPLE, 64), new ItemStack(Items.GOLDEN_APPLE, 64),
                new ItemStack(Items.DIAMOND, 64), new ItemStack(Items.DIAMOND_BLOCK, 64)));
        equal(32, observed.products().get("stone").slotSize(), "slot learned for the named item only");
        equal(74, observed.products().get("stone").count(), "observed number of stones");
        expect(!observed.products().containsKey("diamond") && !observed.products().containsKey("diamond_block"),
                "payment cannot be used as evidence for the product");
        var offer = price("Stone", "слот - 40 алм", observed, PriceUnit.PIECE, "1,25", 1);
        expect(offer.product().icon().is(Items.STONE), "dominant golden apple decoration replaced the named product");
        var fullSlot = BarrelContents.read(new SimpleContainer(new ItemStack(Items.STONE, 64),
                new ItemStack(Items.STONE, 64)));
        price("Stone", "80 алм / сл", fullSlot, PriceUnit.PIECE, "1,25", 1);
        for (String invalid : List.of("слот - 40 алм", "1 шт - 3", "0 шт - 3 алм", "0,5 шт - 1 алм",
                "1 шт - 1,25 алм", "1 шт - 0 алм", "1 шт - 100001 алм", "-1 шт - 2 алм",
                "1 шт - -2 алм", "1 шт --2 алм")) {
            equal(null, resolve(List.of("Stone", invalid), EMPTY), invalid);
        }
        equal(null, resolve(List.of("Stone", "1 ст - 3 алм", "1 ст - 4 алм"), EMPTY), "prices conflict by line");
        equal(null, resolve(List.of("Stone", "1 ст - 3 алм / 1 ст - 4 алм"), EMPTY), "prices conflict on one line");
        equal(null, resolve(List.of("Unrecognizable wares", "1 шт - 3 алм"), observed), "unconfirmed item");
        equal(null, resolve(List.of("1 шт - 3 алм"), observed), "no name and multiple local products");
        equal("stone", resolve(List.of("1 шт - 3 алм"), fullSlot).product().key(), "single local product");
        equal("ppltrades.sign_search.unknown_price",
                ((TranslatableContents) SignSearchOffer.label(null, PriceUnit.AUTO, PriceCurrency.DIAMONDS, '.').accessibleText().getContents()).getKey(),
                "unrecognized price status");

        var variant = price("Potion of Swiftness 2", "1 шт - 3 алм", EMPTY, PriceUnit.AUTO, "3", 1);
        equal("potion@strong_swiftness", ItemVariants.priceKey(variant.product().icon()), "the label icon keeps the potion variant");
        var normalPotion = SignNames.variantIcon("potion@swiftness", registries);
        var observedPotions = BarrelContents.read(new SimpleContainer(variant.product().icon(), normalPotion));
        equal(2, observedPotions.products().size(), "same base item is kept in separate observed variants");
        if (registries.lookup(Registries.ENCHANTMENT).isPresent()) {
            var book = price("Mending", "3 алм", EMPTY, PriceUnit.AUTO, "3", 1);
            equal("enchanted_book@mending=1", ItemVariants.priceKey(book.product().icon()), "unobserved enchantment icon");
        }
        var line = SignSearchRenderer.PriceLine.measure(16, 25, true);
        expect(line.currencyIcon() < line.price() && line.price() < line.quantity() && line.quantity() < line.itemIcon(),
                "label order: diamond icon, price, dash and quantity, product icon");
        var readable = (TranslatableContents) SignSearchOffer.label(offer, PriceUnit.PIECE, PriceCurrency.DIAMONDS, ',').accessibleText().getContents();
        equal(List.of(PriceDisplay.withUnit(1.25, PriceCurrency.DIAMONDS).getString().replace("1.25", "1,25"),
                1, SignNames.displayName("stone")), List.of(readable.getArgs()),
                "the text label names the item and places price before quantity");
        config.collectPrices = true;
        expect(names == SignNames.searchIndex(registries, config.signSearchAliases), "the local index ignores price collection");
        price("Stone", "1 ст - 3 алм", EMPTY, PriceUnit.AUTO, "3", 64);
    }

    private static SignSearchOffer price(String item, String inscription, BarrelContents contents,
                                        PriceUnit unit, String diamonds, int quantity) {
        var offer = resolve(List.of(item, inscription, "", ""), contents);
        expect(offer != null, "could not read " + item + " / " + inscription + " / "
                + names.search(item, false, null, 6));
        var label = SignSearchOffer.label(offer, unit, PriceCurrency.DIAMONDS, ',');
        equal(quantity, label.quantity(), item + " / " + inscription + " quantity");
        equal(diamonds, label.price(), item + " / " + inscription + " price");
        expect(label.item() == offer.product().icon(), "the label must keep the resolved icon");
        return offer;
    }

    private static SignSearchOffer resolve(List<String> lines, BarrelContents contents) {
        return inspect(lines, contents).offer();
    }

    private static SignSearchOffer.Listing inspect(List<String> lines, BarrelContents contents) {
        return SignSearchOffer.inspect(lines, contents,
                (name, offer) -> SignProduct.search(name, offer, names, contents, registries));
    }

    private static void bookOffers() {
        var wind = new SignBookOffers(registries, "wind_burst=3");
        var stack = SignNames.variantIcon("enchanted_book@wind_burst=3", registries);
        var fixture = new Fixture();
        var wanted = new BlockPos(0, 60, 10);
        var wrongLevel = wanted.east();
        var unrelated = wrongLevel.east();
        for (var pos : List.of(wanted, wrongLevel, unrelated)) {
            fixture.supports.put(pos.north(), barrelState);
        }
        fixture.sign(wanted, Direction.SOUTH, BLANK, List.of("Wind Burst", "III", "1 шт - 21 аб", "Phaeton123"));
        fixture.sign(wrongLevel, Direction.SOUTH, List.of("Wind Burst I", "1 шт - 21 аб", "", "Phaeton123"), BLANK);
        fixture.sign(unrelated, Direction.SOUTH, List.of("Починка", "3 алм", "", "Baba4KiH"), BLANK);
        fixture.session.startBook(fixture.world, wind, stack);
        fixture.cycle();
        equal(List.of(wanted), fixture.session.snapshot(fixture.world).stream().map(SignSearchSession.Marker::pos).toList(),
                "selected enchantment and level on a wrapped back side");
        equal("189", fixture.label(wanted).price(), "book payment in diamond blocks");
        equal("Phaeton123", fixture.marker(wanted).seller(), "book seller uses the existing sign format");
        equal(null, wind.inspect(List.of("Wind Burst", "3 алм"), EMPTY), "payment is not an enchantment level");
        equal(null, wind.inspect(List.of("Wind Charge", "3 шт - 21 аб"), EMPTY), "wind charges are not books");
        var knownStock = BarrelContents.read(new SimpleContainer(stack));
        expect(wind.inspect(List.of("Wind Burst", "21 аб"), knownStock).offer() != null,
                "observed stock can confirm a missing level");
        var mixedLevels = BarrelContents.read(new SimpleContainer(stack,
                SignNames.variantIcon("enchanted_book@wind_burst=1", registries)));
        equal(null, wind.inspect(List.of("Wind Burst", "21 аб"), mixedLevels), "ambiguous stock cannot confirm a level");
        expect(wind.inspect(List.of("Порыв 3", "21 аб"), EMPTY).offer() != null, "short Russian spelling");
        var wrappedLevel = wind.inspect(List.of("Порыв", "3 - 21 аб", "Phaeton123"), EMPTY).offer();
        equal(1, wrappedLevel.packSize(), "a level on the next line is not a quantity");
        equal(189.0, wrappedLevel.payment(), "payment after a wrapped level");
        equal(null, wind.inspect(List.of("Порыв", "3 шт - 21 аб"), EMPTY), "explicit pieces cannot supply the level");
        equal(3, wind.inspect(List.of("Порыв III", "3 шт - 21 аб"), EMPTY).offer().packSize(),
                "an explicit quantity remains a quantity with a known level");
        var styled = wind.inspect(List.of("Порыв 𝟥", "𝟣 шт - ٢𝟣 аб", "Phaeton123"), EMPTY).offer();
        equal(189.0, styled.payment(), "Unicode decimal digits in both the level and the price");
        equal(1, styled.packSize(), "supplementary Unicode digit in the pack quantity");
        expect(wind.inspect(List.of("Порыв III", "нет цены"), EMPTY).offer() == null, "unknown price stays unknown");

        var mending = new SignBookOffers(registries, "mending=1");
        var shared = mending.inspect(List.of("Починка", "Прочность III", "1 шт - 2 алм", "KAPIBATOK"), EMPTY).offer();
        equal("enchanted_book@mending=1,unbreaking=3", shared.product().key(), "two enchantments on one book");
        equal(2.0, shared.payment(), "one price for the combined book");
        var slot = mending.inspect(List.of("Починка", "Прочность 3", "1 слот 4 алмаза", "FreeRun4ik"), EMPTY).offer();
        equal(1, slot.packSize(), "an unstackable book occupies a whole slot");
        expect(mending.inspect(List.of("Починка", "Sharpness", "1 шт - 2 алм"), EMPTY).offer() == null,
                "a known enchantment is searchable when the other enchantment lacks a level");
        var separate = mending.inspect(List.of("Починка 3 алм", "Прочность III 7 алм", "", "DriMix42"), EMPTY).offer();
        equal("enchanted_book@mending=1", separate.product().key(), "separately priced books are not one book");
        equal(3.0, separate.payment(), "separate price belongs to the selected enchantment");
        equal(null, new SignBookOffers(registries, "mending=1,unbreaking=3")
                .inspect(List.of("Починка 3 алм", "Прочность III 7 алм"), EMPTY),
                "multiple selected enchantments must be advertised together");
        equal(null, mending.inspect(List.of("Кирка с Починкой", "3 алм"), EMPTY), "an enchanted tool is not a book");

        var sharpness = new SignBookOffers(registries, "sharpness=5");
        var compact = sharpness.inspect(List.of("Острот 5-10 алм", "Lunge 3 - 15 алм", "", "Baba4KiH"), EMPTY).offer();
        equal(1, compact.packSize(), "abbreviated inline level is not a pack quantity");
        equal(10.0, compact.payment(), "correct inline price after an abbreviated level");
        var lunge = new SignBookOffers(registries, "lunge=2");
        expect(lunge.inspect(List.of("Lunge", "2 лвл - 6 алм", "Baba4KiH"), EMPTY).offer() != null,
                "explicit level on a following line");
        var silk = new SignBookOffers(registries, "silk_touch=1");
        expect(silk.inspect(List.of("Шёлковое", "Касание", "3 алмаза", "Baba4KiH"), EMPTY).offer() != null,
                "wrapped Russian title of a single-level enchantment");
    }

    private static void lifecycleAndRender() {
        Fixture f = new Fixture();
        expect(f.session.start(f.world, SignSearchSession.text("stone")), "start succeeds with zero results");
        f.tick(PriceUnit.AUTO);
        equal(List.of(), f.session.snapshot(f.world), "empty result");
        BlockPos sign = new BlockPos(0, 60, 10);
        BlockPos barrel = sign.north();
        BlockPos neighboringSign = barrel.east();
        f.supports.put(barrel, barrelState);
        f.sign(sign, Direction.SOUTH, List.of("Iron Sword", "1 шт - 2 алм", "OtherSeller"),
                List.of("Stone", "1 ст - 3 алм", "☀ MarketUser7 / SecondSeller ☀"));
        f.sign(neighboringSign, Direction.EAST, List.of("Cobblestone", "1 ст - 8 алм"), BLANK);
        f.session.chunkChanged(f.world, CENTER, false);
        f.tick(PriceUnit.AUTO);
        equal("3", f.label(sign).price(), "only the matching back supplies the price");
        equal("MarketUser7", f.marker(sign).seller(), "the first valid seller comes from the matching side");
        equal("8", f.label(neighboringSign).price(), "another sign on the same barrel has its own price");
        equal(null, f.marker(neighboringSign).seller(), "a sign without a seller keeps a price-only panel");
        f.tick(PriceUnit.PIECE);
        equal(1, f.label(sign).quantity(), "changing priceUnit updates an active search");
        equal("0,047", f.label(sign).price(), "reformatted immediately");
        f.tick(PriceUnit.STACK);
        equal("3", f.label(sign).price(), "STACK restores a whole stack while the session is active");
        f.tick(PriceUnit.STACK, PriceCurrency.BLOCKS);
        equal("0,33", f.label(sign).price(), "changing only currency reformats the active selection");
        expect(f.label(sign).currencyIcon().is(Items.DIAMOND_BLOCK), "the label uses the block icon for block prices");
        f.tick(PriceUnit.STACK, PriceCurrency.MIXED);
        expect(f.label(sign).currencyIcon().isEmpty(), "mixed prices carry their own unit labels");
        equal(PriceDisplay.withUnit(3, PriceCurrency.MIXED).getString(), f.label(sign).price(), "mixed currency format");

        f.sign(sign, Direction.SOUTH, BLANK, List.of("Stone", "1 ст - 4 алм"));
        f.cycle();
        equal("4", f.label(sign).price(), "changed sign text");
        Vec3 camera = new Vec3(0.5, 60.5, 0);
        var projection = new Matrix4f().perspective((float) Math.toRadians(70), 1.5f, 0.05f, 100, true).rotateY((float) Math.PI);
        var frame = new SignSearchGeometry.Frame(camera, projection, 320, 240);
        var barrels = new BarrelHudHighlight.Frame(camera, projection, 320, 240);
        var marker = f.marker(sign);
        var visibleBarrel = SignSearchRenderer.project(frame, barrels, marker, f, false, false, true);
        expect(visibleBarrel != null && visibleBarrel.barrel() != null && visibleBarrel.panel() == null,
                "looking from behind the barrel hides its sign panel but retains the barrel highlight");
        var before = f.session.snapshot(f.world);
        f.supports.put(new BlockPos(0, 60, 4), Blocks.OBSIDIAN.defaultBlockState());
        f.cycle();
        equal(before, f.session.snapshot(f.world), "a wall only affects rendering, not the search snapshot");
        var cell = SignSearchRenderer.project(frame, barrels, marker, f, false, true, true);
        equal("4", cell.marker().label().price(), "price behind the wall");
        expect(cell.panel() != null && cell.barrel() != null && cell.corners().isEmpty(),
                "the new mode draws a panel and a barrel highlight through the wall when enabled");
        equal(null, SignSearchRenderer.project(frame, barrels, marker, f, false, false, true),
                "one wall hides both the panel and the barrel highlight when through-block rendering is off");
        var classic = SignSearchRenderer.project(frame, barrels, marker, f, true, true, true);
        expect(classic.corners().size() == 8 && classic.anchor() != null && classic.panel() == null
                && classic.barrel() == null, "classic mode draws corners and a price anchor over the sign");
        equal(null, SignSearchRenderer.project(frame, barrels, marker, f, true, false, true),
                "one wall hides the classic corners and price when through-block rendering is off");
        var noBarrelGlow = SignSearchRenderer.project(frame, barrels, marker, f, false, true, false);
        expect(noBarrelGlow.panel() != null && noBarrelGlow.barrel() == null,
                "switching off highlights leaves the modern panel");
        var noSignCorners = SignSearchRenderer.project(frame, barrels, marker, f, true, true, false);
        expect(noSignCorners.anchor() != null && noSignCorners.corners().isEmpty(),
                "switching off highlights leaves the classic price");

        f.supports.put(new BlockPos(0, 60, 14), Blocks.OBSIDIAN.defaultBlockState());
        var sideCamera = new Vec3(-0.1, 60.5, 17);
        var frontProjection = new Matrix4f().perspective((float) Math.toRadians(70), 1.5f, 0.05f, 100, true);
        var sideFrame = new SignSearchGeometry.Frame(sideCamera, frontProjection, 320, 240);
        var sideBarrels = new BarrelHudHighlight.Frame(sideCamera, frontProjection, 320, 240);
        var partiallyVisible = SignSearchRenderer.project(sideFrame, sideBarrels, marker, f, false, false, true);
        expect(partiallyVisible != null && partiallyVisible.panel() != null && partiallyVisible.barrel() != null,
                "a wall across the center does not hide a partially visible sign or barrel");
        var partialClassic = SignSearchRenderer.project(sideFrame, sideBarrels, marker, f, true, false, true);
        expect(partialClassic != null && partialClassic.anchor() != null && partialClassic.corners().size() == 4,
                "classic mode retains the price and the two exposed corners of a partially covered sign");
        var viewport = new ScreenRectangle(0, 0, 320, 240);
        GuiMeshAssertions.frontFacingQuads(new SignSearchRenderer.Outline(classic.corners(), 0xFF91F4DB, true,
                viewport, viewport), 16);
        GuiMeshAssertions.frontFacingQuads(new SignSearchRenderer.Outline(classic.corners(), 0x4C8D9A9F, false,
                viewport, viewport), 8);
        GuiMeshAssertions.frontFacingQuads(cell.barrel(), cell.barrel().polygon().size() * 2 - 2);
        var board = cell.marker().board();
        equal(1.0, board.bounds().getXsize(), "width of the actual sign board");
        equal(0.5, board.bounds().getYsize(), "height of the actual sign board");
        equal(board.bounds().maxZ, board.surface(0, 0).z, "panel on the outward board face");
        expect(SignSearchRenderer.OUTLINE_PIPELINE.getDepthStencilState() == null, "GUI pipeline has no depth state");
        geometry(camera, projection, cell);

        f.supports.put(barrel, Blocks.STONE.defaultBlockState());
        f.cycle();
        equal(List.of(), f.session.snapshot(f.world), "both signs removed after barrel replacement");
        f.supports.put(barrel, barrelState);
        f.sign(sign, Direction.SOUTH, BLANK, List.of("Stone", "slot - 3 diamonds"));
        f.cycle();
        expect(!f.label(sign).priced(), "unknown price retains its marker");
        f.sign(sign, Direction.SOUTH, BLANK, List.of("Wool", "1 ст - 3 алм"));
        f.cycle();
        equal(1, f.session.snapshot(f.world).size(), "text no longer matches");
        f.chunks.remove(CENTER);
        f.session.chunkChanged(f.world, CENTER, true);
        equal(List.of(), f.session.snapshot(f.world), "chunk unload removes the marker immediately");

        BlockPos across = new BlockPos(15, 60, 10);
        BlockPos support = across.east();
        f.supports.put(support, barrelState);
        f.sign(across, Direction.WEST, List.of("Stone", "1 ст - 2 алм"), BLANK);
        f.session.chunkChanged(f.world, CENTER, false);
        f.tick(PriceUnit.AUTO);
        equal("2", f.label(across).price(), "sign supported across a chunk boundary");
        f.supports.remove(support);
        f.session.chunkChanged(f.world, ChunkPos.containing(support), true);
        equal(List.of(), f.session.snapshot(f.world), "support chunk unload removes neighbor");

        expect(f.session.start(f.world, SignSearchSession.mask("stone")), "item mask starts the local search");
        equal(List.of(), f.session.snapshot(f.world), "replacement session clears the previous result");
        f.supports.put(support, barrelState);
        f.sign(across, Direction.WEST, List.of("stone", "1 ст - 2 алм"), BLANK);
        f.tick(PriceUnit.AUTO);
        equal("2", f.label(across).price(), "item search is independent of the command handler");
        f.session.clear();
        equal(List.of(), f.session.snapshot(f.world), "explicit clear");
        f.session.start(f.world, SignSearchSession.text("stone"));
        f.tick(PriceUnit.AUTO);
        f.session.changeWorld(new Object());
        expect(!f.session.active(f.world) && f.session.snapshot(f.world).isEmpty(), "client level change");
        f.session.start(f.world, SignSearchSession.text("stone"));
        f.tick(PriceUnit.AUTO);
        f.session.changeWorld(null);
        expect(!f.session.active(f.world) && f.session.snapshot(f.world).isEmpty(), "disconnect");
    }

    private static void geometry(Vec3 camera, Matrix4f projection, SignSearchGeometry.Projected example) {
        var label = example.marker().label();
        var frame = new SignSearchGeometry.Frame(camera, projection, 320, 240);
        var barrels = new BarrelHudHighlight.Frame(camera, projection, 320, 240);
        var left = marker(new BlockPos(-1, 60, 10), label, SignSearchSession.Style.STANDARD);
        var right = marker(new BlockPos(1, 60, 10), label, SignSearchSession.Style.STANDARD);
        equal(List.of(left), frame.visible(List.of(right, left), 1, marker -> frame.classic(marker, true, corner -> true)).stream()
                        .map(SignSearchGeometry.Projected::marker).toList(),
                "stable tie at limit");
        var rear = marker(new BlockPos(0, 60, -8), label, SignSearchSession.Style.STANDARD);
        var outsideScreen = marker(new BlockPos(20, 60, 8), label, SignSearchSession.Style.STANDARD);
        var outsideRange = marker(new BlockPos(0, 60, 70), label, SignSearchSession.Style.STANDARD);
        equal(List.of(), frame.visible(List.of(rear, outsideScreen, outsideRange), 48,
                        marker -> frame.classic(marker, true, corner -> true)),
                "behind camera, outside frame and out of range");

        var close = marker(new BlockPos(0, 60, 9), label, SignSearchSession.Style.STANDARD);
        var farther = marker(new BlockPos(0, 60, 10), label, SignSearchSession.Style.CHEAPEST);
        equal(farther, frame.visible(List.of(close, farther), 1, marker -> frame.classic(marker, true, corner -> true))
                        .getFirst().marker(),
                "cheapest visible result retains its highlight when the budget is used");
        var overlap = frame.visible(List.of(farther, close), 48,
                marker -> SignSearchRenderer.project(frame, barrels, marker, EmptyBlockGetter.INSTANCE, false, true, true));
        equal(List.of(close, farther), overlap.stream().map(SignSearchGeometry.Projected::marker).toList(),
                "nearest first, both geometries retained");
        expect(overlap.getFirst().panel().bounds().width() > overlap.getLast().panel().bounds().width(),
                "distant panels shrink with world perspective");

        var bobbed = new Matrix4f().translation(0.025f, -0.02f, 0).mul(projection);
        var movedFrame = new SignSearchGeometry.Frame(camera.add(0.15, 0, 0), bobbed, 320, 240);
        checkPanel(movedFrame, close.board());
        var oblique = new SignSearchGeometry.Frame(camera.add(3, 0.6, 0),
                new Matrix4f(projection).rotateY(0.18f), 320, 240);
        checkPanel(oblique, close.board());
        var fromOtherSide = new SignSearchGeometry.Frame(camera.add(0, 0, 18),
                new Matrix4f().perspective((float) Math.toRadians(70), 1.5f, 0.05f, 100, true), 320, 240);
        checkPanel(fromOtherSide, close.board());
        expect(fromOtherSide.panel(close.board()).reverse() != frame.panel(close.board()).reverse(),
                "the opposite face reads normally on the same fixed surface");
        var empty = SignSearchRenderer.project(frame, barrels, marker(close.pos(), label, SignSearchSession.Style.EMPTY),
                EmptyBlockGetter.INSTANCE, false, true, true);
        expect(empty != null && empty.panel() == null && empty.barrel() != null,
                "an empty barrel keeps a muted barrel highlight in the new mode");
    }

    private static void checkPanel(SignSearchGeometry.Frame frame, SignSearchGeometry.Board board) {
        var panel = frame.panel(board);
        expect(panel != null, "the panel is visible");
        var themeSurface = panel.surface(0xFF303035);
        equal(panel.point(7, 4), themeSurface.getFirst().topLeft(), "the panel uses the theme's two-pixel top corner");
        var viewport = new ScreenRectangle(0, 0, 320, 240);
        GuiMeshAssertions.frontFacingQuads(new SignSearchRenderer.PanelFill(themeSurface, panel.bounds(), viewport), 13);
        var price = panel.rowPose(62, 16, 15);
        var seller = panel.rowPose(125, 9, 33);
        expect(price.determinant() > 0 && seller.determinant() > 0, "rows share the panel's readable orientation");
        var priceLeft = price.transformPosition(new org.joml.Vector2f(0, 8));
        var expectedLeft = panel.point(17, 15);
        expect(Math.abs(priceLeft.x - expectedLeft.x()) < 0.001f && Math.abs(priceLeft.y - expectedLeft.y()) < 0.001f,
                "price is attached to the top row even when the camera moves");
        var sellerRight = seller.transformPosition(new org.joml.Vector2f(125, 4.5f));
        var expectedRight = panel.point(87, 33);
        expect(Math.abs(sellerRight.x - expectedRight.x()) < 0.001f && Math.abs(sellerRight.y - expectedRight.y()) < 0.001f,
                "a long seller row stays inside the lower band");
    }

    private static SignSearchSession.Marker marker(BlockPos pos, SignSearchOffer.Label label, SignSearchSession.Style style) {
        var state = oak.setValue(WallSignBlock.FACING, Direction.SOUTH);
        var bounds = state.getShape(EmptyBlockGetter.INSTANCE, pos).bounds().move(pos);
        return new SignSearchSession.Marker(pos, pos.north(), SignSearchGeometry.board(bounds, pos, pos.north()),
                label, style, null);
    }

    private static void stockAndRanking() {
        var fixture = new Fixture();
        var first = new BlockPos(0, 60, 5);
        var second = new BlockPos(0, 60, 9);
        var distant = new BlockPos(0, 60, 66);
        fixture.supports.put(first.north(), barrelState);
        fixture.supports.put(second.north(), barrelState);
        fixture.supports.put(distant.north(), barrelState);
        fixture.sign(first, Direction.SOUTH, List.of("Stone", "1 шт - 2 алм"), BLANK);
        fixture.sign(second, Direction.SOUTH, List.of("Stone", "1 ст - 8 алм"), BLANK);
        fixture.sign(distant, Direction.SOUTH, List.of("Stone", "1 ст - 9 алм"), BLANK);
        var target = new ItemStack(Items.STONE, 32);
        fixture.session.start(fixture.world, SignSearchSession.mask("Stone"), target);
        target.setCount(0);
        expect(fixture.session.itemSummary(fixture.world).item().is(Items.STONE), "summary retains the searched item");
        lotCounts(fixture, 0, 0);
        equal(null, fixture.session.itemSummary(new Object()), "another world cannot see search counts");
        fixture.tick(PriceUnit.STACK);
        lotCounts(fixture, 2, 0);
        equal(SignSearchSession.Style.STANDARD, fixture.marker(first).style(), "unchecked stock stays visible");
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(second).style(), "compare payment per item, not per lot");
        equal(second.north(), fixture.session.activeTarget(), "lowest unit price is the default target");
        fixture.session.setTargetSort(PpltradesConfig.TargetSort.DISTANCE);
        fixture.tick(PriceUnit.STACK);
        equal(first.north(), fixture.session.activeTarget(), "distance chooses nearer barrel");
        fixture.session.setTargetSort(PpltradesConfig.TargetSort.VALUE);
        fixture.tick(PriceUnit.STACK);
        equal(second.north(), fixture.session.activeTarget(), "large discount offsets travel cost");
        fixture.session.setTargetSort(PpltradesConfig.TargetSort.PRICE);
        fixture.tick(PriceUnit.PIECE);
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(second).style(), "priceUnit does not affect the winner");

        fixture.observations.put(second.north(), BarrelContents.read(new SimpleContainer(
                new ItemStack(Items.DIAMOND, 12), new ItemStack(Items.GOLDEN_APPLE))));
        fixture.session.chunkChanged(fixture.world, CENTER, false);
        fixture.tick(PriceUnit.AUTO);
        equal(SignSearchSession.Style.EMPTY, fixture.marker(second).style(), "payment and decor do not count as stock");
        equal(1, fixture.session.targetCount(), "empty barrels are skipped by navigation");
        equal(first.north(), fixture.session.activeTarget(), "navigation points to the remaining lot");
        lotCounts(fixture, 1, 1);
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(first).style(), "confirmed missing stock leaves the ranking");
        fixture.observations.put(second.north(), BarrelContents.read(new SimpleContainer(new ItemStack(Items.STONE, 32))));
        fixture.session.chunkChanged(fixture.world, CENTER, false);
        fixture.tick(PriceUnit.AUTO);
        equal(SignSearchSession.Style.INSUFFICIENT, fixture.marker(second).style(), "partial stock has its own marker");
        equal(1, fixture.session.targetCount(), "a partial lot is not a navigation target");
        expect(fixture.label(second).priced(), "partial stock keeps the advertised price");
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(first).style(), "a partial lot cannot win");
        equal(1, fixture.session.itemSummary(fixture.world).insufficient(), "separate count of short lots");
        lotCounts(fixture, 2, 0);
        fixture.observations.put(second.north(), BarrelContents.read(new SimpleContainer(new ItemStack(Items.STONE, 64))));
        fixture.session.chunkChanged(fixture.world, CENTER, false);
        fixture.tick(PriceUnit.AUTO);
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(second).style(), "stock observed again restores the result");
        equal(2, fixture.session.targetCount(), "restocked barrel returns to navigation");
        fixture.session.setTargetSort(PpltradesConfig.TargetSort.STOCK);
        fixture.tick(PriceUnit.AUTO);
        equal(second.north(), fixture.session.activeTarget(), "known stock precedes unknown stock");
        fixture.session.setTargetSort(PpltradesConfig.TargetSort.PRICE);
        equal(0, fixture.session.itemSummary(fixture.world).insufficient(), "the stock warning clears after restocking");
        lotCounts(fixture, 2, 0);

        fixture.sign(second, Direction.SOUTH, List.of("Stone", "слот - 8 алм"), BLANK);
        fixture.session.chunkChanged(fixture.world, CENTER, false);
        fixture.tick(PriceUnit.AUTO);
        expect(!fixture.label(second).priced(), "unknown price selects the cross, outside the ranking");
        lotCounts(fixture, 2, 0);
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(first).style(), "unknown prices are excluded");
        fixture.observations.put(second.north(), BarrelContents.read(new SimpleContainer(27)));
        fixture.session.chunkChanged(fixture.world, CENTER, false);
        fixture.tick(PriceUnit.AUTO);
        equal(SignSearchSession.Style.EMPTY, fixture.marker(second).style(), "the observed empty barrel also suppresses the cross");
        fixture.cycle();
        fixture.marker(distant);
        lotCounts(fixture, 1, 1);
        fixture.chunks.remove(CENTER);
        fixture.session.chunkChanged(fixture.world, CENTER, true);
        lotCounts(fixture, 0, 0);
        fixture.session.start(fixture.world, SignSearchSession.text("stone"));
        equal(null, fixture.session.itemSummary(fixture.world), "text search has no selected item");
        fixture.session.start(fixture.world, SignSearchSession.mask("Stone"), new ItemStack(Items.STONE));
        fixture.session.clear();
        equal(null, fixture.session.itemSummary(fixture.world), "clearing the search removes the summary");
    }

    private static void lotCounts(Fixture fixture, int found, int empty) {
        var summary = fixture.session.itemSummary(fixture.world);
        equal(found, summary.found(), "lots with stock or without a stock observation");
        equal(empty, summary.empty(), "lots observed without the product");
    }

    private static void mixedSearchNavigation() {
        var fixture = new Fixture();
        var stone = new BlockPos(0, 60, 5);
        var cobblestone = stone.east();
        fixture.supports.put(stone.north(), barrelState);
        fixture.supports.put(cobblestone.north(), barrelState);
        fixture.sign(stone, Direction.SOUTH, List.of("Stone", "1 шт - 2 алм"), BLANK);
        fixture.sign(cobblestone, Direction.SOUTH, List.of("Cobblestone", "1 ст - 1 алм"), BLANK);
        fixture.session.start(fixture.world, SignSearchSession.text("stone"));
        fixture.tick(PriceUnit.AUTO);
        equal(SignSearchSession.Style.STANDARD, fixture.marker(stone).style(), "mixed search keeps the stone result");
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(cobblestone).style(), "gold identifies the navigation destination");
        fixture.sign(cobblestone, Direction.SOUTH, List.of("Stone", "1 ст - 1 алм"), BLANK);
        fixture.cycle();
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(cobblestone).style(), "same-product text search still ranks");
    }

    private static void navigation() {
        var fixture = new Fixture();
        var nearSign = new BlockPos(0, 60, 8);
        var eastSign = new BlockPos(11, 60, 0);
        fixture.supports.put(nearSign.north(), barrelState);
        fixture.supports.put(eastSign.north(), barrelState);
        fixture.sign(nearSign, Direction.SOUTH, List.of("Stone", "1 ст - 2 алм"), BLANK);
        fixture.sign(eastSign, Direction.SOUTH, List.of("Stone", "1 ст - 3 алм"), BLANK);
        fixture.session.start(fixture.world, SignSearchSession.text("stone"));
        fixture.cycle();

        Vec3 player = new Vec3(0.5, 60.5, 0.5);
        var first = fixture.session.navigation(fixture.world, player, 0);
        equal(nearSign.north(), first.barrel(), "initial goal is the nearest discovered barrel");
        equal("↑", first.direction(), "direction points forward when facing south");
        equal(7.0, first.distance(), "distance to the barrel center");
        equal(List.of(0, 0, 7), List.of(first.deltaX(), first.deltaY(), first.deltaZ()),
                "coordinate differences include vertical offset");
        equal("→", SignSearchSession.direction(new BlockPos(-2, 60, 0), player, 0),
                "Minecraft yaw zero points +Z and its right side is -X");
        equal("→", SignSearchSession.direction(new BlockPos(0, 60, -7), player, 90),
                "Minecraft yaw 90 points -X and its right side is -Z");
        equal("↑", SignSearchSession.direction(new BlockPos(-7, 60, 7), player, 45),
                "diagonal forward direction has no sideways component");

        expect(fixture.session.nextTarget(), "the separate next-target binding can select another found barrel");
        var east = fixture.session.navigation(fixture.world, player, 0);
        equal(eastSign.north(), east.barrel(), "cycle selects the next unique barrel");
        equal(SignSearchSession.Style.CHEAPEST, fixture.marker(eastSign).style(), "gold follows the selected barrel");
        equal(SignSearchSession.Style.STANDARD, fixture.marker(nearSign).style(), "previous barrel loses gold");
        equal(2, fixture.session.targetNumber(), "HUD counter identifies the active destination");
        fixture.tickAt(eastSign, PriceUnit.AUTO, PriceCurrency.DIAMONDS);
        equal(2, fixture.session.targetNumber(), "walking to a barrel preserves the cycle order");
        expect(fixture.session.nextTarget(), "cycle wraps to first target");
        equal(nearSign.north(), fixture.session.activeTarget(), "wrapping keeps original order");
        expect(fixture.session.cycleTarget(true), "Shift cycles backwards");
        equal(eastSign.north(), fixture.session.activeTarget(), "previous wraps to last barrel");
        equal("←", east.direction(), "positive X is left when facing +Z");
        equal(11, east.deltaX(), "target X difference");

        fixture.session.clearTarget();
        equal(null, fixture.session.navigation(fixture.world, player, 0), "clear target leaves no navigation card");
        equal(SignSearchSession.Style.STANDARD, fixture.marker(eastSign).style(), "clear also removes gold");
        expect(fixture.session.active(fixture.world), "clearing a target does not stop the search");
        fixture.cycle();
        equal(null, fixture.session.navigation(fixture.world, player, 0), "cleared target does not immediately return");
        expect(fixture.session.nextTarget(), "the nearest target can be selected again after clearing");
        equal(nearSign.north(), fixture.session.navigation(fixture.world, player, 0).barrel(),
                "clearing the target restarts the cycle at the nearest barrel");
        expect(fixture.session.nextTarget(), "the target cycle can advance after clearing");

        var target = fixture.session.navigation(fixture.world, Vec3.atCenterOf(eastSign.north()), 0);
        expect(target.arrived(), "arrival remains visible as a target status");
        equal(0.0, target.distance(), "arrival distance");
        Object otherWorld = new Object();
        fixture.session.changeWorld(otherWorld);
        var elsewhere = fixture.session.navigation(otherWorld, player, 0);
        expect(elsewhere != null && !elsewhere.sameWorld(), "target remains visible when entering another world");
        equal(eastSign.north(), elsewhere.barrel(), "wrong-world status still names the target coordinates");
        equal(null, elsewhere.direction(), "directions are not shown in a different world");
        fixture.session.clear();
        equal(null, fixture.session.navigation(otherWorld, player, 0), "clearing search also clears the destination");
    }

    private static void scannerBudget() {
        var session = new SignSearchSession(() -> 0L);
        var world = new Object();
        session.start(world, SignSearchSession.text("stone"));
        List<BlockPos> positions = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            positions.add(new BlockPos(0, i, 0));
        }
        int[] reads = {0};
        var view = new SignSearchSession.ChunkView(positions, positions, p -> { reads[0]++; return null; });
        session.tick(world, CAMERA_BLOCK, p -> p.equals(CENTER) ? view : null, SignSearchWorldTest::inspect, names, PriceUnit.AUTO, PriceCurrency.DIAMONDS, '.');
        equal(SignSearchSession.ENTITIES_PER_TICK, reads[0], "first tick is bounded");
        session.tick(world, CAMERA_BLOCK, p -> p.equals(CENTER) ? view : null, SignSearchWorldTest::inspect, names, PriceUnit.AUTO, PriceCurrency.DIAMONDS, '.');
        equal(80, reads[0], "next tick resumes where it stopped");
    }

    private static void scanDeadline() {
        long[] nanos = {0};
        var session = new SignSearchSession(() -> nanos[0]);
        var world = new Object();
        session.start(world, SignSearchSession.text("stone"));
        var positions = List.of(CAMERA_BLOCK, CAMERA_BLOCK.east());
        List<BlockPos> read = new ArrayList<>();
        var view = new SignSearchSession.ChunkView(positions, positions, p -> {
            read.add(p);
            nanos[0] += SignSearchSession.SCAN_BUDGET_NANOS;
            return null;
        });
        for (int tick = 1; tick <= positions.size(); tick++) {
            session.tick(world, CAMERA_BLOCK, p -> p.equals(CENTER) ? view : null, SignSearchWorldTest::inspect,
                    names, PriceUnit.AUTO, PriceCurrency.DIAMONDS, '.');
            equal(positions.subList(0, tick), read, "deadline defers the next entity without losing progress");
        }
    }

    private static void scanningWhileMoving() {
        var fixture = new Fixture();
        for (int i = 0; i < 80; i++) {
            BlockPos sign = new BlockPos(i % 16, 60 + i / 16, 6);
            fixture.supports.put(sign.north(), barrelState);
            fixture.sign(sign, Direction.SOUTH, List.of("Stone", "1 алм"), BLANK);
        }
        var nextChunkSign = new BlockPos(14, 60, 64);
        fixture.supports.put(nextChunkSign.north(), barrelState);
        fixture.sign(nextChunkSign, Direction.SOUTH, List.of("Stone", "1 алм"), BLANK);
        fixture.session.start(fixture.world, SignSearchSession.text("stone"));
        for (int tick = 0; tick < 24; tick++) {
            fixture.tickAt(new BlockPos(15 + tick % 2, 60, 15), PriceUnit.AUTO, PriceCurrency.DIAMONDS);
        }
        equal(81, fixture.session.snapshot(fixture.world).size(), "recenter preserves the active scan and the rest of the queue");
        fixture.marker(nextChunkSign);
        fixture.tickAt(new BlockPos(160, 60, 15), PriceUnit.AUTO, PriceCurrency.DIAMONDS);
        equal(List.of(), fixture.session.snapshot(fixture.world), "results outside the new scan area are dropped");
    }

    private static void cachesRejectedSigns() {
        var session = new SignSearchSession(() -> 0L);
        var world = new Object();
        var pos = CAMERA_BLOCK.south(2);
        var lines = new ArrayList<>(List.of("Cobblestone", "1 алм"));
        int[] parses = {0};
        session.start(world, SignSearchSession.text("stone"), new ItemStack(Items.STONE));
        var view = new SignSearchSession.ChunkView(world, List.of(pos), p ->
                new SignSearchSession.Candidate(pos.north(), new AABB(pos), List.copyOf(lines), BLANK, EMPTY));
        for (int pass = 0; pass < 6; pass++) {
            session.tick(world, CAMERA_BLOCK, p -> p.equals(CENTER) ? view : null, (side, contents) -> {
                parses[0]++;
                return inspect(side, contents);
            }, names, PriceUnit.AUTO, PriceCurrency.DIAMONDS, '.');
            int expectedParses = pass < 5 ? 1 : 2;
            equal(expectedParses, parses[0], "unchanged rejected signs are reused, edited signs are parsed again");
            if (pass == 4) {
                lines.set(0, "Stone");
            }
            session.chunkChanged(world, CENTER, false);
        }
        equal(1, session.snapshot(world).size(), "a rejected sign can become an item match after editing");
    }

    private static void changingFastutilChunk() {
        var fixture = new Fixture();
        var signs = new Object2ObjectOpenHashMap<BlockPos, FakeSign>();
        fixture.chunks.put(CENTER, signs);
        for (int i = 0; i < 80; i++) {
            BlockPos sign = new BlockPos(0, i, 6);
            fixture.supports.put(sign.north(), barrelState);
            fixture.sign(sign, Direction.SOUTH, List.of("Stone", "1 ст - 3 алм"), BLANK);
        }
        fixture.session.start(fixture.world, SignSearchSession.text("stone"));
        fixture.tick(PriceUnit.AUTO);
        equal(List.of(), fixture.session.snapshot(fixture.world), "dense chunk scan is still in progress");

        // A block update mutates the same fastutil map while the chunk stays loaded.
        signs.clear();
        BlockPos newSign = new BlockPos(1, 60, 6);
        fixture.supports.put(newSign.north(), barrelState);
        fixture.sign(newSign, Direction.SOUTH, List.of("Stone", "1 ст - 4 алм"), BLANK);
        fixture.tick(PriceUnit.AUTO);
        equal(List.of(), fixture.session.snapshot(fixture.world), "removed signs from a previous batch cannot reappear");
        fixture.cycle();
        var markers = fixture.session.snapshot(fixture.world);
        equal(List.of(newSign), markers.stream().map(SignSearchSession.Marker::pos).toList(),
                "rescan discovers a sign added after the original snapshot");
        equal("4", fixture.label(newSign).price(), "new sign is read from the live chunk");
    }

    private record FakeSign(BlockState state, List<String> front, List<String> back) {}

    private static final class Fixture implements BlockGetter {
        final Object world = new Object();
        long nanos;
        final SignSearchSession session = new SignSearchSession(() -> nanos);
        final Map<BlockPos, BlockState> supports = new HashMap<>();
        final Map<BlockPos, BarrelContents> observations = new HashMap<>();
        final Map<ChunkPos, Map<BlockPos, FakeSign>> chunks = new HashMap<>();

        @Override public BlockState getBlockState(BlockPos pos) {
            return supports.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }

        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public int getHeight() { return 384; }
        @Override public int getMinY() { return -64; }

        void sign(BlockPos pos, Direction facing, List<String> front, List<String> back) {
            chunks.computeIfAbsent(ChunkPos.containing(pos), ignored -> new HashMap<>())
                    .put(pos, new FakeSign(oak.setValue(WallSignBlock.FACING, facing), front, back));
        }

        void tick(PriceUnit unit) {
            tick(unit, PriceCurrency.DIAMONDS);
        }

        void tick(PriceUnit unit, PriceCurrency currency) {
            tickAt(CAMERA_BLOCK, unit, currency);
        }

        void tickAt(BlockPos camera, PriceUnit unit, PriceCurrency currency) {
            session.tick(world, camera, this::view, SignSearchWorldTest::inspect, names, unit, currency, ',');
        }

        void cycle() {
            for (int i = 0; i < 32; i++) {
                tick(PriceUnit.AUTO);
            }
        }

        SignSearchOffer.Label label(BlockPos pos) {
            return marker(pos).label();
        }

        SignSearchSession.Marker marker(BlockPos pos) {
            return session.snapshot(world).stream().filter(marker -> marker.pos().equals(pos))
                    .findFirst().orElseThrow(() -> new AssertionError("Missing marker " + pos));
        }

        private SignSearchSession.ChunkView view(ChunkPos pos) {
            var chunk = chunks.get(pos);
            return chunk == null ? null : new SignSearchSession.ChunkView(chunk, chunk.keySet(), p -> {
                var sign = chunk.get(p);
                if (sign == null) {
                    return null;
                }
                BlockPos barrel = SignSearchWorld.attachedBarrel(p, sign.state(), supports::get);
                var board = sign.state().getShape(EmptyBlockGetter.INSTANCE, p).bounds().move(p);
                return barrel == null ? null : new SignSearchSession.Candidate(barrel, board,
                        sign.front(), sign.back(), observations.getOrDefault(barrel, EMPTY));
            });
        }
    }

    private static void equal(Object expected, Object actual, String scenario) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(scenario + ": expected " + expected + ", got " + actual);
        }
    }

    private static void expect(boolean condition, String scenario) {
        if (!condition) {
            throw new AssertionError(scenario);
        }
    }
}
