// 【模块职责】绑定作战大屏外壳控件、离线 JSON 取证包导入验真、FPS 采样显示与账号抽屉下钻。
// 【上游入口与下游输出】调用 mock_feed、l121_forensics_contract 与 topology.mountTopology，零写请求。
// 【线程模型与不变量】纯浏览器主线程事件驱动，严格遵循 default-src 'self' CSP，不注入内联脚本或样式。
// 【安全修改指南】变更控件 ID 或事件绑定后需同步验证 1920x1080 浏览器交互验收脚本。

import { validateForensicsBundle, verifyEvidenceHashChain } from "./l121_forensics_contract.js";
import { generateMockForensicsFeed } from "./mock_feed.js";
import { mountTopology } from "./topology.js";
import { EDGE_AUCTION, EDGE_CYCLE, EDGE_STAR } from "./topology_patterns.js";

const els = {
  canvas: document.getElementById("topology-canvas"),
  fps: document.getElementById("metric-fps"),
  graph: document.getElementById("metric-graph"),
  chain: document.getElementById("metric-chain"),
  fileInput: document.getElementById("bundle-file"),
  resetMockBtn: document.getElementById("btn-reset-mock"),
  toggleStar: document.getElementById("toggle-star"),
  toggleCycle: document.getElementById("toggle-cycle"),
  toggleAuction: document.getElementById("toggle-auction"),
  toggleOnlyPatterns: document.getElementById("toggle-only-patterns"),
  cntStar: document.getElementById("cnt-star"),
  cntCycle: document.getElementById("cnt-cycle"),
  cntAuction: document.getElementById("cnt-auction"),
  taintSlider: document.getElementById("taint-slider"),
  taintVal: document.getElementById("taint-val"),
  searchForm: document.getElementById("search-form"),
  accountSearch: document.getElementById("account-search"),
  hopSelect: document.getElementById("hop-select"),
  clearFilterBtn: document.getElementById("btn-clear-filter"),
  statusNote: document.getElementById("status-note"),
  drawerEmpty: document.getElementById("drawer-empty"),
  drawerContent: document.getElementById("drawer-content"),
  dAccount: document.getElementById("d-account"),
  dTaint: document.getElementById("d-taint"),
  dDegree: document.getElementById("d-degree"),
  dInAmount: document.getElementById("d-inamount"),
  dPatterns: document.getElementById("d-patterns"),
  dEvidence: document.getElementById("d-evidence"),
  dBans: document.getElementById("d-bans"),
  dEdges: document.getElementById("d-edges"),
};

let mounted = null;
let lastMetricPaint = 0;

function clearChildren(node) {
  while (node.firstChild) {
    node.removeChild(node.firstChild);
  }
}

function appendTextItem(listEl, text) {
  const li = document.createElement("li");
  li.textContent = text;
  listEl.appendChild(li);
}

function renderDrawer(details) {
  if (!details) {
    els.drawerEmpty.hidden = false;
    els.drawerContent.hidden = true;
    return;
  }
  els.drawerEmpty.hidden = true;
  els.drawerContent.hidden = false;
  els.dAccount.textContent = details.accountId;
  els.dTaint.textContent = details.taint.toFixed(3);
  els.dDegree.textContent = `${details.inDegree} / ${details.outDegree}`;
  els.dInAmount.textContent = details.inAmount.toLocaleString("en-US");

  clearChildren(els.dPatterns);
  const patternTags = [];
  if ((details.patternMask & EDGE_STAR) !== 0) {
    patternTags.push({ label: "星型归集", cls: "star" });
  }
  if ((details.patternMask & EDGE_CYCLE) !== 0) {
    patternTags.push({ label: "闭环洗金", cls: "cycle" });
  }
  if ((details.patternMask & EDGE_AUCTION) !== 0) {
    patternTags.push({ label: "溢价拍卖", cls: "auction" });
  }
  if (patternTags.length === 0) {
    patternTags.push({ label: "常规账号", cls: "" });
  }
  for (const tag of patternTags) {
    const span = document.createElement("span");
    span.className = tag.cls ? `badge ${tag.cls}` : "badge";
    span.textContent = tag.label;
    els.dPatterns.appendChild(span);
  }

  clearChildren(els.dEvidence);
  if (details.evidence.length === 0) {
    appendTextItem(els.dEvidence, "无关联 FairPlay 证据记录");
  } else {
    for (const item of details.evidence) {
      appendTextItem(els.dEvidence, `#${item.id} [${item.verdict}] ${item.category} score=${item.score}`);
    }
  }

  clearChildren(els.dBans);
  if (details.bans.length === 0) {
    appendTextItem(els.dBans, "无关联封禁记录");
  } else {
    for (const ban of details.bans) {
      const state = ban.active ? "ACTIVE" : "LIFTED";
      appendTextItem(els.dBans, `#${ban.id} [${state}] ${ban.reason} (${ban.actor})`);
    }
  }

  clearChildren(els.dEdges);
  for (const edge of details.relatedEdges.slice(0, 15)) {
    appendTextItem(
      els.dEdges,
      `${edge.src} -> ${edge.dst} | ${edge.channel} | amt=${edge.amount} | ratio=${edge.deviationRatio}x`
    );
  }
}

