"use strict";

const $ = (id) => document.getElementById(id);
const state = {
  principal: null,
  csrf: "",
  demo: false,
  replay: false,
  view: "overview",
  selected: null,
  incidents: [],
  detail: null,
  busy: false,
  incidentOffset: 0,
  caseOffset: 0,
  customerOffset: 0,
  showTimelineTable: false,
  showAllLinks: false,
  report: null,
  generation: 0,
};
const SVG = "http://www.w3.org/2000/svg";
const labels = {
  overview: [
    "Incident workspace",
    "Connect the reports. Understand the cause. Close the customer loop.",
  ],
  cases: [
    "Case inbox",
    "Individual reports, versioned evidence and a complete decision history.",
  ],
  customers: [
    "Customer responses",
    "An incident is resolved when the service recovers. The work ends when customers hear back.",
  ],
  activity: [
    "Workspace activity",
    "A traceable record of the decisions behind every coordinated response.",
  ],
  benchmarks: [
    "Detection benchmarks",
    "Understand where each strategy succeeds, and where it needs a human decision.",
  ],
  admin: [
    "Workspace administration",
    "Give your team and integrations the access they need.",
  ],
  intake: [
    "Import support cases",
    "Stable identities and validated records keep intake safe to repeat.",
  ],
};
const canOperate = () => ["ADMIN", "AGENT"].includes(state.principal?.role);
const canAdmin = () => state.principal?.role === "ADMIN" && !state.demo;
const canRead = () => state.principal?.role !== "INGESTOR";
const pct = (n) => (n == null ? "N/A" : `${(n * 100).toFixed(1)}%`);
const clock = (iso) =>
  iso
    ? new Date(iso).toLocaleTimeString([], {
        hour: "2-digit",
        minute: "2-digit",
        timeZone: "UTC",
        hour12: false,
      })
    : "—";
const date = (iso) =>
  iso
    ? new Date(iso).toLocaleString([], {
        dateStyle: "medium",
        timeStyle: "short",
      })
    : "—";

function node(tag, attrs = {}, ...children) {
  const element = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value === false || value == null) continue;
    if (key.startsWith("on")) element.addEventListener(key.slice(2), value);
    else if (key === "class") element.className = value;
    else if (key === "value") element.value = value;
    else if (key === "checked") element.checked = Boolean(value);
    else element.setAttribute(key, value === true ? "" : String(value));
  }
  for (const child of children.flat(Infinity))
    if (child != null && child !== false)
      element.append(child instanceof Node ? child : String(child));
  return element;
}
function svg(tag, attrs = {}) {
  const element = document.createElementNS(SVG, tag);
  for (const [key, value] of Object.entries(attrs))
    element.setAttribute(key, String(value));
  return element;
}
function empty(title, text) {
  return node(
    "div",
    { class: "empty-state" },
    node("span", { class: "empty-icon", "aria-hidden": "true" }, "◎"),
    node("h3", {}, title),
    node("p", {}, text),
  );
}
function badge(status) {
  return node("span", { class: `status ${status}` }, status);
}
function button(text, work, cls = "secondary", disabled = false) {
  return node(
    "button",
    { type: "button", class: cls, disabled, onclick: work },
    text,
  );
}
function table(headers, rows) {
  return node(
    "table",
    {},
    node(
      "thead",
      {},
      node(
        "tr",
        {},
        headers.map((text) => node("th", { scope: "col" }, text)),
      ),
    ),
    node(
      "tbody",
      {},
      rows.map((cells) =>
        node(
          "tr",
          {},
          cells.map((cell) => node("td", {}, cell)),
        ),
      ),
    ),
  );
}
function notify(message, error = false) {
  const host = $(error ? "error" : "notice");
  host.textContent = message;
  host.hidden = false;
  $(error ? "notice" : "error").hidden = true;
}

