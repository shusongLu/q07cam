#!/usr/bin/env python3
"""把抓下来的全部长安 API 文档 JSON 做成一个可切换的单文件 HTML。"""
import html
import json
import re
import sys

SRC = "recon/changan-docs-all.json"
OUT = "recon/changan-8155-car-api.html"

# 按官网左侧文档树的顺序
MODULE_ORDER = [
    "车控模块", "消息盒子模块", "虚拟车模块", "蓝牙电话模块", "蓝牙设置模块",
    "声音模块", "系统设置模块", "长安云模块", "智慧id模块", "子屏模块",
    "业务模块", "行程提醒模块", "语音模块", "地图模块", "网络鉴权模块", "消息事件模块",
]
DOC_ORDER = {
    "车控模块": ["获取和监听方法说明", "充电盖服务", "车门服务"],
    "消息盒子模块": ["消息盒子服务"],
    "虚拟车模块": [
        "获取和监听方法说明", "tbox服务", "辅助驾驶服务", "悬架服务", "空调服务",
        "雨刮服务", "充电盖服务", "电子手刹", "能量电池服务", "车窗服务", "车灯服务",
        "车门服务", "座椅服务", "行驶服务", "车身硬件服务", "伴我回家服务", "极客空间服务",
    ],
    "蓝牙电话模块": ["蓝牙电话服务"],
    "蓝牙设置模块": ["蓝牙设置服务"],
    "声音模块": ["声音服务"],
    "系统设置模块": [
        "本地配置存储服务", "本地开关服务", "按键服务", "WIFI服务",
        "热点服务", "屏幕服务", "屏幕设置服务", "自动亮度服务",
    ],
    "长安云模块": [
        "AVAS业务服务", "下载服务", "主题服务", "壁纸服务",
        "主题音效服务", "特技音效服务", "香氛商城服务",
    ],
    "智慧id模块": ["智慧ID服务"],
    "子屏模块": ["子屏服务"],
    "业务模块": ["业务服务", "白天黑夜服务", "交互屏控制服务", "车控预设场景服务", "编排服务"],
    "行程提醒模块": ["行程提醒服务"],
    "语音模块": ["语音基础服务"],
    "地图模块": ["地图基础服务"],
    "网络鉴权模块": ["网络鉴权服务"],
    "消息事件模块": ["事件转发服务"],
}


def clean(h: str) -> str:
    h = re.sub(r"<script\b.*?</script>", "", h, flags=re.S | re.I)
    h = re.sub(r"<style\b.*?</style>", "", h, flags=re.S | re.I)
    h = re.sub(r"\son\w+\s*=\s*\"[^\"]*\"", "", h, flags=re.I)
    h = re.sub(r"\son\w+\s*=\s*'[^']*'", "", h, flags=re.I)
    h = re.sub(r"href\s*=\s*\"javascript:[^\"]*\"", 'href="#"', h, flags=re.I)
    return h


def main() -> None:
    data = json.load(open(SRC, encoding="utf-8"))

    def rank(item):
        g = item.get("group", "其他")
        gi = MODULE_ORDER.index(g) if g in MODULE_ORDER else len(MODULE_ORDER)
        titles = DOC_ORDER.get(g, [])
        t = item.get("title", "")
        ti = titles.index(t) if t in titles else len(titles)
        return gi, ti

    docs = sorted(data["docs"], key=rank)

    groups = []
    by_group = {}
    for i, d in enumerate(docs):
        g = d.get("group") or "其他"
        if g not in by_group:
            by_group[g] = []
            groups.append(g)
        by_group[g].append((i, d))

    pages = []
    for i, d in enumerate(docs):
        title = html.escape(d["title"])
        group = html.escape(d.get("group", ""))
        body = clean(d.get("html", ""))
        pages.append(
            f"""<section class="doc-page" id="page-{i}">
<div class="crumb">{group} / {title}</div>
<h1>{title}</h1>
<div class="page-body">{body}</div>
</section>"""
        )

    side = []
    for g in groups:
        side.append(f'<div class="group-title">{html.escape(g)}</div>')
        for i, d in by_group[g]:
            side.append(
                f'<button class="page-btn" data-page="{i}" data-group="{html.escape(g)}">'
                f'{html.escape(d["title"])}</button>'
            )

    # 默认打开“行驶服务”，没有就第一篇
    default = next(
        (i for i, d in enumerate(docs) if d.get("group") == "虚拟车模块" and d.get("title") == "行驶服务"),
        0,
    )

    doc = f"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>长安 8155 车机 API 文档 · 全部模块</title>
