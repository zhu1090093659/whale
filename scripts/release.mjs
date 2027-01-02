#!/usr/bin/env node
// Whale 统一发版辅助脚本：由根 Makefile 的 make release-* 目标调用。
// 只使用 Node 内置模块。除显式传入 --push / --android-bump 的子命令外，一律不推送、不写远端。
// 流程规格见 docs/release-process.md；决策记录见 .agents/notes/implemented/process/2026-12-26-unified-release-process.md。

import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

export const ASC_APP_ID = "6826096982";
export const ASC_TESTFLIGHT_URL = `https://appstoreconnect.apple.com/apps/${ASC_APP_ID}/testflight/ios`;
export const ANDROID_REPO = "zhu1090093659/whale";
export const RELEASE_DERIVED_DATA = "build/dd-release";
export const EXPECTED_ANDROID_CERT_SHA256 = "88065d61bd941c64357426c6c4392724a1c48090f277b0326e52332e63a3950c";

export class ReleaseError extends Error {}

// ---------------------------------------------------------------- 纯逻辑（供单测）

export function assertBuild(value) {
  const s = String(value ?? "");
  if (!/^\d+$/.test(s) || Number(s) < 1 || !Number.isSafeInteger(Number(s))) {
    throw new ReleaseError(`无效的构建号（应为正整数）：${value}`);
  }
  return s;
}

export function assertMarketingVersion(value) {
  const s = String(value ?? "");
  if (!/^\d+\.\d+\.\d+$/.test(s)) {
    throw new ReleaseError(`无效的 marketing 版本号（应为 x.y.z）：${value}`);
  }
  return s;
}

export function assertBump(value) {
  if (!["patch", "minor", "major"].includes(value)) {
    throw new ReleaseError(`无效的 Android 递增档位（patch/minor/major）：${value}`);
  }
  return value;
}

function uniq(arr) {
  return [...new Set(arr)];
}

// 解析 project.yml 与 pbxproj 的版本设置并互相核对，确保三端一致。
export function parseProjectVersions(ymlText, pbxprojText) {
  const ymlMarketing = [...ymlText.matchAll(/^\s*MARKETING_VERSION:\s*"([^"]+)"\s*$/gm)].map(m => m[1]);
  const ymlBuild = [...ymlText.matchAll(/^\s*CURRENT_PROJECT_VERSION:\s*"([^"]+)"\s*$/gm)].map(m => m[1]);
  if (ymlMarketing.length < 3 || ymlBuild.length !== ymlMarketing.length) {
    throw new ReleaseError(`project.yml 版本条目数量异常：MARKETING_VERSION=${ymlMarketing.length}, CURRENT_PROJECT_VERSION=${ymlBuild.length}`);
  }
  if (uniq(ymlMarketing).length !== 1 || uniq(ymlBuild).length !== 1) {
    throw new ReleaseError(`project.yml 三个 target 版本不一致：marketing=[${uniq(ymlMarketing)}], build=[${uniq(ymlBuild)}]`);
  }
  const pbxMarketing = [...pbxprojText.matchAll(/MARKETING_VERSION = ([^;\s]+);/g)].map(m => m[1]);
  const pbxBuild = [...pbxprojText.matchAll(/CURRENT_PROJECT_VERSION = ([^;\s]+);/g)].map(m => m[1]);
  if (pbxMarketing.length !== pbxBuild.length || pbxBuild.length < 6) {
    throw new ReleaseError(`pbxproj 版本条目数量异常（Debug/Release 各三端应成对）：marketing=${pbxMarketing.length}, build=${pbxBuild.length}`);
  }
  if (uniq(pbxMarketing).length !== 1 || uniq(pbxBuild).length !== 1) {
    throw new ReleaseError(`pbxproj 各 target 版本不一致：marketing=[${uniq(pbxMarketing)}], build=[${uniq(pbxBuild)}]`);
  }
  if (ymlMarketing[0] !== pbxMarketing[0] || ymlBuild[0] !== pbxBuild[0]) {
    throw new ReleaseError(`project.yml 与 pbxproj 不同步（先跑 xcodegen generate）：yml=${ymlMarketing[0]} (${ymlBuild[0]}), pbxproj=${pbxMarketing[0]} (${pbxBuild[0]})`);
  }
  return { marketingVersion: ymlMarketing[0], build: ymlBuild[0], ymlTargets: ymlBuild.length, pbxEntries: pbxBuild.length };
}

export function updateProjectYmlVersions(ymlText, { marketingVersion, build }) {
  const nextBuild = assertBuild(build);
  if (marketingVersion !== undefined) assertMarketingVersion(marketingVersion);
  const mRe = /^(\s*)MARKETING_VERSION:\s*"[^"]+"/gm;
  const bRe = /^(\s*)CURRENT_PROJECT_VERSION:\s*"[^"]+"/gm;
  const mCount = [...ymlText.matchAll(mRe)].length;
  const bCount = [...ymlText.matchAll(bRe)].length;
  if (bCount < 3 || mCount !== bCount) {
    throw new ReleaseError(`project.yml 版本行数不符合预期：marketing=${mCount}, build=${bCount}`);
  }
  let text = ymlText.replace(bRe, (_, indent) => `${indent}CURRENT_PROJECT_VERSION: "${nextBuild}"`);
  if (marketingVersion !== undefined) {
    text = text.replace(mRe, (_, indent) => `${indent}MARKETING_VERSION: "${marketingVersion}"`);
  }
  return { text, targets: bCount, marketingVersion: marketingVersion, build: nextBuild };
}

export function scanSnapshotFileList(files) {
  const list = Array.isArray(files) ? files : [];
  const violations = list.filter(p => {
    if (p === "docs/evidence" || p.startsWith("docs/evidence/")) return true;
    if (/\.(p8|p12|pem|jks|keystore)$/i.test(p)) return true;
    if (/(^|\/)(identity\.key|standalone\.sqlite[^/]*|standalone-acme\/.*|\.initializing-[^/]*)$/i.test(p)) return true;
    if (/(^|\/)\.env(\..+)?$/.test(p) && !/\.(example|sample|template)$/.test(p)) return true;
    if (/(^|\/)google-services\.json$/.test(p)) return true;
    return false;
  });
  const required = [".github/workflows/android.yml", "android/tools/release-version.mjs", "ios/project.yml", "AGENTS.md"];
  const missingRequired = required.filter(r => !list.includes(r));
  return { ok: violations.length === 0 && missingRequired.length === 0, violations, missingRequired };
}

export function scanSourceForForbiddenImports(sourceText) {
  const hits = [];
  for (const m of sourceText.matchAll(/^\s*import\s+(?:class\s+|struct\s+|enum\s+|func\s+)?(Tailscale\w*|NetworkExtension)\b/gm)) {
    hits.push(m[1]);
  }
  return hits;
}

