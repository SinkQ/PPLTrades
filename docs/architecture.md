# Карта кода PPLTrades

Клиентский мод под Fabric находится в [`src/main/java/ru/sink_q/ppltrades/`](../src/main/java/ru/sink_q/ppltrades/), серверное API на FastAPI и SQLite — в [`server/app/`](../server/app/). Клиент регистрирует обработчики через [`Ppltrades.onInitializeClient`](../src/main/java/ru/sink_q/ppltrades/Ppltrades.java), а маршруты сервера создаёт [`create_app`](../server/app/main.py). Сайт PPLTrades и конфигурация развёртывания находятся за пределами опубликованной части репозитория. [Правила исключения](../.gitignore)

## Где начинать работу

Клиентские задачи из последнего столбца объявлены в [`build.gradle`](../build.gradle). Пути к серверным тестам указаны относительно `server/`. Команды запуска собраны в [`AGENTS.md`](../AGENTS.md).

| Задача | Точки входа | Ближайшие проверки |
| --- | --- | --- |
| Поиск по предмету или команде | [`SignSearch`](../src/main/java/ru/sink_q/ppltrades/SignSearch.java) принимает ввод, [`SignSearchCommands`](../src/main/java/ru/sink_q/ppltrades/SignSearchCommands.java) выбирает обработчик команды, [`SignNames`](../src/main/java/ru/sink_q/ppltrades/sign/SignNames.java) строит индекс имён. | `testSignSearchCommands`, `testSignSearchMasks` |
| Результаты, HUD, подсветка и луч | [`SignSearchWorld`](../src/main/java/ru/sink_q/ppltrades/sign/SignSearchWorld.java) передаёт загруженные чанки в [`SignSearchSession`](../src/main/java/ru/sink_q/ppltrades/sign/SignSearchSession.java), которая ведёт поиск и считает лоты. [`SignSearchRenderer`](../src/main/java/ru/sink_q/ppltrades/sign/SignSearchRenderer.java) рисует метки, [`SignSearchHud`](../src/main/java/ru/sink_q/ppltrades/sign/SignSearchHud.java) показывает счётчики, [`TradeCategoryBeam`](../src/main/java/ru/sink_q/ppltrades/sign/TradeCategoryBeam.java) выбирает луч категории. | `testSignSearchWorld`, `testBarrelHudHighlight` |
| Цены в подсказке и карточка товара | [`TooltipHandler`](../src/main/java/ru/sink_q/ppltrades/TooltipHandler.java) формирует подсказку, [`ItemInfoScreen`](../src/main/java/ru/sink_q/ppltrades/ItemInfoScreen.java) показывает карточку, [`PriceApi`](../src/main/java/ru/sink_q/ppltrades/price/PriceApi.java) загружает цены, историю и лоты. | `testItemInfo`, `testPriceDisplay`, `testPriceStatsValidation`, `testSignListings` |
| Подсказка при редактировании таблички и оценка сделки | [`SignHints`](../src/main/java/ru/sink_q/ppltrades/sign/SignHints.java) регистрирует подсказку редактора, [`SignLint`](../src/main/java/ru/sink_q/ppltrades/sign/SignLint.java) проверяет формат, [`DealPanel`](../src/main/java/ru/sink_q/ppltrades/sign/DealPanel.java) показывает сравнение цены. При изменении формата табличек сверяйтесь и с серверным [`parser.py`](../server/app/parser.py). | `testSignHintLogic`, `testDealMath`, `tests/test_parser.py` |
| Сбор и отправка наблюдений | [`BarrelCollector`](../src/main/java/ru/sink_q/ppltrades/price/BarrelCollector.java) читает открытые бочки, [`SignScanner`](../src/main/java/ru/sink_q/ppltrades/price/SignScanner.java) сканирует таблички, [`PriceApi`](../src/main/java/ru/sink_q/ppltrades/price/PriceApi.java) координирует отправку, [`ReportOutbox`](../src/main/java/ru/sink_q/ppltrades/price/ReportOutbox.java) ведёт очереди. Серверный приём начинается в [`main.py`](../server/app/main.py). | `testObservationPipeline`, `testQueueJson`, `testApiTransport`, `tests/test_observation_delivery.py`, `tests/test_sign_scans.py` |
| Рыночные лоты и агрегаты | Маршруты `/v1/listings`, `/v1/prices` и `/v1/history` определены в [`main.py`](../server/app/main.py). Серверная логика рынка — в [`market.py`](../server/app/market.py), агрегация цен — в [`stats.py`](../server/app/stats.py), хранение — в [`db.py`](../server/app/db.py). | `tests/test_market.py`, `tests/test_stats.py`, `tests/test_api.py` |
| «Мои бочки» и уведомления | Клиентский экран и уведомления — в [`shop/`](../src/main/java/ru/sink_q/ppltrades/shop/), серверная логика магазина — в [`shop.py`](../server/app/shop.py). | `testShopStats`, `testShopNotifier`, `testShopPollPolicy`, `tests/test_shop_ingestion.py` |
| Litematica и подбор закупки | [`LitematicaPrices`](../src/main/java/ru/sink_q/ppltrades/compat/litematica/LitematicaPrices.java) подключает цены списка материалов. [`MaterialQuote`](../src/main/java/ru/sink_q/ppltrades/compat/litematica/MaterialQuote.java) оценивает закупку, [`CraftPurchasePlanner`](../src/main/java/ru/sink_q/ppltrades/compat/litematica/CraftPurchasePlanner.java) сравнивает покупку с крафтом. | `testMaterialQuote`, `testPurchasePlan`, `testCraftPurchasePlanner` |
| Настройки и интеграции | [`PpltradesConfig`](../src/main/java/ru/sink_q/ppltrades/PpltradesConfig.java) читает и сохраняет конфиг, [`ConfigDraft`](../src/main/java/ru/sink_q/ppltrades/compat/modmenu/ConfigDraft.java) связывает настройки с экраном **F7**. Модовые точки входа перечислены в [`fabric.mod.json`](../src/main/resources/fabric.mod.json), переводы находятся в [`lang/`](../src/main/resources/assets/ppltrades/lang/). | `testConfigScreenValues` |

