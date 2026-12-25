import test from 'node:test';
import assert from 'node:assert/strict';
import { buildReleaseNotes, bumpVersion, computeNextRelease, parseAndroidTag } from './release-version.mjs';

test('解析 android-v 标签并区分版本名与构建号', () => {
  assert.deepEqual(parseAndroidTag('android-v0.1.12-build.45'), { major: 0, minor: 1, patch: 12, pre: [], build: 45, versionName: '0.1.12' });
  assert.equal(parseAndroidTag('ios-v1.2.3'), null);
  assert.equal(parseAndroidTag('android-v1.2'), null);
});

test('每次发布自动递增补丁号，即使旧版 versionName 全是 0.1.0 也不会再发 0.1.0', () => {
  const releases = [
    { tag_name: 'android-v0.1.0-build.11', draft: false },
    { tag_name: 'android-v0.1.0-build.9', draft: false },
  ];
  const next = computeNextRelease({ releases, runNumber: 12, commitSha: 'abc' });
  assert.equal(next.versionName, '0.1.1');
  assert.equal(next.versionCode, 12);
  assert.equal(next.tag, 'android-v0.1.1-build.12');
  assert.equal(next.previousTag, 'android-v0.1.0-build.11');
  assert.equal(next.reused, false);
});

test('按数字段而非字符串比较版本大小，并支持 minor/major 档位', () => {
  const releases = [
    { tag_name: 'android-v0.1.9-build.30' },
    { tag_name: 'android-v0.1.10-build.31' },
    { tag_name: 'android-v0.2.0-build.99', draft: true },
    { tag_name: 'ios-v0.8.0' },
  ];
  assert.equal(computeNextRelease({ releases, runNumber: 32, bump: 'patch' }).versionName, '0.1.11');
  assert.equal(computeNextRelease({ releases, runNumber: 32, bump: 'minor' }).versionName, '0.2.0');
  assert.equal(computeNextRelease({ releases: [], runNumber: 1 }).versionName, '0.1.0');
  assert.equal(bumpVersion(parseAndroidTag('android-v1.2.3-build.4'), 'major'), '2.0.0');
});

test('重跑同一 run 复用已发布版本，不重复升版本也不把自己当 previous_tag', () => {
  const releases = [
    { tag_name: 'android-v0.1.1-build.12', target_commitish: 'sha-new' },
    { tag_name: 'android-v0.1.0-build.11', target_commitish: 'sha-old' },
  ];
  const rerun = computeNextRelease({ releases, runNumber: 12, commitSha: 'sha-new' });
  assert.equal(rerun.reused, true);
  assert.equal(rerun.versionName, '0.1.1');
  assert.equal(rerun.tag, 'android-v0.1.1-build.12');
  assert.equal(rerun.previousTag, 'android-v0.1.0-build.11');
});

test('更新说明先给变更正文，再附校验元数据，方便客户端剥离页脚', () => {
  const notes = buildReleaseNotes({
    generatedBody: '## What\'s Changed\n* feat: 自动更新\r\n',
    certDigest: 'ABCD',
    apkSha256: 'EF01',
    fileName: 'whale.apk',
    commitSha: '1234567890abcdef',
  });
  assert.ok(notes.startsWith("## What's Changed\n* feat: 自动更新"));
  assert.ok(notes.includes('ef01  whale.apk'));
  assert.ok(notes.includes('Signing certificate SHA-256: `ABCD`'));
});
