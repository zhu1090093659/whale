import test from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash, X509Certificate } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  ReleaseError,
  assertBuild,
  assertMarketingVersion,
  assertBump,
  parseProjectVersions,
  updateProjectYmlVersions,
  scanSnapshotFileList,
  scanSourceForForbiddenImports,
  scanOtoolForForbiddenLibs,
  planAndroidReleaseTrigger,
  evaluateSnapshotBaseline,
  evaluateIosReadiness,
  parseWorktreePorcelain,
  parseCliArgs,
  relayTargets,
} from "./release.mjs";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

function fixtureYml(builds = ["5", "5", "5"], versions = ["1.0.2", "1.0.2", "1.0.2"]) {
  return builds.map((b, i) => `    MARKETING_VERSION: "${versions[i]}"\n    CURRENT_PROJECT_VERSION: "${b}"`).join("\n") + "\n";
}

function fixturePbx(builds = ["5", "5", "5", "5", "5", "5"], versions = ["1.0.2", "1.0.2", "1.0.2", "1.0.2", "1.0.2", "1.0.2"]) {
  return builds.map((b, i) => `\t\t\t\tCURRENT_PROJECT_VERSION = ${b};\n\t\t\t\tMARKETING_VERSION = ${versions[i]};`).join("\n") + "\n";
}

test("assertBuild 只接受安全正整数并规范为字符串", () => {
  assert.equal(assertBuild(6), "6");
  assert.equal(assertBuild("007"), "007");
  for (const bad of [0, -1, "0", "1.5", "abc", "", null, undefined]) {
    assert.throws(() => assertBuild(bad), ReleaseError);
  }
});

test("assertMarketingVersion 与 assertBump 校验白名单", () => {
  assert.equal(assertMarketingVersion("1.0.2"), "1.0.2");
  for (const bad of ["1.0", "1.0.2-beta", "v1.0.0", ""]) assert.throws(() => assertMarketingVersion(bad), ReleaseError);
  for (const ok of ["patch", "minor", "major"]) assert.equal(assertBump(ok), ok);
  assert.throws(() => assertBump("PATCH"), ReleaseError);
});

test("parseProjectVersions 要求 yml 三端一致且与 pbxproj 同步", () => {
  const v = parseProjectVersions(fixtureYml(), fixturePbx());
  assert.deepEqual(v, { marketingVersion: "1.0.2", build: "5", ymlTargets: 3, pbxEntries: 6 });
  assert.throws(() => parseProjectVersions(fixtureYml(["5", "6", "5"]), fixturePbx()), /不一致/);
  assert.throws(() => parseProjectVersions(fixtureYml(), fixturePbx(["5", "5", "5", "6", "5", "5"])), /不一致/);
  assert.throws(() => parseProjectVersions(fixtureYml(["6", "6", "6"]), fixturePbx(["5", "5", "5", "5", "5", "5"])), /不同步/);
  assert.throws(() => parseProjectVersions("MARKETING_VERSION: \"1.0.2\"\n", fixturePbx()), /数量异常/);
});

test("真实仓库的 project.yml 与 pbxproj 版本始终同步", () => {
  const v = parseProjectVersions(
    fs.readFileSync(path.join(root, "ios/project.yml"), "utf8"),
    fs.readFileSync(path.join(root, "ios/Whale.xcodeproj/project.pbxproj"), "utf8"),
  );
  assert.match(v.marketingVersion, /^\d+\.\d+\.\d+$/);
  assert.match(v.build, /^\d+$/);
  assert.ok(v.ymlTargets >= 3);
  assert.equal(v.pbxEntries, v.ymlTargets * 2);
});

