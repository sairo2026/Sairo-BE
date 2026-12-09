const assert = require("node:assert/strict");
const { access, readFile, writeFile } = require("node:fs/promises");
const { createRequire } = require("node:module");
const path = require("node:path");

const ui = {
  properties: { input: "매물 검색", table: "매물 목록", id: "propertyId", empty: "조건에 맞는 매물이 없습니다." },
  customers: { input: "고객 검색", table: "고객 목록", id: "customerId", empty: "조건에 맞는 고객이 없습니다." },
};
const timeout = 18000;
const percentile = (values, ratio) => values[Math.ceil(values.length * ratio) - 1] ?? null;
const pause = (milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds));

function local(url) {
  const parsed = new URL(url);
  assert.ok(parsed.protocol === "http:" && ["localhost", "127.0.0.1"].includes(parsed.hostname));
  assert.ok(!parsed.username && !parsed.password && !parsed.search && !parsed.hash);
  return parsed.origin;
}

async function probe(browser, tenant, config, results, device, devices, diagnostic, ready) {
  const context = await browser.newContext({ ...devices[device], locale: "ko-KR", serviceWorkers: "block" });
  const { origin } = config;
  try {
    const page = await context.newPage();
    await page.addInitScript(() => {
      performance.setResourceTimingBufferSize(1200);
      const metrics = {
        lcpMs: null, layoutShift: 0, longestInteractionMs: null,
        longTasks: 0, longTaskMs: 0, heapUsedBytes: null,
      };
      window.__sairoWorkMetrics = metrics;
      let shiftStart = -Infinity;
      let lastShift = -Infinity;
      let windowScore = 0;
      const observe = (type, handle, options = {}) => {
        if (!PerformanceObserver.supportedEntryTypes.includes(type)) return;
        const observer = new PerformanceObserver(list => {
          for (const entry of list.getEntries()) handle(entry);
        });
        observer.observe({ type, buffered: true, ...options });
      };
      observe("largest-contentful-paint", (entry) => { metrics.lcpMs = entry.startTime; });
      observe("layout-shift", (entry) => {
        if (entry.hadRecentInput) return;
        if (entry.startTime - lastShift >= 1000 || entry.startTime - shiftStart >= 5000) {
          shiftStart = entry.startTime;
          windowScore = 0;
        }
        windowScore += entry.value;
        lastShift = entry.startTime;
        metrics.layoutShift = Math.max(metrics.layoutShift, windowScore);
      });
      observe("event", (entry) => {
        if (entry.interactionId > 0) {
          metrics.longestInteractionMs = Math.max(metrics.longestInteractionMs ?? 0, entry.duration);
        }
      }, { durationThreshold: 16 });
      observe("longtask", (entry) => {
        metrics.longTasks++;
        metrics.longTaskMs += entry.duration;
      });
    });

    await context.route("**/*", (route) => {
      const request = route.request();
      const url = new URL(request.url());
      const read = ["GET", "HEAD", "OPTIONS"].includes(request.method());
      const login = request.method() === "POST" && url.pathname === "/api/auth/login";
      return url.origin === origin && (read || login) ? route.continue() : route.abort();
    });
    diagnostic.stage = "로그인 폼";
    await page.goto(origin + "/login/email", { waitUntil: "networkidle", timeout: 45000 });
    await page.getByLabel("이메일 주소").fill(tenant.email);
    await page.locator("input[type=password]").fill(tenant.password);
    diagnostic.stage = "이메일 로그인 요청";
    const [login] = await Promise.all([
      page.waitForResponse(r => new URL(r.url()).pathname === "/api/auth/login" && r.request().method() === "POST", { timeout }),
      page.getByRole("button", { name: "로그인하기", exact: true }).click({ timeout }),
    ]);
    assert.ok(login.ok(), "격리 로그인");
    diagnostic.stage = "사무소 접근 상태";
    const auth = await context.request.get(origin + "/api/auth/context", { timeout });
    assert.ok(auth.ok());
    const identity = await auth.json();
    diagnostic.officeMatched = identity.officeId === tenant.officeId;
    diagnostic.access = identity.accessCondition;
    diagnostic.role = identity.role;
    diagnostic.reconsentRequired = identity.reconsentRequired === true;
    assert.ok(diagnostic.officeMatched && identity.accessCondition === "ACTIVE");
    assert.ok(["OWNER", "AGENT"].includes(identity.role) && !diagnostic.reconsentRequired);

    if (device === "Pixel 7") {
      const cdp = await context.newCDPSession(page);
      await cdp.send("Network.enable");
      await cdp.send("Network.emulateNetworkConditions", {
        offline: false, latency: 150, downloadThroughput: 200000, uploadThroughput: 94000,
      });
      await cdp.send("Emulation.setCPUThrottlingRate", { rate: 4 });
    }

    const knownResults = new Map();
    let recordPropertyFrames = true;

    function displayedResult({ caption, path, hrefs, count, empty }) {
      const table = Array.from(document.querySelectorAll("table"))
        .find(element => element.caption?.textContent === caption);
      if (!table || table.closest('[aria-busy="true"]')) return false;
      const visibleHrefs = Array.from(new Set(Array.from(table.querySelectorAll("tbody a[href]"))
        .map(link => link.getAttribute("href"))
        .filter(href => href.startsWith(path))));
      const countText = "총 " + count.toLocaleString("ko-KR") + "건";
      const resultCountVisible = Array.from(document.querySelectorAll("p"))
        .some(element => element.textContent === countText && element.getClientRects().length);
      const emptyVisible = hrefs.length > 0 || Array.from(document.querySelectorAll("p"))
        .some(element => element.textContent.includes(empty) && element.getClientRects().length);
      return resultCountVisible && emptyVisible && JSON.stringify(visibleHrefs) === JSON.stringify(hrefs);
    }

    async function measurement(name, operation, expected, perform) {
      const outcome = { at: new Date().toISOString(), tenant: tenant.kind, device, route: name, operation };
      results.push(outcome);
      const { input, table, id, empty } = ui[name];
      const key = JSON.stringify([name, expected.term || "", expected.params ?? {}]);
      const cached = expected.term ? knownResults.get(key) : undefined;
      const alreadyVisible = cached && await page.evaluate(displayedResult, cached);
      let requestObserved = false;
      const fits = (request) => {
        const url = new URL(request.url());
        return request.method() === "GET" && url.origin === origin && url.pathname === "/api/" + name &&
          (url.searchParams.get("keyword") || "") === (expected.term || "") &&
          Object.entries(expected.params ?? {}).every(([name, value]) => url.searchParams.get(name) === String(value));
      };
      const onRequest = request => {
        if (fits(request)) requestObserved = true;
      };
      page.on("request", onRequest);
      let acceptResponse;
      const response = new Promise(resolve => { acceptResponse = resolve; });
      const onResponse = received => { if (fits(received.request())) acceptResponse(received); };
      page.on("response", onResponse);
      let deadline;
      let phase = "검색 동작";
      const started = performance.now();
      try {
        await perform(page.getByRole("searchbox", { name: input }));
        phase = "서버 응답 또는 확인된 캐시 표시";
        const expired = new Promise((_, reject) => {
          deadline = setTimeout(() => reject(Object.assign(new Error(phase), { name: "TimeoutError" })), timeout);
        });
        let displayed;
        if (cached && !alreadyVisible && !requestObserved) {
          displayed = page.waitForFunction(displayedResult, cached, { timeout }).then(() => null);
        } else if (cached && alreadyVisible && !requestObserved) {
          outcome.unmeasured = "기존 결과와 일치해 DOM에서 전환을 구별할 수 없음";
          return;
        }
        const received = await Promise.race([response, expired, ...(displayed ? [displayed] : [])]);
        outcome.networkRequestObserved = requestObserved;
        if (!received && requestObserved) {
          outcome.unmeasured = "기존 결과가 우선 표시되고 서버 요청도 관측됨";
          return;
        }
        let expectedView = cached;
        if (received) {
          outcome.http = received.status();
          if (!received.ok()) return;
          phase = "서버 결과 검증";
          const body = await received.json();
          assert.ok(Array.isArray(body.items) && Number.isInteger(body.totalElements), "서버 페이지 응답");
          if (expected.minimum !== undefined) assert.ok(body.totalElements >= expected.minimum, "합성 시드의 전체 건수");
          if (expected.total !== undefined) assert.equal(body.totalElements, expected.total, "검색 예상 결과 건수");
          expectedView = {
            caption: table, path: "/" + name + "/", empty, count: body.totalElements,
            hrefs: body.items.map(item => "/" + name + "/" + item[id]),
          };
        }
        phase = "응답과 동일한 결과 행 및 전체 건수 표시";
        await page.waitForFunction(displayedResult, expectedView, { timeout });
        outcome.source = received ? "network" : "browser-cache";
        outcome.visibleMs = +(performance.now() - started).toFixed(1);
        outcome.total = expectedView.count;
        outcome.returned = expectedView.hrefs.length;
        if (received) {
          knownResults.set(key, expectedView);
          const request = received.request();
          const { requestStart, responseEnd } = request.timing();
          outcome.httpMs = requestStart >= 0 && responseEnd >= requestStart ? responseEnd - requestStart : null;
          outcome.responseBytes = (await request.sizes()).responseBodySize;
        }
        outcome.lab = await page.evaluate(() => ({
          ...window.__sairoWorkMetrics,
          heapUsedBytes: performance.memory?.usedJSHeapSize ?? null,
          resourceEntries: performance.getEntriesByType("resource").length,
        }));
      } catch (error) {
        outcome.error = error.name;
        outcome.errorPhase = phase;
        outcome.networkRequestObserved = requestObserved;
      } finally {
        clearTimeout(deadline);
        page.off("request", onRequest);
        page.off("response", onResponse);
      }
    }
    async function clientNavigation(name) {
      const outcome = {
        at: new Date().toISOString(), tenant: tenant.kind, device, route: name,
        operation: "client-navigation",
      };
      results.push(outcome);
      const path = "/" + name;
      const endpoint = "/api" + path;
      let apiResponse;
      const onResponse = response => {
        const url = new URL(response.url());
        if (url.origin === origin && url.pathname === endpoint && !url.searchParams.get("keyword")) {
          apiResponse = response;
        }
      };
      page.on("response", onResponse);
      const toolStarted = performance.now();
      try {
        const captureFrames = name === "properties" && recordPropertyFrames;
        if (captureFrames) recordPropertyFrames = false;
        await page.evaluate(({ path, caption, captureFrames }) => {
          window.__sairoNavProbe?.stop?.();
          const state = { clickAt: null, result: null, pending: false, documentTime: performance.timeOrigin };
          const longTasks = [];
          const longFrames = [];
          const shell = captureFrames ? [
            { name: "navigation", selector: 'nav[aria-label="주요 메뉴"]' },
            { name: "main", selector: "main" },
          ].map(item => {
            const initial = document.querySelector(item.selector);
            return { ...item, initial, last: initial, replacements: 0, missingSnapshots: 0 };
          }) : [];
          function recordShell() {
            if (state.clickAt === null) return;
            for (const item of shell) {
              const current = document.querySelector(item.selector);
              if (!current && item.last) item.missingSnapshots++;
              if (current && current !== item.last && current !== item.initial) item.replacements++;
              item.last = current;
            }
          }
          const frameObserver = captureFrames && PerformanceObserver.supportedEntryTypes.includes("long-animation-frame")
            ? new PerformanceObserver(entries => longFrames.push(...entries.getEntries()))
            : null;
          frameObserver?.observe({ type: "long-animation-frame" });
          const longTaskObserver = new PerformanceObserver(entries => {
            longTasks.push(...entries.getEntries());
          });
          if (PerformanceObserver.supportedEntryTypes.includes("longtask")) {
            longTaskObserver.observe({ type: "longtask", buffered: false });
          }
          function stop() {
            document.removeEventListener("click", onClick, true);
            changes.disconnect();
            longTaskObserver.disconnect();
            frameObserver?.disconnect();
          }
          function onClick(event) {
            const link = event.target instanceof Element ? event.target.closest("a") : null;
            if (link && new URL(link.href).pathname === path && state.clickAt === null) {
              state.clickAt = performance.now();
            }
          }
          function firstUsableRow() {
            if (state.clickAt === null || state.pending || window.location.pathname !== path) return;
            const table = Array.from(document.querySelectorAll("main table"))
              .find(candidate => candidate.caption?.textContent === caption);
            if (!table || table.closest('[aria-busy="true"]')) return;
            const first = Array.from(table.querySelectorAll("tbody a[href]"))
              .find(anchor => anchor.getAttribute("href").startsWith(path + "/"));
            if (!first || !first.getClientRects().length) return;
            state.pending = true;
            const domAt = performance.now();
            requestAnimationFrame(() => requestAnimationFrame(() => {
              const paintedAt = performance.now();
              const startedAt = state.clickAt;
              recordShell();
              const beforeClick = captureFrames
                ? performance.getEntriesByType("resource")
                    .filter(entry => entry.responseEnd <= startedAt)
                    .filter(entry => {
                      const url = new URL(entry.name);
                      return url.origin === location.origin &&
                        url.pathname.startsWith("/_next/static/") && url.pathname.endsWith(".js");
                    })
                    .map(entry => ({
                      path: new URL(entry.name).pathname,
                      startMs: +(entry.startTime - startedAt).toFixed(1),
                      endMs: +(entry.responseEnd - startedAt).toFixed(1),
                      transferBytes: entry.transferSize,
                      encodedBytes: entry.encodedBodySize,
                    }))
                : undefined;
              const resources = performance.getEntriesByType("resource")
                .filter(entry => entry.responseEnd >= startedAt && entry.startTime <= paintedAt)
                .map(entry => {
                  const url = new URL(entry.name);
                  const type = url.pathname === "/api" + path
                    ? "list-api"
                    : url.searchParams.has("_rsc")
                      ? "route-flight"
                      : url.pathname.startsWith("/_next/static/")
                        ? "next-asset"
                        : url.pathname.startsWith("/api/")
                          ? "other-api"
                          : "other";
                  return {
                    type, initiatorType: entry.initiatorType,
                    startMs: +(entry.startTime - startedAt).toFixed(1),
                    endMs: +(entry.responseEnd - startedAt).toFixed(1), bytes: entry.transferSize,
                    ...(url.origin === location.origin && (type === "next-asset" ||
                      url.pathname === path || /^\/api\/[a-z][a-z/-]*$/.test(url.pathname))
                      ? { path: url.pathname } : {}),
                  };
                });
              if (frameObserver) longFrames.push(...frameObserver.takeRecords());
              const scriptTiming = frameObserver ? longFrames
                .flatMap(frame => frame.scripts)
                .filter(script => script.sourceURL.startsWith(location.origin + "/_next/static/") &&
                  script.startTime + script.duration >= startedAt && script.executionStart <= paintedAt)
                .map(script => ({
                  path: new URL(script.sourceURL).pathname,
                  executionStartMs: +(script.executionStart - startedAt).toFixed(1),
                  durationMs: +script.duration.toFixed(1),
                  forcedStyleAndLayoutMs: +script.forcedStyleAndLayoutDuration.toFixed(1),
                })) : undefined;
              state.result = {
                domMs: +(domAt - startedAt).toFixed(1),
                paintProxyMs: +(paintedAt - startedAt).toFixed(1),
                documentReused: performance.timeOrigin === state.documentTime,
                longTaskMs: +longTasks.filter(item => item.startTime < paintedAt && item.startTime + item.duration > startedAt)
                  .reduce((total, item) => total + Math.max(0, Math.min(paintedAt, item.startTime + item.duration) - Math.max(startedAt, item.startTime)), 0)
                  .toFixed(1),
                resources,
                scriptTiming,
                beforeClick,
                shell: shell.map(item => ({
                  name: item.name, initiallyPresent: Boolean(item.initial),
                  presentAtPaint: Boolean(item.last), sameNode: Boolean(item.initial && item.initial === item.last),
                  replacements: item.replacements, missingSnapshots: item.missingSnapshots,
                })),
              };
              stop();
            }));
          }
          const changes = new MutationObserver(() => {
            recordShell();
            firstUsableRow();
          });
          changes.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ["aria-busy", "href"] });
          document.addEventListener("click", onClick, true);
          window.__sairoNavProbe = { ...state, state, stop };
        }, { path, caption: ui[name].table, captureFrames });

        const link = page.locator('a[href="' + path + '"]').filter({ visible: true }).first();
        await link.click({ timeout });
        await page.waitForURL(url => url.origin === origin && url.pathname === path, { timeout });
        const handle = await page.waitForFunction(() => window.__sairoNavProbe?.state.result, undefined, { timeout });
        const measured = await handle.jsonValue();
        await handle.dispose();
        assert.equal(measured.documentReused, true, "앱 내부 이동 대상에서 문서가 다시 로드됐습니다");
        outcome.documentReused = true;
        outcome.visibleMs = measured.paintProxyMs;
        outcome.domMs = measured.domMs;
        outcome.toolObservedMs = +(performance.now() - toolStarted).toFixed(1);
        outcome.longTaskMs = measured.longTaskMs;
        outcome.resources = measured.resources;
        outcome.scriptTiming = measured.scriptTiming;
        outcome.beforeClick = measured.beforeClick;
        outcome.shell = measured.shell;
        outcome.networkRequestObserved = Boolean(apiResponse);
        if (apiResponse) {
          outcome.http = apiResponse.status();
          const { requestStart, responseEnd } = apiResponse.request().timing();
          if (requestStart >= 0 && responseEnd >= requestStart) outcome.httpMs = responseEnd - requestStart;
        }
      } catch (error) {
        outcome.error = error.name;
      } finally {
        await page.evaluate(() => window.__sairoNavProbe?.stop?.()).catch(() => undefined);
        page.off("response", onResponse);
      }
    }
    const routes = ["properties", "customers"];
    diagnostic.stage = "업무 화면 예열";
    await page.goto(origin + "/customers", { waitUntil: "domcontentloaded", timeout: 45000 });
    diagnostic.destination = new URL(page.url()).pathname;
    await page.getByRole("table", { name: ui.customers.table })
      .locator('tbody a[href^="/customers/"]').first().waitFor({ timeout: 30000 });
    diagnostic.customerInitial = await page.evaluate(() => new Promise(resolve =>
      requestAnimationFrame(() => requestAnimationFrame(() => resolve({
        firstRowObservedMs: +performance.now().toFixed(1),
        longTaskMs: window.__sairoWorkMetrics.longTaskMs,
        lcpProxyMs: window.__sairoWorkMetrics.lcpMs,
      })))));
    diagnostic.stage = "혼합 부하 동시 측정";
    await ready();
    const until = Date.now() + config.durationMs;
    do {
      for (const name of routes) {
        const queries = tenant.queries[name];
        assert.ok(ui[name] && Array.isArray(queries) && queries.length >= 2, "소량·대량 공통 검색어");
        if (config.navigationMode === "client") await clientNavigation(name);
        else {
          await measurement(name, "navigation", { minimum: tenant.counts[name] }, () =>
            page.goto(origin + "/" + name, { waitUntil: "domcontentloaded", timeout }),
          );
        }
        for (const raw of queries) {
          const expected = typeof raw === "string" ? { term: raw } : raw;
          assert.ok(typeof expected.term === "string" && expected.term.trim());
          await measurement(name, expected.select?.length ? "compound-search" : "search", expected, async input => {
            if (expected.select?.length) {
              for (const filter of expected.select) {
                await page.getByLabel(filter.label, { exact: true }).selectOption(filter.value, { timeout });
              }
            }
            await input.fill(expected.term, { timeout });
            await input.press("Enter", { timeout });
          });
          await pause(config.thinkMs);
        }
      }
    } while (Date.now() < until);
  } finally {
    await context.close();
  }
}

