const $ = id => document.getElementById(id);
const api = "/v1/exchange";
const login = "/v1/site-login";
const pendingKey = "ppltrades-spot-pilot-order";
let session = null, market = null, pairingUntil = 0, busy = false, loading = false;
let historyOwner = null;
let pending = null;
try {
  const saved = JSON.parse(sessionStorage.getItem(pendingKey));
  if (saved?.uuid && saved?.body) pending = { ...saved, uncertain: true };
} catch {}

function savePending(value) {
  pending = value;
  try {
    if (value) sessionStorage.setItem(pendingKey, JSON.stringify(value));
    else sessionStorage.removeItem(pendingKey);
  } catch {}
  controls();
}

function message(text) { $("notice").textContent = text; }
const date = new Intl.DateTimeFormat("ru", { hour: "2-digit", minute: "2-digit", second: "2-digit" });
const quantityFormat = new Intl.NumberFormat("ru");
function diamonds(units) {
  if (!Number.isSafeInteger(units) || units < 0) return "—";
  const n = BigInt(units);
  return `${quantityFormat.format(n / 100n)},${String(n % 100n).padStart(2, "0")}`;
}

function units(text, max) {
  const m = /^(\d+)(?:[,.](\d{1,2}))?$/.exec(text.trim());
  if (!m) throw Error("Введите число с не более чем двумя знаками после запятой.");
  const n = BigInt(m[1]) * 100n + BigInt((m[2] || "").padEnd(2, "0"));
  if (n <= 0n || n > BigInt(max)) throw Error("Число вне допустимого диапазона.");
  return Number(n);
}

async function request(path, body, account) {
  const headers = {};
  if (body !== undefined) headers["Content-Type"] = "application/json";
  if (account) {
    headers["X-Exchange-Account"] = account;
    headers["X-Exchange-Mode"] = "spot-pilot";
  }
  const response = await fetch(path, {
    credentials: "same-origin", cache: "no-store", headers,
    method: body === undefined ? "GET" : "POST",
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(8000),
  });
  let data;
  try { data = await response.json(); } catch {}
  if (!response.ok || !data) {
    const detail = data?.error ?? data?.detail;
    const error = Error(typeof detail === "string" ? detail : `Сервер не подтвердил запрос (${response.status}).`);
    error.status = response.ok ? 0 : response.status;
    throw error;
  }
  return data;
}

function rows(id, values, fields) {
  const result = values.map(value => {
    const tr = document.createElement("tr");
    for (const field of fields) tr.insertCell().textContent = field(value);
    return tr;
  });
  if (!result.length) {
    const tr = document.createElement("tr");
    const cell = tr.insertCell();
    cell.colSpan = fields.length;
    cell.textContent = "Пока пусто";
    result.push(tr);
  }
  $(id).replaceChildren(...result);
}

function controls() {
  const account = market?.account;
  const canTrade = account?.uuid === session?.uuid && account?.allowed && market?.spotPilot && !market.marginEnabled &&
    market?.exchangeEnabled && market.instrument.status === "active";
  $("submit-order").disabled = !canTrade || busy || Boolean(pending);
  $("pending").hidden = !pending;
  $("retry").disabled = !canTrade || busy || pending?.uuid !== session?.uuid;
  $("discard").disabled = busy;
  $("logout").disabled = busy;
  $("order-history").disabled = busy || !session;
  for (const button of $("orders").querySelectorAll("button")) button.disabled = busy || !market?.exchangeEnabled;
  $("signed-out").hidden = Boolean(session);
  $("signed-in").hidden = !session;
  $("trade").hidden = !session;
}