export function scanOtoolForForbiddenLibs(otoolText) {
  const hits = [];
  for (const line of otoolText.split(/\r?\n/)) {
    if (/tailscale|NetworkExtension\.framework/i.test(line)) hits.push(line.trim());
  }
  return hits;
}

export function planAndroidReleaseTrigger(changedPaths, { wantAndroidRelease = true, bump = "patch" } = {}) {
  assertBump(bump);
  const pushTriggers = (changedPaths || []).some(p => p.startsWith("android/") || p === ".github/workflows/android.yml");
  if (!wantAndroidRelease) {
    return {
      pushTriggers,
      bump,
      action: pushTriggers ? "ci-push-auto-unrequested" : "none",
      reason: pushTriggers
        ? "变更触及 android/ 或 android.yml，推送到 origin/main 会自动触发一次 Android patch 发布（workflow 的 paths 过滤决定）"
        : "未要求 Android 发版且变更不触及 android/，推送不会触发 Android 发布",
    };
  }
  if (pushTriggers && bump === "patch") {
    return { pushTriggers, bump, action: "ci-push-auto", reason: "推送已自动触发 patch 发布，切勿重复 workflow_dispatch（避免连发两版）" };
  }
  if (pushTriggers && bump !== "patch") {
    return { pushTriggers, bump, action: "manual-after-cancel-push", reason: "推送自动触发的是 patch；指定了非 patch 档位，须先取消 push 触发的 run 再手动 dispatch，避免连发两版" };
  }
  return { pushTriggers, bump, action: "workflow_dispatch", reason: "变更未触及 android/ 与 workflow，push 不会触发 Android 发布，须用 workflow_dispatch 手动触发" };
}

// 快照直接采用本地整树作为最新 origin/main 的子树：若本地源提交尚未包含 origin/main，
// 而 origin/main 自共同祖先以来改动过的文件在候选快照树里又呈现差异，推送快照就会把这些
// 远端较新文件回退、删除或覆盖（甚至误触发 Android 发版）。已在本地 merge 过最新 origin/main，
// 或远端改动的文件与快照差异无交集（例如手动推过同树 public-main 后补回合）时才放行。
export function evaluateSnapshotBaseline({ ancestorOfHead, hasCommonBase, remoteChangedPaths, snapshotDiffPaths }) {
  if (ancestorOfHead) {
    return { ok: true, overwrittenPaths: [], reason: "本地源提交已包含最新 origin/main（祖先关系成立）" };
  }
  if (!hasCommonBase) {
    return { ok: false, overwrittenPaths: [], reason: "本地源提交与 origin/main 没有共同祖先，无法确认快照不会覆盖远端改动" };
  }
  const remoteSet = new Set(remoteChangedPaths || []);
  const overwrittenPaths = uniq(snapshotDiffPaths || []).filter(p => remoteSet.has(p));
  if (overwrittenPaths.length === 0) {
    return { ok: true, overwrittenPaths: [], reason: "origin/main 自共同祖先以来的改动文件与快照差异无交集" };
  }
  return {
    ok: false,
    overwrittenPaths,
    reason: `快照会回退、删除或覆盖 origin/main 较新改动涉及的 ${overwrittenPaths.length} 个文件（如 ${overwrittenPaths.slice(0, 5).join(", ")}）`,
  };
}

export function evaluateIosReadiness({ processingState, usesNonExemptEncryption, internalBuildState }) {
  if (processingState === "FAILED" || processingState === "INVALID" || internalBuildState === "EXPIRED") {
    return { phase: "failed", done: true, ok: false, reason: `processingState=${processingState}, internalBuildState=${internalBuildState}` };
  }
  if (processingState !== "VALID") {
    return { phase: "processing", done: false, ok: false, reason: `processingState=${processingState || "unknown"}` };
  }
  if (usesNonExemptEncryption === null || usesNonExemptEncryption === undefined || internalBuildState === "MISSING_EXPORT_COMPLIANCE") {
    return { phase: "needs_compliance", done: false, ok: false, reason: "出口合规未作答（usesNonExemptEncryption=null 或 MISSING_EXPORT_COMPLIANCE），内部测试同样不可装" };
  }
  if (internalBuildState === "IN_BETA_TESTING") {
    return { phase: "installable_internal", done: true, ok: true, reason: "processingState=VALID 且 internalBuildState=IN_BETA_TESTING，内部测试可安装" };
  }
  return { phase: "waiting_internal_state", done: false, ok: false, reason: `internalBuildState=${internalBuildState || "unknown"}` };
}

export function parseWorktreePorcelain(text) {
  const out = [];
  let cur = null;
  for (const raw of text.split(/\r?\n/)) {
    if (!raw.trim()) {
      if (cur) out.push(cur);
      cur = null;
      continue;
    }
    const sp = raw.indexOf(" ");
    const key = sp === -1 ? raw : raw.slice(0, sp);
    let val = sp === -1 ? "" : raw.slice(sp + 1);
    if (val.startsWith("\"") && val.endsWith("\"")) {
      try { val = JSON.parse(val); } catch { /* keep raw */ }
    }
    if (key === "worktree") {
      if (cur) out.push(cur);
      cur = { path: val, head: null, branch: null };
    } else if (cur && key === "HEAD") {
      cur.head = val;
    } else if (cur && key === "branch") {
      cur.branch = val;
    }
  }
  if (cur) out.push(cur);
  return out;
}

const FLAG_SPECS = {
  preflight: { booleans: ["offline", "no-fetch", "allow-dirty"], values: [] },
  "bump-ios": { booleans: ["allow-dirty"], values: ["build", "version"] },
  snapshot: { booleans: ["push", "no-fetch"], values: ["source", "message", "android-bump"] },
  "ios-upload": { booleans: ["archive-only", "no-poll", "allow-dirty"], values: ["timeout-min"] },
  "ios-status": { booleans: ["watch"], values: ["version", "build", "timeout-min"] },
  "android-status": { booleans: ["watch"], values: ["run-id", "timeout-min"] },
  "relay-package": { booleans: [], values: [] },
  "sync-dev": { booleans: [], values: ["main", "dev"] },
};

export function parseCliArgs(argv) {
  const sub = argv[0];
  if (!sub || !FLAG_SPECS[sub]) {
    throw new ReleaseError(`未知子命令：${sub || "(空)"}；可用：${Object.keys(FLAG_SPECS).join(", ")}`);
  }
  const spec = FLAG_SPECS[sub];
  const opts = {};
  for (let i = 1; i < argv.length; i++) {
    const tok = argv[i];
    if (!tok.startsWith("--")) throw new ReleaseError(`无法识别的位置参数：${tok}`);
    const eq = tok.indexOf("=");
    const name = (eq === -1 ? tok : tok.slice(0, eq)).slice(2);
    if (spec.booleans.includes(name)) {
      if (eq !== -1) throw new ReleaseError(`布尔参数 --${name} 不接受值`);
      opts[name] = true;
    } else if (spec.values.includes(name)) {
      const val = eq !== -1 ? tok.slice(eq + 1) : argv[++i];
      if (val === undefined || val.startsWith("--")) throw new ReleaseError(`参数 --${name} 缺值`);
      opts[name] = val;
    } else {
      throw new ReleaseError(`子命令 ${sub} 不支持参数 --${name}`);
    }
  }
  return { sub, opts };
}