async function api(method, path, body) {
  const options = {
    method,
    credentials: "same-origin",
    cache: "no-store",
    headers: { Accept: "application/json" },
  };
  if (method !== "GET") {
    options.headers["Content-Type"] = "application/json";
    options.headers["X-CSRF-Token"] = state.csrf;
    options.body = JSON.stringify(body || {});
  }
  const response = await fetch("/api" + path, options);
  let data;
  try {
    data = await response.json();
  } catch {
    throw new Error(
      "The service returned an unreadable response. Try refreshing.",
    );
  }
  if (!response.ok) {
    if (response.status === 401 && path !== "/auth/login") showLogin();
    const error = new Error(
      data.message || `Request failed (${response.status})`,
    );
    error.status = response.status;
    error.code = data.error;
    error.requestId = response.headers.get("X-Request-ID");
    throw error;
  }
  return data;
}
async function run(work, refresh = true) {
  if (state.busy) return;
  state.busy = true;
  document.body.classList.add("busy");
  $("error").hidden = true;
  try {
    await work();
    if (refresh && state.principal) await loadCurrent();
  } catch (error) {
    notify(
      error.message +
        (error.requestId ? ` · Reference ${error.requestId}` : ""),
      true,
    );
    if (error.status === 409 && state.selected)
      await loadDetail(state.selected).catch(() => {});
  } finally {
    state.busy = false;
    document.body.classList.remove("busy");
  }
}
function showLogin() {
  state.principal = null;
  state.csrf = "";
  state.selected = null;
  state.detail = null;
  state.incidents = [];
  state.report = null;
  for (const id of [
    "incidents",
    "detail",
    "case-list",
    "customer-list",
    "activity-list",
    "user-list",
    "key-list",
    "security-activity",
    "timeline",
    "kpis",
    "benchmark-results",
  ])
    $(id).replaceChildren();
  $("application").hidden = true;
  $("login-screen").hidden = false;
  $("login-password").value = "";
  $("action-dialog").close();
}
function authenticated(data) {
  state.principal = data.principal;
  state.csrf = data.csrfToken || "";
  state.demo = Boolean(data.demo);
  state.replay = Boolean(data.replayEnabled);
  $("login-screen").hidden = true;
  $("application").hidden = false;
  $("identity-name").textContent =
    `${state.principal.username} · ${state.principal.role.toLowerCase()}`;
  $("workspace-name").textContent = state.demo
    ? "LOCAL DEMO"
    : state.principal.tenantId;
  $("logout-button").hidden = state.demo;
  $("security-button").hidden = state.demo;
  for (const control of $("navigation").querySelectorAll("[data-view]"))
    control.hidden = false;
  $("admin-nav").hidden = !canAdmin();
  $("intake-nav").hidden = !canOperate() && state.principal.role !== "INGESTOR";
  $("replay-button").hidden = !state.replay || state.principal.role !== "ADMIN";
  $("import-button").hidden = !canOperate();
  for (const control of $("navigation").querySelectorAll("[data-view]"))
    if (!canRead()) control.hidden = control.dataset.view !== "intake";
  $("connection-status").textContent = state.demo
    ? "Loopback demo"
    : "Authenticated connection";
  if (!canRead()) state.view = "intake";
  return navigate(state.view);
}
async function navigate(view) {
  if (
    !labels[view] ||
    (!canRead() && view !== "intake") ||
    (view === "admin" && !canAdmin())
  )
    view = canRead() ? "overview" : "intake";
  state.view = view;
  location.hash = view;
  for (const section of document.querySelectorAll("section.view"))
    section.hidden = section.id !== `view-${view}`;
  for (const control of $("navigation").querySelectorAll("[data-view]"))
    control.setAttribute(
      "aria-current",
      control.dataset.view === view ? "page" : "false",
    );
  $("page-title").textContent = labels[view][0];
  $("page-subtitle").textContent = labels[view][1];
  $("view-label").textContent =
    view === "overview" ? "Overview" : labels[view][0];
  try {
    await loadCurrent();
  } catch (error) {
    notify(error.message, true);
  }
}
async function loadCurrent() {
  if (!state.principal) return;
  if (canRead()) await overview();
  await {
    overview: async () => {
      if (state.selected) await loadDetail(state.selected);
    },
    cases: loadCases,
    customers: loadCustomers,
    activity: loadActivity,
    benchmarks: loadBenchmarks,
    admin: loadAdmin,
    intake: async () => {},
  }[state.view]();
  $("last-updated").textContent =
    `Updated ${new Date().toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}`;
}
async function overview() {
  const generation = ++state.generation;
  const [totals, incidents, timeline, health] = await Promise.all([
    api("GET", "/overview"),
    api("GET", "/incidents?limit=100"),
    api("GET", "/timeline"),
    api("GET", "/health"),
  ]);
  if (generation !== state.generation || !state.principal) return;
  state.incidents = incidents.incidents;
  state.incidentOffset = 0;
  $("kpis").replaceChildren(
    ...[
      ["Open incidents", totals.openIncidents, "Active investigations", "◫"],
      [
        "Awaiting review",
        totals.awaitingReview,
        "Suggestions and changed evidence",
        "≋",
      ],
      [
        "Customers to contact",
        totals.openFollowUps,
        "Confirmed customers after resolution",
        "◎",
      ],
      ["Support cases", totals.cases, "Stable records in this workspace", "▤"],
    ].map(([label, value, note, symbol]) =>
      node(
        "div",
        { class: "kpi" },
        node(
          "div",
          { class: "kpi-label" },
          label,
          node("span", { class: "kpi-symbol", "aria-hidden": "true" }, symbol),
        ),
        node("div", { class: "kpi-value" }, value),
        node("div", { class: "kpi-note" }, note),
      ),
    ),
  );
  $("nav-followups").textContent = totals.openFollowUps;
  $("storage-status").textContent =
    `${health.events} durable events · ${health.detector} detection`;
  $("more-incidents").hidden = !incidents.hasMore;
  renderIncidents();
  renderTimeline(timeline);
}
function renderTimeline(data) {
  const host = $("timeline");
  host.replaceChildren();
  $("timeline-legend").replaceChildren();
  if (!data.buckets.length) {
    host.append(
      empty(
        "No reports yet",
        "Import cases or replay the synthetic dataset to see the arrival pattern.",
      ),
    );
    return;
  }
  const incidentIds = [
    ...new Set(
      data.buckets.flatMap((bucket) => Object.keys(bucket.byIncident)),
    ),
  ];
  const series = (id) => Math.max(0, incidentIds.indexOf(id)) % 5;
  for (const id of incidentIds.slice(0, 5))
    $("timeline-legend").append(
      node(
        "span",
        { class: "legend-item" },
        node("i", { class: `swatch series-${series(id)}` }),
        state.incidents.find((item) => item.incidentId === id)?.title || id,
      ),
    );
  $("timeline-legend").append(
    node(
      "span",
      { class: "legend-item" },
      node("i", { class: "swatch" }),
      "Individual / unlinked",
    ),
  );
  const width = 1100,
    height = 190,
    left = 27,
    right = 10,
    top = 8,
    bottom = 28,
    plotHeight = height - top - bottom;
  const max = Math.max(4, ...data.buckets.map((bucket) => bucket.total)),
    scale = Math.ceil(max / 4) * 4;
  const root = svg("svg", {
    viewBox: `0 0 ${width} ${height}`,
    role: "img",
    "aria-labelledby": "chart-title chart-description",
  });
  const title = svg("title", { id: "chart-title" });
  title.textContent = "Support case arrival timeline";
  const description = svg("desc", { id: "chart-description" });
  description.textContent = `${data.buckets.length} event-time buckets, each ${data.bucketMinutes} minutes. The accompanying table provides exact values.`;
  root.append(title, description);
  const y = (value) => top + plotHeight * (1 - value / scale),
    barWidth = (width - left - right) / data.buckets.length;
  for (let value = 0; value <= scale; value += scale / 4) {
    root.append(
      svg("line", {
        x1: left,
        x2: width - right,
        y1: y(value),
        y2: y(value),
        class: "gridline",
      }),
    );
    const text = svg("text", {
      x: left - 8,
      y: y(value) + 3,
      "text-anchor": "end",
    });
    text.textContent = value;
    root.append(text);
  }
  data.buckets.forEach((bucket, index) => {
    const x = left + index * barWidth;
    let accumulated = 0;
    const values = [
      ["unlinked", bucket.unlinked],
      ...Object.entries(bucket.byIncident),
    ];
    for (const [id, value] of values) {
      if (!value) continue;
      const bar = svg("rect", {
        x: x + 1,
        y: y(accumulated + value),
        width: Math.max(1, barWidth - 2),
        height: (plotHeight * value) / scale,
        rx: 1,
        class: id === "unlinked" ? "series-u" : `series-${series(id)}`,
      });
      const label = svg("title");
      label.textContent = `${clock(bucket.start)} UTC · ${value} ${id === "unlinked" ? "unlinked cases" : id}`;
      bar.append(label);
      root.append(bar);
      accumulated += value;
    }
    if (index % Math.max(1, Math.ceil(data.buckets.length / 8)) === 0) {
      const text = svg("text", { x, y: height - 6 });
      text.textContent = clock(bucket.start);
      root.append(text);
    }
  });
  host.append(root);
  $("timeline-caption").textContent =
    `${data.bucketMinutes}-minute buckets · ${clock(data.buckets[0].start)}–${clock(data.buckets.at(-1).start)} UTC · event time`;
  $("timeline-table").replaceChildren(
    table(
      ["Time (UTC)", "Cases", "Linked", "Individual"],
      data.buckets.map((bucket) => [
        clock(bucket.start),
        bucket.total,
        bucket.total - bucket.unlinked,
        bucket.unlinked,
      ]),
    ),
  );
}
function renderIncidents() {
  const filter = $("incident-filter").value;
  const incidents = state.incidents.filter(
    (item) => !filter || item.status === filter,
  );
  $("incidents").replaceChildren(
    ...incidents.map((item) =>
      node(
        "button",
        {
          class: `incident-item${state.selected === item.incidentId ? " selected" : ""}`,
          onclick: () => run(() => loadDetail(item.incidentId), false),
        },
        node(
          "div",
          { class: "incident-meta" },
          node("span", { class: "incident-id" }, item.incidentId),
          badge(item.status),
        ),
        node("strong", {}, item.title),
        node(
          "div",
          { class: "incident-meta" },
          `${item.suggested} awaiting review`,
          `${item.confirmed} confirmed`,
        ),
        node(
          "div",
          { class: "incident-meta" },
          `First seen ${clock(item.firstSeen)} · detected ${clock(item.detectedAt)} UTC`,
        ),
      ),
    ),
  );
  if (!incidents.length)
    $("incidents").append(
      empty(
        "No incidents in this view",
        "Individual reports remain in the case inbox.",
      ),
    );
}
async function loadDetail(id) {
  const data = await api("GET", `/incidents/${encodeURIComponent(id)}`);
  state.selected = id;
  state.detail = data;
  renderIncidents();
  renderDetail(data);
}
function renderDetail(incident) {
  const host = $("detail");
  host.replaceChildren();
  host.append(
    node(
      "div",
      { class: "detail-top" },
      node(
        "div",
        {},
        node("span", { class: "eyebrow" }, "INCIDENT EVIDENCE"),
        node("h2", { id: "detail-heading" }, incident.title),
        node("span", { class: "incident-id" }, incident.incidentId),
      ),
      badge(incident.status),
    ),
  );
  host.append(
    node(
      "div",
      { class: "detail-meta" },
      node("span", {}, `Product · ${incident.product}`),
      node("span", {}, `Provider · ${incident.provider || "Not reported"}`),
      node("span", {}, `First seen · ${clock(incident.firstSeen)} UTC`),
      node("span", {}, `Detected · ${clock(incident.detectedAt)} UTC`),
    ),
  );
  if (incident.status === "MERGED") {
    host.append(
      node(
        "div",
        { class: "detail-callout" },
        "This investigation was merged. Decisions and provenance were preserved.",
      ),
      button(
        `Open ${incident.mergedInto}`,
        () => run(() => loadDetail(incident.mergedInto), false),
        "primary",
      ),
    );
    return;
  }
  const pending = incident.links.filter((link) => link.status === "SUGGESTED"),
    flagged = incident.links.filter((link) => link.needsReview),
    open = incident.status === "OPEN";
  host.append(
    node(
      "div",
      { class: `detail-callout${flagged.length ? " review-warning" : ""}` },
      flagged.length
        ? `${flagged.length} previously reviewed case(s) changed. Review the new evidence before resolving.`
        : `${pending.length} suggestions await review. Only confirmed customers receive follow-up work.`,
    ),
  );
  const actions = node("div", { class: "detail-actions" });
  if (canOperate()) {
    actions.append(
      button(
        `Confirm ${pending.length} pending`,
        () => confirmAll(pending),
        "secondary",
        !pending.length,
      ),
      button(
        "Resolve incident",
        () => resolveIncident(incident),
        "primary",
        !open || flagged.length > 0,
      ),
    );
    if (canAdmin() && open)
      actions.append(
        button("Merge incident", () => mergeIncident(incident), "quiet"),
      );
  }
  actions.append(
    button(
      "View activity",
      () => run(() => incidentHistory(incident.incidentId), false),
      "quiet",
    ),
  );
  host.append(actions);
  const visible = state.showAllLinks
    ? incident.links
    : incident.links.filter(
        (link) => link.status === "SUGGESTED" || link.needsReview,
      );
  if (!visible.length)
    host.append(
      empty(
        open ? "All suggestions reviewed" : "Incident resolved",
        open
          ? "Your decisions are recorded. Resolve when the shared failure is fixed."
          : "Confirmed customers are tracked in the response queue.",
      ),
    );
  if (visible.length)
    host.append(
      node(
        "div",
        { class: "evidence-list", tabindex: 0, "aria-label": "Case evidence" },
        visible.map((link) => linkCard(incident, link)),
      ),
    );
  host.append(
    button(
      state.showAllLinks
        ? "Show pending review only"
        : `Show all ${incident.links.length} case decisions`,
      () => {
        state.showAllLinks = !state.showAllLinks;
        renderDetail(incident);
      },
      "quiet full",
    ),
  );
  if (incident.needsIndividualAttention?.length)
    host.append(
      node(
        "p",
        { class: "small muted" },
        `${incident.needsIndividualAttention.length} rejected case(s) remain individual work.`,
      ),
    );
  if (incident.followUps?.length)
    host.append(
      button(
        `Open ${incident.followUps.length} customer responses`,
        () => navigate("customers"),
        "secondary full",
      ),
    );
}
function linkCard(incident, link) {
  const support = link.case || {};
  const card = node("article", { class: "link-card" });
  card.append(
    node(
      "div",
      { class: "link-heading" },
      node(
        "div",
        {},
        node("strong", { class: "mono" }, link.caseId),
        node(
          "p",
          { class: "link-subject" },
          support.subject || "Support report",
        ),
      ),
      badge(link.status),
    ),
    node(
      "div",
      { class: "link-info" },
      node("span", {}, `Customer ${link.customerId}`),
      node("span", {}, support.errorCode || "No error code"),
      node("span", {}, `Revision ${link.revision || 1}`),
      node(
        "span",
        { class: "score" },
        `Evidence ${Number(link.score).toFixed(2)}`,
      ),
    ),
  );
  const tags = [
    ...new Set(
      (link.reasons || []).map((reason) =>
        reason.kind.toLowerCase().replaceAll("_", " "),
      ),
    ),
  ];
  card.append(
    node(
      "div",
      { class: "evidence-tags" },
      tags.map((tag) => node("span", { class: "evidence-tag" }, tag)),
    ),
  );
  if (link.needsReview)
    card.append(
      node(
        "p",
        { class: "small review-warning" },
        link.reviewReason || "Metadata changed after review.",
      ),
    );
  const actions = node("div", { class: "link-actions" });
  if (canOperate()) {
    if (link.status === "SUGGESTED" || link.needsReview)
      actions.append(
        button(
          "Confirm link",
          () => decideLink(incident, link, true),
          "primary",
        ),
        button(
          "Keep individual",
          () => decideLink(incident, link, false),
          "secondary",
        ),
      );
    if (link.needsReview)
      actions.append(
        button(
          "Acknowledge review",
          () => acknowledge(incident, link),
          "quiet",
        ),
      );
    if (link.status === "CONFIRMED" && incident.status === "OPEN")
      actions.append(button("Unlink", () => unlink(incident, link), "quiet"));
    actions.append(
      button(
        "Revise case",
        () => editCase({ ...support, revision: link.revision || 1 }),
        "quiet",
      ),
    );
  }
  if (link.decidedBy)
    actions.append(
      node("span", { class: "small muted" }, `Reviewed by ${link.decidedBy}`),
    );
  card.append(actions);
  const details = node(
    "details",
    { class: "evidence-details" },
    node("summary", {}, "Why this case was suggested"),
    node(
      "ul",
      {},
      (link.reasons || []).map((reason) => node("li", {}, reason.detail)),
    ),
  );
  if (support.description) details.append(node("p", {}, support.description));
  if (link.note) details.append(node("p", {}, `Review note: ${link.note}`));
  if (link.mergedFrom)
    details.append(node("p", {}, `Moved from ${link.mergedFrom}`));
  card.append(details);
  return card;
}
async function decideLink(incident, link, confirm) {
  if (!confirm) {
    noteDialog(
      "Keep this case individual",
      "This report will remain separate from the incident.",
      async (note) => {
        await api(
          "POST",
          `/incidents/${incident.incidentId}/links/${encodeURIComponent(link.caseId)}/reject`,
          { agent: "demo-agent", note, expectedRevision: link.revision },
        );
        notify("Case preserved as individual work.");
      },
    );
    return;
  }
  await run(async () => {
    await api(
      "POST",
      `/incidents/${incident.incidentId}/links/${encodeURIComponent(link.caseId)}/confirm`,
      { agent: "demo-agent", expectedRevision: link.revision },
    );
    notify("Case link confirmed.");
  });
}
function confirmAll(links) {
  noteDialog(
    "Confirm pending suggestions",
    `Confirm ${links.length} cases after reviewing their supporting evidence. Each decision is independently durable.`,
    async (note) => {
      let confirmed = 0;
      try {
        for (const link of links) {
          await api(
            "POST",
            `/incidents/${state.selected}/links/${encodeURIComponent(link.caseId)}/confirm`,
            { agent: "demo-agent", note, expectedRevision: link.revision },
          );
          confirmed++;
        }
      } catch (error) {
        error.message = `${confirmed} links confirmed before the request stopped. ${error.message}`;
        throw error;
      }
      notify(`${confirmed} case links confirmed.`);
    },
  );
}
function resolveIncident(incident) {
  noteDialog(
    "Resolve the shared incident",
    "Confirm that the shared failure is fixed. Unreviewed suggestions are preserved for review; customer responses are created only for confirmed links.",
    async () => {
      const result = await api(
        "POST",
        `/incidents/${incident.incidentId}/resolve`,
        { agent: "demo-agent" },
      );
      notify(
        `Incident resolved. ${result.followUps.length} customer responses are tracked.`,
      );
    },
  );
}
function acknowledge(incident, link) {
  noteDialog(
    "Acknowledge changed evidence",
    "Keep the existing decision after reviewing the latest case revision.",
    async (note) => {
      await api(
        "POST",
        `/incidents/${incident.incidentId}/links/${encodeURIComponent(link.caseId)}/acknowledge`,
        { expectedRevision: link.revision, agent: "demo-agent", note },
      );
      notify("Revised evidence acknowledged.");
    },
  );
}
function unlink(incident, link) {
  noteDialog(
    "Remove this case link",
    "The confirmed decision remains in the audit trail. The case is withdrawn from this open incident.",
    async (note) => {
      await api(
        "POST",
        `/incidents/${incident.incidentId}/links/${encodeURIComponent(link.caseId)}/unlink`,
        { agent: "demo-agent", note },
      );
      notify("Case link withdrawn with an audit record.");
    },
  );
}
function mergeIncident(incident) {
  const candidates = state.incidents.filter(
    (item) =>
      item.incidentId !== incident.incidentId &&
      item.status === "OPEN" &&
      item.product === incident.product &&
      item.errorCode === incident.errorCode &&
      (!item.provider ||
        !incident.provider ||
        item.provider === incident.provider),
  );
  if (!candidates.length) {
    notify(
      "No compatible open incident is currently available. Refresh or load more incidents to check.",
    );
    return;
  }
  openDialog(
    "Merge investigations",
    "Choose a compatible shared cause. The source is marked merged, and existing decisions and provenance are preserved.",
    [
      {
        name: "targetId",
        label: "Target incident",
        type: "select",
        options: candidates.map((item) => [
          item.incidentId,
          `${item.incidentId} · ${item.title}`,
        ]),
      },
      {
        name: "note",
        label: "Reason for merge",
        type: "textarea",
        minLength: 8,
      },
    ],
    async (values) => {
      const result = await api(
        "POST",
        `/incidents/${incident.incidentId}/merge`,
        values,
      );
      state.selected = result.incidentId;
      notify("Investigations merged with their audit trail.");
    },
  );
}
async function incidentHistory(id) {
  const data = await api(
    "GET",
    `/audit?incidentId=${encodeURIComponent(id)}&limit=100`,
  );
  openDialog(
    "Incident activity",
    "Time-stamped decisions and revisions for this incident.",
    [],
    async () => {},
    "Done",
  );
  $("dialog-fields").append(activity(data.events));
}