test("updateProjectYmlVersions 只改三端 build 或同时改 marketing，不动其他配置", () => {
  const src = "# header\nname: Whale\n  MARKETING_VERSION: \"1.0.2\"\n  CURRENT_PROJECT_VERSION: \"5\"\n  MARKETING_VERSION: \"1.0.2\"\n  CURRENT_PROJECT_VERSION: \"5\"\n  MARKETING_VERSION: \"1.0.2\"\n  CURRENT_PROJECT_VERSION: \"5\"\n  SWIFT_VERSION: \"6.0\"\n";
  const onlyBuild = updateProjectYmlVersions(src, { build: 6 });
  assert.equal(onlyBuild.targets, 3);
  assert.ok(onlyBuild.text.includes("CURRENT_PROJECT_VERSION: \"6\""));
  assert.ok(!onlyBuild.text.includes("CURRENT_PROJECT_VERSION: \"5\""));
  assert.ok(onlyBuild.text.includes("MARKETING_VERSION: \"1.0.2\""));
  assert.ok(onlyBuild.text.includes("SWIFT_VERSION: \"6.0\""));

  const both = updateProjectYmlVersions(src, { build: "10", marketingVersion: "1.1.0" });
  assert.ok(both.text.includes('MARKETING_VERSION: "1.1.0"'));
  assert.ok(both.text.includes('CURRENT_PROJECT_VERSION: "10"'));
  assert.throws(() => updateProjectYmlVersions("CURRENT_PROJECT_VERSION: \"1\"\n", { build: 2 }), /行数/);
});

test("scanSnapshotFileList 拦截证据目录、密钥、.env 与 Firebase 配置但放行 example", () => {
  const base = [".github/workflows/android.yml", "android/tools/release-version.mjs", "ios/project.yml", "AGENTS.md"];
  assert.equal(scanSnapshotFileList(base).ok, true);
  assert.equal(scanSnapshotFileList([...base, ".env.example", "config/.env.sample", "scripts/test.mjs"]).ok, true);
  for (const bad of [
    "docs/evidence/token.log",
    "secrets/AuthKey_ABC.p8",
    "release.p12",
    "key.pem",
    "relay/identity.key",
    "standalone.sqlite-journal",
    "private/standalone-acme/relay.example.org",
    "relay/.initializing-123",
    "android/app/release.keystore",
    ".env",
    "Server/.env.production",
    "android/app/google-services.json",
  ]) {
    const r = scanSnapshotFileList([...base, bad]);
    assert.equal(r.ok, false, bad);
    assert.deepEqual(r.violations, [bad]);
  }
  const missing = scanSnapshotFileList(base.filter(f => f !== ".github/workflows/android.yml"));
  assert.equal(missing.ok, false);
  assert.deepEqual(missing.missingRequired, [".github/workflows/android.yml"]);
});

test("禁链检查只看 import 语句与 otool 链接行，不误伤注释和说明文字", () => {
  assert.deepEqual(scanSourceForForbiddenImports("// must not link Tailscale\nimport SwiftUI\nimport NetworkExtension\n"), ["NetworkExtension"]);
  assert.deepEqual(scanSourceForForbiddenImports("import TailscaleKit\nimport class TailscaleKit.Node\n"), ["TailscaleKit", "TailscaleKit"]);
  assert.deepEqual(scanSourceForForbiddenImports("import Foundation\n// import NetworkExtension\n"), []);
  assert.deepEqual(scanOtoolForForbiddenLibs("Whale:\n\t/usr/lib/libSystem.B.dylib (compatibility version 1.0.0)\n\t@rpath/NetworkExtension.framework/NetworkExtension\n"), ["@rpath/NetworkExtension.framework/NetworkExtension"]);
  assert.deepEqual(scanOtoolForForbiddenLibs("Whale:\n\t/usr/lib/libSystem.B.dylib\n\t/System/Library/Frameworks/SwiftUI.framework/SwiftUI\n"), []);
});

test("planAndroidReleaseTrigger 保证 push 与手动 dispatch 不双发", () => {
  const p1 = planAndroidReleaseTrigger(["android/app/a.kt"], { wantAndroidRelease: true, bump: "patch" });
  assert.equal(p1.action, "ci-push-auto");
  const p2 = planAndroidReleaseTrigger(["ios/App/a.swift"], { wantAndroidRelease: true, bump: "patch" });
  assert.equal(p2.action, "workflow_dispatch");
  const p3 = planAndroidReleaseTrigger(["docs/a.md"], { wantAndroidRelease: false, bump: "patch" });
  assert.equal(p3.action, "none");
  const p4 = planAndroidReleaseTrigger(["android/README.md"], { wantAndroidRelease: true, bump: "minor" });
  assert.equal(p4.action, "manual-after-cancel-push");
  const p5 = planAndroidReleaseTrigger([".github/workflows/android.yml"], { wantAndroidRelease: false });
  assert.equal(p5.action, "ci-push-auto-unrequested");
});