// ---------------------------------------------------------------- 进程与 Git 工具

function repoRoot() {
  return path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
}

function run(cmd, args, { cwd, allowFail = false, input, stdio, env } = {}) {
  const r = spawnSync(cmd, args, {
    cwd,
    env,
    input,
    encoding: "utf8",
    maxBuffer: 64 * 1024 * 1024,
    stdio: stdio || ["pipe", "pipe", "pipe"],
  });
  if (r.error) throw new ReleaseError(`无法执行 ${cmd}：${r.error.message}`);
  if (!allowFail && r.status !== 0) {
    const err = (r.stderr || "").trim();
    throw new ReleaseError(`${cmd} ${args.join(" ")} 退出码 ${r.status}${err ? "\n" + err.slice(-3000) : ""}`);
  }
  return { status: r.status, stdout: r.stdout || "", stderr: r.stderr || "" };
}

function git(args, opts = {}) {
  return run("git", args, { ...opts, cwd: opts.cwd || repoRoot() }).stdout.trim();
}

function gitOk(args, opts = {}) {
  return run("git", args, { ...opts, cwd: opts.cwd || repoRoot(), allowFail: true });
}

function assertCleanWorktree(cwd, label) {
  const dirty = git(["status", "--porcelain"], { cwd });
  if (dirty) throw new ReleaseError(`${label} 存在未提交改动，已拒绝继续（脚本绝不 stash/清理他人改动）：\n${dirty}`);
}

function walkFiles(dir, ext, acc = []) {
  if (!fs.existsSync(dir)) return acc;
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, ent.name);
    if (ent.isDirectory()) walkFiles(p, ext, acc);
    else if (ent.isFile() && p.endsWith(ext)) acc.push(p);
  }
  return acc;
}

// ---------------------------------------------------------------- ASC 只读 API（绝不写）

function loadAscCredentials() {
  const dir = process.env.ASC_KEY_DIR || path.join(os.homedir(), ".config", "dsh", "asc");
  const issuerPath = path.join(dir, "issuer-id");
  if (!fs.existsSync(issuerPath)) throw new ReleaseError(`缺少 ASC issuer-id 文件：${issuerPath}`);
  const issuer = fs.readFileSync(issuerPath, "utf8").trim();
  let files = fs.readdirSync(dir).filter(f => /^AuthKey_[A-Z0-9]+\.p8$/.test(f)).sort();
  if (process.env.ASC_KEY_ID) files = files.filter(f => f === `AuthKey_${process.env.ASC_KEY_ID}.p8`);
  if (files.length === 0) throw new ReleaseError(`在 ${dir} 找不到 AuthKey_<KID>.p8`);
  const kid = files[0].slice("AuthKey_".length, -".p8".length);
  return { issuer, kid, keyPem: fs.readFileSync(path.join(dir, files[0]), "utf8") };
}

function ascToken(cred) {
  const b64 = o => Buffer.from(JSON.stringify(o)).toString("base64url");
  const now = Math.floor(Date.now() / 1000);
  const input = b64({ alg: "ES256", kid: cred.kid, typ: "JWT" }) + "." + b64({ iss: cred.issuer, iat: now, exp: now + 900, aud: "appstoreconnect-v1" });
  // Apple 只认 IEEE-P1363（raw R||S 64 字节）签名，DER 会返回 401。
  const sig = crypto.sign("SHA256", Buffer.from(input), { key: cred.keyPem, dsaEncoding: "ieee-p1363" }).toString("base64url");
  return `${input}.${sig}`;
}

async function ascGet(p) {
  const token = ascToken(loadAscCredentials());
  const res = await fetch(`https://api.appstoreconnect.apple.com${p}`, {
    headers: { Authorization: `Bearer ${token}` },
    signal: AbortSignal.timeout(30000),
  });
  const json = await res.json().catch(() => ({}));
  if (!res.ok) {
    const msg = (json.errors || []).map(e => `${e.status} ${e.code}: ${e.detail || e.title}`).join("; ");
    throw new ReleaseError(`ASC 只读请求失败 ${p} -> HTTP ${res.status} ${msg}`);
  }
  return json;
}

async function findAscBuild({ build, marketingVersion }) {
  const j = await ascGet(`/v1/builds?filter[app]=${ASC_APP_ID}&sort=-uploadedDate&limit=50`);
  const candidates = (j.data || []).filter(b => b.attributes && b.attributes.version === String(build));
  for (const b of candidates) {
    const prv = await ascGet(`/v1/builds/${b.id}/preReleaseVersion`);
    const pv = prv.data?.attributes?.version;
    if (!marketingVersion || pv === marketingVersion) {
      return { build: b, marketingVersion: pv };
    }
  }
  return null;
}

async function describeAscBuild(entry) {
  const id = entry.build.id;
  const d = await ascGet(`/v1/builds/${id}/buildBetaDetail`);
  const attrs = entry.build.attributes;
  const beta = d.data?.attributes || {};
  const readiness = evaluateIosReadiness({
    processingState: attrs.processingState,
    usesNonExemptEncryption: attrs.usesNonExemptEncryption,
    internalBuildState: beta.internalBuildState,
  });
  return {
    id,
    marketingVersion: entry.marketingVersion,
    build: attrs.version,
    processingState: attrs.processingState,
    usesNonExemptEncryption: attrs.usesNonExemptEncryption,
    internalBuildState: beta.internalBuildState,
    externalBuildState: beta.externalBuildState,
    autoNotifyEnabled: beta.autoNotifyEnabled,
    expired: attrs.expired,
    readiness,
  };
}

const sleep = ms => new Promise(r => setTimeout(r, ms));

