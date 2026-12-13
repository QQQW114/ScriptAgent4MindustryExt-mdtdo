#!/usr/bin/env node
/**
 * MDT DO 菜单可视化渲染与布局体检引擎（零第三方依赖，Node.js 22+ + 系统 Chrome/Edge 无头 CDP）
 *
 * 支持输入：
 *   1) 开发服抓包产出的 MenuSnapshot v1 JSON（支持 V1 MenuBuilder / V2 MenuV2 / V3 MenuV3 / TextInput / InfoMessage）
 *   2) 离线原版 .msui DSL 文件（MenuV3 快速布局原型，无需启动服务端）
 *   3) 离线简化 JSON（单个菜单对象）
 */
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import http from 'node:http';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

const VIEWPORT_PRESETS = {
  'desktop-1080p': { name: 'desktop-1080p', width: 1920, height: 1080, scl: 1.0 },
  'desktop-720p': { name: 'desktop-720p', width: 1280, height: 720, scl: 1.0 },
  'desktop-wide': { name: 'desktop-wide', width: 2560, height: 961, scl: 1.0 },
  'desktop-1080p-125': { name: 'desktop-1080p-125', width: 1920, height: 1080, scl: 1.25 },
  'mobile-portrait': { name: 'mobile-portrait', width: 720, height: 1280, scl: 1.0 },
  'mobile-hi': { name: 'mobile-hi', width: 1080, height: 2400, scl: 1.5 },
  'mobile-compact': { name: 'mobile-compact', width: 1080, height: 2400, scl: 2.25 },
  'mobile-landscape': { name: 'mobile-landscape', width: 2400, height: 1080, scl: 2.0 },
  'mobile-landscape-720': { name: 'mobile-landscape-720', width: 1600, height: 720, scl: 1.5 },
  'mobile-landscape-hi': { name: 'mobile-landscape-hi', width: 2400, height: 1080, scl: 2.5 },
};

const RENDERABLE_KINDS = new Set(['menu', 'followUpMenu', 'menuBuilder', 'textInput', 'infoMessage']);

function parseArgs(argv) {
  const args = {
    input: '',
    outDir: '',
    viewports: 'desktop-1080p,desktop-720p,mobile-portrait',
    frame: 'all',
    debug: false,
    contactSheet: true,
    assetsDir: '',
    title: null,
    fillScreen: false,
    browser: '',
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => (i + 1 < argv.length ? argv[++i] : '');
    switch (a) {
      case '--input': case '-i': args.input = next(); break;
      case '--out-dir': case '-o': args.outDir = next(); break;
      case '--viewports': case '-v': args.viewports = next(); break;
      case '--frame': args.frame = next(); break;
      case '--debug': args.debug = true; break;
      case '--no-contact-sheet': args.contactSheet = false; break;
      case '--assets-dir': args.assetsDir = next(); break;
      case '--title': args.title = next(); break;
      case '--fill-screen': args.fillScreen = next() !== 'false'; break;
      case '--browser': args.browser = next(); break;
      case '--help': case '-h':
        console.log('Usage: node render.mjs --input <snapshot.json|draft.msui> --out-dir <dir> [--viewports desktop-1080p,desktop-720p,mobile-portrait] [--frame all|last|<idx>] [--debug] [--no-contact-sheet]');
        process.exit(0);
    }
  }
  if (!args.input) {
    console.error('[render] Missing --input <file>');
    process.exit(2);
  }
  if (!args.outDir) {
    args.outDir = path.join(path.dirname(path.resolve(args.input)), 'rendered');
  }
  return args;
}

function parseViewportSpec(spec) {
  const out = [];
  for (const raw of spec.split(',').map(s => s.trim()).filter(Boolean)) {
    if (VIEWPORT_PRESETS[raw]) {
      out.push({ ...VIEWPORT_PRESETS[raw] });
      continue;
    }
    const m = raw.match(/^(\d+)x(\d+)(?:@([0-9.]+))?$/i);
    if (m) {
      const w = parseInt(m[1], 10);
      const h = parseInt(m[2], 10);
      const scl = m[3] ? parseFloat(m[3]) : 1.0;
      out.push({ name: `${w}x${h}_scl${scl}`, width: w, height: h, scl });
    } else {
      throw new Error(`Unknown viewport spec: ${raw}`);
    }
  }
  return out;
}

function findBrowser(explicitPath) {
  const candidates = [
    explicitPath,
    process.env.MDT_PREVIEW_BROWSER,
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  ].filter(Boolean);
  for (const p of candidates) {
    if (fs.existsSync(p)) return p;
  }
  throw new Error('No Chromium-based browser (Chrome/Edge) found. Set --browser or MDT_PREVIEW_BROWSER.');
}

