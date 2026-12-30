package ru.sink_q.ppltrades.sign;

import ru.sink_q.ppltrades.sign.PriceAdvisor.Lot;
import ru.sink_q.ppltrades.sign.SignOfferParser.Currency;
import ru.sink_q.ppltrades.sign.SignOfferParser.Form;
import ru.sink_q.ppltrades.sign.SignOfferParser.Offer;
import ru.sink_q.ppltrades.sign.SignOfferParser.Unit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Разбор цен, поиск товара и рекомендации на табличках, взятых с /v1/listings. */
public final class SignHintLogicTest {
    public static void main(String[] args) {
        parser();
        rental();
        coOwners();
        names();
        advisor();
        lint();
        System.out.println("SignHintLogicTest: OK");
    }

    private static void rental() {
        for (var sign : List.of(
                List.of("губки аренда", "1 губка", "1 час = 1 алм", "CyHDooochok"),
                List.of("Элитры", "аренда 1 алм 1 час"),
                List.of("Элитры", "1 час 1 алм"),
                List.of("Трезубец", "1 алм / час"),
                List.of("Прокат элитр", "5 алм"),
                List.of("Маяк", "3 аб в сутки"))) {
            check(SignOfferParser.isRental(sign) && SignOfferParser.parse(sign) == null, "rental is not a sale: " + sign);
        }
        for (var sign : List.of(
                List.of("Часы", "1 шт - 2 алм"),
                List.of("Удача/Шёлк", "1 шт - 3 алм", "", "VidLex"),
                List.of("редстоун", "1 ст - 1 алм"),
                List.of("Ночное зрение", "8 мин", "2 алм"))) {
            check(!SignOfferParser.isRental(sign) && SignOfferParser.parse(sign) != null, "sale stays a sale: " + sign);
        }
    }

    private static void coOwners() {
        equal(List.of("snrGID", "GIDCORP"), SignNicks.parse("snrGID & GIDCORP"), "two owners joined by &");
        equal(List.of("Silphy08"), SignNicks.parse("☀ Silphy08 ☀"), "decorated single nick");
        equal(List.of("APCHItik", "c48wx"), SignNicks.parse("APCHItik/c48wx"), "two owners joined by slash");
        equal(List.of("motherSatoru"), SignNicks.parse("motherSatoru._"), "punctuation inside the nick line");
        check(SignNicks.parse("Арт за 5").isEmpty() && SignNicks.parse("1 шт. - 32 алм").isEmpty()
                && SignNicks.parse("a.b.c").isEmpty() && SignNicks.parse("Steve.Alex").isEmpty(),
                "punctuated text with several words is not a nick");
        check(SignNicks.parse("100 алм").isEmpty() && SignNicks.parse("64шт - 1АЛМ").isEmpty()
                && SignNicks.parse("5 / 10").isEmpty() && SignNicks.parse("Золотая морковь").isEmpty(),
                "price and name lines are not owners");
        var lines = List.of("ЗОЛОТАЯ МОРКОВЬ", "64шт - 1АЛМ", "snrGID & GIDCORP");
        var offer = SignOfferParser.parse(lines);
        check(offer != null && offer.line() == 1 && offer.quantity() == 64 && offer.price() == 1,
                "price line of the co-owned sign is parsed");
        equal(2, SignLint.parts(lines, offer, null).nickLine(), "owner line of the co-owned sign");
        check(SignNicks.includes("snrGID & GIDCORP", "gidcorp") && SignNicks.includes("snrGID & GIDCORP", "snrGID"),
                "either co-owner counts as the seller");
        check(SignNicks.signedBy(lines, "gidcorp") && SignNicks.signedBy(lines, "snrGID"),
                "shop marks accept either co-owner");
        var changedOwner = List.of("Stone", "1 ст - 3 алм", "OtherPlayer");
        check(SignNicks.signedBy(changedOwner, "OtherPlayer") && !SignNicks.signedBy(changedOwner, "Stone"),
                "the item heading cannot be used as the owner");
        check(!SignNicks.signedBy(List.of("Item", "Stone"), "Stone"), "ownership requires a seller line after a price");
    }

    // --- строка цены ------------------------------------------------------------------------------