async function watchIosBuild({ build, marketingVersion, timeoutMin }) {
  const deadline = Date.now() + timeoutMin * 60 * 1000;
  let lastPhase = "";
  let lastHeartbeat = 0;
  for (;;) {
    const entry = await findAscBuild({ build, marketingVersion });
    if (!entry) {
      if (lastPhase !== "not-found") {
        console.log(`[等待 ASC 收录] 尚未在构建列表看到 build ${build}（上传成功后收录可能需 5–15 分钟）...`);
        lastPhase = "not-found";
      }
    } else {
      const s = await describeAscBuild(entry);
      if (s.readiness.phase !== lastPhase || Date.now() - lastHeartbeat > 180000) {
        console.log(`[ASC 状态] ${s.marketingVersion} (${s.build}) phase=${s.readiness.phase} processing=${s.processingState} enc=${s.usesNonExemptEncryption} internal=${s.internalBuildState} external=${s.externalBuildState} id=${s.id}`);
        if (s.readiness.phase === "needs_compliance") {
          console.log(`[需账号持有人网页确认] 请打开 ${ASC_TESTFLIGHT_URL} 给 ${s.marketingVersion} (${s.build}) 点「缺少合规信息」按实情作答保存；本脚本只读等待，不会重试写接口。`);
        }
        lastPhase = s.readiness.phase;
        lastHeartbeat = Date.now();
      }
      if (s.readiness.done) {
        console.log(s.readiness.ok ? `通过：${s.readiness.reason}` : `失败：${s.readiness.reason}`);
        return s;
      }
    }
    if (Date.now() > deadline) {
      throw new ReleaseError(`等待超时（${timeoutMin} 分钟）仍未达到内部组可装状态；最后状态：${lastPhase}。未做任何写操作。`);
    }
    await sleep(30000);
  }
}

// ---------------------------------------------------------------- 子命令实现

async function cmdPreflight(opts) {
  const root = repoRoot();
  let failures = 0;
  const ok = msg => console.log(`OK   ${msg}`);
  const bad = msg => { failures++; console.log(`FAIL ${msg}`); };
  console.log("== 1. Git 与分支状态 ==");
  const branch = git(["branch", "--show-current"]);
  const dirty = git(["status", "--porcelain"]);
  if (dirty && !opts["allow-dirty"]) bad(`工作树不干净（\n${dirty}\n）`);
  else if (dirty) console.log(`WARN 工作树有改动（--allow-dirty 放行）：\n${dirty}`);
  else ok(`工作树干净，当前分支 ${branch || "(detached)"} @ ${git(["rev-parse", "--short", "HEAD"])}`);

  if (!opts["no-fetch"] && !opts.offline) {
    git(["fetch", "origin", "main"]);
    ok("已执行 git fetch origin main 更新远程跟踪引用");
  }
  if (gitOk(["rev-parse", "--verify", "refs/remotes/origin/main"]).status === 0) {
    const originMain = git(["rev-parse", "origin/main"]);
    const localMainTree = git(["rev-parse", "main^{tree}"]);
    ok(`origin/main=${originMain.slice(0, 12)}，本地 main 树=${localMainTree.slice(0, 12)}`);
    if (gitOk(["rev-parse", "--verify", "refs/heads/public-main"]).status === 0) {
      const anc = gitOk(["merge-base", "--is-ancestor", "public-main", "origin/main"]).status === 0;
      if (anc) ok("本地 public-main 是 origin/main 的祖先（快照链连续）");
      else bad("本地 public-main 不是 origin/main 的祖先（脚本 snapshot 以 origin/main 为父提交，不受旧 public-main 影响，但请留意）");
    }
    const files = git(["ls-tree", "-r", "--name-only", "main"]).split("\n").filter(Boolean);
    const scan = scanSnapshotFileList(files);
    if (scan.ok) ok("本地 main^{tree} 快照安全检查通过（无 evidence/密钥/.env/google-services.json，且含 android.yml 与 release-version.mjs）");
    else bad(`main 树快照安全检查未过：违规=${JSON.stringify(scan.violations)} 缺失=${JSON.stringify(scan.missingRequired)}`);
  }

  console.log("== 2. iOS 工程、账号与禁链红线 ==");
  try {
    const v = parseProjectVersions(
      fs.readFileSync(path.join(root, "ios/project.yml"), "utf8"),
      fs.readFileSync(path.join(root, "ios/Whale.xcodeproj/project.pbxproj"), "utf8"),
    );
    ok(`iOS 版本一致：${v.marketingVersion} (${v.build})，project.yml 与 pbxproj 三端同步`);
  } catch (e) { bad(e.message); }
  if (fs.existsSync(path.join(root, "ios/build/ExportOptions-upload.plist"))) ok("ExportOptions-upload.plist 存在");
  else console.log("INFO ios/build/ExportOptions-upload.plist 尚不存在（build/ 不入库），首次 ios-upload 会自动生成标准上传模板");
  const xbv = run("xcodebuild", ["-version"], { allowFail: true });
  if (xbv.status === 0) ok(xbv.stdout.trim().replace(/\n/g, " ")); else bad("xcodebuild 不可用");
  const xg = run("xcodegen", ["--version"], { allowFail: true });
  if (xg.status === 0) ok(`xcodegen ${xg.stdout.trim()}`); else bad("xcodegen 不在 PATH");
  const acc = run("defaults", ["read", "com.apple.dt.Xcode", "DVTDeveloperAccountManagerAppleIDLists"], { allowFail: true });
  if (acc.status === 0 && /identifier\s*=/.test(acc.stdout)) ok("Xcode 已配置 Apple 账号条目（导出上传仍取决于会话是否有效）");
  else bad("Xcode 未登录 Apple 账号（DVTDeveloperAccountManagerAppleIDLists 为空），上传会撞坑 #8");
  const forbidden = [];
  for (const sub of ["ios/Sources", "ios/App", "ios/Widgets", "ios/ShareExtension"]) {
    for (const f of walkFiles(path.join(root, sub), ".swift")) {
      const hits = scanSourceForForbiddenImports(fs.readFileSync(f, "utf8"));
      if (hits.length) forbidden.push(`${path.relative(root, f)}: ${hits.join(",")}`);
    }
  }
  if (forbidden.length) bad(`发现禁用的 Tailscale/NetworkExtension import：${forbidden.join("; ")}`);
  else ok("iOS Swift 源码无 Tailscale / NetworkExtension import");

  console.log("== 3. GitHub / Android 远端只读检查 ==");
  if (!opts.offline) {
    const gh = run("gh", ["auth", "status"], { allowFail: true });
    if (gh.status === 0) ok("gh 已登录"); else bad("gh 未登录");
    const rel = run("gh", ["release", "list", "--repo", ANDROID_REPO, "--limit", "3"], { allowFail: true });
    if (rel.status === 0) ok(`最近 GitHub Releases：${rel.stdout.trim().split("\n")[0] || "(空)"}`);
    else bad(`gh release list 失败：${rel.stderr.trim()}`);
  }

  console.log("== 4. App Store Connect 只读连通 ==");
  if (!opts.offline) {
    try {
      const latest = await ascGet(`/v1/builds?filter[app]=${ASC_APP_ID}&sort=-uploadedDate&limit=3`);
      ok(`ASC 只读 API 正常，最新构建：${(latest.data || []).map(b => b.attributes.version + "(" + b.attributes.processingState + ")").join(", ")}`);
      if (latest.data?.[0]) {
        const prv = await ascGet(`/v1/builds/${latest.data[0].id}/preReleaseVersion`);
        const d = await describeAscBuild({ build: latest.data[0], marketingVersion: prv.data?.attributes?.version });
        console.log(`     最新 build 详情：${d.marketingVersion} (${d.build}) internal=${d.internalBuildState} external=${d.externalBuildState} enc=${d.usesNonExemptEncryption}`);
      }
    } catch (e) { bad(e.message); }
  }

  if (failures) {
    console.log(`\n体检未通过：${failures} 项 FAIL。请先处理再发版。`);
    process.exitCode = 1;
  } else {
    console.log("\n体检全部通过（只读检查，未修改任何文件或远端状态）。");
  }
}