function findMindustryAssetsCore(explicitDir) {
  if (explicitDir === 'none' || explicitDir === 'fallback') return null;
  const repoRoot = path.resolve(__dirname, '..', '..');
  const candidates = [
    explicitDir,
    process.env.MDT_MINDUSTRY_ASSETS,
    path.join(repoRoot, '.scratch', 'menu-preview-assets', 'core'),
    path.join(repoRoot, '.scratch', 'menu-preview-assets'),
    process.env.MINDUSTRY_SOURCE ? path.join(process.env.MINDUSTRY_SOURCE, 'core') : '',
    path.resolve(__dirname, '..', '..', '..', '..', 'references', 'mindustry', 'Mindustry-master', 'core'),
    path.resolve(__dirname, '..', '..', '..', '..', '..', 'references', 'mindustry', 'Mindustry-master', 'core'),
  ].filter(Boolean);
  for (const dir of candidates) {
    const hasFont = fs.existsSync(path.join(dir, 'assets', 'fonts', 'font.woff')) ||
      fs.existsSync(path.join(dir, 'assets', 'fonts', 'icon.ttf'));
    const hasUi = fs.existsSync(path.join(dir, 'assets-raw', 'sprites', 'ui', 'button.9.png'));
    if (hasFont || hasUi) {
      return dir;
    }
  }
  return null;
}

function getAssetFlags(coreDir) {
  if (!coreDir) return { fontWoff: false, iconTtf: false, uiSprites: false };
  return {
    fontWoff: fs.existsSync(path.join(coreDir, 'assets', 'fonts', 'font.woff')),
    iconTtf: fs.existsSync(path.join(coreDir, 'assets', 'fonts', 'icon.ttf')),
    uiSprites: fs.existsSync(path.join(coreDir, 'assets-raw', 'sprites', 'ui', 'button.9.png')),
  };
}

function loadBundleProperties(coreDir) {
  const map = { back: '返回', ok: '确定', cancel: '取消', close: '关闭', yes: '是', no: '否' };
  if (!coreDir) return map;
  const p = path.join(coreDir, 'assets', 'bundles', 'bundle_zh_CN.properties');
  if (!fs.existsSync(p)) return map;
  const text = fs.readFileSync(p, 'utf8');
  for (const line of text.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#') || trimmed.startsWith('!')) continue;
    const eq = trimmed.indexOf('=');
    if (eq <= 0) continue;
    const k = trimmed.slice(0, eq).trim();
    const v = trimmed.slice(eq + 1).trim().replace(/\\n/g, '\n');
    map[k] = v;
  }
  return map;
}

function listKnownUiSprites(coreDir) {
  if (!coreDir) return [];
  const uiDir = path.join(coreDir, 'assets-raw', 'sprites', 'ui');
  if (!fs.existsSync(uiDir)) return [];
  return fs.readdirSync(uiDir)
    .filter(f => f.endsWith('.png'))
    .map(f => f.replace(/\.9\.png$/, '').replace(/\.png$/, ''));
}

function loadSnapshot(inputPath, args) {
  const abs = path.resolve(inputPath);
  const raw = fs.readFileSync(abs, 'utf8');
  if (abs.toLowerCase().endsWith('.msui')) {
    return {
      schema: 'mdtdo.menu-snapshot.v1',
      command: path.basename(abs),
      role: 'offline',
      mobile: false,
      warnings: [],
      frames: [
        {
          seq: 1,
          tMs: 0,
          kind: 'menuBuilder',
          id: 0,
          token: 1,
          title: args.title !== null ? args.title : path.basename(abs, '.msui'),
          hideOnClick: false,
          hidePrevious: true,
          fillScreen: args.fillScreen,
          msui: raw,
        },
      ],
    };
  }
  const parsed = JSON.parse(raw);
  if (Array.isArray(parsed.frames)) {
    return parsed;
  }
  // Allow single-frame shorthand JSON
  return {
    schema: 'mdtdo.menu-snapshot.v1',
    command: parsed.command || path.basename(abs),
    role: parsed.role || 'offline',
    mobile: !!parsed.mobile,
    warnings: parsed.warnings || [],
    frames: [Object.assign({ seq: 1, tMs: 0 }, parsed)],
  };
}

function startAssetServer(coreDir, captureTexDir) {
  const templateHtml = fs.readFileSync(path.join(__dirname, 'template.html'), 'utf8');
  const fontsDir = coreDir ? path.join(coreDir, 'assets', 'fonts') : null;
  const uiDir = coreDir ? path.join(coreDir, 'assets-raw', 'sprites', 'ui') : null;

  const mime = {
    '.html': 'text/html; charset=utf-8',
    '.woff': 'font/woff',
    '.ttf': 'font/ttf',
    '.png': 'image/png',
    '.json': 'application/json; charset=utf-8',
  };

  const server = http.createServer((req, res) => {
    const urlPath = (req.url || '/').split('?')[0];
    if (urlPath === '/' || urlPath === '/template.html') {
      res.writeHead(200, { 'Content-Type': mime['.html'] });
      res.end(templateHtml);
      return;
    }
    if (urlPath.startsWith('/assets/fonts/') && fontsDir) {
      const name = path.basename(urlPath);
      const fp = path.join(fontsDir, name);
      if (fs.existsSync(fp)) {
        res.writeHead(200, { 'Content-Type': mime[path.extname(fp)] || 'application/octet-stream' });
        fs.createReadStream(fp).pipe(res);
        return;
      }
    }
    if (urlPath.startsWith('/assets/ui/') && uiDir) {
      const name = path.basename(urlPath);
      const fp = path.join(uiDir, name);
      if (fs.existsSync(fp)) {
        res.writeHead(200, { 'Content-Type': mime['.png'] });
        fs.createReadStream(fp).pipe(res);
        return;
      }
    }
    if (urlPath.startsWith('/capture-textures/') && captureTexDir) {
      const name = path.basename(decodeURIComponent(urlPath));
      const fp = path.join(captureTexDir, name);
      if (fs.existsSync(fp)) {
        res.writeHead(200, { 'Content-Type': mime['.png'] });
        fs.createReadStream(fp).pipe(res);
        return;
      }
    }
    res.writeHead(404);
    res.end('Not Found');
  });

  return new Promise((resolve, reject) => {
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, baseUrl: `http://127.0.0.1:${addr.port}` });
    });
  });
}

