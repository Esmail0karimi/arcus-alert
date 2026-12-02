const { onSchedule } = require("firebase-functions/v2/scheduler");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore, FieldValue } = require("firebase-admin/firestore");
const { getMessaging } = require("firebase-admin/messaging");
const { randomUUID } = require("node:crypto");

initializeApp();
const db = getFirestore();

/* ------------------------------------------------------------------ price sources */

// Binance/OKX (FreeTrading crypto symbols are stored as "EX:SYM", e.g. "BINANCE:BTCUSDT" / "OKX:BTC-USDT").
async function priceBinance(pair) {
  const r = await fetch("https://api.binance.com/api/v3/ticker/price?symbol=" + encodeURIComponent(pair), {
    headers: { Accept: "application/json", "User-Agent": "arcus-alerts" },
  });
  if (!r.ok) throw new Error("binance HTTP " + r.status);
  const d = await r.json();
  return parseFloat(d.price);
}
async function priceOkx(inst) {
  const r = await fetch("https://www.okx.com/api/v5/market/ticker?instId=" + encodeURIComponent(inst), {
    headers: { Accept: "application/json", "User-Agent": "arcus-alerts" },
  });
  if (!r.ok) throw new Error("okx HTTP " + r.status);
  const d = await r.json();
  const p = d && d.data && d.data[0] ? parseFloat(d.data[0].last) : NaN;
  if (!Number.isFinite(p)) throw new Error("okx no last");
  return p;
}
async function cryptoPrice(symbol) {
  const parts = String(symbol).split(":");
  const ex = (parts[0] || "").toUpperCase();
  const raw = parts[1] || "";
  if (!ex || !raw) throw new Error("bad symbol " + symbol);
  const binancePair = ex === "BINANCE" ? raw : raw.replace(/-/g, "");
  const okxInst = ex === "OKX" ? raw : raw.replace(/(USDT|USDC|BUSD|BTC|ETH|BNB)$/, "-$1");
  const tries = ex === "BINANCE"
    ? [() => priceBinance(binancePair), () => priceOkx(okxInst)]
    : [() => priceOkx(okxInst), () => priceBinance(binancePair)];
  let err;
  for (const t of tries) { try { return await t(); } catch (e) { err = e; } }
  throw err;
}

// Human-friendly symbol for notifications: "BINANCE:BTCUSDT" -> "BTC/USDT", "OKX:BTC-USDT" -> "BTC-USDT".
function displaySymbol(symbol) {
  if (!symbol || !symbol.includes(":")) return symbol;
  const raw = symbol.split(":")[1] || symbol;
  if (raw.includes("-")) return raw;
  return raw.replace(/(USDT|USDC|BUSD|BTC|ETH|BNB|USD)$/, "/$1");
}

/* ------------------------------------------------------------------ alert check */

