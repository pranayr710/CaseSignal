import { chromium } from "@playwright/test";
import AxeBuilder from "@axe-core/playwright";
import { mkdir, writeFile } from "node:fs/promises";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
const browser = await chromium.launch({
  ...(process.env.CI ? {} : { channel: "chrome" }),
  headless: true,
});
const context = await browser.newContext({
  viewport: { width: 1440, height: 1000 },
});
const page = await context.newPage();
const errors = [];
page.on("pageerror", (error) => errors.push(error.message));
await mkdir("target/browser-evidence", { recursive: true });
try {
  await page.goto(
    process.env.CASESIGNAL_BROWSER_URL || "http://127.0.0.1:8096",
  );
  await page.locator("#login-user").fill("admin");
  await page
    .locator("#login-password")
    .fill(
      process.env.CASESIGNAL_BROWSER_PASSWORD ||
        "Synthetic browser test password 123!",
    );
  await page.locator("#login-form button").click();
  await page.locator("#application").waitFor({ state: "visible" });
  await page.locator("#replay-button").click();
  await page.waitForFunction(() =>
    document.querySelector("#kpis").textContent.includes("100"),
  );
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page.locator("#incidents button").first().click();
  await page.locator(".link-card").first().waitFor();
  await page
    .locator(".link-card")
    .first()
    .getByRole("button", { name: "Confirm link", exact: true })
    .click();
  await page.getByText("Case link confirmed.", { exact: true }).waitFor();
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.screenshot({
    path: "target/browser-evidence/workspace-desktop.png",
    fullPage: true,
  });
  let axe = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21aa"])
    .analyze();
  await writeFile(
    "target/browser-evidence/accessibility-desktop.json",
    JSON.stringify(axe.violations, null, 2),
  );
  assert.deepEqual(
    axe.violations.map((v) => ({
      id: v.id,
      impact: v.impact,
      nodes: v.nodes.map((n) => n.target),
    })),
    [],
  );
  for (const view of [
    "cases",
    "customers",
    "activity",
    "benchmarks",
    "admin",
  ]) {
    await page.locator(`[data-view="${view}"]`).click();
    await page.locator(`#view-${view}`).waitFor({ state: "visible" });
    await page.waitForFunction(() => !document.body.classList.contains("busy"));
    assert.equal(
      await page.locator("#error").isVisible(),
      false,
      await page.locator("#error").textContent(),
    );
  }
  await page.locator('[data-view="overview"]').click();
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page.setViewportSize({ width: 390, height: 844 });
  await page.screenshot({
    path: "target/browser-evidence/workspace-mobile.png",
    fullPage: true,
  });
  assert.equal(
    await page.evaluate(
      () => document.documentElement.scrollWidth > innerWidth,
    ),
    false,
    "Mobile page has horizontal overflow",
  );
  axe = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21aa"])
    .analyze();
  await writeFile(
    "target/browser-evidence/accessibility-mobile.json",
    JSON.stringify(axe.violations, null, 2),
  );
  assert.deepEqual(
    axe.violations.map((v) => ({
      id: v.id,
      nodes: v.nodes.map((n) => n.target),
    })),
    [],
  );
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.locator('[data-view="overview"]').click();
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page
    .getByRole("button", { name: /Show all .* case decisions/ })
    .click();
  const confirmed = page
    .locator(".link-card")
    .filter({ has: page.locator(".status.CONFIRMED") })
    .first();
  await confirmed
    .getByRole("button", { name: "Revise case", exact: true })
    .click();
  await page.locator("#field-errorCode").fill("PAY-402");
  await page
    .locator("#field-note")
    .fill("Updated synthetic evidence for revision review");
  await page.locator("#dialog-submit").click();
  await page.locator("#action-dialog").waitFor({ state: "hidden" });
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  assert.equal(
    await page
      .getByRole("button", { name: "Resolve incident", exact: true })
      .isDisabled(),
    true,
  );
  await page
    .getByRole("button", { name: "Acknowledge review", exact: true })
    .click();
  await page
    .locator("#field-note")
    .fill("Reviewed revised evidence and retained the decision");
  await page.locator("#dialog-submit").click();
  await page.locator("#action-dialog").waitFor({ state: "hidden" });
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page.getByRole("button", { name: /Confirm \d+ pending/ }).click();
  await page
    .locator("#field-note")
    .fill("Reviewed all remaining synthetic outage suggestions");
  await page.locator("#dialog-submit").click();
  await page
    .locator("#action-dialog")
    .waitFor({ state: "hidden", timeout: 60000 });
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page
    .getByRole("button", { name: "Resolve incident", exact: true })
    .click();
  await page
    .locator("#field-note")
    .fill("Confirmed the synthetic payment service has recovered");
  await page.locator("#dialog-submit").click();
  await page.locator("#action-dialog").waitFor({ state: "hidden" });
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page.locator('[data-view="customers"]').click();
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page
    .getByRole("button", { name: "Mark responded", exact: true })
    .first()
    .click();
  await page
    .locator("#field-note")
    .fill("Synthetic customer received a service recovery update");
  await page.locator("#dialog-submit").click();
  await page.locator("#action-dialog").waitFor({ state: "hidden" });
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  const origin = new URL(page.url()).origin;
  const before = await (
    await context.request.get(origin + "/api/overview")
  ).json();
  await page.locator("#replay-button").click();
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  const after = await (
    await context.request.get(origin + "/api/overview")
  ).json();
  assert.deepEqual(
    after,
    before,
    "Replay changed resolved incident or customer-response counts",
  );
  await page.locator('[data-view="admin"]').click();
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page.locator("#create-user").click();
  await page.locator("#field-username").fill("synthetic-viewer");
  await page
    .locator("#field-password")
    .fill("Synthetic viewer password for browser tests 456!");
  await page.locator("#dialog-submit").click();
  await page.locator("#action-dialog").waitFor({ state: "hidden" });
  await page.waitForFunction(() => !document.body.classList.contains("busy"));
  await page
    .locator("#user-list")
    .getByText("synthetic-viewer", { exact: true })
    .waitFor();
  await page.locator("#create-key").click();
  await page.locator("#field-label").fill("synthetic-browser-probe");
  await page.locator("#field-role").selectOption("VIEWER");
  await page.locator("#dialog-submit").click();
  await page
    .getByRole("heading", { name: "Save your service key", exact: true })
    .waitFor();
  const key = await page
    .getByRole("textbox", { name: "New service key", exact: true })
    .inputValue();
  assert.match(key, /^cs_[A-Za-z0-9_-]{40,}$/);
  const probe = spawnSync(
    "java",
    ["-cp", "target/casesignal.jar", "dev.casesignal.ops.LoadProbe", origin],
    {
      env: { ...process.env, CASESIGNAL_PROBE_KEY: key },
      encoding: "utf8",
      timeout: 90000,
    },
  );
  assert.equal(probe.status, 0, probe.stderr);
  const measurement = JSON.parse(probe.stdout.trim());
  assert.equal(measurement.errors, 0);
  assert.equal(measurement.requests, 240);
  await writeFile(
    "target/browser-evidence/load-probe.json",
    JSON.stringify(measurement, null, 2),
  );
  await page.locator("#dialog-submit").click();
  assert.equal(
    await page
      .locator("#application")
      .textContent()
      .then((text) => text.includes(key)),
    false,
    "A one-time key remained in the workspace",
  );
  assert.deepEqual(errors, []);
  console.log(
    "PASS: authenticated desktop/mobile navigation, replay, confirmation, accessibility, and runtime errors",
  );
} finally {
  await browser.close();
}