function cmdBumpIos(opts) {
  const root = repoRoot();
  if (!opts.build) throw new ReleaseError("bump-ios 必须指定 --build <正整数>");
  const nextBuild = assertBuild(opts.build);
  if (opts.version !== undefined) assertMarketingVersion(opts.version);
  if (!opts["allow-dirty"]) {
    const dirty = git(["status", "--porcelain", "--", "ios/project.yml", "ios/Whale.xcodeproj/project.pbxproj"]);
    if (dirty) throw new ReleaseError(`ios/project.yml 或 project.pbxproj 已有未提交改动，拒绝覆盖（可加 --allow-dirty 显式放行）：\n${dirty}`);
  }
  const ymlPath = path.join(root, "ios/project.yml");
  const pbxPath = path.join(root, "ios/Whale.xcodeproj/project.pbxproj");
  const before = parseProjectVersions(fs.readFileSync(ymlPath, "utf8"), fs.readFileSync(pbxPath, "utf8"));
  const res = updateProjectYmlVersions(fs.readFileSync(ymlPath, "utf8"), { build: nextBuild, marketingVersion: opts.version });
  fs.writeFileSync(ymlPath, res.text, "utf8");
  run("xcodegen", ["generate"], { cwd: path.join(root, "ios") });
  const after = parseProjectVersions(fs.readFileSync(ymlPath, "utf8"), fs.readFileSync(pbxPath, "utf8"));
  console.log(`iOS 版本已更新：${before.marketingVersion} (${before.build}) -> ${after.marketingVersion} (${after.build})，${after.ymlTargets} 个 target 同步并经 xcodegen 写入 pbxproj`);
  console.log("提示：请人工核对 git diff 后用显式路径提交这两个文件（脚本不自动 git commit）。");
}

function assertPublicMainNotCheckedOut() {
  const wts = parseWorktreePorcelain(git(["worktree", "list", "--porcelain"]));
  const hit = wts.find(w => w.branch === "refs/heads/public-main");
  if (hit) throw new ReleaseError(`public-main 正被工作树 ${hit.path} 检出，拒绝用 branch -f 移动，请换到该工作树操作或先切走`);
}

// 两次 commit-tree 即使内容完全相同，也会因时钟走动产生两个提交。仅当源提交
// 的唯一父节点就是公开基线时复用时间；公开说明、身份与父链仍由快照命令决定。
function snapshotCommit(head, tree, originMain, message) {
  if (tree === git(["rev-parse", `${originMain}^{tree}`])) return originMain;
  const [parents, authorDate, committerDate] = git(["show", "-s", "--format=%P%n%aI%n%cI", head]).split(/\r?\n/);
  const args = ["commit-tree", tree, "-p", originMain, "-m", message];
  if (parents === originMain) {
    const env = { ...process.env, GIT_AUTHOR_DATE: authorDate, GIT_COMMITTER_DATE: committerDate };
    const candidate = git(args, { env });
    if (candidate === head) return candidate;
  }
  return git(args);
}

// 多个本地提交、私有历史或不同的公开说明无法复用同一个提交。只把公开快照
// 接回本地，绝不把本地父链带到公开端，也不重写 main、暂存区或工作区。
function reconcilePublishedMain(head, commit) {
  if (head === commit || gitOk(["merge-base", "--is-ancestor", commit, head]).status === 0) return;
  const tree = git(["rev-parse", `${head}^{tree}`]);
  if (git(["branch", "--show-current"]) !== "main" || git(["rev-parse", "HEAD"]) !== head ||
      git(["rev-parse", "origin/main"]) !== commit || git(["rev-parse", `${commit}^{tree}`]) !== tree) {
    throw new ReleaseError("分支、公开快照或文件树已变化，拒绝自动回合");
  }
  assertCleanWorktree(repoRoot(), "推送后的本地 main");
  const next = gitOk(["merge-base", "--is-ancestor", head, commit]).status === 0
    ? commit
    : git(["commit-tree", tree, "-p", head, "-p", commit, "-m", `chore: record published snapshot ${commit.slice(0, 12)}`]);
  git(["update-ref", "-m", "合入同树的公开快照", "refs/heads/main", next, head]);
  console.log(`已在本地 main 接回公开快照 ${commit.slice(0, 12)}，原提交历史保留，未再次推送`);
}

function assertSnapshotBaselineIncludesOrigin(originMain, head, source) {
  const ancestorOfHead = gitOk(["merge-base", "--is-ancestor", originMain, head]).status === 0;
  let base = "";
  let remoteChangedPaths = [];
  if (!ancestorOfHead) {
    const mb = gitOk(["merge-base", originMain, head]);
    base = mb.status === 0 ? mb.stdout.trim() : "";
    if (base) {
      remoteChangedPaths = git(["diff", "--name-only", "-z", base, originMain]).split("\0").filter(Boolean);
    }
  }
  const snapshotDiffPaths = ancestorOfHead
    ? []
    : git(["diff", "--name-only", "-z", originMain, head]).split("\0").filter(Boolean);
  const verdict = evaluateSnapshotBaseline({
    ancestorOfHead,
    hasCommonBase: Boolean(base),
    remoteChangedPaths,
    snapshotDiffPaths,
  });
  if (!verdict.ok) {
    throw new ReleaseError(
      `本地源分支 ${source}（${head.slice(0, 12)}）的树未包含最新 origin/main（${originMain.slice(0, 12)}）的最新改动：${verdict.reason}。` +
      "为避免回退或覆盖远端较新提交（可能误触发 Android 发版），已在生成快照前拒绝，本地 public-main 与远端均未改动。" +
      "请先同步 origin/main（例如执行 git merge origin/main 并解决冲突、完成本地验证后再提交），再重新运行 make release-snapshot"
    );
  }
}