function updateMetricsBar(metrics) {
  const now = performance.now();
  if (now - lastMetricPaint < 120) {
    return;
  }
  lastMetricPaint = now;
  const suffix = metrics.degraded ? " [降级]" : "";
  els.fps.textContent = `FPS: ${metrics.fps} (${metrics.avgFrameMs}ms)${suffix}`;
  els.fps.className = metrics.fps >= 50 ? "pill ok" : "pill warn";
  els.graph.textContent = `节点: ${metrics.visibleNodes}/${metrics.totalNodes} · 边: ${metrics.visibleEdges}/${metrics.totalEdges}`;
  els.cntStar.textContent = String(metrics.starHubs);
  els.cntCycle.textContent = String(metrics.cycleEdges);
  els.cntAuction.textContent = String(metrics.auctionEdges);
}

function syncFilters() {
  if (!mounted) {
    return;
  }
  mounted.engine.setHighlights({
    star: els.toggleStar.checked,
    cycle: els.toggleCycle.checked,
    auction: els.toggleAuction.checked,
  });
  const taintThreshold = Number(els.taintSlider.value);
  els.taintVal.textContent = taintThreshold.toFixed(2);
  const res = mounted.engine.setFilter({
    taintThreshold,
    accountId: els.accountSearch.value.trim(),
    hops: Number(els.hopSelect.value),
    onlyPatterns: els.toggleOnlyPatterns.checked,
  });
  if (res.matchedAccountIndex >= 0) {
    renderDrawer(mounted.engine.getNodeDetails(res.matchedAccountIndex));
  }
}

async function loadBundle(rawBundle) {
  const check = validateForensicsBundle(rawBundle);
  if (!check.valid) {
    els.chain.textContent = `契约错误: ${check.errors[0]}`;
    els.chain.className = "pill err";
    return;
  }
  if (!check.bundle.chainVerifiable) {
    els.chain.textContent = `契约 ${check.bundle.contractLabel || check.bundle.sourceSchemaVersion} 无逐行哈希链（跳过链验真）`;
    els.chain.className = "pill warn";
  } else {
    const verify = await verifyEvidenceHashChain(check.bundle.evidenceChain);
    if (verify.valid) {
      els.chain.textContent = `证据链验真通过 (${verify.checkedCount} 条)`;
      els.chain.className = "pill ok";
    } else {
      els.chain.textContent = `证据链篡改 @${verify.brokenIndex}`;
      els.chain.className = "pill err";
    }
  }

  if (mounted) {
    mounted.destroy();
  }
  mounted = mountTopology(els.canvas, check.bundle, {
    onSelect: renderDrawer,
    onMetrics: updateMetricsBar,
  });
  window.__WARROOM__ = mounted.engine;
  renderDrawer(null);
  syncFilters();
  els.statusNote.textContent = `已加载 ${check.bundle.contractLabel || check.bundle.source.kind} (${check.bundle.fundTopologyEdges.length} 边 · ${check.bundle.signals.length} 信号)`;
}

async function loadMockBaseline() {
  const { bundle } = await generateMockForensicsFeed({ nodeCount: 2000, edgeCount: 5000 });
  await loadBundle(bundle);
}

els.toggleStar.addEventListener("change", syncFilters);
els.toggleCycle.addEventListener("change", syncFilters);
els.toggleAuction.addEventListener("change", syncFilters);
els.toggleOnlyPatterns.addEventListener("change", syncFilters);
els.taintSlider.addEventListener("input", syncFilters);

els.searchForm.addEventListener("submit", (event) => {
  event.preventDefault();
  syncFilters();
});

els.clearFilterBtn.addEventListener("click", () => {
  els.accountSearch.value = "";
  els.taintSlider.value = "0";
  els.toggleOnlyPatterns.checked = false;
  syncFilters();
});

els.resetMockBtn.addEventListener("click", () => {
  loadMockBaseline();
});

els.fileInput.addEventListener("change", async (event) => {
  const file = event.target.files && event.target.files[0];
  if (!file) {
    return;
  }
  try {
    const parsed = JSON.parse(await file.text());
    await loadBundle(parsed);
  } catch (err) {
    els.chain.textContent = `导入失败: ${err.message}`;
    els.chain.className = "pill err";
  }
});

loadMockBaseline();