exports.checkArcusAlerts = onSchedule(
  { schedule: "*/1 * * * *", timeoutSeconds: 120, memory: "256MiB", maxInstances: 1 },
  async () => {
    // 1) Arcus market prices (single call).
    const response = await fetch("https://api.arcus.xyz/v1/prices", { headers: { Accept: "application/json" } });
    if (!response.ok) throw new Error("Arcus API HTTP " + response.status);
    const raw = await response.json();
    const prices = {};
    for (const item of Object.values(raw || {})) {
      if (!item || !item.marketDisplayName) continue;
      const price = Number(item.markPrice ?? item.oraclePrice);
      if (Number.isFinite(price)) prices[String(item.marketDisplayName).toUpperCase()] = price;
    }
    if (!Object.keys(prices).length) throw new Error("Arcus returned no usable prices");

    const users = await db.collection("users").get();

    // 2) Collect every active FreeTrading crypto symbol (EX:SYM) across all users, fetch once.
    const cryptoPrices = {};
    const cryptoSyms = new Set();
    for (const userDoc of users.docs) {
      const snap = await db.doc(userDoc.ref.collection("appData").doc("state")).get();
      const levels = (snap.data() || {}).levels || [];
      for (const l of levels) {
        if (!l || l.enabled === false) continue;
        const sym = String(l.symbol || "").toUpperCase();
        if (sym.includes(":")) cryptoSyms.add(sym);
      }
    }
    for (const sym of cryptoSyms) {
      try { cryptoPrices[sym] = await cryptoPrice(sym); }
      catch (e) { console.warn("crypto price fail " + sym + ": " + e.message); }
    }

    // 3) Per-user crossing detection.
    for (const userDoc of users.docs) {
      const stateRef = userDoc.ref.collection("appData").doc("state");
      const result = await db.runTransaction(async tx => {
        const snap = await tx.get(stateRef);
        if (!snap.exists) return [];
        const state = snap.data() || {};
        const levels = Array.isArray(state.levels) ? state.levels : [];
        const lastPrices = { ...(state.lastPrices || {}) };
        const remaining = [];
        const fired = [];
        for (const level of levels) {
          if (!level || level.enabled === false) { remaining.push(level); continue; }
          const symbol = String(level.symbol || "").toUpperCase();
          const target = Number(level.price);
          const current = symbol.includes(":") ? cryptoPrices[symbol] : prices[symbol];
          if (!symbol || !Number.isFinite(target) || target <= 0 || !Number.isFinite(current)) {
            remaining.push(level); continue;
          }
          const previous = Number(lastPrices[symbol]);
          const mode = String(level.mode || "CROSS").toUpperCase();
          const dir = String(level.dir || "cross").toLowerCase(); // 'above' | 'below' | 'cross'
          let hit = false;
          if (mode === "NEAR") {
            const threshold = Math.max(0, Number(level.nearPct ?? 0.1));
            hit = Math.abs(current - target) / target * 100 <= threshold;
          } else if (Number.isFinite(previous)) {
            const up = previous < target && current >= target;
            const down = previous > target && current <= target;
            const exact = current === target;
            hit = dir === "above" ? (up || exact) : dir === "below" ? (down || exact) : (up || down || exact);
          }
          if (hit) {
            fired.push({ id: randomUUID(), symbol, target, current, time: Date.now(), message: level.message || undefined });
            if (level.once === false) remaining.push(level); // "every time": stay armed
          } else {
            remaining.push(level);
          }
        }
        Object.assign(lastPrices, prices);
        for (const sym of Object.keys(cryptoPrices)) if (cryptoPrices[sym] != null) lastPrices[sym] = cryptoPrices[sym];
        if (fired.length || Object.keys(prices).length || cryptoSyms.size) {
          const history = Array.isArray(state.history) ? state.history.slice(0, 200) : [];
          for (const item of fired) history.unshift({
            id: item.id, symbol: item.symbol, price: item.target,
            actual: item.current, time: item.time
          });
          tx.set(stateRef, {
            levels: remaining,
            history: history.slice(0, 200),
            lastPrices,
            schemaVersion: 1,
            updatedAt: FieldValue.serverTimestamp()
          }, { merge: true });
        }
        return fired;
      });

      if (!result.length) continue;
      const deviceSnap = await userDoc.ref.collection("devices").get();
      const tokens = deviceSnap.docs.map(d => String(d.data().token || d.id)).filter(Boolean);
      if (!tokens.length) continue;
      for (const alert of result) {
        const sym = displaySymbol(alert.symbol);
        const custom = alert.message ? String(alert.message).replace("{price}", String(alert.target)) : null;
        const message = {
          tokens,
          data: {
            title: "Arcus Alert · " + sym,
            body: custom || (sym + " crossed " + alert.target + " · Current " + alert.current),
            symbol: sym,
            target: String(alert.target),
            current: String(alert.current)
          },
          android: { priority: "high" }
        };
        try {
          await getMessaging().sendEachForMulticast(message);
        } catch (error) {
          console.error("FCM delivery failed", error);
        }
      }
    }
  }
);