<style>
:root {{
  --bg:#fff; --text:#1f2328; --muted:#667085; --border:#e6e8ec;
  --accent:#1677ff; --soft:#f5f7fa; --code:#f6f8fa;
}}
* {{ box-sizing:border-box; }}
html,body {{ height:100%; }}
body {{
  margin:0; background:var(--bg); color:var(--text);
  font-family:-apple-system,BlinkMacSystemFont,"Segoe UI","Microsoft YaHei",sans-serif;
  font-size:14px;
}}
.topbar {{
  height:56px; display:flex; align-items:center; gap:10px; padding:0 22px;
  border-bottom:1px solid var(--border); background:#fff; position:sticky; top:0; z-index:30;
}}
.topbar b {{ font-size:16px; letter-spacing:.5px; }}
.topbar span {{ color:var(--muted); font-size:13px; }}
.topbar .count {{
  margin-left:auto; color:var(--muted); font-size:12px; border:1px solid var(--border);
  border-radius:999px; padding:3px 10px;
}}
.layout {{ display:flex; height:calc(100vh - 56px); }}
.sidebar {{
  width:300px; flex:0 0 300px; border-right:1px solid var(--border);
  background:#fbfcfd; overflow:auto; padding:14px 10px 40px;
}}
.sidebar input {{
  width:100%; height:34px; border:1px solid var(--border); border-radius:8px;
  padding:0 10px; outline:none; margin:2px 0 12px; background:#fff;
}}
.sidebar input:focus {{ border-color:var(--accent); }}
.group-title {{
  font-size:12px; color:var(--muted); margin:14px 8px 4px;
  position:sticky; top:0; background:#fbfcfd; padding:4px 0;
}}
.page-btn {{
  display:block; width:100%; text-align:left; border:0; background:transparent;
  padding:7px 12px; border-radius:8px; color:var(--text); cursor:pointer;
  font-size:13.5px; line-height:1.45;
}}
.page-btn:hover {{ background:var(--soft); }}
.page-btn.active {{ background:#e6f4ff; color:#0958d9; font-weight:600; }}
.main {{ flex:1; display:flex; min-width:0; }}
.doc {{ flex:1; overflow:auto; padding:28px 44px 100px; min-width:0; }}
.doc-inner {{ max-width:980px; }}
.doc-page {{ display:none; }}
.doc-page.active {{ display:block; }}
.crumb {{ color:var(--muted); font-size:12px; margin-bottom:12px; }}
.doc h1 {{ font-size:28px; line-height:1.3; margin:0 0 20px; }}
.page-body h1,.page-body h2,.page-body h3,.page-body h4,.page-body h5 {{
  color:var(--text); line-height:1.45; scroll-margin-top:16px;
}}
.page-body h2 {{ font-size:22px; margin:30px 0 12px; padding-bottom:8px; border-bottom:1px solid var(--border); }}
.page-body h3 {{ font-size:18px; margin:26px 0 10px; }}
.page-body h4 {{ font-size:16px; margin:22px 0 8px; }}
.page-body p {{ line-height:1.85; margin:10px 0; }}
.page-body table {{ border-collapse:collapse; width:100%; margin:12px 0 18px; font-size:13px; }}
.page-body th,.page-body td {{ border:1px solid var(--border); padding:8px 10px; text-align:left; vertical-align:top; }}
.page-body th {{ background:var(--soft); font-weight:600; }}
.page-body pre {{
  background:var(--code); border:1px solid var(--border); border-radius:8px;
  padding:12px 14px; overflow:auto; font-size:12.5px; line-height:1.65;
}}
.page-body code {{ font-family:ui-monospace,SFMono-Regular,Consolas,"Liberation Mono",monospace; }}
.page-body blockquote {{
  margin:12px 0; padding:8px 14px; border-left:3px solid var(--accent);
  background:#f7faff; color:#475467; font-size:12.5px; line-height:1.7;
}}
.page-body strong {{ color:#101828; }}
.page-body a {{ color:var(--accent); }}
.toc {{
  width:240px; flex:0 0 240px; border-left:1px solid var(--border);
  overflow:auto; padding:28px 14px 50px; background:#fff;
}}
.toc-title {{ font-size:12px; color:var(--muted); margin:0 0 8px 4px; }}
.toc a {{
  display:block; color:var(--muted); text-decoration:none;
  font-size:12.5px; line-height:1.5; padding:3px 4px; border-radius:5px;
  overflow:hidden; text-overflow:ellipsis; white-space:nowrap;
}}
.toc a:hover {{ color:var(--accent); background:var(--soft); }}
.toc a.lv3 {{ padding-left:16px; }}
.toc a.lv4 {{ padding-left:28px; }}
@media (max-width:1180px) {{ .toc {{ display:none; }} }}
@media (max-width:860px) {{
  .sidebar {{ width:210px; flex-basis:210px; }}
  .doc {{ padding:20px 18px 60px; }}
}}
</style>
</head>
<body>
<header class="topbar">
  <b>长安开发者平台</b><span>/ 8155车机API文档 / 全部模块</span>
  <span class="count">{len(docs)} 篇</span>
</header>
<div class="layout">
  <aside class="sidebar">
    <input id="filter" placeholder="筛选文档…" autocomplete="off">
    {''.join(side)}
  </aside>
  <main class="main">
    <div class="doc"><div class="doc-inner">
      {''.join(pages)}
    </div></div>
    <aside class="toc">
      <div class="toc-title">本页目录</div>
      <div id="page-toc"></div>
    </aside>
  </main>
</div>
<script>
const buttons = Array.from(document.querySelectorAll('.page-btn'));
const pages = Array.from(document.querySelectorAll('.doc-page'));
const filter = document.getElementById('filter');
const pageToc = document.getElementById('page-toc');
const docEl = document.querySelector('.doc');
let current = -1;

function show(i) {{
  if (i < 0 || i >= pages.length) return;
  current = i;
  buttons.forEach(b => b.classList.toggle('active', Number(b.dataset.page) === i));
  pages.forEach((p, j) => p.classList.toggle('active', j === i));
  const page = pages[i];
  const hs = Array.from(page.querySelectorAll('.page-body h2,.page-body h3,.page-body h4,.page-body h5'));
  pageToc.innerHTML = '';
  hs.forEach((h, n) => {{
    if (!h.id) h.id = 'p' + i + '-t' + n;
    const a = document.createElement('a');
    a.href = '#' + h.id;
    a.textContent = h.textContent.trim();
    const tag = h.tagName.toLowerCase();
    if (tag === 'h3') a.classList.add('lv3');
    if (tag === 'h4' || tag === 'h5') a.classList.add('lv4');
    pageToc.appendChild(a);
  }});
  docEl.scrollTop = 0;
}}

buttons.forEach(b => b.addEventListener('click', () => show(Number(b.dataset.page))));
filter.addEventListener('input', () => {{
  const q = filter.value.trim().toLowerCase();
  buttons.forEach(b => {{
    const text = (b.textContent + ' ' + (b.dataset.group || '')).toLowerCase();
    b.style.display = !q || text.includes(q) ? '' : 'none';
  }});
}});
show({default});
</script>
</body>
</html>
"""
    open(OUT, "w", encoding="utf-8", newline="\n").write(doc)
    print(f"saved {OUT}  {len(doc)} bytes  {len(docs)} docs")


if __name__ == "__main__":
    main()
