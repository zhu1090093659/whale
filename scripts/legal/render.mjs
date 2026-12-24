#!/usr/bin/env node
// scripts/legal/render.mjs — 把 docs/legal/{privacy-policy,terms-of-service}.md 渲染成 /legal/{privacy,terms} 的静态 HTML。
// 用法: CONTACT_EMAIL=... node scripts/legal/render.mjs --out <dir>
//       CONTACT_EMAIL_FILE=/path/contact-email.txt node scripts/legal/render.mjs --out <dir>
// 邮箱优先级: CONTACT_EMAIL 环境变量 > CONTACT_EMAIL_FILE > 内置候选文件(服务器 account.env / 本机 asc/contact-email.txt)。
// 仓库里不存真实地址；渲染时未解析到地址则直接失败，不产出带占位符的页面。

import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs';
import path from 'node:path';
import os from 'node:os';

const PAGES = [
  { src: 'docs/legal/privacy-policy.md', out: 'privacy.html' },
  { src: 'docs/legal/terms-of-service.md', out: 'terms.html' },
];

const EMAIL_CANDIDATES = [
  '/opt/whale-go/account/account.env',
  '/opt/whale-account/.env',
  path.join(os.homedir(), '.config/dsh/asc/contact-email.txt'),
];

const PLACEHOLDER = '{{' + 'CONTACT_EMAIL}}';
const CODE_SPAN = new RegExp('\u0060([^\u0060]+)\u0060', 'g');