function pagination(host, data, offset, load) {
  host.replaceChildren(
    node(
      "span",
      { class: "muted" },
      `${data.total === 0 ? 0 : offset + 1}–${Math.min(offset + data.limit, data.total)} of ${data.total}`,
    ),
    button(
      "Previous",
      () => run(() => load(Math.max(0, offset - data.limit)), false),
      "secondary",
      offset === 0,
    ),
    button(
      "Next",
      () => run(() => load(offset + data.limit), false),
      "secondary",
      !data.hasMore,
    ),
  );
}
async function loadCases(offset = state.caseOffset) {
  state.caseOffset = offset;
  const data = await api(
    "GET",
    `/cases?limit=25&offset=${offset}&q=${encodeURIComponent($("case-search").value.trim())}`,
  );
  $("case-list").replaceChildren(
    data.cases.length
      ? table(
          ["Case", "Customer", "Product / error", "Received", "Evidence"],
          data.cases.map((item) => [
            node(
              "div",
              {},
              node("strong", {}, item.caseId),
              node("p", { class: "small muted" }, item.subject),
            ),
            item.customerId,
            `${item.product} · ${item.errorCode || "Unspecified"}`,
            date(item.createdAt),
            node(
              "div",
              { class: "row-actions" },
              button(`Revision ${item.revision}`, () => editCase(item)),
              button("History", () =>
                run(async () => {
                  const result = await api(
                    "GET",
                    `/audit?caseId=${encodeURIComponent(item.caseId)}&limit=100`,
                  );
                  openDialog(
                    "Case history",
                    item.caseId,
                    [],
                    async () => {},
                    "Done",
                  );
                  $("dialog-fields").append(activity(result.events));
                }),
              ),
            ),
          ]),
        )
      : empty(
          "No cases found",
          "Try a different search or import support reports.",
        ),
  );
  pagination($("case-pagination"), data, offset, loadCases);
}
function editCase(item) {
  const fields = [
    "product",
    "errorCode",
    "provider",
    "subject",
    "description",
    "channel",
  ].map((name) => ({
    name,
    label:
      name === "errorCode"
        ? "Error code"
        : name[0].toUpperCase() + name.slice(1),
    type: name === "description" ? "textarea" : "text",
    value: item[name] || "",
    required: name === "product" || name === "subject",
  }));
  if (canOperate())
    fields.push({
      name: "note",
      label: "Reason for revision",
      type: "textarea",
      minLength: 8,
    });
  openDialog(
    `Case ${item.caseId}`,
    `Revision ${item.revision}. Customer identity and original receipt time are preserved.`,
    fields,
    async (values) => {
      const note = values.note;
      delete values.note;
      await api("POST", `/cases/${encodeURIComponent(item.caseId)}/revisions`, {
        expectedRevision: item.revision,
        case: { ...item, ...values },
        note,
      });
      notify("Case revised. Linked evidence may now require review.");
    },
    canOperate() ? "Save revision" : "Close",
  );
  if (!canOperate()) {
    for (const input of $("dialog-fields").querySelectorAll("input,textarea"))
      input.readOnly = true;
    $("dialog-form").onsubmit = (event) => {
      event.preventDefault();
      $("action-dialog").close();
    };
  }
}
async function loadCustomers(offset = state.customerOffset) {
  state.customerOffset = offset;
  const filter = $("customer-filter").value;
  const data = await api(
    "GET",
    `/followups?limit=25&offset=${offset}${filter ? `&status=${filter}` : ""}`,
  );
  $("customer-list").replaceChildren(
    data.followUps.length
      ? table(
          ["Customer", "Incident / cases", "Status", "Response"],
          data.followUps.map((item) => [
            node("strong", {}, item.customerId),
            node(
              "div",
              {},
              item.incidentId,
              node("p", { class: "small muted" }, item.caseIds.join(", ")),
            ),
            badge(item.status),
            item.status === "OPEN" && canOperate()
              ? button("Mark responded", () =>
                  noteDialog(
                    "Confirm customer response",
                    `Record that customer ${item.customerId} has received a response. This records completion; it does not send a message.`,
                    async () => {
                      await api(
                        "POST",
                        `/followups/${encodeURIComponent(item.followUpId)}/complete`,
                        { agent: "demo-agent" },
                      );
                      notify("Customer response recorded.");
                    },
                  ),
                )
              : node(
                  "span",
                  { class: "small muted" },
                  item.completedAt
                    ? `${date(item.completedAt)} · ${item.completedBy}`
                    : "Waiting for an agent",
                ),
          ]),
        )
      : empty(
          "No responses in this view",
          "Confirmed customers appear here when an incident is resolved.",
        ),
  );
  pagination($("customer-pagination"), data, offset, loadCustomers);
}
function activity(events) {
  return events?.length
    ? node(
        "ol",
        { class: "activity-feed" },
        events.map((event) =>
          node(
            "li",
            {},
            node("div", { class: "activity-mark", "aria-hidden": "true" }, "•"),
            node(
              "div",
              {},
              node("strong", {}, event.summary || event.action || event.type),
              node(
                "p",
                { class: "small muted" },
                [
                  event.actor,
                  date(event.at || event.occurredAt),
                  event.target || event.caseId || event.incidentId,
                ]
                  .filter(Boolean)
                  .join(" · "),
              ),
            ),
          ),
        ),
      )
    : empty(
        "No activity yet",
        "Reviewed decisions and revisions will appear here.",
      );
}
async function loadActivity() {
  $("activity-list").replaceChildren(
    activity((await api("GET", "/audit?limit=100")).events),
  );
}
async function loadBenchmarks() {
  state.report = await api("GET", "/evaluation");
  const report = state.report;
  const host = $("benchmark-results");
  host.replaceChildren(
    node(
      "div",
      { class: "callout" },
      node("strong", {}, "Synthetic evaluation"),
      node(
        "p",
        {},
        "These labelled simulations measure repeatable behaviour. They do not establish real-world accuracy. Thresholds are fixed before the separate holdout run.",
      ),
    ),
    node("p", { class: "muted" }, report.dataset),
    table(
      ["Strategy", "Precision", "Recall", "False links", "Detection latency"],
      report.detectors.map((row) => [
        row.detector,
        pct(row.precision),
        pct(row.recall),
        String(row.falsePositives ?? row.falseLinks ?? 0),
        row.detectionLatencyMinutes == null
          ? "No detection"
          : `${Number(row.detectionLatencyMinutes).toFixed(1)} min`,
      ]),
    ),
  );
  if (report.holdout) {
    const holdout = report.holdout;
    host.append(
      node("h3", {}, "Separate synthetic holdout"),
      node(
        "p",
        { class: "muted" },
        `${holdout.dataset.cases} cases · ${holdout.dataset.incidents} incidents · ${holdout.dataset.unrelatedCases} unrelated reports · frozen thresholds`,
      ),
      node(
        "div",
        { class: "table-scroll" },
        table(
          [
            "Strategy",
            "Incidents found",
            "Case recall",
            "Precision",
            "Unrelated linked",
            "Duplicate incidents",
          ],
          holdout.detectors.map((row) => [
            row.detector,
            `${row.incidentsDetected} / ${row.incidents}`,
            pct(row.recall),
            pct(row.precision),
            `${row.unrelatedCasesLinked} / ${row.unrelatedCases}`,
            row.duplicateIncidents,
          ]),
        ),
      ),
    );
    for (const row of holdout.detectors)
      host.append(
        node(
          "details",
          { class: "benchmark-detail" },
          node(
            "summary",
            {},
            `${row.detector} · incident breakdown and latency`,
          ),
          node(
            "div",
            { class: "table-scroll" },
            table(
              ["Incident", "Cases found", "Recall", "Detection from onset"],
              row.perIncident.map((item) => [
                item.label.replace("incident:", ""),
                `${item.linkedCases} / ${item.cases}`,
                pct(item.recall),
                item.detected
                  ? `${item.latencyFromOnsetMinutes.toFixed(1)} min`
                  : "Missed",
              ]),
            ),
          ),
          node(
            "p",
            { class: "small muted" },
            `Pairwise precision ${pct(row.pairwisePrecision)} · recall ${pct(row.pairwiseRecall)} · false links ${row.falseLinks}`,
          ),
        ),
      );
    host.append(
      node(
        "details",
        { class: "benchmark-detail" },
        node("summary", {}, "Methodology and limitations"),
        node(
          "ul",
          {},
          [...holdout.methodology, ...holdout.limitations].map((text) =>
            node("li", {}, text),
          ),
        ),
      ),
    );
  }
}
async function loadAdmin() {
  const [users, keys, audit] = await Promise.all([
    api("GET", "/admin/users"),
    api("GET", "/admin/keys"),
    api("GET", "/admin/audit?limit=50"),
  ]);
  $("user-list").replaceChildren(
    table(
      ["User", "Role", "Status", "Access"],
      users.users.map((user) => [
        user.username,
        user.role,
        badge(user.active ? "ACTIVE" : "DISABLED"),
        button("Edit access", () =>
          openDialog(
            "Edit user access",
            `${user.username}. Changes revoke existing sessions and service keys.`,
            [
              {
                name: "role",
                label: "Role",
                type: "select",
                value: user.role,
                options: ["VIEWER", "AGENT", "ADMIN", "INGESTOR"].map(
                  (role) => [role, role],
                ),
              },
              {
                name: "active",
                label: "Account status",
                type: "select",
                value: String(user.active),
                options: [
                  ["true", "Active"],
                  ["false", "Disabled"],
                ],
              },
            ],
            async (values) => {
              await api(
                "PATCH",
                `/admin/users/${encodeURIComponent(user.userId)}`,
                { role: values.role, active: values.active === "true" },
              );
              notify("User access updated.");
            },
          ),
        ),
      ]),
    ),
  );
  $("key-list").replaceChildren(
    keys.keys.length
      ? table(
          ["Integration", "Role", "Expires", "Access"],
          keys.keys.map((key) => [
            key.label,
            key.role,
            date(key.expiresAt),
            key.active
              ? button("Revoke", () =>
                  noteDialog(
                    "Revoke service access",
                    `Revoke ${key.label} immediately. Integrations using this credential will stop working.`,
                    async () => {
                      await api(
                        "DELETE",
                        `/admin/keys/${encodeURIComponent(key.keyId)}`,
                      );
                      notify("Service key revoked.");
                    },
                  ),
                )
              : badge("REVOKED"),
          ]),
        )
      : empty(
          "No service keys",
          "Create a narrowly scoped key for a trusted integration.",
        ),
  );
  $("security-activity").replaceChildren(activity(audit.events));
}
function openDialog(title, description, fields, submit, label = "Confirm") {
  const dialog = $("action-dialog");
  if (dialog.open) dialog.close();
  $("dialog-title").textContent = title;
  $("dialog-description").textContent = description;
  $("dialog-error").hidden = true;
  $("dialog-submit").textContent = label;
  $("dialog-submit").disabled = false;
  $("dialog-fields").replaceChildren();
  for (const field of fields) {
    const id = `field-${field.name}`;
    let control;
    if (field.type === "select") {
      control = node(
        "select",
        { id, name: field.name },
        field.options.map(([value, text]) => node("option", { value }, text)),
      );
      control.value = field.value ?? field.options[0][0];
    } else {
      control = node(field.type === "textarea" ? "textarea" : "input", {
        id,
        name: field.name,
        type: field.type === "textarea" ? null : field.type || "text",
        value: field.value ?? "",
        required: field.required !== false,
        minlength: field.minLength,
        maxlength:
          field.type === "password"
            ? 128
            : field.type === "textarea"
              ? 4000
              : 255,
        autocomplete: field.type === "password" ? "new-password" : "off",
        rows: field.type === "textarea" ? 4 : null,
      });
    }
    const wrapper = node(
      "label",
      { class: "field", for: id },
      field.label,
      control,
    );
    if (field.help)
      wrapper.append(node("span", { class: "small muted" }, field.help));
    $("dialog-fields").append(wrapper);
  }
  $("dialog-form").onsubmit = async (event) => {
    event.preventDefault();
    if (state.busy) return;
    if (!$("dialog-form").reportValidity()) return;
    state.busy = true;
    document.body.classList.add("busy");
    const values = Object.fromEntries(new FormData($("dialog-form")).entries());
    $("dialog-submit").disabled = true;
    try {
      await submit(values);
      if (dialog.open) dialog.close();
      if (state.principal) await loadCurrent();
    } catch (error) {
      $("dialog-error").textContent = error.message;
      $("dialog-error").hidden = false;
    } finally {
      $("dialog-submit").disabled = false;
      state.busy = false;
      document.body.classList.remove("busy");
    }
  };
  dialog.showModal();
}
function noteDialog(title, description, submit) {
  openDialog(
    title,
    description,
    [{ name: "note", label: "Review note", type: "textarea", minLength: 8 }],
    (values) => submit(values.note),
  );
}
function createUser() {
  openDialog(
    "Add workspace user",
    "Choose the minimum access this person needs. Share the initial password through a private channel.",
    [
      { name: "username", label: "Username", minLength: 3 },
      {
        name: "password",
        label: "Initial password",
        type: "password",
        minLength: 12,
      },
      {
        name: "role",
        label: "Role",
        type: "select",
        options: [
          ["VIEWER", "Viewer — read only"],
          ["AGENT", "Agent — review and respond"],
          ["ADMIN", "Administrator — manage access"],
          ["INGESTOR", "Ingestor — import only"],
        ],
      },
    ],
    async (values) => {
      await api("POST", "/admin/users", values);
      notify("Workspace user created.");
    },
  );
}
function createKey() {
  openDialog(
    "Create service key",
    "The secret is shown once. Store it in your integration’s credential manager.",
    [
      { name: "label", label: "Integration name", minLength: 1 },
      {
        name: "role",
        label: "Role",
        type: "select",
        options: [
          ["INGESTOR", "Ingestor — import only"],
          ["VIEWER", "Viewer — read only"],
          ["AGENT", "Agent — review and respond"],
        ],
      },
      {
        name: "days",
        label: "Valid for days (1–90)",
        type: "number",
        value: "30",
      },
    ],
    async (values) => {
      const result = await api("POST", "/admin/keys", {
        ...values,
        days: Number(values.days),
      });
      $("action-dialog").close();
      await loadAdmin();
      setTimeout(() => {
        openDialog(
          "Save your service key",
          "Copy this secret now. It cannot be retrieved again.",
          [],
          async () => {},
          "I have saved it",
        );
        $("dialog-fields").append(
          node(
            "label",
            { class: "field" },
            "Service key",
            node(
              "textarea",
              { readonly: true, rows: 3, "aria-label": "New service key" },
              result.token || result.key,
            ),
          ),
        );
      }, 0);
    },
  );
}
function importCases() {
  openDialog(
    "Import support cases",
    "Paste a JSON object containing a cases array. Stable case IDs make exact retries safe.",
    [{ name: "json", label: "Case JSON", type: "textarea", minLength: 2 }],
    async (values) => {
      const result = await api("POST", "/cases", parseIntake(values.json));
      notify(`Import complete: ${JSON.stringify(result)}`);
    },
  );
}
function parseIntake(text) {
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    parsed = text
      .trim()
      .split(/\r?\n/)
      .filter(Boolean)
      .map((line) => JSON.parse(line));
  }
  return Array.isArray(parsed) ? { cases: parsed } : parsed;
}
function changePassword() {
  openDialog(
    "Change your password",
    "Existing sessions and service credentials created by your account will be revoked. Sign in again after the change.",
    [
      { name: "currentPassword", label: "Current password", type: "password" },
      {
        name: "password",
        label: "New password",
        type: "password",
        minLength: 12,
      },
    ],
    async (values) => {
      await api("POST", "/auth/password", values);
      showLogin();
      notify("Password updated. Sign in again.");
    },
  );
}
document
  .querySelectorAll("[data-view]")
  .forEach((control) =>
    control.addEventListener("click", () =>
      run(() => navigate(control.dataset.view)),
    ),
  );
