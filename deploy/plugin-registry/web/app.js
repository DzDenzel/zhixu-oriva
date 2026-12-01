(function (root) {
  "use strict";

  var MAX_URL_LENGTH = 2048;

  function hasControlOrWhitespace(value) {
    for (var i = 0; i < value.length; i += 1) {
      var code = value.charCodeAt(i);
      if (code <= 0x20 || (code >= 0x7f && code <= 0x9f) || /\s/.test(value.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  function safeHttpUrl(raw) {
    if (typeof raw !== "string") return null;
    var trimmed = raw.trim();
    if (!trimmed || trimmed.length > MAX_URL_LENGTH) return null;
    if (hasControlOrWhitespace(trimmed) || trimmed.indexOf("\\") !== -1) return null;
    var lower = trimmed.toLowerCase();
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null;
    try {
      var parsed = new URL(trimmed);
      if (parsed.protocol !== "http:" && parsed.protocol !== "https:") return null;
      if (!parsed.hostname || parsed.username || parsed.password) return null;
      if (trimmed.slice(trimmed.indexOf("://") + 3).split(/[/?#]/)[0].includes("@")) return null;
      return parsed.href;
    } catch (_err) {
      return null;
    }
  }

  var SAFE_ARTIFACT_REL_PATTERN = /^(?:\.\/)?artifacts\/([A-Za-z0-9._-]+)$/;
  var SAFE_ARTIFACT_FILENAME_PATTERN = /^[A-Za-z0-9._-]+$/;

  function isSafeArtifactFilename(name) {
    if (!name || name.includes("..") || name.length > 180 || name === ".") return false;
    if (!SAFE_ARTIFACT_FILENAME_PATTERN.test(name)) return false;
    return name.endsWith(".plp") || name.endsWith(".pljs");
  }

  function safeDownloadUrl(raw, baseHref) {
    if (typeof raw !== "string") return null;
    var trimmed = raw.trim();
    if (!trimmed || trimmed.length > MAX_URL_LENGTH) return null;
    if (hasControlOrWhitespace(trimmed) || trimmed.indexOf("\\") !== -1) return null;
    if (trimmed.indexOf("?") !== -1 || trimmed.indexOf("#") !== -1) return null;
    if (trimmed.startsWith("//")) return null;

    var relMatch = SAFE_ARTIFACT_REL_PATTERN.exec(trimmed);
    if (relMatch) {
      if (!isSafeArtifactFilename(relMatch[1])) return null;
      if (baseHref && (baseHref.startsWith("http://") || baseHref.startsWith("https://"))) {
        try {
          var base = new URL(baseHref);
          var resolved = new URL("./artifacts/" + relMatch[1], base);
          if (resolved.origin !== base.origin || resolved.search || resolved.hash) return null;
          return safeHttpUrl(resolved.href);
        } catch (_err) {
          return null;
        }
      }
      return "./artifacts/" + relMatch[1];
    }

    var safeAbs = safeHttpUrl(trimmed);
    if (!safeAbs || !baseHref) return null;
    try {
      var targetUrl = new URL(safeAbs);
      var originUrl = new URL(baseHref);
      if (targetUrl.origin !== originUrl.origin) return null;
      if (targetUrl.search || targetUrl.hash) return null;
      var expectedArtifactsDir = new URL("./artifacts/", originUrl);
      if (targetUrl.origin !== expectedArtifactsDir.origin) return null;
      if (!targetUrl.pathname.startsWith(expectedArtifactsDir.pathname)) return null;
      var remainder = targetUrl.pathname.slice(expectedArtifactsDir.pathname.length);
      if (!isSafeArtifactFilename(remainder)) return null;
      return targetUrl.href;
    } catch (_err) {
      return null;
    }
  }

  var capabilityLabels = new Map([
    ["QUERY_TODAY", "读取今日安排"],
    ["FEEDBACK", "显示提示反馈"],
    ["OVERLAY", "在其他应用上方显示内容"],
    ["ACCESSIBILITY", "使用系统无障碍功能"],
    ["HOME", "返回手机主屏幕"],
    ["HAPTIC", "触发振动反馈"]
  ]);

  function capabilityLabel(value) {
    return capabilityLabels.get(value) || "其他权限，请在手机上查看";
  }

  function pluginCategory(plugin) {
    var caps = Array.isArray(plugin.requiredCapabilities) ? plugin.requiredCapabilities : [];
    if (caps.some(function (cap) { return ["FEEDBACK", "OVERLAY", "ACCESSIBILITY", "HOME"].includes(cap); })) return "focus";
    if (caps.includes("QUERY_TODAY")) return "rhythm";
    return "tools";
  }

  function filterPlugins(plugins, query, typeFilter) {
    var list = Array.isArray(plugins) ? plugins : [];
    var needle = typeof query === "string" ? query.trim().toLowerCase() : "";
    var category = ["focus", "rhythm", "tools"].includes(typeFilter) ? typeFilter : "all";
    return list.filter(function (plugin) {
      if (!plugin || (category !== "all" && pluginCategory(plugin) !== category)) return false;
      if (!needle) return true;
      var haystack = [
        plugin.name,
        plugin.id,
        plugin.description,
        plugin.author,
        plugin.license,
        Array.isArray(plugin.requiredCapabilities) ? plugin.requiredCapabilities.map(capabilityLabel).join(" ") : ""
      ]
        .filter(Boolean)
        .join(" ")
        .toLowerCase();
      return haystack.indexOf(needle) !== -1;
    });
  }

  function appendBadge(doc, parent, text, extraClass) {
    var span = doc.createElement("span");
    span.className = extraClass ? "badge " + extraClass : "badge";
    span.textContent = text;
    parent.appendChild(span);
    return span;
  }

  function appendMetaRow(doc, dl, label, value, isUrl) {
    if (value === undefined || value === null || String(value).trim() === "") return;
    var dt = doc.createElement("dt");
    dt.textContent = label;
    var dd = doc.createElement("dd");
    if (isUrl) {
      var safeUrl = safeHttpUrl(String(value));
      if (safeUrl) {
        var anchor = doc.createElement("a");
        anchor.href = safeUrl;
        anchor.target = "_blank";
        anchor.rel = "noopener noreferrer";
        anchor.textContent = safeUrl;
        dd.appendChild(anchor);
      } else {
        var blocked = doc.createElement("span");
        blocked.className = "badge badge-crimson";
        blocked.textContent = "已拦截不安全链接";
        dd.appendChild(blocked);
      }
    } else {
      dd.textContent = String(value);
    }
    dl.appendChild(dt);
    dl.appendChild(dd);
  }

  function createPluginCard(doc, plugin, baseHref, onCopy, fingerprints = []) {
    var article = doc.createElement("article");
    article.className = "plugin-card";

    var head = doc.createElement("div");
    head.className = "card-head";

    var titleWrap = doc.createElement("div");
    var title = doc.createElement("h3");
    title.className = "card-title";
    title.textContent = String(plugin.name || plugin.id || "");
    var subtitle = doc.createElement("p");
    subtitle.className = "card-subtitle";
    subtitle.textContent = "社区精选" + (plugin.version ? " · " + plugin.version : "") + (plugin.author ? " · " + plugin.author : "");
    titleWrap.appendChild(title);
    titleWrap.appendChild(subtitle);

    var category = pluginCategory(plugin);
    var icon = doc.createElement("span");
    icon.className = "store-icon store-icon-" + category;
    icon.setAttribute("aria-hidden", "true");
    icon.textContent = { focus: "◉", rhythm: "◷", tools: "◇" }[category];
    head.appendChild(icon);
    head.appendChild(titleWrap);
    article.appendChild(head);

    var desc = doc.createElement("p");
    desc.className = "card-desc";
    desc.textContent = plugin.description ? String(plugin.description) : "暂无简介";
    article.appendChild(desc);

    var caps = Array.isArray(plugin.requiredCapabilities) ? plugin.requiredCapabilities : [];
    var capList = doc.createElement("div");
    capList.className = "cap-list";
    if (caps.length === 0) {
      appendBadge(doc, capList, "无需额外权限");
    } else {
      for (var label of new Set(caps.map(capabilityLabel))) {
        appendBadge(doc, capList, label);
      }
    }
    article.appendChild(capList);

    var details = doc.createElement("dialog");
    details.className = "detail-dialog";
    details.setAttribute("aria-label", title.textContent + " · 安全校验与详情");
    var detailTitle = doc.createElement("h2");
    detailTitle.textContent = title.textContent + " · 安全校验与详情";
    details.appendChild(detailTitle);
    var fullDescription = doc.createElement("p");
    fullDescription.textContent = desc.textContent;
    details.appendChild(fullDescription);
    var safety = doc.createElement("p");
    safety.className = "safety-note";
    safety.textContent = "请在手机知序「设置 › 插件」中安装。客户端会核验文件 SHA-256 与签名证书指纹，请通过独立可信渠道核对这些信息。";
    details.appendChild(safety);

    var dl = doc.createElement("dl");
    dl.className = "meta-table";
    appendMetaRow(doc, dl, "插件标识", plugin.id, false);
    appendMetaRow(doc, dl, "产物路径", plugin.downloadUrl, false);
    appendMetaRow(doc, dl, "入口", plugin.entryPoint, false);
    appendMetaRow(doc, dl, "作者", plugin.author, false);
    appendMetaRow(doc, dl, "许可证", plugin.license, false);
    appendMetaRow(doc, dl, "主页", plugin.homepage, true);
    appendMetaRow(doc, dl, "仓库", plugin.repository, true);
    for (var fingerprint of fingerprints) {
      appendMetaRow(doc, dl, "证书指纹", fingerprint, false);
    }
    details.appendChild(dl);

    var shaValue = String(plugin.sha256 || "");
    var hashRow = doc.createElement("div");
    hashRow.className = "hash-row";
    var hashCode = doc.createElement("code");
    hashCode.className = "hash-code";
    hashCode.title = shaValue;
    hashCode.textContent = "SHA-256: " + shaValue;
    var copyHashBtn = doc.createElement("button");
    copyHashBtn.type = "button";
    copyHashBtn.className = "outline-btn";
    copyHashBtn.textContent = "复制校验和";
    copyHashBtn.addEventListener("click", function () {
      copyDetail(shaValue, "已复制包 SHA-256");
    });
    hashRow.appendChild(hashCode);
    hashRow.appendChild(copyHashBtn);
    if (shaValue) details.appendChild(hashRow);

    var actions = doc.createElement("div");
    actions.className = "card-actions";
    var downloadSafe = safeDownloadUrl(plugin.downloadUrl, baseHref);
    if (downloadSafe) {
      var dlLink = doc.createElement("a");
      dlLink.href = downloadSafe;
      dlLink.setAttribute("download", "");
      dlLink.textContent = "下载签名包";
      actions.appendChild(dlLink);
    } else {
      appendBadge(doc, actions, "下载地址不可用", "badge-crimson");
    }
    var copyIdBtn = doc.createElement("button");
    copyIdBtn.type = "button";
    copyIdBtn.className = "ghost-btn";
    copyIdBtn.textContent = "复制插件 ID";
    copyIdBtn.addEventListener("click", function () {
      copyDetail(String(plugin.id || ""), "已复制插件标识");
    });
    actions.appendChild(copyIdBtn);
    var close = doc.createElement("button");
    close.type = "button";
    close.className = "outline-btn";
    close.textContent = "关闭";
    close.addEventListener("click", function () { details.close(); });
    actions.appendChild(close);
    details.appendChild(actions);
    var copyStatus = doc.createElement("p");
    copyStatus.className = "detail-status";
    copyStatus.setAttribute("role", "status");
    details.appendChild(copyStatus);
    function copyDetail(text, label) {
      if (onCopy) onCopy(text, label, function (status) { copyStatus.textContent = status; });
    }
    article.appendChild(details);

    var cardActions = doc.createElement("div");
    cardActions.className = "card-actions";
    var copyAddress = doc.createElement("button");
    copyAddress.type = "button";
    copyAddress.className = "seal-btn";
    copyAddress.textContent = "复制目录地址";
    copyAddress.addEventListener("click", function () {
      if (onCopy) onCopy(resolveCatalogHref(baseHref), "已复制目录地址");
    });
    var open = doc.createElement("button");
    open.type = "button";
    open.className = "outline-btn";
    open.textContent = "查看安全校验与详情";
    open.addEventListener("click", function () {
      copyStatus.textContent = "";
      details.showModal();
    });
    cardActions.appendChild(copyAddress);
    cardActions.appendChild(open);
    article.appendChild(cardActions);

    return article;
  }

  function renderCatalogState(doc, elements, catalog, siteMeta, options) {
    var opts = options || {};
    var query = opts.query || "";
    var typeFilter = opts.typeFilter || "all";
    var baseHref = opts.baseHref || "";
    var onCopy = opts.onCopy || null;

    var sourceId = String((catalog && catalog.sourceId) || (siteMeta && siteMeta.sourceId) || "—");
    var plugins = Array.isArray(catalog && catalog.plugins) ? catalog.plugins : [];

    elements.siteTitle.textContent = String((siteMeta && siteMeta.sourceName) || "开源插件商店");
    elements.siteDescription.textContent = "发现社区插件，复制目录地址后在手机知序「设置 › 插件」中添加。";
    if (elements.sourceDescription) {
      elements.sourceDescription.textContent = siteMeta?.sourceDescription || "";
      elements.sourceDescription.hidden = !elements.sourceDescription.textContent;
    }


    elements.sourceIdText.textContent = sourceId;
    var catalogHref = baseHref ? resolveCatalogHref(baseHref) : "./catalog.json";
    elements.catalogUrlText.textContent = catalogHref;

    elements.fingerprintList.replaceChildren();
    var fps = Array.isArray(siteMeta && siteMeta.trustedFingerprints) ? siteMeta.trustedFingerprints : [];
    if (fps.length === 0) {
      var noFp = doc.createElement("p");
      noFp.className = "safety-note";
      noFp.textContent = "此目录尚未提供证书指纹，在手机上只能浏览。";
      elements.fingerprintList.appendChild(noFp);
    } else {
      for (var i = 0; i < fps.length; i += 1) {
        (function (fp) {
          var row = doc.createElement("div");
          row.className = "copy-row";
          var code = doc.createElement("code");
          code.className = "mono-box";
          code.textContent = String(fp);
          var btn = doc.createElement("button");
          btn.type = "button";
          btn.className = "seal-btn";
          btn.textContent = "复制指纹";
          btn.addEventListener("click", function () {
            if (onCopy) onCopy(String(fp), "已复制信任锚 SHA-256 指纹");
          });
          row.appendChild(code);
          row.appendChild(btn);
          elements.fingerprintList.appendChild(row);
        })(fps[i]);
      }
    }

    var filtered = filterPlugins(plugins, query, typeFilter);
    elements.resultSummary.textContent =
      "显示 " + String(filtered.length) + " / " + String(plugins.length) + " 个收录插件";

    elements.pluginGrid.replaceChildren();
    if (plugins.length === 0) {
      elements.statusPanel.hidden = false;
      elements.statusPanel.className = "status-panel";
      elements.statusPanel.textContent = "这里暂时没有收录插件。";
      return;
    }
    if (filtered.length === 0) {
      elements.statusPanel.hidden = false;
      elements.statusPanel.className = "status-panel";
      elements.statusPanel.textContent = "没有匹配的插件。试试其他关键词或分类。";
      return;
    }

    elements.statusPanel.hidden = true;
    for (var j = 0; j < filtered.length; j += 1) {
      elements.pluginGrid.appendChild(createPluginCard(doc, filtered[j], baseHref, onCopy, fps));
    }
  }

  function resolveCatalogHref(pageHref) {
    try {
      return new URL("./catalog.json", pageHref).href;
    } catch (_err) {
      return "./catalog.json";
    }
  }

  function copyText(text, label, showToast) {
    if (!text) return;
    if (typeof navigator !== "undefined" && navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      navigator.clipboard.writeText(text).then(
        function () { showToast(label); },
        function () { fallbackCopy(text, label, showToast); }
      );
      return;
    }
    fallbackCopy(text, label, showToast);
  }

  function fallbackCopy(text, label, showToast) {
    var area = document.createElement("textarea");
    area.value = text;
    area.setAttribute("readonly", "");
    area.className = "clipboard-buffer";
    area.tabIndex = -1;
    area.setAttribute("aria-label", "复制内容");
    var focused = document.activeElement;
    (focused && focused.closest("dialog[open]") || document.body).appendChild(area);
    try {
      area.focus({ preventScroll: true });
      area.select();
      var copied = Boolean(document.execCommand("copy"));
      showToast(copied ? label : "复制失败，请手动选中复制");
    } catch (_err) {
      showToast("复制失败，请手动选中复制");
    } finally {
      area.remove();
      if (focused) focused.focus({ preventScroll: true });
    }
  }

  function initBrowserApp() {
    if (typeof document === "undefined") return;
    var elements = {
      siteTitle: document.getElementById("site-title"),
      siteDescription: document.getElementById("site-description"),
      sourceDescription: document.getElementById("source-description"),
      catalogUrlText: document.getElementById("catalog-url-text"),
      sourceIdText: document.getElementById("source-id-text"),
      fingerprintList: document.getElementById("fingerprint-list"),
      searchInput: document.getElementById("search-input"),
      resultSummary: document.getElementById("result-summary"),
      statusPanel: document.getElementById("status-panel"),
      pluginGrid: document.getElementById("plugin-grid"),
      copyCatalogBtn: document.getElementById("copy-catalog-url"),
      copySourceIdBtn: document.getElementById("copy-source-id"),
      themeToggle: document.getElementById("theme-toggle"),
      toast: document.getElementById("copy-toast")
    };
    if (!elements.pluginGrid) return;

    var toastTimer = null;
    function showToast(msg) {
      elements.toast.textContent = msg;
      elements.toast.hidden = false;
      if (toastTimer) clearTimeout(toastTimer);
      toastTimer = setTimeout(function () {
        elements.toast.hidden = true;
      }, 2400);
    }

    var state = {
      catalog: null,
      siteMeta: null,
      query: "",
      typeFilter: "all"
    };

    function rerender() {
      if (!state.catalog) return;
      renderCatalogState(document, elements, state.catalog, state.siteMeta, {
        query: state.query,
        typeFilter: state.typeFilter,
        baseHref: window.location.href,
        onCopy: function (value, msg, announce) { copyText(value, msg, announce || showToast); }
      });
    }

    elements.copyCatalogBtn.addEventListener("click", function () {
      copyText(elements.catalogUrlText.textContent, "已复制目录 JSON 地址", showToast);
    });
    elements.copySourceIdBtn.addEventListener("click", function () {
      copyText(elements.sourceIdText.textContent, "已复制来源 ID", showToast);
    });

    elements.searchInput.addEventListener("input", function (evt) {
      state.query = evt.target.value || "";
      rerender();
    });

    var filterBtns = document.querySelectorAll(".filter-btn");
    for (var i = 0; i < filterBtns.length; i += 1) {
      filterBtns[i].addEventListener("click", function (evt) {
        var btn = evt.currentTarget;
        state.typeFilter = btn.getAttribute("data-type") || "all";
        for (var k = 0; k < filterBtns.length; k += 1) {
          var active = filterBtns[k] === btn;
          filterBtns[k].classList.toggle("is-active", active);
          filterBtns[k].setAttribute("aria-pressed", active ? "true" : "false");
        }
        rerender();
      });
    }

    elements.themeToggle.addEventListener("click", function () {
      var html = document.documentElement;
      var current = html.getAttribute("data-theme");
      var prefersDark = window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches;
      var next = current ? (current === "dark" ? "light" : "dark") : (prefersDark ? "light" : "dark");
      html.setAttribute("data-theme", next);
      elements.themeToggle.setAttribute("aria-pressed", next === "dark" ? "true" : "false");
      elements.themeToggle.textContent = next === "dark" ? "切换宣纸" : "切换夜墨";
    });

    Promise.all([
      fetch("./catalog.json").then(function (resp) {
        if (!resp.ok) throw new Error("catalog.json HTTP " + resp.status);
        return resp.json();
      }),
      fetch("./site-meta.json")
        .then(function (resp) { return resp.ok ? resp.json() : null; })
        .catch(function () { return null; })
    ])
      .then(function (results) {
        var catalog = results[0];
        if (!catalog || typeof catalog !== "object" || !Array.isArray(catalog.plugins)) {
          throw new Error("目录 JSON 结构无效");
        }
        state.catalog = catalog;
        state.siteMeta = results[1];
        rerender();
      })
      .catch(function () {
        elements.siteTitle.textContent = "目录加载失败";
        elements.siteDescription.textContent = "无法读取静态目录数据。";
        elements.statusPanel.hidden = false;
        elements.statusPanel.className = "status-panel is-error";
        elements.statusPanel.textContent = window.location.protocol === "file:"
          ? "请通过站点地址访问开源插件商店。"
          : "暂时无法读取目录，请稍后重试。";
      });
  }

  if (typeof document !== "undefined") {
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", initBrowserApp);
    } else {
      initBrowserApp();
    }
  }

  if (typeof module !== "undefined" && module.exports) {
    module.exports = {
      safeHttpUrl: safeHttpUrl,
      safeDownloadUrl: safeDownloadUrl,
      filterPlugins: filterPlugins,
      renderCatalogState: renderCatalogState,
      createPluginCard: createPluginCard
    };
  }
})(typeof globalThis !== "undefined" ? globalThis : this);