function resolveEmail() {
  const fromEnv = (process.env.CONTACT_EMAIL || '').trim();
  if (fromEnv) return fromEnv;
  const candidates = process.env.CONTACT_EMAIL_FILE
    ? [process.env.CONTACT_EMAIL_FILE]
    : EMAIL_CANDIDATES;
  for (const file of candidates) {
    if (!existsSync(file)) continue;
    const lines = readFileSync(file, 'utf8').split('\n').map((l) => l.trim());
    for (const line of lines) {
      if (!line || line.startsWith('#')) continue;
      const value = (line.startsWith('CONTACT_EMAIL=')
        ? line.slice('CONTACT_EMAIL='.length)
        : line).replace(/^["']|["']$/g, '').trim();
      if (value.includes('@')) return value;
    }
  }
  return '';
}

function esc(s) {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function inline(text) {
  const slots = [];
  const keep = (html) => slots.push(html) - 1;
  let t = text;
  t = t.replace(CODE_SPAN, (_, code) => '\u0000' + keep('<code>' + esc(code) + '</code>') + '\u0000');
  t = t.replace(/<((?:https?:\/\/|mailto:)[^>\s]+)>/g, (_, url) =>
    '\u0000' + keep('<a href="' + esc(url) + '">' + esc(url) + '</a>') + '\u0000');
  t = esc(t);
  t = t.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
  t = t.replace(/\u0000(\d+)\u0000/g, (_, i) => slots[Number(i)]);
  return t;
}

function isCjk(ch) {
  return /[\u3000-\u303f\u3400-\u4dbf\u4e00-\u9fff\uff00-\uffef]/.test(ch);
}

function joinSoft(prev, next) {
  return isCjk(prev.slice(-1)) && isCjk(next.slice(0, 1)) ? prev + next : prev + ' ' + next;
}

function splitRow(line) {
  return line.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
}

function renderMarkdown(md) {
  const lines = md.replace(/\r\n/g, '\n').split('\n');
  const out = [];
  let i = 0;
  let para = [];
  const flush = () => {
    if (!para.length) return;
    out.push('<p>' + inline(para.reduce((a, b) => joinSoft(a, b))) + '</p>');
    para = [];
  };
  while (i < lines.length) {
    const trimmed = lines[i].trim();
    if (!trimmed) { flush(); i++; continue; }
    if (/^-{3,}$/.test(trimmed) || /^\*{3,}$/.test(trimmed)) { flush(); out.push('<hr>'); i++; continue; }
    const heading = /^(#{1,6})\s+(.*)$/.exec(trimmed);
    if (heading) {
      flush();
      const level = heading[1].length;
      out.push('<h' + level + '>' + inline(heading[2].trim()) + '</h' + level + '>');
      i++; continue;
    }
    if (/^\|/.test(trimmed) && i + 1 < lines.length && /^\|[\s:|-]+\|?$/.test(lines[i + 1].trim())) {
      flush();
      const head = splitRow(trimmed);
      i += 2;
      const rows = [];
      while (i < lines.length && /^\|/.test(lines[i].trim())) { rows.push(splitRow(lines[i].trim())); i++; }
      let html = '<table><thead><tr>' + head.map((c) => '<th>' + inline(c) + '</th>').join('') + '</tr></thead><tbody>';
      for (const row of rows) {
        html += '<tr>';
        for (let c = 0; c < head.length; c++) html += '<td>' + inline(row[c] || '') + '</td>';
        html += '</tr>';
      }
      out.push(html + '</tbody></table>');
      continue;
    }
    if (/^[-*]\s+/.test(trimmed)) {
      flush();
      const items = [];
      while (i < lines.length && /^[-*]\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^[-*]\s+/, ''));
        i++;
        while (i < lines.length && lines[i].trim() && /^\s{2,}\S/.test(lines[i])) {
          items[items.length - 1] = joinSoft(items[items.length - 1], lines[i].trim());
          i++;
        }
        while (i < lines.length && !lines[i].trim()) { i++; break; }
      }
      out.push('<ul>' + items.map((it) => '<li>' + inline(it) + '</li>').join('') + '</ul>');
      continue;
    }
    para.push(trimmed);
    i++;
  }
  flush();
  return out.join('\n');
}

function page(title, body) {
  return [
    '<!doctype html>',
    '<html lang="en">',
    '<head>',
    '<meta charset="utf-8">',
    '<meta name="viewport" content="width=device-width, initial-scale=1">',
    '<title>' + esc(title) + '</title>',
    '<style>',
    ':root { color-scheme: light dark; }',
    'body { margin: 0; background: #fff; color: #1b1b1f; }',
    'main { max-width: 46rem; margin: 0 auto; padding: 2.5rem 1.25rem 4rem;',
    '  font: 16px/1.65 -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif; }',
    'h1 { font-size: 1.65rem; line-height: 1.3; margin: 0 0 1.5rem; }',
    'h2 { font-size: 1.3rem; margin: 2.25rem 0 .75rem; }',
    'h3 { font-size: 1.05rem; margin: 1.75rem 0 .5rem; }',
    'p, li { margin: .75rem 0; }',
    'ul { padding-left: 1.35rem; }',
    'hr { border: 0; border-top: 1px solid #d8d8de; margin: 2.25rem 0; }',
    'table { border-collapse: collapse; width: 100%; margin: 1.25rem 0; font-size: .95rem; }',
    'th, td { border: 1px solid #d8d8de; padding: .5rem .65rem; text-align: left; vertical-align: top; }',
    'th { background: #f5f5f7; }',
    'code { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: .9em;',
    '  background: #f2f2f5; padding: .1em .35em; border-radius: 4px; }',
    'a { color: #0b63ce; }',
    '@media (prefers-color-scheme: dark) {',
    '  body { background: #131316; color: #ececf1; }',
    '  th { background: #1e1e23; }',
    '  th, td, hr { border-color: #35353c; }',
    '  code { background: #1e1e23; }',
    '  a { color: #6fb2ff; }',
    '}',
    '</style>',
    '</head>',
    '<body>',
    '<main>',
    body,
    '</main>',
    '</body>',
    '</html>',
    '',
  ].join('\n');
}

function firstHeading(md) {
  const m = /^#\s+(.+)$/m.exec(md);
  return m ? m[1].trim() : 'Whale';
}

function main() {
  const args = process.argv.slice(2);
  const outIdx = args.indexOf('--out');
  const outDir = outIdx >= 0 && args[outIdx + 1] ? args[outIdx + 1] : 'build/legal';
  const root = process.cwd();

  const email = resolveEmail();
  if (!email) throw new Error('CONTACT_EMAIL unresolved: set CONTACT_EMAIL or CONTACT_EMAIL_FILE');
  if (!/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email)) throw new Error('CONTACT_EMAIL is not a usable address');

  mkdirSync(outDir, { recursive: true });
  const report = [];
  for (const spec of PAGES) {
    const md = readFileSync(path.join(root, spec.src), 'utf8');
    const body = renderMarkdown(md).split(PLACEHOLDER).join(esc(email));
    const html = page(firstHeading(md), body);
    if (html.includes(PLACEHOLDER)) throw new Error(spec.src + ': placeholder survived');
    if (/^#{2,6}\s/m.test(html.replace(/<[^>]+>/g, ''))) throw new Error(spec.src + ': raw markdown heading leaked');
    writeFileSync(path.join(outDir, spec.out), html);
    report.push('rendered ' + spec.out + ' <- ' + spec.src + ' (' + html.length + ' bytes)');
  }
  return report;
}

try {
  for (const line of main()) console.log(line);
} catch (err) {
  console.error('render failed: ' + err.message);
  process.exit(1);
}