    private static void parser() {
        var partial = "Скидка: 1 шт - 40 алм / сегодня";
        var parsed = SignOfferParser.parse(List.of(partial));
        equal("Скидка: 1 шт - 35 алм / сегодня", SignHintPanel.replaceOffer(partial, parsed, "1 шт - 35 алм"),
                "price replacement preserves text surrounding the offer");
        check(SignHintPanel.blankSign(new String[]{"", " ", "", ""})
                        && !SignHintPanel.blankSign(new String[]{"", "", "Цена по договорённости", ""}),
                "whole-sign fill is available only when there is no existing text");
        offer(List.of("Незеритовый", "слиток", "1 шт. - 32 алм", "fxshame"), 2, 1, Unit.PIECE, 32, Currency.DIAMOND, Form.FULL);
        offer(List.of("Глубинносланцев", "угольная руда", "1 шт. - 1 а.б.", "_BuboBubo_"), 2, 1, Unit.PIECE, 1,
                Currency.BLOCK, Form.FULL);
        offer(List.of("Незерит", "1ШТ - 42 алм", "", "Nedsy"), 1, 1, Unit.PIECE, 42, Currency.DIAMOND, Form.FULL);
        offer(List.of("Незерит", "Незеритовый", "42алм/шт.", "MrCubicko"), 2, 1, Unit.PIECE, 42, Currency.DIAMOND, Form.FULL);
        offer(List.of("Незерит слитки", "1шт = 50алм", "", "Fairakey"), 1, 1, Unit.PIECE, 50, Currency.DIAMOND, Form.FULL);
        offer(List.of("Незеритовый", "Слиток", "1шт - 6аб", "Gus_ik"), 2, 1, Unit.PIECE, 6, Currency.BLOCK, Form.FULL);
        offer(List.of("Аметистовые ", "блоки", "1.5 ст - 1 алмаз", "Koromyslo1380"), 2, 1.5, Unit.STACK, 1, Currency.DIAMOND, Form.FULL);
        offer(List.of("кальцит", "2,5 ст - 1 алм", "", ""), 1, 2.5, Unit.STACK, 1, Currency.DIAMOND, Form.FULL);
        offer(List.of("Костный блок", "1 стак = 3 алм", "Synthonic_", ""), 1, 1, Unit.STACK, 3, Currency.DIAMOND, Form.FULL);
        offer(List.of("Бревно", "1стк-2алм", "Perry_Plat_", ""), 1, 1, Unit.STACK, 2, Currency.DIAMOND, Form.FULL);
        offer(List.of("Камень", "2 cт - 2 алм", "Kavoshn1k", ""), 1, 2, Unit.STACK, 2, Currency.DIAMOND, Form.FULL); // латинская «c»
        offer(List.of("Кварц", "2 слота - 1 алм", "PepeGwin", ""), 1, 2, Unit.SLOT, 1, Currency.DIAMOND, Form.FULL);
        offer(List.of("Починка", "2 алм - 1 шт", "Qusst", ""), 1, 1, Unit.PIECE, 2, Currency.DIAMOND, Form.FULL);
        offer(List.of("Починка", "", "1 алм", "Fangerr"), 2, 1, Unit.PIECE, 1, Currency.DIAMOND, Form.NO_QUANTITY);
        offer(List.of("кол. сланец", "4 ст. 1 алмаз", "Gentelmanski", ""), 1, 4, Unit.STACK, 1, Currency.DIAMOND, Form.FULL);
        offer(List.of("тростник", "стак = 2 алмаза", "ilia_pet41", ""), 1, 1, Unit.STACK, 2, Currency.DIAMOND, Form.FULL);
        offer(List.of("=====", "лазурит 1сл-1ал", "zicrol", ""), 1, 1, Unit.SLOT, 1, Currency.DIAMOND, Form.FULL);
        offer(List.of("Топ кирки", "16 алмазов/шт", "Alexoff35", ""), 1, 1, Unit.PIECE, 16, Currency.DIAMOND, Form.FULL);
        offer(List.of("ОБСИДИАН", "32 шт — 5 алм", "yellow_M1r", ""), 1, 32, Unit.PIECE, 5, Currency.DIAMOND, Form.FULL);
        offer(List.of("Кирка", "1шт - 2 АБ/18алм", "Silphy08", ""), 1, 1, Unit.PIECE, 2, Currency.BLOCK, Form.FULL);
        offer(List.of("Обсидиан", "16шт - 2", "", ""), 1, 16, Unit.PIECE, 2, Currency.DIAMOND, Form.NO_CURRENCY);
        offer(List.of("Сахарный", "трост.", "64 шт - 1 алм", "K0T0F3Y"), 2, 64, Unit.PIECE, 1, Currency.DIAMOND, Form.FULL);
        offer(List.of("Золотая морковь", "64 штук - 3 алм", "", ""), 1, 64, Unit.PIECE, 3, Currency.DIAMOND, Form.FULL);
        offer(List.of("Редстоун", "64 - 1 алмаз", "Ry3ex", ""), 1, 64, Unit.PIECE, 1, Currency.DIAMOND, Form.FULL);
        check(SignOfferParser.parse(List.of("Незеритовый", "слиток", "", "")) == null, "no price line");
        for (String invalid : List.of("0 шт - 2 алм", "-1 шт - 2 алм", "1 шт - -2 алм",
                "1 шт --2 алм", "-2 алм за 1 шт", "1 шт = −2 алм", "0 - 2 алм")) {
            var lines = List.of("Stone", invalid);
            var result = SignOfferParser.inspect(lines);
            check(result.malformed() && result.first() != null && result.offers().isEmpty()
                    && SignOfferParser.parse(lines) == null, "no valid price can be extracted from " + invalid);
        }
        offer(List.of("Камень", "1 шт -- 2 алм"), 1, 1, Unit.PIECE, 2, Currency.DIAMOND, Form.FULL);
        offer(List.of("Камень", "1 шт -> 2 алм"), 1, 1, Unit.PIECE, 2, Currency.DIAMOND, Form.FULL);

        Offer half = SignOfferParser.parse(List.of("Тростник", "64 шт - 1.5 алм", "", ""));
        check(half != null && !half.wholePrice(), "half diamond is not a valid price");
        equal(-1, half.tradePackSize(64, null), "fractional diamonds cannot be used for a deal comparison");
        equal(-1, SignOfferParser.parse(List.of("1 шт - 3")).tradePackSize(64, null), "missing currency cannot be used for a deal");
        Offer stacks = SignOfferParser.parse(List.of("Сланец", "2.5 ст - 1 алм", "", ""));
        equal(160, stacks.packSize(64, null), "2.5 stacks");
        equal(16, SignOfferParser.parse(List.of("Перлы", "1 ст - 3 алм")).packSize(16, null), "stack of 16");
        equal(8, SignOfferParser.parse(List.of("Грибосвет", "1 слот - 1 алмаз")).packSize(64, 8), "slot of 8");
        equal(18.0, SignOfferParser.parse(List.of("x", "1 шт - 2 аб")).priceDiamonds(), "blocks are 9 diamonds");
    }

