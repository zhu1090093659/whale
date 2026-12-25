#!/usr/bin/env node
// 计算 Whale Android 下一次发布的版本号并生成 Release 说明。
// 只依赖 Node 标准库与 GitHub CLI（gh），由 .github/workflows/android.yml 调用。

import { appendFileSync, readFileSync, writeFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import path from 'node:path';

const ANDROID_TAG_RE = /^android-v(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$/;
const BUILD_SUFFIX_RE = /-build\.(\d+)$/;

export function parseAndroidTag(tag) {
  if (typeof tag !== "string") return null;
  let body = tag.trim();
  if (!body.startsWith("android-v")) return null;
  body = body.slice("android-v".length);
  const bm = BUILD_SUFFIX_RE.exec(body);
  const build = bm ? Number(bm[1]) : null;
  if (bm) body = body.slice(0, bm.index);
  const m = ANDROID_TAG_RE.exec(`android-v${body}`);
  if (!m) return null;
  const major = Number(m[1]);
  const minor = Number(m[2]);
  const patch = Number(m[3]);
  if (![major, minor, patch].every(Number.isSafeInteger) || (build !== null && !Number.isSafeInteger(build))) return null;
  const pre = m[4] ? m[4].split(".") : [];
  if (pre.some((part) => part.length === 0)) return null;
  return {
    major,
    minor,
    patch,
    pre,
    build,
    versionName: pre.length > 0 ? `${major}.${minor}.${patch}-${m[4]}` : `${major}.${minor}.${patch}`,
  };
}

function comparePre(a, b) {
  if (a.length === 0 || b.length === 0) return a.length === b.length ? 0 : (a.length === 0 ? 1 : -1);
  for (let i = 0; i < Math.min(a.length, b.length); i += 1) {
    if (a[i] === b[i]) continue;
    const x = /^\d+$/.test(a[i]) ? Number(a[i]) : null;
    const y = /^\d+$/.test(b[i]) ? Number(b[i]) : null;
    if (x !== null && y !== null) return x - y;
    if (x !== null) return -1;
    if (y !== null) return 1;
    return a[i] < b[i] ? -1 : 1;
  }
  return a.length - b.length;
}

export function compareVersions(a, b, includeBuild = false) {
  for (const key of ["major", "minor", "patch"]) {
    if (a[key] !== b[key]) return a[key] - b[key];
  }
  const preCmp = comparePre(a.pre || [], b.pre || []);
  if (preCmp !== 0) return preCmp;
  if (includeBuild) return (a.build ?? 0) - (b.build ?? 0);
  return 0;
}

export function bumpVersion(parsed, bump = "patch") {
  if (bump === "major") return `${parsed.major + 1}.0.0`;
  if (bump === "minor") return `${parsed.major}.${parsed.minor + 1}.0`;
  return `${parsed.major}.${parsed.minor}.${parsed.patch + 1}`;
}

function entriesFromReleases(releases) {
  if (!Array.isArray(releases)) return [];
  const seen = new Set();
  const entries = [];
  for (const release of releases) {
    if (!release || release.draft === true || seen.has(release.tag_name)) continue;
    const parsed = parseAndroidTag(release.tag_name);
    if (!parsed) continue;
    seen.add(release.tag_name);
    entries.push({ tag: release.tag_name, parsed, targetCommitish: release.target_commitish ?? null });
  }
  return entries;
}

export function computeNextRelease({ releases = [], runNumber, commitSha = "", bump = "patch", fallbackVersion = "0.1.0" } = {}) {
  const run = Number(runNumber);
  if (!Number.isSafeInteger(run) || run <= 0) throw new Error(`非法的 runNumber: ${runNumber}`);
  if (!["patch", "minor", "major"].includes(bump)) throw new Error(`不支持的版本递增档位: ${bump}`);
  const entries = entriesFromReleases(releases);
  const byReleaseOrder = [...entries].sort((a, b) => compareVersions(b.parsed, a.parsed, true));

  // 重跑同一个 workflow run 时沿用原版本与 tag，只刷新产物和说明，绝不把版本号再升一次。
  const rerun = entries.find((e) => e.parsed.build === run);
  if (rerun) {
    const previousTag = byReleaseOrder.find((e) => e.tag !== rerun.tag && compareVersions(e.parsed, rerun.parsed, true) < 0)?.tag || "";
    return {
      versionName: rerun.parsed.versionName,
      versionCode: run,
      tag: rerun.tag,
      title: `Whale Android ${rerun.parsed.versionName} (build ${run})`,
      previousTag,
      reused: true,
    };
  }

  const highestName = entries.reduce((best, e) => (best === null || compareVersions(e.parsed, best) > 0 ? e.parsed : best), null);
  let versionName;
  if (highestName === null) {
    const fallback = parseAndroidTag(`android-v${fallbackVersion}`);
    versionName = fallback ? fallback.versionName : "0.1.0";
  } else {
    versionName = bumpVersion(highestName, bump);
  }
  const tag = `android-v${versionName}-build.${run}`;
  return {
    versionName,
    versionCode: run,
    tag,
    title: `Whale Android ${versionName} (build ${run})`,
    previousTag: byReleaseOrder[0]?.tag || "",
    reused: false,
  };
}

export function buildReleaseNotes({ generatedBody = "", certDigest = "", apkSha256 = "", fileName = "", commitSha = "", previousTag = "" } = {}) {
  const body = String(generatedBody || "").replace(/\r\n/g, "\n").trim();
  const fallbackLines = [`Android 版本更新（${commitSha ? commitSha.slice(0, 12) : "最新提交"}${previousTag ? `，自 ${previousTag} 以来` : ""}）。`];
  const changeBody = body.length > 0 ? body : fallbackLines.join("\n");
  const meta = [
    "---",
    `Automated build of ${commitSha} for Android 12 or newer.`,
    "",
    "Unit tests and lint passed. This build has not been accepted on a physical device, so it is published as a pre-release.",
    "",
  ];
  if (apkSha256) meta.push(`${apkSha256.toLowerCase()}  ${fileName}`);
  if (certDigest) meta.push(`Signing certificate SHA-256: \`${certDigest}\``);
  return `${changeBody}\n\n${meta.join("\n").trim()}\n`;
}

function readFallbackVersion() {
  try {
    const gradlePath = new URL("../app/build.gradle.kts", import.meta.url);
    const text = readFileSync(gradlePath, "utf8");
    const m = /versionName\s*=\s*env\("WHALE_VERSION_NAME"\)\s*\?:\s*"([^"]+)"/.exec(text) || /versionName\s*=\s*"([^"]+)"/.exec(text);
    return m ? m[1] : "0.1.0";
  } catch {
    return "0.1.0";
  }
}

function gh(args) {
  return execFileSync("gh", args, { encoding: "utf8", maxBuffer: 16 * 1024 * 1024 }).trim();
}

function generateBody(repo, plan, commitSha) {
  const args = ["api", "-X", "POST", `repos/${repo}/releases/generate-notes`, "-f", `tag_name=${plan.tag}`, "-f", `target_commitish=${commitSha}`];
  if (plan.previousTag) args.push("-f", `previous_tag_name=${plan.previousTag}`);
  try {
    const parsed = JSON.parse(gh(args));
    if (typeof parsed.body === "string" && parsed.body.trim().length > 0) return parsed.body;
  } catch (error) {
    console.error(`generate-notes 接口不可用，退回 git log：${error.message}`);
  }
  try {
    const range = plan.previousTag ? `${plan.previousTag}..${commitSha || "HEAD"}` : (commitSha || "HEAD");
    return execFileSync("git", ["log", "--no-merges", "--max-count=80", "--pretty=format:- %s (%h)", range], { encoding: "utf8" }).trim();
  } catch {
    return "";
  }
}

function runCli(argv) {
  const command = argv[2];
  if (command === "plan") {
    const repo = process.env.GITHUB_REPOSITORY || "zhu1090093659/whale";
    const runNumber = process.env.GITHUB_RUN_NUMBER || process.env.WHALE_VERSION_CODE;
    const commitSha = process.env.GITHUB_SHA || "";
    const bump = process.env.BUMP || "patch";
    const releases = JSON.parse(gh(["api", `repos/${repo}/releases?per_page=100`]));
    const plan = computeNextRelease({ releases, runNumber, commitSha, bump, fallbackVersion: readFallbackVersion() });
    const lines = [
      `version_name=${plan.versionName}`,
      `version_code=${plan.versionCode}`,
      `tag=${plan.tag}`,
      `title=${plan.title}`,
      `previous_tag=${plan.previousTag}`,
    ];
    if (process.env.GITHUB_OUTPUT) appendFileSync(process.env.GITHUB_OUTPUT, lines.join("\n") + "\n");
    process.stdout.write(JSON.stringify(plan) + "\n");
    return;
  }
  if (command === "notes") {
    const repo = process.env.GITHUB_REPOSITORY || "zhu1090093659/whale";
    const tag = process.env.TAG;
    const outFile = process.env.OUT_FILE;
    if (!tag || !outFile) throw new Error("notes 命令需要 TAG 与 OUT_FILE 环境变量");
    const plan = { tag, previousTag: process.env.PREVIOUS_TAG || "" };
    const commitSha = process.env.GITHUB_SHA || "";
    const markdown = buildReleaseNotes({
      generatedBody: generateBody(repo, plan, commitSha),
      certDigest: process.env.CERT || "",
      apkSha256: process.env.APK_SHA256 || "",
      fileName: process.env.FILE_NAME || "",
      commitSha,
      previousTag: plan.previousTag,
    });
    writeFileSync(outFile, markdown, "utf8");
    return;
  }
  console.error("用法: node tools/release-version.mjs plan|notes");
  process.exitCode = 2;
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  runCli(process.argv);
}
