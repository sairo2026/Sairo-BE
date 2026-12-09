const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { createRequire } = require("node:module");
const path = require("node:path");

const [frontend, phase] = process.argv.slice(2);
const fixture = JSON.parse(readFileSync(0, "utf8"));
const { chromium } = createRequire(path.join(frontend, "package.json"))("playwright");
const local = "http://127.0.0.1:3100";
const paymentPath = "/api/subscriptions/first-payment";
let step = "browser-start";

async function run() {
  const browser = await chromium.launch();
  try {
    const context = await browser.newContext({ baseURL: local, serviceWorkers: "block" });
    let paymentRequests = 0;
    await context.route("**/*", route => {
      const request = route.request();
      const url = new URL(request.url());
      if (url.origin !== local) return route.abort();
      if (request.method() === "GET" || request.method() === "HEAD") return route.continue();
      if (request.method() !== "POST") return route.abort();
      if (url.pathname === "/api/auth/login") return route.continue();
      if (url.pathname === paymentPath) {
        paymentRequests++;
        if (phase === "charge" && paymentRequests === 1) return route.continue();
      }
      return route.abort();
    });
    const page = await context.newPage();
    page.setDefaultTimeout(20000);
    step = "login";
    await page.goto("/login/email", { waitUntil: "domcontentloaded" });
    await page.getByLabel("이메일 주소").fill(fixture.email);
    await page.locator("input[type=password]").fill(fixture.password);
    const logged = page.waitForResponse(response =>
      new URL(response.url()).pathname === "/api/auth/login" && response.request().method() === "POST");
    await page.getByRole("button", { name: "로그인하기", exact: true }).click();
    assert.equal((await logged).status(), 200);
    step = "billing-page";
    await page.goto("/billing", { waitUntil: "domcontentloaded" });

    if (phase === "blocked") {
      step = "card-required";
      const promotion = await context.request.get("/api/subscriptions/launch-paid-promotion");
      assert.equal(promotion.status(), 200);
      assert.equal((await promotion.json()).state, "CARD_REQUIRED");
      const cardRegistration = page.getByRole("link", { name: "카드 등록", exact: true }).first();
      await cardRegistration.waitFor();
      assert.equal(await cardRegistration.getAttribute("href"), "/billing/card");
      assert.equal(await page.getByRole("button", { name: /첫 결제.*결제하기/ }).count(), 0);
      assert.equal(paymentRequests, 0);
    } else if (phase === "charge") {
      step = "confirm";
      await page.getByRole("button", { name: /첫 결제.*19,500원.*결제하기/ }).click();
      const dialog = page.getByRole("dialog", { name: "첫 결제를 진행할까요?" });
      await dialog.waitFor();
      assert.equal(paymentRequests, 0);
      step = "mock-charge";
      const applied = page.waitForResponse(response =>
        new URL(response.url()).pathname === paymentPath && response.request().method() === "POST");
      await dialog.getByRole("button", { name: "결제하기", exact: true }).click();
      const response = await applied;
      assert.deepEqual(response.request().postDataJSON(), fixture.payment);
      assert.equal(response.status(), 200);
      assert.equal((await response.json()).status, "ACTIVE");
      assert.equal(paymentRequests, 1);
    } else {
      step = "cancellation";
      const subscription = await context.request.get("/api/subscriptions/current");
      assert.equal(subscription.status(), 200);
      assert.ok((await subscription.json()).cancellationEffectiveAt);
      await page.getByRole("button", { name: "해지 예약 취소", exact: true }).waitFor();
      assert.equal(paymentRequests, 0);
    }
    console.log("BILLING_BROWSER_PASS=" + phase);
  } finally {
    await browser.close();
  }
}

run().catch(error => {
  console.error("BILLING_BROWSER_PHASE=" + phase + "/" + step + " ERROR=" + error.name);
  process.exitCode = 1;
});