    private static void offer(List<String> lines, int line, double qty, Unit unit, double price, Currency cur, Form form) {
        Offer o = SignOfferParser.parse(lines);
        String ctx = String.join(" / ", lines);
        check(o != null, "parsed: " + ctx);
        equal(line, o.line(), "line: " + ctx);
        equal(qty, o.quantity(), "qty: " + ctx);
        equal(unit, o.unit(), "unit: " + ctx);
        equal(price, o.price(), "price: " + ctx);
        equal(cur, o.currency(), "currency: " + ctx);
        equal(form, o.form(), "form: " + ctx);
    }

    // --- название товара --------------------------------------------------------------------------

    private static void names() {
        equal("pigstep", SignNames.discSongId("item.minecraft.music_disc_pigstep"), "music disc song id");
        check(SignNames.discSongId("item.minecraft.stone") == null, "non-disc has no song id");
        equal("Pigstep", SignNames.songTitle("Lena Raine - Pigstep"), "record song title omits author");
        equal("Creator Music Box", SignNames.songTitle("Mojang Studios — Creator Music Box"),
                "record song title handles an em dash");

        ItemNameIndex index = new ItemNameIndex(Map.ofEntries(
                Map.entry("netherite_ingot", List.of("Незеритовый слиток", "Netherite Ingot", "незерит")),
                Map.entry("netherite_block", List.of("Незеритовый блок", "Block of Netherite", "незеритовый бл")),
                Map.entry("netherite_scrap", List.of("Незеритовый лом", "Netherite Scrap")),
                Map.entry("amethyst_block", List.of("Аметистовый блок", "Block of Amethyst")),
                Map.entry("amethyst_shard", List.of("Осколок аметиста", "Amethyst Shard")),
                Map.entry("cobbled_deepslate", List.of("Колотый глубинный сланец", "Cobbled Deepslate", "колотый сланец")),
                Map.entry("deepslate", List.of("Глубинный сланец", "Deepslate")),
                Map.entry("redstone", List.of("Редстоун", "Redstone Dust", "редстоун пыль")),
                Map.entry("redstone_block", List.of("Блок редстоуна", "Block of Redstone", "редстоун блок")),
                Map.entry("golden_carrot", List.of("Золотая морковь", "Golden Carrot")),
                Map.entry("carrot", List.of("Морковь", "Carrot")),
                Map.entry("enchanted_book@mending=1", List.of("Починка", "книга починка", "Mending")),
                Map.entry("enchanted_book@silk_touch=1", List.of("Шёлковое касание", "шелк")),
                Map.entry("diamond_pickaxe", List.of("Алмазная кирка", "кирка")),
                Map.entry("totem_of_undying", List.of("Тотем бессмертия", "Totem of Undying", "тотемы"))));
        top(index, "незерит", "netherite_ingot");
        equal("netherite_block", index.search("Незеритовый бл Незерит", false, null, 2).getFirst().key(),
                "the truncated block title beats the ingot slang");
        equal("netherite_ingot", index.search("Незерит", false, null, 2).getFirst().key(),
                "bare netherite remains ingot slang");
        equal("netherite_ingot", index.search("Незеритовый слиток", false, null, 2).getFirst().key(),
                "a fully named ingot stays an ingot");
        top(index, "Незеритовые слитки", "netherite_ingot");
        top(index, "незеритовый сл", "netherite_ingot");
        top(index, "Незеритовый блок", "netherite_block");
        top(index, "Аметистовые блоки", "amethyst_block");
        top(index, "кол. глуб. сланец", "cobbled_deepslate");
        top(index, "Колотый глубин- ный сланец", "cobbled_deepslate");
        top(index, "Редстоун Блоки", "redstone_block");
        top(index, "редстоун-пыль", "redstone");
        top(index, "Золотая Морковь", "golden_carrot");
        top(index, "Починка", "enchanted_book@mending=1");
        top(index, "Тотемы", "totem_of_undying");
        top(index, "шелк", "enchanted_book@silk_touch=1");
        equal("diamond_pickaxe", index.search("Кирки на удачу/шелк/шёлк", false, null, 3).getFirst().key(),
                "a pickaxe with enchantments is not a book");
        top(index, "незиритовый слиток", "netherite_ingot"); // опечатка
        check(index.search("абвгд", false, null, 3).isEmpty()
                || index.search("абвгд", false, null, 3).getFirst().score() < 0.45, "garbage is not confident");
    }

