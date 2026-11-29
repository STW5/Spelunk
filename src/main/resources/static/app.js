"use strict";

/*
 * Spelunk dashboard. Reads the stored analysis through same-origin relative API URLs.
 * Server text is always written with textContent; the page never parses server text as HTML.
 */
(function () {
  const $ = (id) => document.getElementById(id);
  const TABS = ["flow", "sql", "rules", "lookup"];

  const els = {
    snapshot: $("snapshot-status"),
    search: $("route-search"),
    count: $("route-count"),
    routesState: $("routes-state"),
    list: $("route-list"),
    detail: $("detail"),
    head: $("detail-head"),
    empty: $("detail-empty"),
    method: $("detail-method"),
    path: $("detail-path"),
    handler: $("detail-handler"),
    at: $("detail-at"),
    variants: $("detail-variants"),
    tableForm: $("table-form"),
    tableName: $("table-name"),
    impactForm: $("impact-form"),
    impactTarget: $("impact-target"),
  };

  const state = {
    routes: [],
    visible: [],
    selected: null, // route key "METHOD path"
    tab: "flow",
    seq: 0, // bumps on every route selection; stale responses are dropped
    lookupSeq: 0,
    controller: null,
    lookupController: null,
  };

  // ------------------------------------------------------------ helpers

  function h(tag, props, ...children) {
    const el = document.createElement(tag);
    if (props) {
      for (const [k, v] of Object.entries(props)) {
        if (v === undefined || v === null || v === false) continue;
        if (k === "class") el.className = v;
        else if (k === "text") el.textContent = String(v);
        else if (k === "dataset") Object.assign(el.dataset, v);
        else if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
        else el.setAttribute(k, v === true ? "" : String(v));
      }
    }
    for (const c of children.flat()) {
      if (c === undefined || c === null || c === false) continue;
      el.append(c instanceof Node ? c : document.createTextNode(String(c)));
    }
    return el;
  }

  // routeKey is the API url sent to the server; routeId also carries the handler so
  // duplicate METHOD+path rows with different handlers stay distinct in the list.
  const routeKey = (r) => `${r.httpMethod} ${r.path}`;
  const routeId = (r) => `${routeKey(r)}\t${r.handler || ""}`;

  function findRoute(key, handler) {
    return (handler != null && state.routes.find((r) => routeKey(r) === key && (r.handler || "") === handler))
      || state.routes.find((r) => routeKey(r) === key);
  }

  function variantHead(r, selected) {
    return h("h2", { class: "variant-head" },
      methodBadge(r.httpMethod),
      h("span", { class: "mono", text: r.path }),
      h("span", { class: "mono handler", text: r.handler || "핸들러 미확인" }),
      selected ? h("span", { class: "selected-tag", text: "선택됨" }) : null);
  }

  function fmtAt(at) {
    if (!at) return "위치 정보 없음";
    if (typeof at === "string") return at;
    if (at.file) return at.line != null ? `${at.file}:${at.line}` : at.file;
    return String(at);
  }

  function methodBadge(method) {
    const m = (method || "?").toUpperCase();
    return h("span", { class: "method", dataset: { method: m }, text: m });
  }

  function shortHandler(id) {
    if (!id) return "";
    // pkg.Type#name(T1,T2) -> Type#name
    const hash = id.indexOf("#");
    const head = hash >= 0 ? id.slice(0, hash) : id;
    const tail = hash >= 0 ? id.slice(hash) : "";
    const type = head.slice(head.lastIndexOf(".") + 1);
    return type + tail.replace(/\(.*\)$/, "()");
  }

  class ApiError extends Error {
    constructor(message, status) {
      super(message);
      this.status = status;
    }
  }

  async function getJson(path, params, signal) {
    const query = params ? `?${new URLSearchParams(params)}` : "";
    let res;
    try {
      res = await fetch(`./api/${path}${query}`, { headers: { Accept: "application/json" }, signal });
    } catch (e) {
      if (e.name === "AbortError") throw e;
      throw new ApiError("서버에 연결할 수 없습니다.", 0);
    }
    let body = null;
    try {
      body = await res.json();
    } catch (_) {
      body = null;
    }
    if (!res.ok) {
      const detail = body && (body.error || body.message || body.detail);
      throw new ApiError(detail ? String(detail) : `요청이 실패했습니다 (HTTP ${res.status}).`, res.status);
    }
    if (body === null) throw new ApiError("응답을 해석할 수 없습니다.", res.status);
    return body;
  }

  function setState(el, tone, message, retry) {
    el.replaceChildren();
    if (!tone) {
      el.removeAttribute("data-tone");
      return;
    }
    el.dataset.tone = tone;
    el.append(message);
    if (retry) el.append(h("button", { type: "button", class: "btn secondary", text: "다시 시도", onclick: retry }));
  }

  const panelState = (name) => document.querySelector(`[data-state="${name}"]`);
  const panelBody = (name) => document.querySelector(`[data-body="${name}"]`);

  function block(title, sub, ...body) {
    return h("section", { class: "block" },
      h("header", { class: "block-head" }, h("h3", { text: title }), sub ? h("span", { class: "sub", text: sub }) : null),
      h("div", { class: "block-body" }, ...body));
  }

  // ------------------------------------------------------------ hash state

  function readHash() {
    const p = new URLSearchParams(location.hash.slice(1));
    return { route: p.get("route"), handler: p.get("handler"), tab: p.get("tab") };
  }

  function selectedRoute() {
    return state.routes.find((r) => routeId(r) === state.selected) || null;
  }

  function writeHash() {
    const p = new URLSearchParams();
    const sel = selectedRoute();
    if (sel) {
      p.set("route", routeKey(sel));
      if (sel.handler) p.set("handler", sel.handler);
    }
    if (state.tab !== "flow") p.set("tab", state.tab);
    const next = `#${p}`;
    if (location.hash !== next) history.replaceState(null, "", next);
  }

  // ------------------------------------------------------------ tabs

  function selectTab(name, focus) {
    if (!TABS.includes(name)) name = "flow";
    state.tab = name;
    for (const t of TABS) {
      const tab = $(`tab-${t}`);
      const on = t === name;
      tab.setAttribute("aria-selected", String(on));
      tab.tabIndex = on ? 0 : -1;
      $(`panel-${t}`).hidden = !on;
      if (on && focus) tab.focus();
    }
    writeHash();
  }

  function initTabs() {
    const list = document.querySelector('[role="tablist"]');
    list.addEventListener("click", (e) => {
      const tab = e.target.closest('[role="tab"]');
      if (tab) selectTab(tab.dataset.tab, false);
    });
    list.addEventListener("keydown", (e) => {
      const i = TABS.indexOf(state.tab);
      let next = null;
      if (e.key === "ArrowRight") next = TABS[(i + 1) % TABS.length];
      else if (e.key === "ArrowLeft") next = TABS[(i - 1 + TABS.length) % TABS.length];
      else if (e.key === "Home") next = TABS[0];
      else if (e.key === "End") next = TABS[TABS.length - 1];
      if (next) {
        e.preventDefault();
        selectTab(next, true);
      }
    });
  }

  // ------------------------------------------------------------ route list

  async function loadRoutes() {
    els.list.replaceChildren();
    els.count.textContent = "";
    setState(els.routesState, "loading", "라우트 목록을 불러오는 중…");
    els.snapshot.dataset.tone = "";
    els.snapshot.textContent = "분석 결과 확인 중…";
    let body;
    try {
      body = await getJson("routes");
    } catch (e) {
      setState(els.routesState, "error", `라우트를 불러오지 못했습니다. ${e.message}`, loadRoutes);
      els.snapshot.dataset.tone = "error";
      els.snapshot.textContent = "서버 응답 오류";
      return;
    }
    const routes = Array.isArray(body.routes) ? body.routes : [];
    if (body.ready === false) {
      setState(els.routesState, "warn",
        "저장된 분석 결과가 없습니다. scan 명령으로 소스를 분석한 뒤 웹 서버에 SQLite 파일을 연결하세요.", loadRoutes);
      els.snapshot.dataset.tone = "warn";
      els.snapshot.textContent = "분석 결과 없음";
      showEmpty("분석 결과가 준비되면 API를 선택할 수 있습니다.");
      return;
    }
    state.routes = routes.slice().sort((a, b) =>
      String(a.path).localeCompare(String(b.path)) || String(a.httpMethod).localeCompare(String(b.httpMethod)));
    setState(els.routesState, null);
    els.snapshot.dataset.tone = "ok";
    els.snapshot.textContent = `라우트 ${state.routes.length}개 분석됨`;

    if (state.routes.length === 0) {
      setState(els.routesState, "warn", "분석 결과에 추출된 API 라우트가 없습니다.");
      showEmpty("표시할 API가 없습니다.");
      return;
    }
    renderRouteList();

    const wanted = readHash();
    if (wanted.tab) selectTab(wanted.tab, false);
    const initial = (wanted.route && findRoute(wanted.route, wanted.handler)) || state.routes[0];
    selectRoute(routeId(initial), false);
  }

  function matches(route, terms) {
    if (terms.length === 0) return true;
    const hay = `${route.httpMethod} ${route.path} ${route.handler || ""}`.toLowerCase();
    return terms.every((t) => hay.includes(t));
  }

  function renderRouteList() {
    const terms = els.search.value.trim().toLowerCase().split(/\s+/).filter(Boolean);
    state.visible = state.routes.filter((r) => matches(r, terms));
    els.count.textContent = terms.length
      ? `${state.visible.length} / ${state.routes.length}`
      : `${state.routes.length}개`;

    const items = state.visible.map((r) => {
      const key = routeId(r);
      return h("li", null,
        h("button", {
          type: "button",
          class: "route",
          dataset: { key },
          "aria-current": key === state.selected ? "true" : "false",
          title: r.handler || routeKey(r),
        },
        methodBadge(r.httpMethod),
        h("span", { class: "route-path", text: r.path }),
        h("span", { class: "route-handler", text: shortHandler(r.handler) || "핸들러 미확인" })));
    });
    els.list.replaceChildren(...items);
    if (state.routes.length && state.visible.length === 0) {
      setState(els.routesState, "warn", `"${els.search.value.trim()}"와 일치하는 라우트가 없습니다.`);
    } else if (state.routes.length) {
      setState(els.routesState, null);
    }
  }

  function routeButtons() {
    return Array.from(els.list.querySelectorAll("button.route"));
  }

  function initRouteList() {
    els.search.addEventListener("input", renderRouteList);
    els.search.addEventListener("keydown", (e) => {
      if (e.key === "ArrowDown") {
        const first = routeButtons()[0];
        if (first) {
          e.preventDefault();
          first.focus();
        }
      } else if (e.key === "Enter") {
        const first = state.visible[0];
        if (first) {
          e.preventDefault();
          selectRoute(routeId(first), true);
        }
      } else if (e.key === "Escape" && els.search.value) {
        els.search.value = "";
        renderRouteList();
      }
    });
    els.list.addEventListener("click", (e) => {
      const btn = e.target.closest("button.route");
      if (btn) selectRoute(btn.dataset.key, false);
    });
    els.list.addEventListener("keydown", (e) => {
      const buttons = routeButtons();
      const i = buttons.indexOf(document.activeElement);
      if (i < 0) return;
      let target = null;
      if (e.key === "ArrowDown") target = buttons[Math.min(i + 1, buttons.length - 1)];
      else if (e.key === "ArrowUp") target = i === 0 ? els.search : buttons[i - 1];
      else if (e.key === "Home") target = buttons[0];
      else if (e.key === "End") target = buttons[buttons.length - 1];
      if (target) {
        e.preventDefault();
        target.focus();
      }
    });
    document.addEventListener("keydown", (e) => {
      const typing = /^(INPUT|TEXTAREA|SELECT)$/.test(document.activeElement.tagName);
      if (e.key === "/" && !typing && !e.metaKey && !e.ctrlKey && !e.altKey) {
        e.preventDefault();
        els.search.focus();
        els.search.select();
      }
    });
  }

  // ------------------------------------------------------------ selection

  function showEmpty(message) {
    els.head.hidden = true;
    els.empty.hidden = false;
    els.empty.textContent = message;
    for (const t of ["flow", "sql", "rules"]) {
      panelBody(t).replaceChildren();
      setState(panelState(t), null);
      $(`count-${t}`).textContent = "";
    }
  }

  function selectRoute(id, moveFocus) {
    const route = state.routes.find((r) => routeId(r) === id);
    if (!route) return;
    state.selected = id;
    for (const b of routeButtons()) b.setAttribute("aria-current", b.dataset.key === id ? "true" : "false");
    writeHash();

    els.empty.hidden = true;
    els.head.hidden = false;
    const m = (route.httpMethod || "?").toUpperCase();
    els.method.textContent = m;
    els.method.dataset.method = m;
    els.path.textContent = route.path;
    els.handler.textContent = route.handler || "핸들러 미확인";
    els.at.textContent = fmtAt(route.at);
    els.variants.hidden = true;
    if (moveFocus) els.detail.focus();

    loadEvidence(route);
  }

  function loadEvidence(route) {
    if (state.controller) state.controller.abort();
    const controller = new AbortController();
    state.controller = controller;
    const seq = ++state.seq;
    const url = routeKey(route);
    const fresh = () => seq === state.seq;

    for (const t of ["flow", "sql", "rules"]) {
      panelBody(t).replaceChildren();
      $(`count-${t}`).textContent = "";
    }
    setState(panelState("flow"), "loading", "호출 흐름을 불러오는 중…");
    setState(panelState("sql"), "loading", "SQL과 테이블을 불러오는 중…");
    setState(panelState("rules"), "loading", "저장된 규칙을 불러오는 중…");
    const retry = () => { if (fresh()) loadEvidence(route); };

    getJson("flow", { url }, controller.signal).then((body) => {
      if (!fresh()) return;
      renderFlow(body, route, retry);
    }, (e) => {
      if (!fresh() || e.name === "AbortError") return;
      const msg = `흐름을 불러오지 못했습니다. ${e.message}`;
      setState(panelState("flow"), "error", msg, retry);
      setState(panelState("sql"), "error", msg, retry);
    });

    getJson("rules", { url }, controller.signal).then((body) => {
      if (!fresh()) return;
      renderRules(body, retry);
    }, (e) => {
      if (!fresh() || e.name === "AbortError") return;
      setState(panelState("rules"), "error", `규칙을 불러오지 못했습니다. ${e.message}`, retry);
    });
  }

  // ------------------------------------------------------------ flow + sql

  function treeKind(line, index) {
    if (index === 0) return "root";
    const t = line.trimStart();
    if (t.startsWith("SQL ")) return "sql";
    if (t.endsWith("[unresolved]")) return "unresolved";
    if (t.endsWith("[already shown]")) return "repeat";
    return "call";
  }

  function orderFlows(flows, route) {
    const exact = flows.filter((f) => f.route && routeId(f.route) === routeId(route));
    const rest = flows.filter((f) => !exact.includes(f));
    return exact.concat(rest);
  }

  function renderFlow(body, route, retry) {
    const flows = orderFlows(Array.isArray(body.flows) ? body.flows : [], route);
    const flowBody = panelBody("flow");
    const sqlBody = panelBody("sql");

    if (flows.length === 0) {
      const msg = "이 API와 일치하는 흐름이 분석 결과에 없습니다. 재스캔 후 다시 시도하세요.";
      setState(panelState("flow"), "warn", msg, retry);
      setState(panelState("sql"), "warn", msg, retry);
      return;
    }
    setState(panelState("flow"), null);
    setState(panelState("sql"), null);

    if (flows.length > 1) {
      els.variants.hidden = false;
      els.variants.textContent = `요청 ${routeKey(route)}에 일치하는 라우트 ${flows.length}개를 모두 표시합니다. 선택한 핸들러가 맨 앞에 옵니다.`;
    }

    let sqlCount = 0;
    let callCount = 0;
    const multi = flows.length > 1;

    for (const f of flows) {
      const r = f.route || route;
      if (multi) {
        const isSelected = routeId(r) === routeId(route);
        flowBody.append(variantHead(r, isSelected));
        sqlBody.append(variantHead(r, isSelected));
      }
      const tree = Array.isArray(f.callTree) ? f.callTree : [];
      const calls = Array.isArray(f.calls) ? f.calls : [];
      const sql = Array.isArray(f.sql) ? f.sql : [];
      const tables = Array.isArray(f.tables) ? f.tables : [];
      callCount += calls.length;
      sqlCount += sql.length;

      // flow tab
      flowBody.append(
        h("div", { class: "summary" },
          h("span", { class: "stat" }, "호출", h("strong", { text: calls.length })),
          h("span", { class: "stat" }, "SQL", h("strong", { text: sql.length })),
          h("span", { class: "stat" }, "테이블", h("strong", { text: tables.length }))),
        block("호출 트리", "핸들러에서 정적으로 도달하는 메서드와 SQL",
          tree.length
            ? h("div", { class: "tree", role: "list", "aria-label": "호출 트리" },
                tree.map((line, i) => h("div", { class: "tree-line", role: "listitem", dataset: { kind: treeKind(line, i) }, text: line })))
            : h("p", { text: "추출된 호출이 없습니다." })));

      // sql tab
      sqlBody.append(
        block("테이블 접근", "테이블을 누르면 사용처를 조회합니다",
          tables.length ? tableSummary(tables) : h("p", { text: "이 흐름에서 접근하는 테이블이 없습니다." })));
      if (sql.length === 0) {
        sqlBody.append(block("SQL", null, h("p", { text: "이 흐름에서 도달하는 SQL이 없습니다." })));
      }
      for (const s of sql) sqlBody.append(sqlBlock(s));
    }

    const diags = Array.isArray(body.relatedDiagnostics) ? body.relatedDiagnostics : [];
    if (diags.length) {
      flowBody.append(h("details", { class: "block diag" },
        h("summary", { text: `관련 진단 ${diags.length}건` }),
        h("ul", null, diags.map((d) => h("li", { text: d })))));
    }

    $("count-flow").textContent = String(callCount);
    $("count-sql").textContent = String(sqlCount);
  }

  function tableChip(name, access) {
    return h("button", {
      type: "button", class: "chip", title: `${name} 사용처 조회`,
      onclick: () => lookupTable(name),
    }, h("span", { text: name }), access ? h("span", { class: "access", text: access }) : null);
  }

  function tableSummary(tables) {
    return h("div", { class: "table-wrap" },
      h("table", { class: "grid" },
        h("thead", null, h("tr", null, h("th", { text: "테이블" }), h("th", { text: "접근" }), h("th", { text: "SQL ID" }))),
        h("tbody", null, tables.map((t) => h("tr", null,
          h("td", null, tableChip(t.table)),
          h("td", { class: "mono", text: t.access || "" }),
          h("td", { class: "mono wrap", text: (t.sqlIds || []).join(", ") }))))));
  }

  function sqlBlock(s) {
    const tables = Array.isArray(s.tables) ? s.tables : [];
    return h("section", { class: "block" },
      h("header", { class: "block-head" },
        h("span", { class: "op", text: s.operation || "?" }),
        h("h3", { class: "mono", text: s.id }),
        h("span", { class: "loc", text: fmtAt(s.at) })),
      h("div", { class: "block-body" },
        tables.length ? h("div", { class: "chips" }, tables.map((t) => tableChip(t.table, t.access))) : null,
        s.text ? h("pre", { class: "sql-text" }, s.text) : h("p", { text: "SQL 본문이 없습니다." })));
  }

  // ------------------------------------------------------------ rules

  const RULE_STATUS = {
    extracted: null,
    partially_extracted: ["warn", "일치한 핸들러 중 일부만 규칙이 저장되어 있습니다."],
    not_extracted: ["warn", "이 API에 저장된 규칙이 없습니다. CLI에서 extract-rules로 추출하면 여기에 표시됩니다."],
    no_match: ["warn", "이 API와 일치하는 라우트가 분석 결과에 없습니다."],
  };

  function renderRules(body, retry) {
    const rules = Array.isArray(body.rules) ? body.rules : [];
    const status = RULE_STATUS[body.status];
    const st = panelState("rules");
    const out = panelBody("rules");
    $("count-rules").textContent = String(rules.length);

    if (status) setState(st, status[0], status[1], body.status === "no_match" ? retry : null);
    else if (rules.length === 0) setState(st, "warn", "저장된 추출 결과에 규칙이 없습니다.");
    else setState(st, null);

    const extractions = Array.isArray(body.extractions) ? body.extractions : [];
    for (const x of extractions) {
      const who = x.route ? `${shortHandler(x.route.handler)}` : "";
      out.append(h("p", { class: "loc" },
        `추출: ${x.model || "모델 미상"} · ${x.extractedAt || "시각 미상"}${who ? ` · ${who}` : ""}`));
    }

    if (rules.length === 0) return;
    const tally = { extracted: 0, verified: 0, mismatched: 0 };
    for (const r of rules) if (r.status in tally) tally[r.status] += 1;
    out.append(h("div", { class: "summary rule-tally" },
      ["verified", "mismatched", "extracted"].map((s) =>
        h("span", { class: "stat", dataset: { status: s } }, VERIFY_STATUS[s], h("strong", { text: tally[s] })))));
    const matched = Array.isArray(body.matchedRoutes) ? body.matchedRoutes : [];
    const multiRoute = matched.length > 1 || new Set(rules.map((r) => (r.route ? routeId(r.route) : ""))).size > 1;
    out.append(h("section", { class: "block" },
      h("ul", { class: "rule-list" }, rules.map((r) => ruleItem(r, multiRoute)))));
  }

  // Per-rule verification status. extracted = no characterization case has checked this rule yet.
  const VERIFY_STATUS = { extracted: "검증 전", verified: "검증됨", mismatched: "불일치" };

  // Stable JSON text for an expected/observed value (sorted keys). Strings stay quoted so that
  // false and "false" read differently.
  function fmtValue(v) {
    if (v === undefined) return "undefined";
    const sort = (x) => {
      if (Array.isArray(x)) return x.map(sort);
      if (x && typeof x === "object") return Object.fromEntries(Object.keys(x).sort().map((k) => [k, sort(x[k])]));
      return x;
    };
    return JSON.stringify(sort(v));
  }

  function checkItem(c) {
    const expected = c.expected && typeof c.expected === "object" ? c.expected : {};
    const observed = c.observed && typeof c.observed === "object" ? c.observed : {};
    const keys = Array.from(new Set(Object.keys(expected).concat(Object.keys(observed),
      Array.isArray(c.differences) ? c.differences.map(String) : [])));
    const cell = (obj, k) => (Object.prototype.hasOwnProperty.call(obj, k)
      ? h("td", { class: "mono wrap", text: fmtValue(obj[k]) })
      : h("td", { class: "mono wrap missing", text: "없음" }));
    const ok = c.matched === true;
    // Prefer the server's field-level verdict; compare display text only for older payloads.
    const serverDiff = Array.isArray(c.differences) ? new Set(c.differences.map(String)) : null;
    const has = (obj, k) => Object.prototype.hasOwnProperty.call(obj, k);
    const differs = (k) => (serverDiff
      ? serverDiff.has(k)
      : !(has(expected, k) && has(observed, k) && fmtValue(expected[k]) === fmtValue(observed[k])));
    return h("li", { class: "rule-check", dataset: { matched: String(ok) } },
      h("div", { class: "rule-check-head" },
        h("span", { class: "rule-check-result", text: ok ? "일치" : "불일치" }),
        h("span", { class: "mono rule-check-case", text: c.caseId || "케이스 미상" }),
        c.suite ? h("span", { class: "loc", text: c.suite }) : null),
      keys.length
        ? h("div", { class: "table-wrap" },
            h("table", { class: "grid rule-check-grid" },
              h("thead", null, h("tr", null, h("th", { text: "항목" }), h("th", { text: "기대" }), h("th", { text: "관찰" }))),
              h("tbody", null, keys.map((k) => h("tr", { dataset: { diff: String(differs(k)) } },
                h("td", { class: "mono", text: k }), cell(expected, k), cell(observed, k))))))
        : h("p", { class: "loc", text: "기대값과 관찰값이 기록되지 않았습니다." }));
  }

  function ruleItem(r, showRoute) {
    const evidence = Array.isArray(r.evidence) ? r.evidence : [];
    const checks = Array.isArray(r.verification) ? r.verification : [];
    const status = r.status || "extracted";
    return h("li", { class: "rule", dataset: { status } },
      h("div", { class: "rule-head" },
        r.ruleNumber != null ? h("span", { class: "rule-number", text: `#${r.ruleNumber}` }) : null,
        h("span", { class: "rule-status", dataset: { status }, text: VERIFY_STATUS[status] || status }),
        h("span", { class: "rule-type", text: r.type || "규칙" }),
        h("span", { class: "rule-subject", text: r.subject || "" }),
        showRoute && r.route
          ? h("span", { class: "rule-route", text: `${routeKey(r.route)} · ${r.route.handler || "핸들러 미확인"}` })
          : null),
      h("dl", null,
        r.condition ? [h("dt", { text: "조건" }), h("dd", { text: r.condition })] : null,
        r.outcome ? [h("dt", { text: "결과" }), h("dd", { text: r.outcome })] : null,
        h("dt", { text: "근거" }),
        h("dd", null, evidence.length
          ? h("ul", { class: "evidence" }, evidence.map((e) => h("li", null,
              fmtAt(e),
              e.target ? ` · ${e.target}` : null,
              e.kind ? h("span", { class: "kind", text: ` (${e.kind})` }) : null)))
          : "근거 없음"),
        checks.length
          ? [h("dt", { text: "검증" }), h("dd", null, h("ul", { class: "rule-checks" }, checks.map(checkItem)))]
          : null));
  }

  // ------------------------------------------------------------ lookup

  function lookupTable(name) {
    els.tableName.value = name;
    selectTab("lookup", true);
    runLookup("table", name);
  }

  function initLookup() {
    els.tableForm.addEventListener("submit", (e) => {
      e.preventDefault();
      const v = els.tableName.value.trim();
      if (v) runLookup("table", v);
    });
    els.impactForm.addEventListener("submit", (e) => {
      e.preventDefault();
      const v = els.impactTarget.value.trim();
      if (v) runLookup("impact", v);
    });
  }

  function runLookup(kind, value) {
    if (state.lookupController) state.lookupController.abort();
    const controller = new AbortController();
    state.lookupController = controller;
    const seq = ++state.lookupSeq;
    const fresh = () => seq === state.lookupSeq;
    const st = panelState("lookup");
    const out = panelBody("lookup");
    const retry = () => { if (fresh()) runLookup(kind, value); };
    out.replaceChildren();
    setState(st, "loading", kind === "table" ? `${value} 사용처를 조회하는 중…` : `${value} 영향 범위를 조회하는 중…`);

    const req = kind === "table"
      ? getJson("tables", { name: value }, controller.signal)
      : getJson("impact", { target: value }, controller.signal);

    req.then((body) => {
      if (!fresh()) return;
      setState(st, null);
      if (kind === "table") renderTableUsage(value, body);
      else renderImpact(value, body);
    }, (e) => {
      if (!fresh() || e.name === "AbortError") return;
      if (kind === "impact" && (e.status === 404 || e.status === 405)) {
        setState(st, "warn", "이 서버는 변경 영향 조회를 아직 제공하지 않습니다.");
        return;
      }
      setState(st, "error", `조회하지 못했습니다. ${e.message}`, retry);
    });
  }

  function routeLink(r) {
    const key = routeKey(r);
    const target = findRoute(key, r.handler || "");
    const label = [methodBadge(r.httpMethod), " ", h("span", { class: "mono", text: r.path })];
    if (!target) return h("span", null, label);
    return h("button", {
      type: "button", class: "link", title: `${key} 선택`,
      onclick: () => { selectTab("flow", false); selectRoute(routeId(target), true); },
    }, label);
  }

  function renderTableUsage(name, body) {
    const usages = Array.isArray(body.usages) ? body.usages : [];
    const out = panelBody("lookup");
    if (usages.length === 0) {
      setState(panelState("lookup"), "warn", `${name} 테이블을 사용하는 API가 없습니다. 테이블 이름을 확인하세요.`);
      return;
    }
    out.append(block(`테이블 ${name}`, `API ${body.routes ?? "?"}개 · 사용 ${usages.length}건`,
      h("div", { class: "table-wrap" },
        h("table", { class: "grid" },
          h("thead", null, h("tr", null,
            h("th", { text: "API" }), h("th", { text: "테이블" }), h("th", { text: "접근" }),
            h("th", { text: "연산" }), h("th", { text: "SQL ID" }), h("th", { text: "SQL 위치" }))),
          h("tbody", null, usages.map((u) => h("tr", null,
            h("td", null, u.route ? routeLink(u.route) : "?"),
            h("td", { class: "mono", text: u.table || "" }),
            h("td", { class: "mono", text: u.access || "" }),
            h("td", null, h("span", { class: "op", text: u.operation || "?" })),
            h("td", { class: "mono", text: u.sqlId || "" }),
            h("td", { class: "loc", text: fmtAt(u.sqlAt) }))))))));
  }

  function renderImpact(target, body) {
    const routes = Array.isArray(body.routes) ? body.routes : [];
    const out = panelBody("lookup");
    if (routes.length === 0) {
      setState(panelState("lookup"), "warn",
        `${target}에 도달하는 API가 없습니다. 메서드 ID(pkg.Type#name(T1,T2)) 또는 SQL ID인지 확인하세요.`);
      return;
    }
    out.append(block(`변경 영향 · ${target}`, `영향 API ${body.affected ?? routes.length}개`,
      h("div", { class: "table-wrap" },
        h("table", { class: "grid" },
          h("thead", null, h("tr", null, h("th", { text: "API" }), h("th", { text: "핸들러" }), h("th", { text: "선언 위치" }))),
          h("tbody", null, routes.map((r) => h("tr", null,
            h("td", null, routeLink(r)),
            h("td", { class: "mono", text: r.handler || "" }),
            h("td", { class: "loc", text: fmtAt(r.at) }))))))));
  }

  // ------------------------------------------------------------ boot

  window.addEventListener("hashchange", () => {
    const want = readHash();
    if (want.tab && want.tab !== state.tab) selectTab(want.tab, false);
    const target = want.route && findRoute(want.route, want.handler);
    if (target && routeId(target) !== state.selected) selectRoute(routeId(target), false);
  });

  initTabs();
  initRouteList();
  initLookup();
  loadRoutes();
})();