function cmdSnapshot(opts) {
  const root = repoRoot();
  const source = opts.source || "main";
  if (!/^[A-Za-z0-9._/-]+$/.test(source) || source.startsWith("-")) throw new ReleaseError(`非法分支名：${source}`);
  const current = git(["branch", "--show-current"]);
  if (current !== source) throw new ReleaseError(`当前检出分支是 ${current || "(detached)"}，与 --source ${source} 不一致；请在目标分支检出状态下执行快照`);
  assertCleanWorktree(root, `当前工作树（${source}）`);
  if (opts["android-bump"] !== undefined) assertBump(opts["android-bump"]);
  if (!opts["no-fetch"]) git(["fetch", "origin", "main"]);
  const originMain = git(["rev-parse", "origin/main"]);
  const head = git(["rev-parse", "HEAD"]);
  const tree = git(["rev-parse", `${head}^{tree}`]);
  assertSnapshotBaselineIncludesOrigin(originMain, head, source);
  const msg = opts.message || "chore: sync open-source snapshot";
  const commit = snapshotCommit(head, tree, originMain, msg);
  if (git(["rev-parse", `${commit}^{tree}`]) !== tree) throw new ReleaseError("快照树与源树不一致（内部校验失败）");
  if (commit !== originMain && git(["show", "-s", "--format=%P", commit]) !== originMain) throw new ReleaseError("快照唯一父提交不是最新 origin/main（内部校验失败）");
  const files = git(["ls-tree", "-r", "--name-only", commit]).split("\n").filter(Boolean);
  const scan = scanSnapshotFileList(files);
  if (!scan.ok) {
    throw new ReleaseError(`快照安全扫描未通过（本地 public-main 未移动）：违规=${JSON.stringify(scan.violations)} 缺失=${JSON.stringify(scan.missingRequired)}`);
  }
  const changed = git(["diff", "--name-only", originMain, commit]).split("\n").filter(Boolean);
  const wantAndroid = opts["android-bump"] !== undefined;
  const plan = planAndroidReleaseTrigger(changed, { wantAndroidRelease: wantAndroid, bump: opts["android-bump"] || "patch" });
  assertPublicMainNotCheckedOut();
  git(["branch", "-f", "public-main", commit]);
  if (opts.push && plan.action === "manual-after-cancel-push") {
    throw new ReleaseError(`本地快照已生成（${commit}），但推送前已中止：本次变更触及 android/ 且指定 ${plan.bump}，直接推会触发一次非预期的 patch 发布。请按 docs/release-process.md 第 5 步先取消 push run 再手动 dispatch 的顺序手工执行。`);
  }

  console.log(`本地 public-main：${commit}`);
  if (commit === originMain) console.log("  文件树已同步，不创建空快照");
  else console.log(`  父提交（== 当前 origin/main）：${originMain}`);
  console.log(`  源树（== ${source}^{tree}）：${tree}`);
  console.log(`  敏感文件扫描：通过（共 ${files.length} 个跟踪文件；已确认含 .github/workflows/android.yml）`);
  console.log(`  Android CI 触发判定：action=${plan.action} — ${plan.reason}`);

  if (!opts.push) {
    console.log("\n未推送。获得当次授权后沿用本次参数执行 make release-snapshot PUSH=1（snapshot --push），由脚本核验并同步本地分支。");
    return;
  }

  // 推送前二次核对远端 main 未被别人推进，保证快进且不覆盖他人提交。
  const remoteNow = git(["ls-remote", "origin", "refs/heads/main"]).split(/\s+/)[0];
  if (remoteNow !== originMain) {
    throw new ReleaseError(`远端 origin/main 已变为 ${remoteNow}（生成快照时为 ${originMain}），拒绝推送，请重新同步后再生成快照`);
  }
  if (git(["branch", "--show-current"]) !== source || git(["rev-parse", "public-main"]) !== commit || git(["rev-parse", "HEAD"]) !== head) {
    throw new ReleaseError("生成快照后分支已变化，拒绝推送");
  }
  if (commit !== originMain) {
    assertCleanWorktree(root, `推送前的工作树（${source}）`);
    run("git", ["push", "origin", "public-main:main"], { cwd: root });
    console.log(`已推送 origin/main（public-main:main 快进）-> ${commit}`);
  }
  if (source === "main") {
    try {
      reconcilePublishedMain(head, commit);
    } catch (e) {
      throw new ReleaseError(`公开快照 ${commit} 已在远端，但本地未能同步，请勿重复推送：${e.message}`);
    }
  }

  if (plan.action === "workflow_dispatch") {
    run("gh", ["workflow", "run", "android.yml", "--repo", ANDROID_REPO, "--ref", "main", "-f", `version_bump=${plan.bump}`], { cwd: root });
    console.log(`已手动触发 workflow_dispatch（version_bump=${plan.bump}）；推送本身未改动 android/，不会双发`);
  } else if (plan.pushTriggers) {
    console.log("推送涉及 android/ 或 android.yml，GitHub Actions 会自动跑一次 Android patch 发布（无需手动 dispatch）。");
  }
}

export function defaultExportOptionsPlist() {
  return [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">',
    '<plist version="1.0">',
    '<dict>',
    '\t<key>destination</key>',
    '\t<string>upload</string>',
    '\t<key>method</key>',
    '\t<string>app-store-connect</string>',
    '\t<key>signingStyle</key>',
    '\t<string>automatic</string>',
    '\t<key>teamID</key>',
    '\t<string>P7595YVTRB</string>',
    '\t<key>uploadSymbols</key>',
    '\t<true/>',
    '</dict>',
    '</plist>',
    '',
  ].join("\n");
}

function ensureExportOptionsPlist(iosDir) {
  const p = path.join(iosDir, "build", "ExportOptions-upload.plist");
  if (!fs.existsSync(p)) {
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(p, defaultExportOptionsPlist(), "utf8");
    console.log(`已生成默认上传配置 ${p}（gitignored）`);
  }
  const dest = run("plutil", ["-extract", "destination", "raw", p]).stdout.trim();
  if (dest !== "upload") throw new ReleaseError(`${p} 的 destination=${dest}，统一流程上传要求 destination=upload`);
  return p;
}

function plutilRaw(plistPath, key) {
  return run("plutil", ["-extract", key, "raw", plistPath]).stdout.trim();
}