test("公开快照：同一提交不分叉，不同历史只向本地回合，重复同步不产生空提交", () => {
  // 在系统临时目录使用两个隔离的 Git 库，禁止继承调用方的仓库路径和网络远端。
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "whale-snapshot-"));
  const cwd = path.join(dir, "local");
  fs.mkdirSync(cwd);
  const config = path.join(dir, "gitconfig");
  fs.writeFileSync(config, "");
  const env = {
    ...Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("GIT_"))),
    GIT_CONFIG_GLOBAL: config, GIT_CONFIG_NOSYSTEM: "1", GIT_ALLOW_PROTOCOL: "file",
    GIT_AUTHOR_NAME: "Fixture", GIT_AUTHOR_EMAIL: "fixture@example.invalid",
    GIT_COMMITTER_NAME: "Fixture", GIT_COMMITTER_EMAIL: "fixture@example.invalid",
  };
  const run = (exe, args, extra) => execFileSync(exe, args, { cwd, env: { ...env, ...extra }, encoding: "utf8", stdio: "pipe" }).trim();
  const git = (...args) => run("git", args);
  const rev = ref => git("rev-parse", ref);
  const snapshot = (...args) => run(process.execPath, ["scripts/release.mjs", "snapshot", ...args]);
  git("init", "--bare", "-b", "main", "../origin.git");
  git("init", "-b", "main");
  git("remote", "add", "origin", "../origin.git");
  const files = [".github/workflows/android.yml", "android/tools/release-version.mjs", "ios/project.yml", "AGENTS.md"];
  for (const file of files) {
    fs.mkdirSync(path.dirname(path.join(cwd, file)), { recursive: true });
    fs.writeFileSync(path.join(cwd, file), "fixture\n");
  }
  fs.mkdirSync(path.join(cwd, "scripts"));
  fs.copyFileSync(path.join(root, "scripts/release.mjs"), path.join(cwd, "scripts/release.mjs"));
  git("add", "--", ...files, "scripts/release.mjs");
  git("commit", "-m", "base");
  git("branch", "public-main");
  git("push", "origin", "public-main:main");
  const base = rev("origin/main");
  function change(message) {
    fs.appendFileSync(path.join(cwd, "AGENTS.md"), "change\n");
    const date = "2025-01-02T03:04:05+08:00";
    run("git", ["commit", "-m", message, "--", "AGENTS.md"], { GIT_AUTHOR_DATE: date, GIT_COMMITTER_DATE: date });
    return rev("HEAD");
  }

  const single = change("approved message");
  snapshot("--message", "approved message");
  assert.equal(rev("public-main"), single);
  assert.equal(rev("origin/main"), base);
  snapshot("--message", "approved message", "--push");
  assert.equal(rev("origin/main"), single);
  assert.equal(rev("main"), single);
  assert.equal(git("diff", "--name-only", "origin/main...main"), "");

  const privateCommit = change("local only");
  const tip = change("also local only");
  snapshot();
  assert.equal(rev("main"), tip);
  assert.equal(rev("origin/main"), single);
  git("remote", "set-url", "--push", "origin", "../no-such-remote.git");
  assert.throws(() => snapshot("--push"), /git push origin public-main:main/);
  assert.equal(rev("main"), tip);
  git("remote", "set-url", "--push", "origin", "../origin.git");
  snapshot("--push");
  const published = rev("origin/main");
  assert.equal(git("--git-dir=../origin.git", "rev-parse", "main"), published);
  assert.equal(git("show", "-s", "--format=%P", published), single);
  assert.equal(rev("public-main"), published);
  assert.equal(rev("main^1"), tip);
  assert.equal(rev("main^1^"), privateCommit);
  assert.equal(rev("main^2"), published);
  assert.equal(rev("main^{tree}"), rev("origin/main^{tree}"));
  assert.equal(git("diff", "--name-only", "origin/main...main"), "");
  const aligned = rev("HEAD");
  snapshot("--push");
  assert.equal(rev("origin/main"), published);
  assert.equal(rev("HEAD"), aligned);
  assert.equal(git("status", "--porcelain"), "");

  // 兼容旧流程：手动只推了 public-main，两个分支同树但已经分叉。
  const manual = change("manual local commit");
  snapshot();
  const manualPublic = rev("public-main");
  git("push", "origin", "public-main:main");
  assert.equal(git("diff", "--name-only", "origin/main...main"), "AGENTS.md");
  snapshot("--push");
  assert.equal(rev("origin/main"), manualPublic);
  assert.equal(rev("main^1"), manual);
  assert.equal(rev("main^2"), manualPublic);
  assert.equal(git("diff", "--name-only", "origin/main...main"), "");
});

