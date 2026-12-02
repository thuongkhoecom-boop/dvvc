package com.tamson.omsauto

object OmsJsBridge {

    fun buildPackAndDvvcScript(
        orderCode: String,
        dvvcCode: String,
        cancelKeywordsJson: String,
        packRetries: Int,
        dvvcRetries: Int
    ): String {
        val safeOrder = escapeJs(orderCode)
        val safeDvvc = escapeJs(dvvcCode)
        return """
            (async function() {
              const ORDER_CODE = "$safeOrder";
              const DVVC_CODE = "$safeDvvc";
              const CANCEL_KEYWORDS = $cancelKeywordsJson;
              const PACK_RETRIES = $packRetries;
              const DVVC_RETRIES = $dvvcRetries;

              const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
              const normText = (s) => (s || "")
                .normalize("NFD")
                .replace(/[\u0300-\u036f]/g, "")
                .replace(/[đĐ]/g, "d")
                .toLowerCase()
                .replace(/\s+/g, " ")
                .trim();

              function xpathAll(expr, root = document) {
                const res = document.evaluate(expr, root, null, XPathResult.ORDERED_NODE_SNAPSHOT_TYPE, null);
                const out = [];
                for (let i = 0; i < res.snapshotLength; i++) out.push(res.snapshotItem(i));
                return out;
              }
              function isVisible(el) {
                if (!el) return false;
                if (el.offsetParent === null && el.getClientRects().length === 0) return false;
                const st = window.getComputedStyle(el);
                return st.display !== "none" && st.visibility !== "hidden";
              }
              function firstVisible(expr, root = document) {
                return xpathAll(expr, root).find(isVisible) || null;
              }
              function anySpinnerVisible() {
                for (const s of document.getElementsByClassName("ant-spin-spinning")) {
                  if (isVisible(s)) return true;
                }
                return false;
              }
              function waitUntil(fn, timeout = 10000, interval = 120) {
                return new Promise((resolve) => {
                  const start = Date.now();
                  const timer = setInterval(() => {
                    try {
                      const v = fn();
                      if (v) { clearInterval(timer); resolve(v); return; }
                    } catch (_) {}
                    if (Date.now() - start >= timeout) { clearInterval(timer); resolve(null); }
                  }, interval);
                });
              }
              async function clickEl(el) {
                if (!el) return false;
                el.scrollIntoView({ block: "center", behavior: "instant" });
                await sleep(150);
                const r = el.getBoundingClientRect();
                const opt = { bubbles: true, cancelable: true, view: window, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2 };
                el.dispatchEvent(new MouseEvent("mouseover", opt));
                el.dispatchEvent(new MouseEvent("mousedown", opt));
                el.dispatchEvent(new MouseEvent("mouseup", opt));
                el.click();
                return true;
              }
              function detectCancelled() {
                const set = new Set((CANCEL_KEYWORDS || []).map(normText).filter(Boolean));
                if (!set.size) return null;
                const scope = ".ant-tag, .ant-badge-status-text, .ant-descriptions-item-content, .ant-steps-item-title, .ant-table-cell, .ant-alert-message";
                for (const el of document.querySelectorAll(scope)) {
                  if (el.closest("button") || !isVisible(el)) continue;
                  const raw = (el.textContent || "").trim();
                  if (raw && raw.length <= 40 && set.has(normText(raw))) return raw;
                }
                return null;
              }

              const OK_XPATH = "//div[@class='ant-popconfirm-buttons']//button[span[text()='OK']]";
              const NO_DATA_XPATH = "//*[text()='No data']";
              const PACK_BTN_XPATH = "//button[span[text()='Đóng gói']]";
              const DVVC_MAP = {
                "dvvc.vippost": "//button[span[normalize-space()='VIPPOST']]",
                "dvvc.grab": "//button[span[normalize-space()='Grab']]",
                "dvvc.hoatoc": "//button[span[contains(text(),'VIPPOST hoả tốc')]]",
                "dvvc.tructiep": "//button[span[contains(text(),'Giao trực tiếp')]]",
                "dvvc.v60": "//button[span[normalize-space()='VIPPOST V60']]"
              };
              const TOAST_XPATH = "//*[contains(normalize-space(text()),'Gói hàng đã được giao')]";

              if (location.href.includes("/login") || document.getElementById("username")) {
                return JSON.stringify({ ok: false, status: "LOGIN_REQUIRED" });
              }

              await waitUntil(() => !anySpinnerVisible(), 8000);
              const cancelEarly = detectCancelled();
              if (cancelEarly) {
                return JSON.stringify({ ok: false, status: "CANCELLED_PACK", matched: cancelEarly });
              }

              let packDone = false;
              for (let a = 0; a < PACK_RETRIES; a++) {
                await waitUntil(() => !anySpinnerVisible(), 5000);
                const cNow = detectCancelled();
                if (cNow) return JSON.stringify({ ok: false, status: "CANCELLED_PACK", matched: cNow });
                const packBtn = firstVisible(PACK_BTN_XPATH);
                if (packBtn) {
                  await clickEl(packBtn);
                  const okBtn = await waitUntil(() => firstVisible(OK_XPATH), 5000);
                  if (okBtn && await clickEl(okBtn)) {
                    await sleep(700);
                    await waitUntil(() => !anySpinnerVisible(), 7000);
                    packDone = true;
                    break;
                  }
                } else if (firstVisible(NO_DATA_XPATH)) {
                  packDone = true;
                  break;
                }
                await sleep(400);
              }

              if (!packDone) {
                return JSON.stringify({ ok: false, status: "PACK_FAILED" });
              }

              const shipXPath = DVVC_MAP[DVVC_CODE];
              if (!shipXPath) {
                return JSON.stringify({ ok: false, status: "UNSUPPORTED_DVVC" });
              }

              const tabBtn = await waitUntil(() => firstVisible("//div[@role='tab' and contains(., 'Chọn ĐVVC')]"), 8000);
              if (!tabBtn) return JSON.stringify({ ok: false, status: "DVVC_TAB_MISSING" });
              await clickEl(tabBtn);
              await sleep(600);
              await waitUntil(() => !anySpinnerVisible(), 10000);

              for (let b = 0; b < DVVC_RETRIES; b++) {
                const cDvvc = detectCancelled();
                if (cDvvc) return JSON.stringify({ ok: false, status: "CANCELLED_PACKED", matched: cDvvc });

                const shipBtn = await waitUntil(() => firstVisible(shipXPath), 6000);
                if (shipBtn) {
                  await clickEl(shipBtn);
                  const okBtn = await waitUntil(() => firstVisible(OK_XPATH), 6000);
                  if (okBtn && await clickEl(okBtn)) {
                    const toast = await waitUntil(() => firstVisible(TOAST_XPATH), 10000);
                    if (toast) {
                      return JSON.stringify({ ok: true, status: "SUCCESS" });
                    }
                  }
                } else if (firstVisible(NO_DATA_XPATH)) {
                  return JSON.stringify({ ok: true, status: "ALREADY_DONE" });
                }
                await sleep(500);
              }

              return JSON.stringify({ ok: false, status: "DVVC_FAILED" });
            })();
        """.trimIndent()
    }