async function cmdIosUpload(opts) {
  const root = repoRoot();
  const iosDir = path.join(root, "ios");
  const timeoutMin = Number(opts["timeout-min"] || 30);
  if (!Number.isFinite(timeoutMin) || timeoutMin <= 0) throw new ReleaseError("--timeout-min 必须是正数分钟数");
  if (!opts["allow-dirty"]) assertCleanWorktree(root, "当前工作树（归档必须对应干净提交）");
  const v = parseProjectVersions(
    fs.readFileSync(path.join(iosDir, "project.yml"), "utf8"),
    fs.readFileSync(path.join(iosDir, "Whale.xcodeproj/project.pbxproj"), "utf8"),
  );
  const buildDir = path.join(iosDir, "build");
  fs.mkdirSync(buildDir, { recursive: true });
  const tag = `${v.marketingVersion}-b${v.build}`;
  const archiveRel = `build/Whale-${tag}.xcarchive`;
  const archivePath = path.join(iosDir, archiveRel);
  const archiveLog = path.join(buildDir, `archive-${tag}.log`);
  const exportOpts = ensureExportOptionsPlist(iosDir);

  console.log(`开始 Release 归档：${v.marketingVersion} (${v.build})，日志 ${archiveLog}`);
  const fdA = fs.openSync(archiveLog, "w");
  try {
    const r = run("xcodebuild", [
      "-project", "Whale.xcodeproj", "-scheme", "Whale", "-sdk", "iphoneos",
      "-destination", "generic/platform=iOS", "-configuration", "Release",
      "-derivedDataPath", RELEASE_DERIVED_DATA, "archive", "-archivePath", archiveRel,
      "DEVELOPMENT_TEAM=P7595YVTRB", "CODE_SIGN_STYLE=Automatic", "-allowProvisioningUpdates",
    ], { cwd: iosDir, allowFail: true, stdio: ["ignore", fdA, fdA] });
    if (r.status !== 0) {
      const tail = fs.readFileSync(archiveLog, "utf8").split("\n").slice(-50).join("\n");
      throw new ReleaseError(`归档失败（exit ${r.status}），日志尾部：\n${tail}`);
    }
  } finally {
    fs.closeSync(fdA);
  }
  const appPlist = path.join(archivePath, "Products/Applications/Whale.app/Info.plist");
  const appVer = plutilRaw(appPlist, "CFBundleShortVersionString");
  const appBuild = plutilRaw(appPlist, "CFBundleVersion");
  if (appVer !== v.marketingVersion || appBuild !== v.build) {
    throw new ReleaseError(`归档版本与工程不符：包内 ${appVer} (${appBuild})，预期 ${v.marketingVersion} (${v.build})`);
  }
  const plugDir = path.join(archivePath, "Products/Applications/Whale.app/PlugIns");
  for (const name of fs.existsSync(plugDir) ? fs.readdirSync(plugDir).filter(n => n.endsWith(".appex")) : []) {
    const pl = path.join(plugDir, name, "Info.plist");
    if (plutilRaw(pl, "CFBundleShortVersionString") !== v.marketingVersion || plutilRaw(pl, "CFBundleVersion") !== v.build) {
      throw new ReleaseError(`扩展 ${name} 版本与主 App 不一致`);
    }
  }
  const otool = run("otool", ["-L", path.join(archivePath, "Products/Applications/Whale.app/Whale")]).stdout;
  const linkedBad = scanOtoolForForbiddenLibs(otool);
  if (linkedBad.length) throw new ReleaseError(`二进制链接了禁用框架：${linkedBad.join(", ")}`);
  console.log(`归档成功且三端版本核对一致、二进制未链接禁用框架：${archivePath}`);

  if (opts["archive-only"]) return;

  const exportLog = path.join(buildDir, `upload-${tag}.log`);
  console.log(`开始上传 App Store Connect（导出日志 ${exportLog}）...`);
  const fdE = fs.openSync(exportLog, "w");
  try {
    const r = run("xcodebuild", [
      "-exportArchive", "-archivePath", archiveRel,
      "-exportOptionsPlist", "build/ExportOptions-upload.plist",
      "-exportPath", `build/upload-${tag}`, "-allowProvisioningUpdates",
    ], { cwd: iosDir, allowFail: true, stdio: ["ignore", fdE, fdE] });
    const text = fs.readFileSync(exportLog, "utf8");
    // 导出目录可能在成功上传后被 Xcode 回收，以日志三行与退出码为准。
    if (r.status !== 0 || !text.includes("Upload succeeded") || !text.includes("EXPORT SUCCEEDED")) {
      const tail = text.split("\n").slice(-60).join("\n");
      throw new ReleaseError(`导出上传未确认成功（exit ${r.status}）。若报账号会话失效请到 Xcode -> Settings -> Accounts 重新登录（坑 #8）。日志尾部：\n${tail}`);
    }
  } finally {
    fs.closeSync(fdE);
  }
  console.log("上传日志确认成功：Uploading complete / Uploaded package is processing / Upload succeeded / EXPORT SUCCEEDED");
  if (opts["no-poll"]) return;
  const final = await watchIosBuild({ build: v.build, marketingVersion: v.marketingVersion, timeoutMin });
  if (!final.readiness.ok) process.exitCode = 1;
}

async function cmdIosStatus(opts) {
  if (opts.build) {
    assertBuild(opts.build);
    if (opts.version) assertMarketingVersion(opts.version);
    if (opts.watch) {
      const timeoutMin = Number(opts["timeout-min"] || 30);
      const final = await watchIosBuild({ build: opts.build, marketingVersion: opts.version, timeoutMin });
      if (!final.readiness.ok) process.exitCode = 1;
      return;
    }
    const entry = await findAscBuild({ build: opts.build, marketingVersion: opts.version });
    if (!entry) {
      console.log(`未在 ASC 最近 50 个构建中找到 build ${opts.build}${opts.version ? `（${opts.version}）` : ""}`);
      process.exitCode = 1;
      return;
    }
    const s = await describeAscBuild(entry);
    console.log(JSON.stringify(s, null, 2));
    if (s.readiness.phase === "needs_compliance") console.log(`网页补合规入口：${ASC_TESTFLIGHT_URL}`);
    if (!s.readiness.ok) process.exitCode = 2;
    return;
  }
  const j = await ascGet(`/v1/builds?filter[app]=${ASC_APP_ID}&sort=-uploadedDate&limit=5`);
  for (const b of j.data || []) {
    const prv = await ascGet(`/v1/builds/${b.id}/preReleaseVersion`);
    const s = await describeAscBuild({ build: b, marketingVersion: prv.data?.attributes?.version });
    console.log(`${s.marketingVersion} (${s.build}) processing=${s.processingState} enc=${s.usesNonExemptEncryption} internal=${s.internalBuildState} external=${s.externalBuildState} expired=${s.expired} id=${s.id}`);
  }
  const vs = await ascGet(`/v1/apps/${ASC_APP_ID}/appStoreVersions?limit=3`);
  for (const v of vs.data || []) {
    const vb = await ascGet(`/v1/appStoreVersions/${v.id}/build`);
    console.log(`App Store 版本 ${v.attributes.versionString} state=${v.attributes.appStoreState} attachedBuild=${vb.data?.attributes?.version || "-"}`);
  }
}

async function cmdAndroidStatus(opts) {
  let runId = opts["run-id"];
  if (!runId) {
    const runs = JSON.parse(run("gh", ["run", "list", "--repo", ANDROID_REPO, "--workflow", "android.yml", "--branch", "main", "--limit", "3", "--json", "databaseId,status,conclusion,event,headSha,url,displayTitle"]).stdout);
    for (const r of runs) console.log(`run ${r.databaseId} ${r.event} ${r.headSha.slice(0, 8)} status=${r.status} conclusion=${r.conclusion || "-"} ${r.url}`);
    runId = runs[0]?.databaseId ? String(runs[0].databaseId) : null;
  }
  const timeoutMin = Number(opts["timeout-min"] || 45);
  if (opts.watch && runId) {
    const deadline = Date.now() + timeoutMin * 60 * 1000;
    for (;;) {
      const r = JSON.parse(run("gh", ["run", "view", String(runId), "--repo", ANDROID_REPO, "--json", "status,conclusion,jobs,url"]).stdout);
      const summary = `${r.status}/${r.conclusion || "-"} [${r.jobs.map(j => `${j.name}:${j.status}/${j.conclusion || "-"}`).join(", ")}]`;
      console.log(`Android CI run ${runId}: ${summary}`);
      if (r.status === "completed") {
        if (r.conclusion !== "success") process.exitCode = 1;
        break;
      }
      if (Date.now() > deadline) {
        console.log("等待 CI 超时，未做任何取消或重跑操作");
        process.exitCode = 2;
        return;
      }
      await sleep(30000);
    }
  }
  const rel = run("gh", ["release", "list", "--repo", ANDROID_REPO, "--limit", "3"]).stdout.trim();
  console.log("最近 GitHub Releases：\n" + rel);
}