function render() {
  if (historyOwner !== session?.uuid) $("history").replaceChildren();
  $("identity").textContent = session ? `Minecraft: ${session.nickname} · ${session.uuid}` : "";
  const account = market?.account;
  const stock = account?.holdings.find(h => h.symbol === market.instrument.symbol);
  $("balances").textContent = account && account.uuid === session?.uuid
    ? `Доступно: ${diamonds(account.diamonds.available)} алм. · В резерве: ${
      diamonds(account.diamonds.reserved)} алм. · Акций: ${stock?.available ?? 0} (резерв: ${stock?.reserved ?? 0})`
    : "";
  $("market-status").textContent = !market ? "Загрузка данных…" : [
    !market.exchangeEnabled ? "Торги выключены." : market.instrument.status !== "active" ? "Торги по компании остановлены." : "",
    market.ticker?.last != null ? `Последняя цена: ${diamonds(market.ticker.last)} алм.` : "",
    account && !account.allowed ? "Вашего UUID пока нет в списке участников." : "",
  ].filter(Boolean).join(" ");
  const level = [x => diamonds(x.price), x => quantityFormat.format(x.quantity)];
  rows("bids", market?.book.bids ?? [], level);
  rows("asks", market?.book.asks ?? [], level);
  rows("trades", (market?.trades ?? []).slice(0, 15), [x => date.format(x.createdAt * 1000), ...level]);
  $("orders").replaceChildren(...(account?.uuid === session?.uuid ? account?.openOrders ?? [] : []).map(order => {
    const li = document.createElement("li");
    const cancel = document.createElement("button");
    cancel.type = "button";
    cancel.textContent = "Отменить";
    cancel.addEventListener("click", () => {
      if (busy) return;
      void perform(async () => {
        await request(`${api}/orders/${order.id}/cancel`, {}, account.uuid);
        message(`Заявка #${order.id} отменена или уже закрыта.`);
        await refresh();
      });
    });
    li.append(`#${order.id} · ${order.side === "buy" ? "Купить" : "Продать"} · Остаток ${
      order.remaining} · ${diamonds(order.price)} алм./акция`, cancel);
    return li;
  }));
  controls();
}

async function refresh() {
  if (loading || document.hidden || !$("instrument").value) return;
  const symbol = $("instrument").value;
  loading = true;
  try {
    const data = await request(`${api}/market?symbol=${encodeURIComponent(symbol)}&depth=10`);
    if (symbol === $("instrument").value) {
      if (data.account && data.account.uuid !== session?.uuid) {
        session = (await request(`${login}/session`)).account;
      }
      market = data;
      render();
    }
  } catch (error) {
    market = null; // stale balances cannot authorize a click
    if (error.status === 401) session = (await request(`${login}/session`)).account;
    render();
    throw error;
  } finally { loading = false; }
}

async function perform(action) {
  if (busy) return;
  busy = true;
  controls();
  try { await action(); }
  catch (error) { message(error.message || "Не удалось связаться с сервером."); }
  finally { busy = false; controls(); }
}

function finishPairing() {
  pairingUntil = 0;
  $("pairing-command").hidden = true;
  $("pairing-command").textContent = "";
}

async function tick() {
  if (busy || document.hidden) return;
  if (pairingUntil) {
    if (Date.now() >= pairingUntil) {
      finishPairing();
      message("Команда истекла. Запросите новую.");
    } else {
      const state = await request(`${login}/status`, {});
      if (state.status !== "pending") {
        session = state.account ?? null;
        finishPairing();
        render();
        message(session ? "Вход подтверждён." : "Вход не подтверждён.");
      }
      return;
    }
  }
  await refresh();
}

$("pairing").addEventListener("submit", event => {
  event.preventDefault();
  void perform(async () => {
    const res = await request(`${login}/start`, { nickname: $("nickname").value.trim() });
    pairingUntil = res.expiresAt * 1000;
    $("pairing-command").textContent = `Для официального сайта: /ppltrades login ${res.code}. На тестовом сервере используйте вход через Minecraft-код.`;
    $("pairing-command").hidden = false;
  });
});
$("mc-login").addEventListener("submit", event => {
  event.preventDefault();
  void perform(async () => {
    await request(`${login}/mc-code`, { code: $("mc-code").value.trim() });
    $("mc-code").value = "";
    session = (await request(`${login}/session`)).account;
    finishPairing();
    render();
    await refresh();
  });
});
$("logout").addEventListener("click", () => void perform(async () => {
  await request(`${login}/logout`, {});
  session = market = null;
  finishPairing();
  render();
}));
$("order-history").addEventListener("click", () => void perform(async () => {
  const owner = session?.uuid;
  $("history").replaceChildren();
  if (!owner) return;
  const data = await request(`${api}/orders?limit=10`, undefined, owner);
  if (session?.uuid !== owner) return;
  historyOwner = owner;
  const statuses = { open: "открыта", filled: "исполнена", cancelled: "закрыта" };
  const items = data.orders.map(order => {
    const li = document.createElement("li");
    li.textContent = `#${order.id} · ${order.symbol} · ${order.side === "buy" ? "покупка" : "продажа"} · ${
      statuses[order.status] ?? order.status} · ${order.quantity - order.remaining} из ${order.quantity}`;
    return li;
  });
  if (!items.length) {
    const li = document.createElement("li");
    li.textContent = "Заявок пока нет.";
    items.push(li);
  }
  $("history").replaceChildren(...items);
}));