test("evaluateSnapshotBaseline 拦截未包含最新 origin/main 的回退或覆盖型快照", () => {
  const ancestor = evaluateSnapshotBaseline({ ancestorOfHead: true, hasCommonBase: true, remoteChangedPaths: ["android/a.kt"], snapshotDiffPaths: ["android/a.kt", "ios/b.swift"] });
  assert.equal(ancestor.ok, true);
  assert.deepEqual(ancestor.overwrittenPaths, []);

  const disjoint = evaluateSnapshotBaseline({ ancestorOfHead: false, hasCommonBase: true, remoteChangedPaths: ["README.md"], snapshotDiffPaths: ["ios/b.swift", "ios/new.swift"] });
  assert.equal(disjoint.ok, true);

  const regression = evaluateSnapshotBaseline({
    ancestorOfHead: false,
    hasCommonBase: true,
    remoteChangedPaths: ["android/a.kt", "Server/edge/main.go", "ios/deleted-later.swift"],
    snapshotDiffPaths: ["ios/local.swift", "ios/deleted-later.swift", "android/a.kt", "android/a.kt"],
  });
  assert.equal(regression.ok, false);
  assert.deepEqual(regression.overwrittenPaths, ["ios/deleted-later.swift", "android/a.kt"]);
  assert.match(regression.reason, /2 个文件/);

  const orphan = evaluateSnapshotBaseline({ ancestorOfHead: false, hasCommonBase: false, remoteChangedPaths: [], snapshotDiffPaths: [] });
  assert.equal(orphan.ok, false);
});

