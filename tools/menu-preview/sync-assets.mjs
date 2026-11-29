#!/usr/bin/env node
/**
 * 协作者可选工具：把官方 Mindustry UI 渲染资产同步到本地 `.scratch/menu-preview-assets/core/`（已 .gitignore，不入库）。
 *
 * 未运行本脚本时，menu-preview 也可零配置正常运行（内置倒角按钮 + SVG 图标降级渲染，布局与体检完全一致）；
 * 运行本脚本后，渲染器将自动升级为官方 font.woff + icon.ttf + 原版九宫格 .9.png 贴图。
 *
 * 用法：
 *   1) 从本机已有的 Mindustry 源码仓库复制：
 *      node tools/menu-preview/sync-assets.mjs --from-source <path/to/Mindustry>
 *   2) 从本机 Mindustry 客户端 JAR 提取字体与中文语言包：
 *      node tools/menu-preview/sync-assets.mjs --from-jar <path/to/Mindustry.jar>
 *   3) 直接从 GitHub 官方 Anuken/Mindustry 仓库按 tag 下载最小 UI 资产集（约 3.7MB）：
 *      node tools/menu-preview/sync-assets.mjs --download [--tag v160.7]
 */
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..', '..');
const defaultOut = path.join(repoRoot, '.scratch', 'menu-preview-assets', 'core');

const FONT_FILES = ['font.woff', 'icon.ttf', 'monospace.woff', 'tech.ttf'];
const UI_SPRITE_FILES = [
  'button.9.png', 'button-over.9.png', 'button-down.9.png', 'button-disabled.9.png',
  'pane.9.png', 'window-empty.9.png', 'scroll.9.png', 'scroll-knob-vertical-black.png',
  'underline.9.png', 'underline-white.9.png', 'flat-down-base.9.png',
  'check-off.png', 'check-on.png', 'slider-back.9.png', 'slider-knob.png', 'nomap.png', 'error.png',
];

function parseArgs(argv) {
  const args = { fromSource: '', fromJar: '', download: false, tag: 'v160.7', outDir: defaultOut };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => (i + 1 < argv.length ? argv[++i] : '');
    switch (a) {
      case '--from-source': args.fromSource = next(); break;
      case '--from-jar': args.fromJar = next(); break;
      case '--download': args.download = true; break;
      case '--tag': args.tag = next(); break;
      case '--out': args.outDir = path.resolve(next()); break;
      case '--help': case '-h':
        console.log('Usage:\n  node sync-assets.mjs --from-source <MindustryDir>\n  node sync-assets.mjs --from-jar <Mindustry.jar>\n  node sync-assets.mjs --download [--tag v160.7]');
        process.exit(0);
    }
  }
  return args;
}

function ensureDirs(outDir) {
  fs.mkdirSync(path.join(outDir, 'assets', 'fonts'), { recursive: true });
  fs.mkdirSync(path.join(outDir, 'assets', 'bundles'), { recursive: true });
  fs.mkdirSync(path.join(outDir, 'assets-raw', 'sprites', 'ui'), { recursive: true });
}

function copyFromSource(srcRoot, outDir) {
  const core = fs.existsSync(path.join(srcRoot, 'core', 'assets')) ? path.join(srcRoot, 'core') : srcRoot;
  ensureDirs(outDir);
  let count = 0;
  for (const f of FONT_FILES) {
    const src = path.join(core, 'assets', 'fonts', f);
    if (fs.existsSync(src)) { fs.copyFileSync(src, path.join(outDir, 'assets', 'fonts', f)); count++; }
  }
  const bundleSrc = path.join(core, 'assets', 'bundles', 'bundle_zh_CN.properties');
  if (fs.existsSync(bundleSrc)) {
    fs.copyFileSync(bundleSrc, path.join(outDir, 'assets', 'bundles', 'bundle_zh_CN.properties'));
    count++;
  }
  for (const f of UI_SPRITE_FILES) {
    const src = path.join(core, 'assets-raw', 'sprites', 'ui', f);
    if (fs.existsSync(src)) { fs.copyFileSync(src, path.join(outDir, 'assets-raw', 'sprites', 'ui', f)); count++; }
  }
  console.log(`[sync-assets] 已从源码复制 ${count} 个官方资产到: ${outDir}`);
}

function extractFromJar(jarPath, outDir) {
  const absJar = path.resolve(jarPath);
  if (!fs.existsSync(absJar)) throw new Error('JAR 不存在: ' + absJar);
  ensureDirs(outDir);
  const assetsDir = path.join(outDir, 'assets');
  const targets = [
    ...FONT_FILES.map(f => `fonts/${f}`),
    'bundles/bundle_zh_CN.properties',
  ];
  execFileSync('jar', ['xf', absJar, ...targets], { cwd: assetsDir, stdio: 'inherit' });
  console.log(`[sync-assets] 已从客户端 JAR 提取字体与中文语言包到: ${assetsDir}`);
}

async function downloadFromGitHub(tag, outDir) {
  ensureDirs(outDir);
  const base = `https://raw.githubusercontent.com/Anuken/Mindustry/${tag}/core`;
  const files = [
    ...FONT_FILES.map(f => [`assets/fonts/${f}`, path.join(outDir, 'assets', 'fonts', f)]),
    ['assets/bundles/bundle_zh_CN.properties', path.join(outDir, 'assets', 'bundles', 'bundle_zh_CN.properties')],
    ...UI_SPRITE_FILES.map(f => [`assets-raw/sprites/ui/${f}`, path.join(outDir, 'assets-raw', 'sprites', 'ui', f)]),
  ];
  let ok = 0;
  for (const [rel, dst] of files) {
    const url = `${base}/${rel}`;
    const res = await fetch(url);
    if (!res.ok) {
      console.warn(`[sync-assets] 跳过 ${rel} (HTTP ${res.status})`);
      continue;
    }
    const buf = Buffer.from(await res.arrayBuffer());
    fs.writeFileSync(dst, buf);
    ok++;
  }
  console.log(`[sync-assets] 已从 Anuken/Mindustry@${tag} 下载 ${ok}/${files.length} 个官方资产到: ${outDir}`);
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.fromSource) {
    copyFromSource(args.fromSource, args.outDir);
  } else if (args.fromJar) {
    extractFromJar(args.fromJar, args.outDir);
  } else if (args.download) {
    await downloadFromGitHub(args.tag, args.outDir);
  } else {
    console.error('请指定 --from-source <目录>、--from-jar <客户端JAR> 或 --download [--tag v160.7]');
    process.exit(2);
  }
}

main().catch(err => {
  console.error('[sync-assets] FAIL:', err && err.message ? err.message : err);
  process.exit(1);
});
