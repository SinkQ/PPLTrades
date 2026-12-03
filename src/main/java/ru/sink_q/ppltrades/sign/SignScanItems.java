package ru.sink_q.ppltrades.sign;

import java.util.List;

/**
 * Товар бочки по одному тексту табличек — для бочек, которые никто не открывал. Те же правила, что у панели
 * сделки: первая табличка с ценой, название без цены и ника, поиск по индексу названий. Без содержимого бочки
 * подтвердить догадку нечем, поэтому порог уверенности выше, а сервер ещё раз сверяет название.
 */
public final class SignScanItems {
    /** Выше, чем у панели сделки (0.55): там догадку подкрепляет содержимое бочки. */
    private static final double MIN_CONFIDENCE = 0.7;
    /** Две похожие догадки — не угадываем. */
    private static final double MIN_MARGIN = 0.08;

    private SignScanItems() {
    }

    /** @param key ключ цены ("redstone", "enchanted_book@mending=1") */
    public record Guess(String key, String item, String variant, int maxStack) {
    }

    /** Товар первой таблички с распознанной ценой или null. */
    public static Guess identify(List<List<String>> signs) {
        for (List<String> lines : signs) {
            SignOfferParser.Offer offer = SignOfferParser.parse(lines);
            if (offer == null) {
                continue;
            }
            String name = SignLint.parts(lines, offer, null).name();
            if (name.isEmpty()) {
                return null;
            }
            List<ItemNameIndex.Match> found = SignNames.index().search(name, false, SignNames::popularity, 2);
            if (found.isEmpty() || found.getFirst().score() < MIN_CONFIDENCE
                    || found.size() > 1 && found.getFirst().score() - found.get(1).score() < MIN_MARGIN) {
                return null;
            }
            String key = found.getFirst().key();
            if (SignLint.CURRENCY.contains(key) || SignNames.item(key) == null) {
                return null;
            }
            int at = key.indexOf('@');
            return new Guess(key, at < 0 ? key : key.substring(0, at), at < 0 ? "" : key.substring(at + 1),
                    SignNames.maxStack(key));
        }
        return null;
    }
}