async function main() {
  const [, , fixtureFile, output] = process.argv;
  const config = JSON.parse(await readFile(fixtureFile, "utf8"));
  config.origin = local(process.env.SAIRO_BROWSER_FE_URL ?? "http://127.0.0.1:3100");
  config.durationMs = config.durationMs ?? 60000;
  config.thinkMs = config.thinkMs ?? 1500;
  assert.ok(config.durationMs >= 0 && config.durationMs <= 300000 && config.thinkMs >= 300);
  assert.ok(Array.isArray(config.tenants) && config.tenants.length > 0 && config.tenants.length <= 4);
  const load = createRequire(path.resolve(process.env.SAIRO_FE_CHECKOUT ?? process.cwd(), "package.json"));
  const { chromium, devices } = load("playwright");
  const device = config.device ?? "Desktop Chrome";
  assert.ok(["Desktop Chrome", "Pixel 7"].includes(device));
  const browser = await chromium.launch();
  const results = [], failures = [], diagnostics = [];
  let prepared = 0;
  async function ready() {
    prepared++;
    if (prepared === config.tenants.length && process.env.SAIRO_BROWSER_READY_FILE) {
      await writeFile(process.env.SAIRO_BROWSER_READY_FILE, new Date().toISOString());
    }
    if (!process.env.SAIRO_BROWSER_START_FILE) return;
    const expires = Date.now() + 60000;
    while (Date.now() < expires) {
      if (await access(process.env.SAIRO_BROWSER_START_FILE).then(() => true, () => false)) return;
      await pause(200);
    }
    throw new Error("동시 부하 시작 표식 시간 초과");
  }
  try {
    await Promise.all(config.tenants.map(async tenant => {
      const diagnostic = { tenant: tenant.kind }; diagnostics.push(diagnostic);
      try { await probe(browser, tenant, config, results, device, devices, diagnostic, ready); }
      catch (error) { failures.push({ tenant: tenant.kind, type: error.name }); }
    }));
    const groups = [...new Set(results.map(row => [row.tenant, row.route, row.operation].join("|")))];
    const aggregates = groups.map(group => {
      const rows = results.filter(row => [row.tenant, row.route, row.operation].join("|") === group);
      const stat = key => {
        const values = rows.map(row => row[key]).filter(Number.isFinite).sort((a, b) => a - b);
        return { samples: values.length, p50: percentile(values, 0.50), p95: percentile(values, 0.95), p99: percentile(values, 0.99) };
      };
      const bySource = source => {
        const values = rows.filter(row => row.source === source).map(row => row.visibleMs).filter(Number.isFinite).sort((a, b) => a - b);
        return { samples: values.length, p50: percentile(values, 0.50), p95: percentile(values, 0.95), p99: percentile(values, 0.99) };
      };
      return {
        group, errors: rows.filter(row => row.error || (row.http && row.http !== 200)).length,
        unmeasured: rows.filter(row => row.unmeasured).length, http: stat("httpMs"), display: stat("visibleMs"),
        networkDisplay: bySource("network"), cacheDisplay: bySource("browser-cache"),
      };
    });
    await writeFile(output, JSON.stringify({
      feSha: config.feSha, beSha: config.beSha, phase: config.phase,
      utc: new Date().toISOString(), device, browser: browser.version(), thinkMs: config.thinkMs,
      diagnostics, failures, aggregates, results,
    }, null, 2));
    const invalid = results.some(row =>
      row.error || row.unmeasured || !Number.isFinite(row.visibleMs) ||
      (row.http !== undefined && row.http !== 200) ||
      (row.source === "network" && row.http !== 200) ||
      (row.operation === "client-navigation" && row.documentReused !== true)
    );
    if (failures.length || !results.length || invalid) process.exitCode = 1;
  } finally {
    await browser.close();
  }
}

main().catch(error => { console.error(error.name); process.exitCode = 1; });