test("公开快照基线保护：本地树未同步 origin/main 时在生成前拒绝，同步后放行", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "whale-snapshot-base-"));
  const local = path.join(dir, "local");
  fs.mkdirSync(local);
  const config = path.join(dir, "gitconfig");
  fs.writeFileSync(config, "");
  const env = {
    ...Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("GIT_"))),
    GIT_CONFIG_GLOBAL: config, GIT_CONFIG_NOSYSTEM: "1", GIT_ALLOW_PROTOCOL: "file",
    GIT_AUTHOR_NAME: "Fixture", GIT_AUTHOR_EMAIL: "fixture@example.invalid",
    GIT_COMMITTER_NAME: "Fixture", GIT_COMMITTER_EMAIL: "fixture@example.invalid",
  };
  const runIn = (workdir, exe, args) => execFileSync(exe, args, { cwd: workdir, env, encoding: "utf8", stdio: "pipe" }).trim();
  const git = (...args) => runIn(local, "git", args);
  const rev = ref => git("rev-parse", ref);
  const snapshot = (...args) => runIn(local, process.execPath, ["scripts/release.mjs", "snapshot", ...args]);

  git("init", "--bare", "-b", "main", "../origin.git");
  git("init", "-b", "main");
  git("remote", "add", "origin", "../origin.git");
  const files = [".github/workflows/android.yml", "android/tools/release-version.mjs", "ios/project.yml", "AGENTS.md"];
  for (const file of files) {
    fs.mkdirSync(path.dirname(path.join(local, file)), { recursive: true });
    fs.writeFileSync(path.join(local, file), "fixture\n");
  }
  fs.mkdirSync(path.join(local, "scripts"));
  fs.copyFileSync(path.join(root, "scripts/release.mjs"), path.join(local, "scripts/release.mjs"));
  git("add", "--", ...files, "scripts/release.mjs");
  git("commit", "-m", "base");
  git("branch", "public-main");
  git("push", "origin", "main");
  git("fetch", "origin", "main");
  const base = rev("HEAD");
  assert.equal(rev("origin/main"), base);

  // 协作者克隆同一远端并推送新提交（改已有文件 + 新增文件），本地 main 尚未同步。
  const collab = path.join(dir, "collab");
  runIn(dir, "git", ["clone", "origin.git", "collab"]);
  fs.appendFileSync(path.join(collab, "AGENTS.md"), "collaborator remote update\n");
  fs.writeFileSync(path.join(collab, "remote-new.txt"), "new remote file\n");
  runIn(collab, "git", ["add", "--", "AGENTS.md", "remote-new.txt"]);
  runIn(collab, "git", ["commit", "-m", "collaborator remote work"]);
  runIn(collab, "git", ["push", "origin", "main"]);
  const remoteTip = runIn(collab, "git", ["rev-parse", "HEAD"]);

  git("fetch", "origin", "main");
  assert.equal(rev("origin/main"), remoteTip);
  assert.equal(rev("main"), base);
  fs.writeFileSync(path.join(local, "local-note.txt"), "local only change\n");
  git("add", "--", "local-note.txt");
  git("commit", "-m", "local unpublished work");

  const pubBefore = rev("public-main");
  const originRefBefore = rev("origin/main");
  const bareMainBefore = git("--git-dir=../origin.git", "rev-parse", "main");
  // 阻断 push URL：若保护失效走到推送会以 push 错误失败，而不是基线保护消息。
  git("remote", "set-url", "--push", "origin", "../no-such-push-remote.git");

  for (const extra of [[], ["--push"]]) {
    assert.throws(
      () => snapshot("--no-fetch", ...extra),
      err => {
        assert.match(err.message, /的树未包含最新 origin\/main/);
        assert.match(err.message, /已在生成快照前拒绝/);
        assert.match(err.message, /git merge origin\/main/);
        assert.match(err.message, /remote-new\.txt/);
        assert.doesNotMatch(err.message, /git push origin public-main:main/);
        return true;
      },
    );
  }
  assert.equal(rev("public-main"), pubBefore);
  assert.equal(rev("origin/main"), originRefBefore);
  assert.equal(git("--git-dir=../origin.git", "rev-parse", "main"), bareMainBefore);
  assert.equal(git("status", "--porcelain"), "");

  // 显式 merge 最新 origin/main 后包含远端改动，快照恢复放行（仅生成本地快照，不推送）。
  git("merge", "--no-ff", "origin/main", "-m", "sync origin main");
  snapshot("--no-fetch");
  const syncedSnapshot = rev("public-main");
  assert.notEqual(syncedSnapshot, pubBefore);
  assert.equal(git("show", "-s", "--format=%P", syncedSnapshot), remoteTip);
  assert.equal(rev("public-main^{tree}"), rev("main^{tree}"));
  assert.equal(git("--git-dir=../origin.git", "rev-parse", "main"), bareMainBefore);
});
test("evaluateIosReadiness 只有 VALID + 合规已答 + IN_BETA_TESTING 才算内部可装", () => {
  assert.equal(evaluateIosReadiness({ processingState: "PROCESSING" }).phase, "processing");
  assert.equal(evaluateIosReadiness({ processingState: "FAILED" }).ok, false);
  assert.equal(evaluateIosReadiness({ processingState: "FAILED" }).done, true);
  const nc = evaluateIosReadiness({ processingState: "VALID", usesNonExemptEncryption: null, internalBuildState: "MISSING_EXPORT_COMPLIANCE" });
  assert.equal(nc.phase, "needs_compliance");
  assert.equal(nc.done, false);
  // 即便 internalBuildState 还没刷新但 enc 已是 null，仍按缺合规处理
  assert.equal(evaluateIosReadiness({ processingState: "VALID", usesNonExemptEncryption: null, internalBuildState: "IN_BETA_TESTING" }).phase, "needs_compliance");
  const ok1 = evaluateIosReadiness({ processingState: "VALID", usesNonExemptEncryption: false, internalBuildState: "IN_BETA_TESTING" });
  assert.equal(ok1.ok, true);
  assert.equal(ok1.done, true);
  // 合规已答为 true（有批准材料）同样属于已作答，可装状态由 Apple 的 internalBuildState 判定
  assert.equal(evaluateIosReadiness({ processingState: "VALID", usesNonExemptEncryption: true, internalBuildState: "IN_BETA_TESTING" }).ok, true);
  const waiting = evaluateIosReadiness({ processingState: "VALID", usesNonExemptEncryption: false, internalBuildState: "READY_FOR_BETA_SUBMISSION" });
  assert.equal(waiting.phase, "waiting_internal_state");
  assert.equal(waiting.done, false);
});