function cmdSyncDev(opts) {
  const root = repoRoot();
  const mainBranch = opts.main || "main";
  const devBranch = opts.dev || "dev";
  const mainRef = `refs/heads/${mainBranch}`;
  const devRef = `refs/heads/${devBranch}`;
  if (git(["rev-parse", "--verify", mainRef]).length === 0) throw new ReleaseError(`本地分支不存在：${mainBranch}`);
  if (gitOk(["rev-parse", "--verify", devRef]).status !== 0) {
    console.log(`本地不存在分支 ${devBranch}，无需回合`);
    return;
  }
  const wts = parseWorktreePorcelain(git(["worktree", "list", "--porcelain"]));
  const wt = wts.find(w => w.branch === devRef);
  if (!wt) {
    console.log(`本地分支 ${devBranch} 当前未在任何工作树检出，脚本不代切分支，跳过自动回合。可手工在干净工作树执行 git merge ${mainBranch}`);
    return;
  }
  assertCleanWorktree(wt.path, `${devBranch} 所在工作树 ${wt.path}`);
  const curBranch = git(["branch", "--show-current"], { cwd: wt.path });
  if (curBranch !== devBranch) throw new ReleaseError(`工作树 ${wt.path} 当前分支为 ${curBranch}，非 ${devBranch}，已中止`);
  const before = git(["rev-parse", devRef]);
  const m = run("git", ["merge", "--no-edit", mainBranch], { cwd: wt.path, allowFail: true });
  if (m.status !== 0) {
    const conflicts = git(["diff", "--name-only", "--diff-filter=U"], { cwd: wt.path }).split("\n").filter(Boolean);
    if (gitOk(["rev-parse", "-q", "--verify", "MERGE_HEAD"], { cwd: wt.path }).status === 0) {
      gitOk(["merge", "--abort"], { cwd: wt.path });
    }
    assertCleanWorktree(wt.path, `${devBranch} 工作树（merge --abort 后复核）`);
    throw new ReleaseError(`本地 ${mainBranch} 合入 ${devBranch} 发生合并失败，已执行 git merge --abort 恢复干净现场（工作树未留下半截合并）。冲突文件：${conflicts.join(", ") || "（非冲突类失败）"}；请人工解冲突后自行合并。原始输出：${(m.stdout + m.stderr).trim().slice(-1500)}`);
  }
  const after = git(["rev-parse", devRef]);
  if (before === after) console.log(`${devBranch} 已包含 ${mainBranch}（${after.slice(0, 12)}），无需新合并`);
  else console.log(`已把本地 ${mainBranch} 回合到本地 ${devBranch}（工作树 ${wt.path}）：${before.slice(0, 8)} -> ${after.slice(0, 8)}`);
  if (gitOk(["rev-parse", "--verify", `refs/remotes/origin/${devBranch}`]).status === 0) {
    const counts = git(["rev-list", "--left-right", "--count", `origin/${devBranch}...${devBranch}`]).split("\s+");
    console.log(`相对 origin/${devBranch}：本地 dev 领先 ${counts[0]}、落后 ${counts[1]}（未推送；推 origin/${devBranch} 须单独当次授权）`);
  }
}

export function relayTargets() {
  return ["linux", "windows", "darwin"].flatMap(platform =>
    ["amd64", "arm64"].map(arch => ({
      platform, arch,
      file: `whale-relay-${platform}-${arch}${platform === "windows" ? ".exe" : ""}`,
    })),
  );
}

// 只制作本地候选产物，不改版本、分支或远端。完整构建后才写校验清单。
function cmdRelayPackage() {
  const root = repoRoot();
  const cwd = path.join(root, "Server", "go");
  const base = path.join(root, "build");
  fs.mkdirSync(base, { recursive: true });
  run("go", ["test", "./cmd/relayservice", "./internal/relay"], { cwd });
  const dir = fs.mkdtempSync(path.join(base, "whale-relay-"));
  const checksums = [];
  for (const { platform, arch, file } of relayTargets()) {
    const target = path.join(dir, file);
    const env = { ...process.env, CGO_ENABLED: "0", GOOS: platform, GOARCH: arch };
    run("go", ["build", "-mod=readonly", "-buildvcs=false", "-trimpath", "-ldflags=-s -w", "-o", target, "./cmd/relayservice"], { cwd, env });
    const meta = run("go", ["version", "-m", target], { cwd }).stdout;
    for (const key of ["GOOS", "GOARCH", "CGO_ENABLED"]) {
      if (!meta.split(/\r?\n/).some(line => line.trim().endsWith(`\t${key}=${env[key]}`))) {
        throw new ReleaseError(`中继构建信息不匹配：${file} ${key}`);
      }
    }
    const hash = crypto.createHash("sha256").update(fs.readFileSync(target)).digest("hex");
    checksums.push(`${hash}  ${file}`);
    console.log(`已构建 ${file}：${hash}`);
  }
  fs.writeFileSync(path.join(dir, "SHA256SUMS"), checksums.join("\n") + "\n", { flag: "wx" });
  console.log(`本地中继候选包：${dir}（未签名、未上传）`);
}

async function main() {
  const { sub, opts } = parseCliArgs(process.argv.slice(2));
  switch (sub) {
    case "preflight": return cmdPreflight(opts);
    case "bump-ios": return cmdBumpIos(opts);
    case "snapshot": return cmdSnapshot(opts);
    case "ios-upload": return cmdIosUpload(opts);
    case "ios-status": return cmdIosStatus(opts);
    case "android-status": return cmdAndroidStatus(opts);
    case "relay-package": return cmdRelayPackage();
    case "sync-dev": return cmdSyncDev(opts);
    default: throw new ReleaseError(`未实现的子命令：${sub}`);
  }
}

const invokedPath = process.argv[1] ? pathToFileURL(path.resolve(process.argv[1])).href : "";
if (import.meta.url === invokedPath) {
  Promise.resolve().then(main).catch(err => {
    console.error(`ERROR: ${err instanceof Error ? err.message : String(err)}`);
    process.exitCode = 1;
  });
}
