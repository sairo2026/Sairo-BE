const assert = require("node:assert/strict");
const { readFileSync, writeFileSync } = require("node:fs");
const http = require("node:http");
const https = require("node:https");
const { createRequire } = require("node:module");
const path = require("node:path");

const [frontend, result] = process.argv.slice(2);
const operatorSession = readFileSync(0, "utf8").trim();
const { chromium } = createRequire(path.join(frontend, "package.json"))("playwright");
const origin = "http://127.0.0.1:3100";
const company = "Synthetic lead browser proof";
let phase = "chromium";

async function startOperatorProxy() {
  const proxy = https.createServer({
    key: readFileSync(process.env.LEAD_BROWSER_TLS_KEY),
    cert: readFileSync(process.env.LEAD_BROWSER_TLS_CERT),
  }, (incoming, outgoing) => {
    const upstream = http.request(origin, {
      path: incoming.url,
      method: incoming.method,
      headers: { ...incoming.headers, "x-forwarded-proto": "https" },
    }, response => {
      outgoing.writeHead(response.statusCode, response.headers);
      response.pipe(outgoing);
    });
    upstream.on("error", () => outgoing.writeHead(502).end());
    incoming.pipe(upstream);
  });
  await new Promise((resolve, reject) => {
    proxy.once("error", reject);
    proxy.listen(0, "127.0.0.1", resolve);
  });
  return proxy;
}

async function run() {
  assert.ok(operatorSession);
  const browser = await chromium.launch();
  let operatorProxy;
  try {
    const customer = await browser.newContext({ baseURL: origin });
    phase = "offer";
    const publicOffer = await customer.request.get("/api/public/launch-offer");
    assert.equal(publicOffer.status(), 200);
    const catalog = await publicOffer.json();
    assert.equal(catalog.published, true);
    assert.equal(catalog.businessMaxAvailableForInquiry, true);
    phase = "public-page";
    const page = await customer.newPage();
    page.setDefaultTimeout(12000);
    await page.goto("/pricing", { waitUntil: "domcontentloaded" });
    const confirmation = page.getByText(/도입 문의를 접수했습니다/);
    const form = page.locator("#pricing-contact form");
    await page.getByRole("link", { name: "도입 문의 연락처" }).first().click();
    await form.waitFor();
    for (const [field, label, value] of [
      ["company", "회사 또는 사무소 이름", company],
      ["contact", "담당자 이름", "Synthetic contact"],
      ["email", "담당자 이메일", "lead-test@example.com"],
      ["phone", "연락처", "010-0000-0000"],
      ["branches", "사무소 또는 지점 수", "3"],
      ["seats", "예상 사용자 수", "12"],
      ["content", "문의 내용", "Synthetic lead browser fixture"],
    ]) {
      phase = "form-" + field;
      const input = form.getByRole("textbox", { name: label, exact: true });
      await input.fill(value);
    }
    phase = "form-acknowledgment";
    await form.getByLabel("기존 자료 이전이 필요합니다.", { exact: true }).check();
    await form.getByLabel("문의 접수에 필요한 개인정보 처리 안내를 확인했습니다.", { exact: true }).check();
    phase = "new-submission";
    const submitted = page.waitForResponse(response =>
      response.url() === origin + "/api/enterprise-leads" && response.request().method() === "POST");
    await form.getByRole("button", { name: "도입 문의 접수", exact: true }).click();
    const first = await submitted;
    assert.equal(first.status(), 201);
    const { leadId } = await first.json();
    assert.ok(Number.isInteger(leadId) && leadId > 0);
    phase = "receipt";
    await confirmation.waitFor();
    assert.ok((await confirmation.textContent()).includes(String(leadId)));

    phase = "idempotent-replay";
    const original = first.request();
    const headers = await original.allHeaders();
    const replayHeaders = Object.fromEntries(
      ["content-type", "idempotency-key", "x-xsrf-token"].map(name => [name, headers[name]]));
    assert.ok(Object.values(replayHeaders).every(Boolean));
    const repeat = await customer.request.post("/api/enterprise-leads", {
      headers: replayHeaders, data: original.postData(),
    });
    assert.equal(repeat.status(), 201);
    assert.equal((await repeat.json()).leadId, leadId);

    phase = "operator-https";
    operatorProxy = await startOperatorProxy();
    const operatorOrigin = "https://127.0.0.1:" + operatorProxy.address().port;
    phase = "operator-session";
    const operator = await browser.newContext({
      baseURL: operatorOrigin, ignoreHTTPSErrors: true,
    });
    await operator.addCookies([{
      name: "__Host-sairo_ops_session", value: operatorSession,
      url: operatorOrigin + "/", httpOnly: true, sameSite: "Lax",
    }]);
    const [sessionCookie] = await operator.cookies(operatorOrigin);
    assert.equal(sessionCookie?.name, "__Host-sairo_ops_session");
    assert.equal(sessionCookie.secure, true);
    assert.equal(sessionCookie.path, "/");
    phase = "operator-list";
    const desk = await operator.newPage();
    desk.setDefaultTimeout(12000);
    await desk.goto("/ops/enterprise-leads", { waitUntil: "domcontentloaded" });
    const table = desk.getByRole("table", { name: "기업 도입 문의 목록" });
    await table.getByRole("link", { name: company, exact: true }).click();
    phase = "operator-detail";
    await desk.getByRole("heading", { name: "기업 도입 문의 " + leadId }).waitFor();
    await desk.getByText("Synthetic lead browser fixture", { exact: true }).waitFor();
    assert.equal(new URL(desk.url()).pathname, "/ops/enterprise-leads/" + leadId);
    writeFileSync(result, String(leadId));
  } finally {
    await browser.close();
    operatorProxy?.close();
  }
}

run().catch(error => {
  console.error("LEAD_PHASE=" + phase + " LEAD_EXCEPTION=" + error.name);
  process.exitCode = 1;
});