    private static void top(ItemNameIndex index, String text, String expected) {
        var found = index.search(text, true, null, 3);
        check(!found.isEmpty(), "no match for " + text);
        equal(expected, found.getFirst().key(), "best match for «" + text + "»: " + found);
        check(found.getFirst().score() >= 0.55, "confident match for «" + text + "»: " + found);
    }

    // --- рекомендация -----------------------------------------------------------------------------

    private static void advisor() {
        var marketData = new SignMarket.Data();
        var pos = new net.minecraft.core.BlockPos(1, 64, 2);
        long now = System.currentTimeMillis() / 1000;
        marketData.listings = List.of(
                new SignMarket.Listing(3, 64, now, "Seller1", "abc", "minecraft:overworld", 1, 64, 2, 1),
                new SignMarket.Listing(3, 64, now, "Seller2", "def", "minecraft:overworld", 1, 64, 2, 1));
        var scopedLots = SignMarket.lots(marketData, pos, "abc", "minecraft:overworld");
        check(scopedLots.getFirst().sameBarrel() && !scopedLots.getLast().sameBarrel(),
                "A competitor at identical coordinates in another world is not the player's barrel");
        // незеритовые слитки из реальных лотов: 32, 39, 40, 41, 42, 42, 45, 48, 48, 48, 50, 54
        List<Lot> lots = new ArrayList<>();
        for (double p : new double[]{32, 39, 40, 41, 42, 42, 45, 48, 48, 48, 50, 54}) {
            lots.add(new Lot(p, 4, 3600, "seller" + (int) p, false));
        }
        lots.add(new Lot(20, 5, 3600, "Me", false));            // свой лот не конкурент
        lots.add(new Lot(10, 5, 10 * 86_400, "old", false));    // давно не видели
        lots.add(new Lot(5, 5, 60, "here", true));              // эта же бочка
        lots.add(new Lot(3, 0, 60, "soldOut", false));          // всё раскупили — не конкурент
        lots.add(new Lot(2, 10, 60, "short", false, 16));       // меньше одной партии «16 шт» — купить нельзя
        var anchors = PriceAdvisor.anchors(new PriceAdvisor.Market(lots, 40.0, 0.0), "me");
        check(anchors != null, "anchors");
        equal(12, anchors.active().size(), "only active competitors");
        // покупают самое дешёвое: оптимально — чуть дешевле всех, а не «по медиане»
        check(anchors.optimal() < 32 && anchors.optimal() > 30, "optimal undercuts the cheapest seller: " + anchors);
        check(anchors.fast() < 24 && anchors.fast() >= 16, "fast is real dumping, not below half the market: " + anchors);
        check(anchors.max() > 32 && anchors.max() < 45, "max is between the cheapest and the median: " + anchors);
        equal("1 шт - 31 алм", PriceAdvisor.signLine(PriceSlider.quote(anchors, PriceAdvisor.OPTIMAL_AT, 64, null, 0), 64),
                "optimal netherite");
        var at42 = PriceAdvisor.position(anchors, 42, 40.0);
        equal(4, at42.aheadSellers(), "four sellers are cheaper than 42");
        equal(16, at42.aheadItems(), "their items are sold first");
        equal(PriceAdvisor.Speed.MEDIUM, at42.speed(), "42 waits in the queue");
        check(Math.abs(PriceAdvisor.priceAt(anchors, PriceAdvisor.OPTIMAL_AT) - anchors.optimal()) < 1e-9, "slider anchor");
        check(PriceAdvisor.priceAt(anchors, 0.3) < PriceAdvisor.priceAt(anchors, 0.7), "slider is monotonic");
        check(Math.abs(PriceAdvisor.sliderOf(anchors, anchors.max()) - PriceAdvisor.MAX_AT) < 1e-9, "inverse");

        var fastQuote = PriceAdvisor.snap(anchors.fast(), 64, 1, anchors.cheapest());
        check(fastQuote.unit() < 32, "fast quote undercuts the cheapest: " + fastQuote);
        equal(PriceAdvisor.Speed.FASTEST, PriceAdvisor.position(anchors, fastQuote.unit(), 40.0).speed(), "fastest");
        equal(PriceAdvisor.Speed.VERY_SLOW, PriceAdvisor.position(anchors, 60, 40.0).speed(), "too expensive");

        // то, как реально покупают: дорогое — поштучно, дешёвое — маленькой партией за 1–3 алмаза
        equal("1 шт - 5 алм", PriceAdvisor.signLine(PriceAdvisor.snap(4.9, 64, null, null), 64), "ender chest");
        equal("1 шт - 5 алм", PriceAdvisor.signLine(PriceAdvisor.snap(4.9, 64, null, null, 3), 64), "only 3 in barrel");
        equal("2 шт - 3 алм", PriceAdvisor.signLine(PriceAdvisor.snap(1.45, 64, null, null), 64), "1.45 per piece");
        equal("3 шт - 1 алм", PriceAdvisor.signLine(PriceAdvisor.snap(1.0 / 3, 1, null, null), 1), "totems");
        equal("3 ст - 1 алм", PriceAdvisor.signLine(PriceAdvisor.snap(0.0049, 64, null, null), 64), "deepslate");
        // у конкурентов принято «1 ст - 3 алм» — пишем так же, а не «21 шт - 1 алм»
        equal("1 ст - 3 алм", PriceAdvisor.signLine(PriceAdvisor.snap(3.0 / 64, 64, null, null, 0, 64), 64), "market pack");
        // золотая морковь с реального рынка: 16/32/64 шт, большинство по 6–8 алм/ст и демпинг по 1–3 алм/ст
        List<Lot> carrots = new ArrayList<>();
        double[][] market = {{1, 64}, {2, 64}, {2, 64}, {2, 64}, {2, 64}, {3, 64}, {3, 64}, {3, 64}, {4, 16}, {5.33, 24},
                {6, 32}, {6, 32}, {6, 32}, {6, 32}, {6, 32}, {6, 32}, {6, 32}, {6, 32}, {6, 32},
                {8, 16}, {8, 16}, {8, 16}, {8, 32}, {8, 16}, {8, 16}, {8, 16}, {8, 32}, {8, 16}, {8, 32}, {8, 16},
                {8, 16}, {8, 32}, {8, 16}, {8, 16}, {8, 16}, {8, 16}, {9, 64}, {10, 32}, {12, 16}};
        for (double[] m : market) {
            carrots.add(new Lot(m[0] / 64, 432, 3600, null, false, (int) m[1]));
        }
        var carrot = PriceAdvisor.anchors(new PriceAdvisor.Market(carrots, 8.0 / 64, null), null);
        equal(8, carrot.outliers(), "dumping lots ignored");
        // самый дешёвый нормальный продавец — «16 шт - 1 алм»; встаём перед ним, а не за ним
        equal("20 шт - 1 алм", PriceAdvisor.signLine(PriceSlider.quote(carrot, PriceAdvisor.OPTIMAL_AT, 64, null, 0), 64),
                "carrots undercut the cheapest normal seller");
        check(!PriceAdvisor.signLine(PriceSlider.quote(carrot, PriceAdvisor.FAST_AT, 64, null, 0), 64).equals("1 ст - 1 алм"),
                "fast is not the dumping price");
        // тотемы: рынок пополам — 10 лотов по 1 алм и 9 по «3 шт - 1 алм»; половина рынка не выброс
        List<Lot> totems = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            totems.add(new Lot(1, 20, 3600, null, false, 1));
        }
        for (int i = 0; i < 9; i++) {
            totems.add(new Lot(1.0 / 3, 20, 3600, null, false, 3));
        }
        totems.add(new Lot(72, 1, 3600, null, false, 1));
        var totem = PriceAdvisor.anchors(new PriceAdvisor.Market(totems, null, null), null);
        equal(1, totem.outliers(), "only the 72-diamond totem is an outlier");
        equal("4 шт - 1 алм", PriceAdvisor.signLine(PriceSlider.quote(totem, PriceAdvisor.FAST_AT, 1, null, 0), 1),
                "fast totems dump below «3 шт - 1 алм»");
        check(PriceSlider.quote(totem, PriceAdvisor.OPTIMAL_AT, 1, null, 0).unit() < 1.0 / 3,
                "optimal totems are first in the queue");
        // десять эндерсундуков «по цене одного» с ошибкой округления — нет
        check(PriceAdvisor.snap(4.9, 64, 10, null).pack() == 1, "a bad player pack is not kept for expensive items");
        // дешёвые блоки: 2 стака за алмаз
        var cheap = PriceAdvisor.snap(1.0 / 128, 64, null, null);
        equal("2 ст - 1 алм", PriceAdvisor.signLine(cheap, 64), "cheap blocks");
        equal("1 шт - 40 алм", PriceAdvisor.signLine(PriceAdvisor.snap(40, 64, null, null), 64), "expensive");
        equal("1 шт - 2 аб", PriceAdvisor.signLine(PriceAdvisor.snap(18, 1, null, null), 1), "blocks");
        var mixed = ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency.MIXED;
        equal("20 аб", PriceAdvisor.priceText(180, mixed), "180 diamonds as blocks");
        equal("1 аб", PriceAdvisor.priceText(9, mixed), "one block with block currency");
        equal("9 алм", PriceAdvisor.priceText(9, ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency.DIAMONDS), "one block stays diamonds");
        equal("20 алм", PriceAdvisor.priceText(20, mixed), "signs cannot hold a mixed amount");
        equal(171, PriceAdvisor.toBlocks(new PriceAdvisor.Quote(1, 175), null, mixed).price(), "175 rounds to 19 blocks");
        equal(180, PriceAdvisor.toBlocks(new PriceAdvisor.Quote(1, 177), null, mixed).price(), "177 rounds to 20 blocks");
        equal(171, PriceAdvisor.toBlocks(new PriceAdvisor.Quote(1, 177), 178.0, mixed).price(), "not behind the next competitor");
        equal(175, PriceAdvisor.toBlocks(new PriceAdvisor.Quote(1, 175), null,
                ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency.DIAMONDS).price(), "diamonds stay exact");
        equal(30, PriceAdvisor.toBlocks(new PriceAdvisor.Quote(1, 30), null, mixed).price(), "cheap prices stay exact");
        // партия игрока сохраняется
        equal(new PriceAdvisor.Quote(64, 3), PriceAdvisor.snap(3.1 / 64, 64, 64, null), "keep player's pack");
        equal("1.5 ст - 1 алм", PriceAdvisor.signLine(new PriceAdvisor.Quote(96, 1), 64), "half stacks");