$("instrument").addEventListener("change", () => {
  market = null;
  $("price").value = "";
  render();
  void refresh().catch(error => message(error.message));
});
$("type").addEventListener("change", () => {
  const limit = $("type").value === "limit";
  $("price-field").hidden = $("price").disabled = !limit;
  $("slippage-field").hidden = $("slippage").disabled = limit;
});

async function sendOrder() {
  const ticket = pending;
  if (!ticket || ticket.uuid !== session?.uuid) return;
  let result;
  try {
    result = await request(`${api}/orders`, ticket.body, ticket.uuid);
  } catch (error) {
    // A definite validation rejection is safe to clear only on the first attempt.
    // A retry can hit a rate limit or another precondition after an earlier commit.
    if (!ticket.uncertain && [400, 403, 409, 422].includes(error.status)) savePending(null);
    else savePending({ ...ticket, uncertain: true });
    throw error;
  }
  savePending(null);
  const order = result.order;
  const statuses = { open: "открыта", filled: "исполнена", cancelled: "закрыта" };
  message(`Заявка #${order.id}: ${statuses[order.status] ?? order.status}. Исполнено ${
    order.quantity - order.remaining} из ${order.quantity} акций.`);
  await refresh();
}

$("order").addEventListener("submit", event => {
  event.preventDefault();
  if ($("submit-order").disabled) return;
  void perform(async () => {
    const quantity = Number($("quantity").value);
    if (!Number.isSafeInteger(quantity) || quantity <= 0 || quantity > market.instrument.maxQty) {
      throw Error("Проверьте количество акций.");
    }
    const symbol = market.instrument.symbol, side = $("side").value, type = $("type").value;
    const body = { clientOrderId: crypto.randomUUID(), symbol, side, type, quantity };
    if (type === "limit") body.price = units($("price").value, 1_000_000_000);
    else body.maxSlippageBps = units($("slippage").value, 500);
    const condition = type === "limit" ? `по лимиту ${diamonds(body.price)} алм./акция` :
      `по рынку, допуск ${diamonds(body.maxSlippageBps)}%`;
    if (!confirm(`${session.nickname}: ${side === "buy" ? "купить" : "продать"} ${quantity} акций ${symbol} ${condition}? Реальные алмазы, возможна комиссия.`)) return;
    savePending({ uuid: session.uuid, body, uncertain: false });
    await sendOrder();
  });
});
$("retry").addEventListener("click", () => void perform(sendOrder));
$("discard").addEventListener("click", () => {
  if (confirm("Убрать сохранённый запрос? Это не отменит заявку, если сервер её уже принял.")) savePending(null);
});

async function start() {
  const data = await request(`${api}/instruments`);
  if (!data.spotPilot || data.unitsPerDiamond !== 100) throw Error("Это не сервер закрытого спот-теста.");
  $("mc-login").hidden = $("mc-instructions").hidden = !data.minecraftCodeServer;
  if (data.minecraftCodeServer) {
    $("mc-instructions").textContent = `В Minecraft подключитесь к ${data.minecraftCodeServer}. Сервер покажет одноразовый код входа.`;
  }
  $("instrument").replaceChildren(...data.instruments.map(i => new Option(`${i.name} (${i.symbol})`, i.symbol)));
  $("instrument").disabled = !data.instruments.length;
  session = (await request(`${login}/session`)).account;
  render();
  window.setInterval(() => void tick().catch(error => message(error.message)), 5000);
  await refresh();
}
void start().catch(error => { render(); message(error.message); });