test("parseWorktreePorcelain 解析多工作树与 detached", () => {
  const text = "worktree /Users/zcl/code/whale\nHEAD abc123\nbranch refs/heads/main\n\nworktree /Users/zcl/code/whale-dev\nHEAD def456\nbranch refs/heads/dev\n\nworktree /tmp/wt3\nHEAD 999\ndetached\n\n";
  const wts = parseWorktreePorcelain(text);
  assert.equal(wts.length, 3);
  assert.equal(wts[1].path, "/Users/zcl/code/whale-dev");
  assert.equal(wts[1].branch, "refs/heads/dev");
  assert.equal(wts[2].branch, null);
});

// 没有 Xcode 的打包机也要能检查随源码交付的公开证书向量。
test("个人中继 iOS 证书夹具必须可解析、匹配 IP 和独立计算的 SPKI 指纹", () => {
  const source = fs.readFileSync(path.join(root, "ios/Tests/RemoteKitTests/StandaloneRelayTests.swift"), "utf8");
  const der = /let derBase64\s*=\s*"([A-Za-z0-9+/]+=*)"/.exec(source)?.[1];
  const pin = /let expectedPin\s*=\s*"([A-Za-z0-9_-]{43})"/.exec(source)?.[1];
  assert.ok(der && pin, "需写入实际 DER 和指纹，不得遗留插值占位符");
  const cert = new X509Certificate(Buffer.from(der, "base64"));
  assert.equal(cert.checkIP("203.0.113.10"), "203.0.113.10");
  assert.equal(cert.ca, false);
  assert.equal(cert.publicKey.asymmetricKeyDetails.namedCurve, "prime256v1");
  assert.ok(cert.verify(cert.publicKey));
  const spki = cert.publicKey.export({ type: "spki", format: "der" });
  assert.equal(createHash("sha256").update(spki).digest("base64url"), pin);
});

test("中继候选包覆盖六种不同架构，只允许本地打包", () => {
  assert.equal(parseCliArgs(["relay-package"]).sub, "relay-package");
  assert.throws(() => parseCliArgs(["relay-package", "--push"]), /不支持参数/);
  const names = relayTargets().map(t => t.file);
  assert.deepEqual(names, [
    "whale-relay-linux-amd64", "whale-relay-linux-arm64",
    "whale-relay-windows-amd64.exe", "whale-relay-windows-arm64.exe",
    "whale-relay-darwin-amd64", "whale-relay-darwin-arm64",
  ]);
});

test("parseCliArgs 严格白名单拒绝拼错或跨子命令参数", () => {
  assert.deepEqual(parseCliArgs(["snapshot", "--push", "--android-bump", "minor"]), {
    sub: "snapshot",
    opts: { push: true, "android-bump": "minor" },
  });
  assert.deepEqual(parseCliArgs(["bump-ios", "--build=7"]), { sub: "bump-ios", opts: { build: "7" } });
  assert.throws(() => parseCliArgs(["snapshot", "--main"]));
  assert.throws(() => parseCliArgs(["bump-ios", "--push"]), /不支持参数/);
  assert.throws(() => parseCliArgs(["bump-ios", "--build"]), /缺值/);
  assert.throws(() => parseCliArgs(["unknown-cmd"]), /未知子命令/);
});