        // без лотов — по недельной медиане
        var byStats = PriceAdvisor.anchors(new PriceAdvisor.Market(List.of(), 10.0, null), null);
        check(byStats != null && byStats.optimal() < 10 && byStats.max() > 10, "stats only: " + byStats);
        check(PriceAdvisor.anchors(new PriceAdvisor.Market(List.of(), null, null), null) == null, "no data");
    }

    // --- замечания --------------------------------------------------------------------------------

    private static void lint() {
        var lines = List.of("Незеритовый", "слиток", "1 шт - 40 алм", "Steve");
        var offer = SignOfferParser.parse(lines);
        var parts = SignLint.parts(lines, offer, "Steve");
        equal("Незеритовый слиток", parts.name(), "name lines");
        equal(3, parts.nickLine(), "nick");
        var clean = SignLint.check(input(lines, offer, parts, "netherite_ingot", 40.0, false));
        check(clean.isEmpty(), "clean sign has no issues: " + clean);

        var noPrice = List.of("Незеритовый", "слиток", "", "");
        var p2 = SignLint.parts(noPrice, null, "Steve");
        equal(-1, p2.nickLine(), "no nick");
        var issues = SignLint.check(input(noPrice, null, p2, "netherite_ingot", 40.0, false));
        check(has(issues, "ppltrades.sign.issue.no_price.example"), "missing price: " + issues);
        check(has(issues, "ppltrades.sign.issue.no_nick"), "missing nick: " + issues);
        equal(SignLint.Severity.ERROR, issues.getFirst().severity(), "errors first");

        var typo = List.of("Незерит", "1 ст - 40 алм", "Steve", "");
        var o3 = SignOfferParser.parse(typo);
        var i3 = SignLint.check(input(typo, o3, SignLint.parts(typo, o3, "Steve"), "netherite_ingot", 40.0, false));
        check(has(i3, "ppltrades.sign.issue.too_cheap"), "40 per stack is far below market: " + i3);

        var colored = SignLint.check(input(lines, offer, parts, "netherite_ingot", 40.0, true));
        check(has(colored, "ppltrades.sign.issue.formatting"), "formatting codes");

        var decorated = List.of("Бутылочки", "опыта", "16шт - 2алм", "✦Fogi_night✦");
        var o4 = SignOfferParser.parse(decorated);
        equal(3, SignLint.parts(decorated, o4, null).nickLine(), "decorated nick");

        brief(clean, issues, colored);
    }

    // --- краткий вид подсказки --------------------------------------------------------------------

    private static void brief(List<SignLint.Issue> clean, List<SignLint.Issue> noPrice, List<SignLint.Issue> colored) {
        check(SignLint.brief(clean, false, SignLint.BRIEF_MAX).isEmpty(), "a fine sign shows no issue pills");
        check(SignLint.brief(noPrice, true, SignLint.BRIEF_MAX).isEmpty(),
                "a blank sign shows no issue pills: the fill button covers it");
        var shown = SignLint.brief(noPrice, false, SignLint.BRIEF_MAX);
        equal(2, shown.size(), "missing price and nick: " + shown);
        check(has(shown, "ppltrades.sign.issue.no_price.example") && has(shown, "ppltrades.sign.issue.no_nick"),
                "missing price and nick are both essential: " + shown);

        var many = List.of(
                new SignLint.Issue(SignLint.Severity.ERROR, "ppltrades.sign.issue.non_oak"),
                new SignLint.Issue(SignLint.Severity.ERROR, "ppltrades.sign.issue.formatting"),
                new SignLint.Issue(SignLint.Severity.WARNING, "ppltrades.sign.issue.no_currency"),
                new SignLint.Issue(SignLint.Severity.INFO, "ppltrades.sign.issue.no_nick"));
        var two = SignLint.brief(many, false, SignLint.BRIEF_MAX);
        equal(List.of("ppltrades.sign.issue.non_oak", "ppltrades.sign.issue.formatting"),
                two.stream().map(SignLint.Issue::key).toList(), "at most two pills, errors first");
        var infos = List.of(
                new SignLint.Issue(SignLint.Severity.INFO, "ppltrades.sign.issue.no_quantity"),
                new SignLint.Issue(SignLint.Severity.INFO, "ppltrades.sign.issue.slot"));
        check(SignLint.brief(infos, false, SignLint.BRIEF_MAX).isEmpty(), "hints are not shown in the brief view");
        check(has(SignLint.brief(colored, false, SignLint.BRIEF_MAX), "ppltrades.sign.issue.formatting"),
                "formatting codes are an essential problem");

        equal("ppltrades.sign.issue.no_price.short",
                SignLint.shortKey(new SignLint.Issue(SignLint.Severity.ERROR, "ppltrades.sign.issue.no_price.example", "x")),
                "example variant shares the short text");
        equal("ppltrades.sign.issue.no_nick.short",
                SignLint.shortKey(new SignLint.Issue(SignLint.Severity.INFO, "ppltrades.sign.issue.no_nick")), "short key");

        // каждое замечание, которое может попасть в краткий вид, имеет короткий текст в обоих языках
        String ru = resource("/assets/ppltrades/lang/ru_ru.json");
        String en = resource("/assets/ppltrades/lang/en_us.json");
        for (String key : List.of("non_oak", "formatting", "dye", "unknown_item", "forbidden", "currency_item",
                "barrel_mismatch", "no_price", "no_price.example", "no_currency", "fractional_price", "fractional_pack",
                "stack_unstackable", "price_cap", "too_expensive", "too_cheap", "no_nick")) {
            String shortKey = SignLint.shortKey(new SignLint.Issue(SignLint.Severity.ERROR, "ppltrades.sign.issue." + key));
            check(ru.contains("\"" + shortKey + "\"") && en.contains("\"" + shortKey + "\""), "missing " + shortKey);
        }

        // «Заполнить»: пустую табличку — если товар известен; начатую — если чего-то не хватает
        check(SignHintPanel.fillUseful(true, true, false, false, false), "blank sign with a known item");
        check(!SignHintPanel.fillUseful(true, false, false, false, false), "blank sign, unknown item: nothing to fill");
        check(!SignHintPanel.fillUseful(false, true, false, false, false), "complete sign: no fill button");
        check(SignHintPanel.fillUseful(false, true, false, true, false), "price missing");
        check(SignHintPanel.fillUseful(false, true, false, false, true), "nick missing");
        check(SignHintPanel.fillUseful(false, true, true, false, false), "name missing");
    }

    private static String resource(String path) {
        try (var in = SignHintLogicTest.class.getResourceAsStream(path)) {
            check(in != null, "resource " + path);
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    private static SignLint.Input input(List<String> lines, Offer offer, SignLint.Parts parts, String key,
                                        Double ref, boolean codes) {
        return new SignLint.Input(lines, offer, parts, key, true, "Незеритовый слиток", null, null, null, 64,
                ref, codes, false, false, false, "1 шт - 40 алм");
    }

    private static boolean has(List<SignLint.Issue> issues, String key) {
        return issues.stream().anyMatch(i -> i.key().equals(key));
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual);
        }
    }
}