class CdpSession {
  constructor(ws) {
    this.ws = ws;
    this.id = 0;
    this.pending = new Map();
    this.eventWaiters = [];
    ws.addEventListener('message', (ev) => {
      const msg = JSON.parse(String(ev.data));
      if (msg.id && this.pending.has(msg.id)) {
        const { resolve, reject } = this.pending.get(msg.id);
        this.pending.delete(msg.id);
        if (msg.error) reject(new Error(msg.error.message || JSON.stringify(msg.error)));
        else resolve(msg.result);
      } else if (msg.method) {
        for (let i = this.eventWaiters.length - 1; i >= 0; i--) {
          const w = this.eventWaiters[i];
          if (w.method === msg.method && (!w.predicate || w.predicate(msg.params))) {
            this.eventWaiters.splice(i, 1);
            w.resolve(msg.params);
          }
        }
      }
    });
  }

  send(method, params = {}, sessionId = undefined) {
    const id = ++this.id;
    const payload = sessionId ? { id, method, params, sessionId } : { id, method, params };
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      this.ws.send(JSON.stringify(payload));
    });
  }

  waitForEvent(method, predicate = null, timeoutMs = 10000) {
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const idx = this.eventWaiters.indexOf(waiter);
        if (idx >= 0) this.eventWaiters.splice(idx, 1);
        reject(new Error(`Timeout waiting for CDP event ${method}`));
      }, timeoutMs);
      const waiter = {
        method,
        predicate,
        resolve: (params) => { clearTimeout(timer); resolve(params); },
      };
      this.eventWaiters.push(waiter);
    });
  }

  close() {
    try { this.ws.close(); } catch {}
  }
}

async function launchBrowserCdp(browserPath) {
  const profileDir = fs.mkdtempSync(path.join(os.tmpdir(), 'mdt-menu-preview-'));
  const proc = spawn(browserPath, [
    '--headless=new',
    '--disable-gpu',
    '--no-first-run',
    '--no-default-browser-check',
    '--hide-scrollbars',
    '--force-device-scale-factor=1',
    '--remote-debugging-port=0',
    '--user-data-dir=' + profileDir,
    'about:blank',
  ], { stdio: ['ignore', 'pipe', 'pipe'] });

  const wsUrl = await new Promise((resolve, reject) => {
    let stderr = '';
    const timer = setTimeout(() => reject(new Error('Browser CDP startup timeout: ' + stderr)), 12000);
    proc.stderr.on('data', (chunk) => {
      stderr += chunk.toString();
      const m = stderr.match(/DevTools listening on (ws:\/\/[^\s]+)/);
      if (m) {
        clearTimeout(timer);
        resolve(m[1]);
      }
    });
    proc.on('exit', (code) => {
      clearTimeout(timer);
      reject(new Error(`Browser exited early with code ${code}: ${stderr}`));
    });
  });

  const ws = new WebSocket(wsUrl);
  await new Promise((resolve, reject) => {
    ws.addEventListener('open', resolve, { once: true });
    ws.addEventListener('error', reject, { once: true });
  });
  const cdp = new CdpSession(ws);
  const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank' });
  const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true });
  await cdp.send('Page.enable', {}, sessionId);
  await cdp.send('Runtime.enable', {}, sessionId);

  return {
    cdp,
    sessionId,
    async dispose() {
      cdp.close();
      try { proc.kill(); } catch {}
      await new Promise(r => setTimeout(r, 150));
      try { fs.rmSync(profileDir, { recursive: true, force: true }); } catch {}
    },
  };
}