## Поиск и отрисовка

Обработчик тика передаёт загруженные чанки в `SignSearchSession`. Сканер сохраняет ключи для продолжения работы на следующем тике и читает актуальное состояние чанка при обработке. Рендер получает опубликованный снимок результатов. Для проблем с видимостью начните с [`GameRendererMixin`](../src/main/java/ru/sink_q/ppltrades/mixin/GameRendererMixin.java). Он подключает отдельные проходы для подсветки в мире и экранных панелей.

Локальный поиск читает таблички и сведения о ранее осмотренных бочках из [`BarrelMemory`](../src/main/java/ru/sink_q/ppltrades/sign/BarrelMemory.java). Если бочку ещё не осматривали, поиск всё равно учитывает найденный лот. Для списка рыночных предложений сервер также различает лоты с известным остатком и предложения, для которых известна только табличка.

## Доставка наблюдений

```mermaid
flowchart LR
    Barrel["Открытая бочка<br/>BarrelCollector"] --> Outbox["Локальные очереди<br/>ReportOutbox"]
    Signs["Сканирование табличек<br/>SignScanner"] --> Outbox
    Outbox --> Client["Отправка<br/>PriceApi"]
    Client --> API["Маршруты приёма<br/>server/app/main.py"]
    API --> DB["SQLite<br/>Наблюдения, квитанции и состояние лотов"]
    API -->|Результат по каждой записи| Client
```

Форматы пакетов, порядок захвата, повторы и совместимость версий описаны в [протоколе доставки наблюдений](observation-delivery.md).