    fun buildAutoLoginScript(username: String, password: String): String {
        val u = escapeJs(username)
        val p = escapeJs(password)
        return """
            (async function() {
              const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
              const uEl = document.getElementById("username");
              const pEl = document.getElementById("password");
              if (!uEl || !pEl) return JSON.stringify({ ok: false });
              const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set;
              setter.call(uEl, "$u");
              uEl.dispatchEvent(new Event("input", { bubbles: true }));
              setter.call(pEl, "$p");
              pEl.dispatchEvent(new Event("input", { bubbles: true }));
              await sleep(200);
              const sub = document.querySelector("button[type='submit']");
              if (sub) sub.click();
              return JSON.stringify({ ok: true });
            })();
        """.trimIndent()
    }

    fun buildCollectReportsScript(cancelKeywordsJson: String): String {
        return """
            (function() {
              const CANCEL_KEYWORDS = $cancelKeywordsJson;
              const norm = (s) => (s || "")
                .normalize("NFD")
                .replace(/[\u0300-\u036f]/g, "")
                .replace(/[đĐ]/g, "d")
                .toLowerCase()
                .replace(/\s+/g, " ")
                .trim();
              const cancelSet = new Set((CANCEL_KEYWORDS || []).map(norm).filter(Boolean));
              const rows = Array.from(document.querySelectorAll("table tbody tr"));
              const ready = [];
              const cancelled = [];
              for (const tr of rows) {
                const txt = (tr.innerText || "").trim();
                if (!txt) continue;
                const matchCode = txt.match(/\b\d{8,}\b/);
                const orderId = matchCode ? matchCode[0] : "";
                if (!orderId) continue;
                const nTxt = norm(txt);
                const isCancel = Array.from(cancelSet).some((k) => k && nTxt.includes(k));
                if (isCancel) {
                  cancelled.push({ orderId, status: "Cancelled" });
                } else {
                  const ecom = nTxt.includes("ecom") && nTxt.includes("ha noi");
                  ready.push({ orderId, status: "Ready", ecom });
                }
              }
              return JSON.stringify({ ok: true, ready, cancelled });
            })();
        """.trimIndent()
    }

    private fun escapeJs(s: String): String =
        s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
}
