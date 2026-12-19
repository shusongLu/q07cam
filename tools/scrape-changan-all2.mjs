import fs from 'node:fs';

const CDP = 'http://127.0.0.1:9223';
const START = 'https://open.sda.changan.com.cn/docCenter?marketCode=car-api-8155&documentNodeId=1926924660051136513&documentId=1983907356082278402';
const OUT = 'recon/changan-docs-all.json';

let existing = { docs: [] };
try { existing = JSON.parse(fs.readFileSync(OUT, 'utf8')); } catch {}
const known = new Map(existing.docs.map(d => [d.group + '|' + d.title, d]));

const targets = await (await fetch(CDP + '/json')).json();
const target = targets.find(t => t.type === 'page');
const ws = new WebSocket(target.webSocketDebuggerUrl);
let seq = 0;
const pending = new Map();
ws.onmessage = ev => {
  const m = JSON.parse(ev.data);
  if (m.id && pending.has(m.id)) {
    const { resolve, reject } = pending.get(m.id);
    pending.delete(m.id);
    m.error ? reject(new Error(JSON.stringify(m.error))) : resolve(m.result);
  }
};
await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });
const send = (method, params = {}) => new Promise((resolve, reject) => {
  const id = ++seq;
  pending.set(id, { resolve, reject });
  ws.send(JSON.stringify({ id, method, params }));
});
const sleep = ms => new Promise(r => setTimeout(r, ms));
const ev = async expression => {
  const r = await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
  if (r.exceptionDetails) throw new Error(JSON.stringify(r.exceptionDetails));
  return r.result.value;
};

await send('Page.enable');
await send('Runtime.enable');
await send('Page.navigate', { url: START });
await sleep(8000);

const tree = await ev(`(async () => {
  const levelOf = n => n.querySelectorAll('.ant-tree-indent-unit').length;
  const titleOf = n => (n.querySelector('.ant-tree-title')?.innerText || '').trim();
  const topTitles = [...document.querySelectorAll('.ant-tree-treenode')]
    .filter(n => levelOf(n) === 0 && !n.querySelector('.ant-tree-switcher-noop'))
    .map(titleOf).filter(Boolean);
  for (const title of topTitles) {
    const n = [...document.querySelectorAll('.ant-tree-treenode')]
      .find(n => levelOf(n) === 0 && titleOf(n) === title);
    if (n && n.classList.contains('ant-tree-treenode-switcher-close')) {
      const sw = n.querySelector('.ant-tree-switcher');
      if (sw) sw.click();
      await new Promise(r => setTimeout(r, 900));
    }
  }
  await new Promise(r => setTimeout(r, 800));
  const nodes = [...document.querySelectorAll('.ant-tree-treenode')];
  const rows = [];
  let group = '';
  for (const n of nodes) {
    const title = titleOf(n);
    if (!title) continue;
    if (levelOf(n) === 0) group = title;
    rows.push({ level: levelOf(n), title, group, leaf: !!n.querySelector('.ant-tree-switcher-noop') });
  }
  return { href: location.href, rows, topTitles };
})()`);
const leaves = tree.rows.filter(r => r.leaf);
console.log('top', tree.topTitles.length, 'rows', tree.rows.length, 'leaves', leaves.length);
for (const [i, r] of leaves.entries()) console.log(i, r.group, '=>', r.title);

const docs = [...existing.docs];
for (let i = 0; i < leaves.length; i++) {
  const meta = leaves[i];
  const key = meta.group + '|' + meta.title;
  if (known.has(key)) {
    console.log(`[${i + 1}/${leaves.length}] skip ${key}`);
    continue;
  }
  const clicked = await ev(`(() => {
    const leaves = [...document.querySelectorAll('.ant-tree-treenode')].filter(n => n.querySelector('.ant-tree-switcher-noop'));
    const n = leaves[${i}];
    if (!n) return { ok: false, count: leaves.length };
    const t = n.querySelector('.ant-tree-title');
    if (!t) return { ok: false, why: 'no title' };
    t.click();
    return { ok: true, title: t.innerText };
  })()`);
  if (!clicked.ok) {
    console.log('click failed', i, clicked);
    continue;
  }
  let body = '';
  let href = '';
  for (let k = 0; k < 20; k++) {
    await sleep(500);
    const s = await ev(`({ href: location.href, len: (document.querySelector('#markdownBody')?.innerText || '').length })`);
    body = await ev(`(document.querySelector('#markdownBody')?.innerHTML || '')`);
    href = s.href;
    if (s.len > 0) break;
  }
  const doc = { group: meta.group, title: meta.title, href, html: body, textLen: body.length };
  docs.push(doc);
  known.set(key, doc);
  console.log(`[${i + 1}/${leaves.length}] ${meta.group} / ${meta.title}  ${href}  html=${body.length}`);
}

fs.writeFileSync(OUT, JSON.stringify({ generatedAt: new Date().toISOString(), source: START, docs }, null, 2), 'utf8');
console.log('saved', OUT, 'docs', docs.length);
ws.close();