$("refresh-button").onclick = () => run(loadCurrent);
$("activity-refresh").onclick = () => run(loadActivity);
$("incident-filter").onchange = () => renderIncidents();
$("more-incidents").onclick = () =>
  run(async () => {
    state.incidentOffset += 100;
    const data = await api(
      "GET",
      `/incidents?limit=100&offset=${state.incidentOffset}`,
    );
    state.incidents.push(...data.incidents);
    $("more-incidents").hidden = !data.hasMore;
    renderIncidents();
  }, false);
$("timeline-toggle").onclick = () => {
  state.showTimelineTable = !state.showTimelineTable;
  $("timeline-table").hidden = !state.showTimelineTable;
  $("timeline-toggle").setAttribute(
    "aria-expanded",
    String(state.showTimelineTable),
  );
};
let searchTimer;
$("case-search").oninput = () => {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(() => run(() => loadCases(0)), 300);
};
$("customer-filter").onchange = () => run(() => loadCustomers(0));
$("create-user").onclick = createUser;
$("create-key").onclick = createKey;
$("import-button").onclick = importCases;
$("security-button").onclick = changePassword;
$("dialog-close").onclick = $("dialog-cancel").onclick = () =>
  $("action-dialog").close();
$("action-dialog").addEventListener("close", (event) => {
  // A queued close can arrive after the same dialog has reopened.
  if (!event.currentTarget.open) $("dialog-fields").replaceChildren();
});
$("export-report").onclick = () => {
  if (!state.report) return;
  const url = URL.createObjectURL(
    new Blob([JSON.stringify(state.report, null, 2)], {
      type: "application/json",
    }),
  );
  const link = node("a", { href: url, download: "casesignal-evaluation.json" });
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
};
$("replay-button").onclick = () =>
  run(async () => {
    const result = await api("POST", "/replay");
    notify(`Replay complete. ${JSON.stringify(result)}`);
  });
$("logout-button").onclick = () =>
  run(async () => {
    await api("POST", "/auth/logout");
    showLogin();
  });
$("intake-form").onsubmit = (event) => {
  event.preventDefault();
  run(async () => {
    const result = await api(
      "POST",
      "/cases",
      parseIntake($("intake-json").value),
    );
    $("intake-json").value = "";
    notify(`Import complete. ${JSON.stringify(result)}`);
  });
};
$("login-form").onsubmit = async (event) => {
  event.preventDefault();
  const submit = $("login-form").querySelector("button");
  submit.disabled = true;
  $("login-error").hidden = true;
  try {
    const data = await api("POST", "/auth/login", {
      tenant: $("login-tenant").value.trim(),
      username: $("login-user").value.trim(),
      password: $("login-password").value,
    });
    $("login-password").value = "";
    await authenticated(data);
  } catch (error) {
    $("login-password").value = "";
    $("login-error").textContent = error.message;
    $("login-error").hidden = false;
  } finally {
    submit.disabled = false;
  }
};
run(async () => {
  try {
    await authenticated(await api("GET", "/auth/me"));
  } catch (error) {
    if (error.status === 401) showLogin();
    else throw error;
  }
});