function stripMindustryMarkup(raw) {
  return String(raw == null ? '' : raw)
    .replace(/\[\[/g, '\u0001')
    .replace(/\[(?:#[0-9a-fA-F]{3,8}|[a-zA-Z0-9_]*)\]/g, '')
    .replace(/\u0001/g, '[')
    .replace(/\s+/g, ' ')
    .trim();
}

function buildPreviewIdentity(snapshot) {
  if (snapshot && snapshot.previewIdentity && typeof snapshot.previewIdentity === 'object') {
    return snapshot.previewIdentity;
  }
  const role = (snapshot && snapshot.role) || 'offline';
  const isOffline = role === 'offline';
  const isAuthedRole = role === 'level1' || role === 'admin4';
  return {
    role,
    synthetic: true,
    uid: isOffline ? 'offline' : (isAuthedRole ? 'account:0' : 'preview-guest'),
    admin: role === 'admin4',
    playerDataAuthed: isAuthedRole,
    mdcAccountEligible: false,
    scope: 'ui_layout_and_navigation_only',
    note: isOffline
      ? '离线渲染输入，仅验证静态排版与视觉样式，不代表真实服务端业务或正式账号会话。'
      : '虚拟预览身份（guest=随机UUID，level1/admin4=account:0）无真实数据库账号记录，不满足 isMdcAccountUid(account:<id>0)；仅验证菜单渲染、布局、入口跳转与权限视图，绝不可替代正式账号签到领奖或写库业务验证。',
  };
}

function detectObservedIdentityView(frame) {
  const parts = [];
  if (frame.title) parts.push(frame.title);
  if (frame.message) parts.push(frame.message);
  if (frame.msui) parts.push(frame.msui);
  if (Array.isArray(frame.updates)) {
    for (const u of frame.updates) {
      if (u && u.msui) parts.push(u.msui);
    }
  }
  const plain = stripMindustryMarkup(parts.join('\n'));
  const cueDefs = [
    { label: '未登录游客', re: /未登录游客/ },
    { label: '需登录账号', re: /需登录(?:正式)?账号/ },
    { label: '请先使用 /login 登录', re: /请先使用\s*\/login\s*登录/ },
  ];
  const matchedCues = [];
  for (const cue of cueDefs) {
    if (cue.re.test(plain)) matchedCues.push(cue.label);
  }
  return {
    guestPromptDetected: matchedCues.length > 0,
    matchedCues,
  };
}

function collectCaptureFailureReasons(snapshot, selectedFramesCount, totalRenderableCount, frameArg) {
  const reasons = [];
  const clickResults = Array.isArray(snapshot.clickResults) ? snapshot.clickResults : [];
  const failedFromStructured = new Set();
  for (const cr of clickResults) {
    if (cr && cr.status === 'failed') {
      const key = `click_step_${cr.stepIndex}`;
      failedFromStructured.add(key);
      reasons.push(
        `click_step_${cr.stepIndex}_${cr.reason || 'failed'}: step='${cr.step}' 在 ${cr.menuTitle || '(无活动菜单)'} 执行失败 (${cr.reason || 'failed'})`
      );
    }
  }
  for (const w of (snapshot.warnings || [])) {
    const s = String(w || '');
    const m = s.match(/^(click_step_\d+)_/);
    if (m) {
      if (!failedFromStructured.has(m[1])) {
        reasons.push(s);
      }
      continue;
    }
    if (/^command_exception:/.test(s)) {
      reasons.push(s);
    }
  }
  if (selectedFramesCount === 0) {
    if (totalRenderableCount > 0 && frameArg !== 'all' && frameArg !== 'last') {
      reasons.push(`frame_index_out_of_range: 指定 --frame ${frameArg} 越界（共 ${totalRenderableCount} 个可渲染帧）`);
    } else {
      reasons.push(`zero_renderable_frames: 未捕获到任何可渲染菜单帧（cmd=${snapshot.command || ''}）`);
    }
  }
  return reasons;
}

function summarizeIssues(m) {
  const issues = [];
  if (m.overflowX > 0) issues.push({ level: 'error', code: 'viewport_overflow_x', msg: `对话框宽度超出视口 +${m.overflowX}px（对话框 ${m.dialogRect.width}px > 视口 ${m.viewport.width}px）` });
  if (m.overflowY > 0) issues.push({ level: 'error', code: 'viewport_overflow_y', msg: `对话框高度超出视口 +${m.overflowY}px（对话框 ${m.dialogRect.height}px > 视口 ${m.viewport.height}px）` });
  for (const cb of m.clippedButtons) {
    issues.push({ level: 'warn', code: 'button_text_clip', msg: `按钮 #${cb.index} "${cb.text}" 文字高 ${cb.textHeight}px > 可用 ${cb.availHeight}px（裁切 +${cb.clipY}px）` });
  }
  const seenBadTags = new Set();
  for (const bt of m.invalidColorTags) {
    const key = `${bt.tag}@${bt.source}`;
    if (seenBadTags.has(key)) continue;
    seenBadTags.add(key);
    issues.push({ level: 'error', code: 'invalid_color_tag', msg: `无效颜色标签 ${bt.tag}（客户端将按明文显示，应改为 ${bt.suggested}）于 ${bt.source}` });
  }
  for (const dup of m.v3DuplicateClose) {
    issues.push({ level: 'info', code: 'v3_duplicate_close', msg: `MenuV3 自定义了“${dup}”按钮，与原版 BaseDialog 自带“返回”按钮并存` });
  }
  for (const prop of m.v3RootIgnoredProps) {
    issues.push({ level: 'warn', code: 'v3_root_ignored_prop', msg: `MenuV3 根节点属性 ${prop} 会被客户端 UiTreeBuilder 静默丢弃` });
  }
  if (m.v3WrapInPaneWithPack) {
    issues.push({ level: 'warn', code: 'v3_wrap_in_pane_pack', msg: `MenuV3 在 fillScreen=false 下仍启用 wrapInPane=true（外层多余 ScrollPane 且扣除 24px 滚动条位）` });
  }
  for (const mi of m.missingIcons) {
    issues.push({ level: 'error', code: 'missing_icon_or_region', msg: `未在原版图标/UI图集中找到贴图 "${mi.name}" (${mi.context})` });
  }
  for (const pf of (m.markupOnPlainFonts || [])) {
    issues.push({ level: 'error', code: 'markup_on_plain_font', msg: `${pf.style} 在客户端关闭了 markupEnabled，内联标签会明文露出: "${pf.sample}"` });
  }
  for (const tf of (m.nonAsciiOnTechFonts || [])) {
    issues.push({ level: 'error', code: 'non_ascii_on_tech_font', msg: `techLabel 仅含 ASCII 字形且无回退字体，非 ASCII 文本会缺字: "${tf.sample}"` });
  }
  for (const ib of (m.imageButtonStyleWipes || [])) {
    issues.push({ level: 'error', code: 'image_button_style_wipes_icon', msg: `原版 UiTreeBuilder 中 imageButton 同时设置 icon="${ib.icon}" 与 style="${ib.style}" 会清空图标（请改用 buttonTable + image）` });
  }
  for (const wt of (m.wrapTablesInPane || [])) {
    issues.push({ level: 'error', code: 'wrap_table_in_scroll_pane', msg: `ScrollPane 内嵌无固定宽度的 WrapTable 在 Arc 客户端不会折行，会退化为单行横滑带（请改用显式 row() 的 responsiveGrid）` });
  }
  const bareBtns = m.unconstrainedButtonTables || [];
  if (bareBtns.length > 0) {
    const sample = bareBtns.slice(0, 3).map(x => x.id || x.style).join(', ');
    issues.push({ level: 'warn', code: 'unconstrained_button_table', msg: `${bareBtns.length} 处裸 buttonTable 未声明 minWidth/maxWidth/width/size，在 Arc 客户端可能被折行 Label 撑爆列宽 (${sample})` });
  }
  for (const sp of (m.scrollPanes || [])) {
    if ((sp.hiddenX || 0) > 4 && sp.style !== 'horizontalPane') {
      issues.push({ level: 'warn', code: 'scroll_pane_overflow_x', msg: `ScrollPane(${sp.id || '#' + sp.index}) 发生横向溢出 ${sp.hiddenX}px，真机会出现意外左右滑动` });
    }
  }
  const dr = m.dialogRect;
  const isFullScreenDialog = dr && m.viewport &&
    Math.abs(dr.width - m.viewport.width) <= 4 &&
    Math.abs(dr.height - m.viewport.height) <= 4;
  if (isFullScreenDialog && (m.scrollPanes || []).length > 0) {
    const primaryPane = m.scrollPanes.reduce((best, cur) => (!best || cur.clientHeight > best.clientHeight) ? cur : best, null);
    if (primaryPane && primaryPane.scrollHeight > primaryPane.clientHeight + 8) {
      const pct = Math.round((primaryPane.clientHeight / Math.max(1, m.viewport.height)) * 100);
      const minComfortPx = Math.round(100 * (m.viewport.scl || 1));
      if (primaryPane.clientHeight < Math.round(40 * (m.viewport.scl || 1))) {
        issues.push({ level: 'error', code: 'scroll_pane_starved', msg: `主滚动区被压缩至 ${primaryPane.clientHeight}px（占视口 ${pct}%），内容几乎不可见` });
      } else if (primaryPane.clientHeight < m.viewport.height * 0.25 && primaryPane.clientHeight < minComfortPx) {
        issues.push({ level: 'warn', code: 'scroll_pane_starved', msg: `主滚动区高度仅 ${primaryPane.clientHeight}px（占视口 ${pct}%），固定头尾栏占用过高` });
      }
    }
  }
  const unstreamed = m.unstreamedNetTextures || [];
  if (unstreamed.length > 0) {
    const sample = unstreamed.slice(0, 4).map(x => x.name).join(', ');
    issues.push({ level: 'warn', code: 'unstreamed_net_texture', msg: `${unstreamed.length} 处动态贴图未捕获到 sendTexture 流（已按占位图显示）: ${sample}` });
  }
  if (m.emptyButtons > 0) {
    issues.push({ level: 'info', code: 'empty_padding_buttons', msg: `包含 ${m.emptyButtons} 个空文案占位按钮（V2 / PagedMenuBuilder 特性）` });
  }
  for (const cw of (m.captureWarnings || [])) {
    issues.push({ level: 'error', code: 'capture_runtime_warning', msg: cw });
  }
  return issues;
}

async function renderContactSheet(cdp, sessionId, frameMeta, items, outPath) {
  const tileW = 640;
  const cols = Math.min(items.length, 3);
  const rows = Math.ceil(items.length / cols);
  const cardsHtml = items.map(item => {
    const imgB64 = fs.readFileSync(item.pngPath).toString('base64');
    const errs = item.issues.filter(x => x.level === 'error').length;
    const warns = item.issues.filter(x => x.level === 'warn').length;
    const badge = errs > 0
      ? `<span style="color:#ff5c5c;font-weight:700">${errs} ERR / ${warns} WARN</span>`
      : (warns > 0 ? `<span style="color:#ffd37f;font-weight:700">${warns} WARN</span>` : `<span style="color:#38d667;font-weight:700">PASS</span>`);
    const dr = item.metrics.dialogRect || { width: 0, height: 0 };
    const aspectH = Math.round(tileW * (item.viewport.height / item.viewport.width));
    const displayH = Math.min(aspectH, 760);
    const issueBullets = item.issues.slice(0, 4).map(x => `<div class="iss iss-${x.level}">• ${escapeHtml(x.msg)}</div>`).join('');
    return `
      <div class="card">
        <div class="card-head">
          <div><b>${escapeHtml(item.viewport.name)}</b> (${item.viewport.width}×${item.viewport.height} @ scl=${item.viewport.scl})</div>
          <div>Dialog ${dr.width}×${dr.height} · ${badge}</div>
        </div>
        <div class="img-wrap" style="height:${displayH}px">
          <img src="data:image/png;base64,${imgB64}" />
        </div>
        ${issueBullets ? `<div class="issues">${issueBullets}</div>` : ''}
      </div>
    `;
  }).join('');

  const identityTag = frameMeta.previewIdentity && frameMeta.previewIdentity.synthetic
    ? `${frameMeta.role} [虚拟/非正式账号]`
    : frameMeta.role;
  const guestTag = (frameMeta.observedIdentityView && frameMeta.observedIdentityView.guestPromptDetected && (frameMeta.role === 'level1' || frameMeta.role === 'admin4'))
    ? ' | 实显: 游客提示页(account:0非正式MDC账号)'
    : '';
  const html = `<!DOCTYPE html><html><head><meta charset="utf-8"><style>
    * { box-sizing: border-box; margin: 0; padding: 0; }
    body { background: #0e1218; color: #e6edf3; font-family: 'Microsoft YaHei', Consolas, sans-serif; padding: 18px; }
    .header { margin-bottom: 14px; border-bottom: 2px solid #ffd37f; padding-bottom: 8px; display: flex; justify-content: space-between; align-items: baseline; }
    .header h1 { font-size: 20px; color: #ffd37f; }
    .header .meta { font-size: 13px; color: #9aa7b8; }
    .grid { display: grid; grid-template-columns: repeat(${cols}, ${tileW}px); gap: 16px; align-items: start; }
    .card { background: #161c26; border: 1px solid #2d3748; border-radius: 6px; overflow: hidden; }
    .card-head { padding: 8px 10px; background: #1c2432; font-size: 12px; display: flex; justify-content: space-between; gap: 8px; }
    .img-wrap { width: 100%; background: #0a0d12; display: flex; align-items: center; justify-content: center; overflow: hidden; }
    .img-wrap img { max-width: 100%; max-height: 100%; object-fit: contain; }
    .issues { padding: 8px 10px; border-top: 1px solid #2d3748; font-size: 11px; line-height: 1.45; }
    .iss-error { color: #ff7b7b; }
    .iss-warn { color: #ffd37f; }
    .iss-info { color: #8ab4f8; }
  </style></head><body>
    <div class="header">
      <h1>${escapeHtml(frameMeta.title || '(无标题)')} — ${escapeHtml(frameMeta.kind)}</h1>
      <div class="meta">cmd=${escapeHtml(frameMeta.command)} | role=${escapeHtml(identityTag)} | mobile=${frameMeta.mobile} | frame#${frameMeta.frameIndex}${escapeHtml(guestTag)}</div>
    </div>
    <div class="grid">${cardsHtml}</div>
  </body></html>`;

  const totalW = cols * tileW + (cols - 1) * 16 + 36;
  await cdp.send('Emulation.setDeviceMetricsOverride', {
    width: totalW, height: 1000, deviceScaleFactor: 1, mobile: false,
  }, sessionId);
  await cdp.send('Page.setDocumentContent', {
    frameId: (await cdp.send('Page.getFrameTree', {}, sessionId)).frameTree.frame.id,
    html,
  }, sessionId);
  await new Promise(r => setTimeout(r, 120));
  const { result } = await cdp.send('Runtime.evaluate', {
    expression: 'Math.ceil(document.documentElement.scrollHeight)',
    returnByValue: true,
  }, sessionId);
  const totalH = Math.max(400, Math.min(4096, Number(result.value) || 900));
  await cdp.send('Emulation.setDeviceMetricsOverride', {
    width: totalW, height: totalH, deviceScaleFactor: 1, mobile: false,
  }, sessionId);
  await new Promise(r => setTimeout(r, 80));
  const shot = await cdp.send('Page.captureScreenshot', { format: 'png' }, sessionId);
  fs.writeFileSync(outPath, Buffer.from(shot.data, 'base64'));
}

function escapeHtml(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const viewports = parseViewportSpec(args.viewports);
  const browserPath = findBrowser(args.browser);
  const coreDir = findMindustryAssetsCore(args.assetsDir);
  const assetFlags = getAssetFlags(coreDir);
  const bundle = loadBundleProperties(coreDir);
  const knownUiSprites = listKnownUiSprites(coreDir);
  const iconCodesPath = path.join(__dirname, 'icon-codes.json');
  const iconCodes = fs.existsSync(iconCodesPath) ? JSON.parse(fs.readFileSync(iconCodesPath, 'utf8')) : { uiIcons: {}, iconc: {} };
  const snapshot = loadSnapshot(args.input, args);

  fs.mkdirSync(args.outDir, { recursive: true });

  // Collect renderable frames (including composited MenuV4 menuBuilderUpdate states)
  const renderFrames = [];
  const activeMenuBuilders = new Map();
  for (const f of snapshot.frames || []) {
    if (f.kind === 'menuBuilder') {
      const state = { ...f, updates: [] };
      activeMenuBuilders.set(f.id ?? 0, state);
      renderFrames.push(state);
    } else if (f.kind === 'menuBuilderUpdate') {
      const base = activeMenuBuilders.get(f.id ?? 0);
      if (base) {
        const nextState = {
          ...base,
          seq: f.seq,
          tMs: f.tMs,
          updates: [...(base.updates || []), { tableId: f.tableId, msui: f.msui }],
        };
        activeMenuBuilders.set(f.id ?? 0, nextState);
        renderFrames.push(nextState);
      }
    } else if (f.kind === 'hideMenuBuilder') {
      activeMenuBuilders.delete(f.menuId ?? 0);
    } else if (RENDERABLE_KINDS.has(f.kind)) {
      renderFrames.push(f);
    }
  }

  let selectedFrames = renderFrames;
  if (args.frame === 'last') {
    selectedFrames = renderFrames.length > 0 ? [renderFrames[renderFrames.length - 1]] : [];
  } else if (args.frame !== 'all') {
    const idx = parseInt(args.frame, 10);
    if (!Number.isNaN(idx) && idx >= 0 && idx < renderFrames.length) {
      selectedFrames = [renderFrames[idx]];
    } else {
      selectedFrames = [];
    }
  }

  const previewIdentity = buildPreviewIdentity(snapshot);
  const clickResults = Array.isArray(snapshot.clickResults) ? snapshot.clickResults : [];
  const failureReasons = collectCaptureFailureReasons(snapshot, selectedFrames.length, renderFrames.length, args.frame);

  if (selectedFrames.length === 0) {
    const chatMsgs = (snapshot.frames || []).filter(f => f.kind === 'chatMessage').map(f => f.message);
    const report = {
      schema: 'mdtdo.menu-lint.v1',
      ok: false,
      command: snapshot.command,
      role: snapshot.role,
      mobile: !!snapshot.mobile,
      previewIdentity,
      assetsDir: coreDir,
      renderedFrames: 0,
      clickResults,
      failureReasons,
      captureWarnings: snapshot.warnings || [],
      chatMessages: chatMsgs,
      results: [],
    };
    const lintPath = path.join(args.outDir, 'lint.json');
    fs.writeFileSync(lintPath, JSON.stringify(report, null, 2), 'utf8');
    console.error(`[MenuPreview][FAIL] 未渲染出任何菜单帧（cmd=${snapshot.command}，renderedFrames=0）。`);
    console.error(`[MenuPreview] Identity: role=${previewIdentity.role} (uid=${previewIdentity.uid}, mdcAccountEligible=${previewIdentity.mdcAccountEligible}; ${previewIdentity.note})`);
    console.error(`[MenuPreview] 聊天回显: ${chatMsgs.join(' | ') || '(无)'}`);
    for (const r of failureReasons) {
      console.error(`[MenuPreview][FAIL] ${r}`);
    }
    if ((snapshot.warnings || []).length > 0) {
      console.error(`[MenuPreview] 抓包警告: ${snapshot.warnings.join(' ; ')}`);
    }
    console.error(`[MenuPreview] lint=${lintPath}`);
    process.exit(1);
  }

  const captureTexDir = path.join(path.dirname(path.resolve(args.input)), 'textures');
  const { server, baseUrl } = await startAssetServer(coreDir, fs.existsSync(captureTexDir) ? captureTexDir : null);
  const browser = await launchBrowserCdp(browserPath);

  const report = {
    schema: 'mdtdo.menu-lint.v1',
    ok: failureReasons.length === 0,
    command: snapshot.command,
    role: snapshot.role,
    mobile: !!snapshot.mobile,
    previewIdentity,
    assetsDir: coreDir,
    renderedFrames: selectedFrames.length,
    clickResults,
    failureReasons,
    captureWarnings: snapshot.warnings || [],
    results: [],
  };

  try {
    const { cdp, sessionId } = browser;

    for (let fIdx = 0; fIdx < selectedFrames.length; fIdx++) {
      const frame = selectedFrames[fIdx];
      const frameNum = String(fIdx + 1).padStart(2, '0');
      const observedIdentityView = detectObservedIdentityView(frame);
      const frameResult = {
        frameIndex: fIdx + 1,
        seq: frame.seq,
        kind: frame.kind,
        title: frame.title || '',
        fillScreen: frame.fillScreen,
        observedIdentityView,
        viewports: [],
        contactSheet: null,
      };

      const sheetItems = [];
      for (const vp of viewports) {
        const loadPromise = cdp.waitForEvent('Page.loadEventFired');
        await cdp.send('Emulation.setDeviceMetricsOverride', {
          width: vp.width,
          height: vp.height,
          deviceScaleFactor: 1,
          mobile: false,
        }, sessionId);
        await cdp.send('Page.navigate', { url: baseUrl + '/template.html' }, sessionId);
        await loadPromise;

        const payload = {
          frame,
          viewport: vp,
          debug: args.debug,
          bundle,
          iconCodes,
          knownUiSprites,
          assetFlags,
          capturedTextures: snapshot.textures || {},
          captureWarnings: fIdx === 0 ? (snapshot.warnings || []) : [],
        };

        const evalRes = await cdp.send('Runtime.evaluate', {
          expression: `window.__renderMenu(${JSON.stringify(payload)})`,
          awaitPromise: true,
          returnByValue: true,
        }, sessionId);

        if (evalRes.exceptionDetails) {
          throw new Error('Render JS error: ' + JSON.stringify(evalRes.exceptionDetails));
        }
        const metrics = evalRes.result.value;
        const issues = summarizeIssues(metrics);
        if (observedIdentityView.guestPromptDetected && (snapshot.role === 'level1' || snapshot.role === 'admin4')) {
          issues.push({
            level: 'info',
            code: 'preview_identity_guest_view',
            msg: `当前帧呈现游客/未登录提示页（命中: ${observedIdentityView.matchedCues.join('、')}）；虚拟预览身份 account:0 不满足正式 MDC 账号校验(id>0)，仅验证排版与入口跳转，绝不等同于正式账号领奖验证。`,
          });
        }

        const pngName = `frame-${frameNum}-${vp.name}.png`;
        const pngPath = path.join(args.outDir, pngName);
        const shot = await cdp.send('Page.captureScreenshot', { format: 'png' }, sessionId);
        fs.writeFileSync(pngPath, Buffer.from(shot.data, 'base64'));

        frameResult.viewports.push({
          viewport: vp,
          png: pngName,
          metrics,
          issues,
        });
        sheetItems.push({ viewport: vp, pngPath, metrics, issues });
      }

      if (args.contactSheet && sheetItems.length > 0) {
        const sheetName = `frame-${frameNum}-sheet.png`;
        const sheetPath = path.join(args.outDir, sheetName);
        await renderContactSheet(cdp, sessionId, {
          title: frame.title || '',
          kind: frame.kind,
          command: snapshot.command || '',
          role: snapshot.role || '',
          mobile: !!snapshot.mobile,
          frameIndex: fIdx + 1,
          previewIdentity,
          observedIdentityView,
        }, sheetItems, sheetPath);
        frameResult.contactSheet = sheetName;
      }

      report.results.push(frameResult);
    }
  } finally {
    await browser.dispose();
    server.close();
  }

  const lintPath = path.join(args.outDir, 'lint.json');
  fs.writeFileSync(lintPath, JSON.stringify(report, null, 2), 'utf8');

  // Concise console summary for Agents & humans
  console.log(`=== Menu Preview Render Summary (${snapshot.command}, role=${snapshot.role}, mobile=${!!snapshot.mobile}) ===`);
  console.log(`Identity: role=${previewIdentity.role} (synthetic=${previewIdentity.synthetic}, uid=${previewIdentity.uid}, playerDataAuthed=${previewIdentity.playerDataAuthed}, mdcAccountEligible=${previewIdentity.mdcAccountEligible})`);
  console.log(`IdentityScope: ${previewIdentity.note}`);
  if (clickResults.length > 0) {
    const clickDesc = clickResults.map(cr => `#${cr.stepIndex} '${cr.step}'=>${cr.status}(${cr.reason}, pkts=${cr.packetsAfterClick})`).join(' | ');
    console.log(`Clicks: ${clickDesc}`);
  }
  console.log(`Assets: ${coreDir ? 'OFFICIAL (' + coreDir + ')' : 'FALLBACK CSS'}`);
  console.log(`Output: ${path.resolve(args.outDir)}`);
  let totalErr = 0, totalWarn = 0;
  for (const fr of report.results) {
    const guestNote = (fr.observedIdentityView && fr.observedIdentityView.guestPromptDetected)
      ? ` [observed=guest_prompt:${fr.observedIdentityView.matchedCues.join(',')}]`
      : '';
    console.log(`\n[Frame #${fr.frameIndex}] kind=${fr.kind} title="${fr.title}"${fr.contactSheet ? ' sheet=' + fr.contactSheet : ''}${guestNote}`);
    for (const vr of fr.viewports) {
      const errs = vr.issues.filter(x => x.level === 'error');
      const warns = vr.issues.filter(x => x.level === 'warn');
      const infos = vr.issues.filter(x => x.level === 'info');
      totalErr += errs.length;
      totalWarn += warns.length;
      const dr = vr.metrics.dialogRect || { width: 0, height: 0 };
      const status = errs.length > 0 ? `ERR(${errs.length})` : (warns.length > 0 ? `WARN(${warns.length})` : 'PASS');
      console.log(`  - ${vr.viewport.name.padEnd(18)} ${status.padEnd(9)} dialog=${dr.width}x${dr.height} ov=(${vr.metrics.overflowX},${vr.metrics.overflowY}) png=${vr.png}`);
      for (const x of [...errs, ...warns, ...infos]) {
        console.log(`      [${x.level.toUpperCase()}] ${x.msg}`);
      }
    }
  }
  console.log(`\nTotal: ok=${report.ok}, frames=${report.renderedFrames}, errors=${totalErr}, warnings=${totalWarn}, lint=${lintPath}`);
  if (failureReasons.length > 0) {
    console.error(`\n[MenuPreview][FAIL] 检测到 ${failureReasons.length} 项执行失败（返回非零退出码 1）：`);
    for (const r of failureReasons) {
      console.error(`  - ${r}`);
    }
    process.exitCode = 1;
  }
}

main().catch((err) => {
  console.error('[render] FATAL:', err && err.stack ? err.stack : err);
  process.exit(1);
});
