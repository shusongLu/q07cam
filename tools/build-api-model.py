#!/usr/bin/env python3
"""从抓取的长安 API 文档生成 shellapp 用的三层接口模型。

输出 shellplugin/api-model.json：
  模块 -> 服务 -> { keys: [可读 Vehicle key], sets: [control 方法] }

数据来源：
  recon/changan-docs-all.json
  carapp/libs/CaSdkManager-*.aar（controlXxx -> module/service、Method 常量值）
"""
import glob
import html
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DOCS = os.path.join(ROOT, 'recon', 'changan-docs-all.json')
AARS = sorted(glob.glob(os.path.join(ROOT, 'carapp', 'libs', 'CaSdkManager-*.aar')))
if not AARS:
    raise SystemExit('找不到 carapp/libs/CaSdkManager-*.aar')
AAR = AARS[-1]
OUT = os.path.join(ROOT, 'shellplugin', 'api-model.json')

MODULE_ORDER = [
    '车控模块', '消息盒子模块', '虚拟车模块', '蓝牙电话模块', '蓝牙设置模块',
    '声音模块', '系统设置模块', '长安云模块', '智慧id模块', '子屏模块',
    '业务模块', '行程提醒模块', '语音模块', '地图模块', '网络鉴权模块', '消息事件模块',
]
DOC_ORDER = {
    '车控模块': ['获取和监听方法说明', '充电盖服务', '车门服务'],
    '消息盒子模块': ['消息盒子服务'],
    '虚拟车模块': [
        '获取和监听方法说明', 'tbox服务', '辅助驾驶服务', '悬架服务', '空调服务',
        '雨刮服务', '充电盖服务', '电子手刹', '能量电池服务', '车窗服务', '车灯服务',
        '车门服务', '座椅服务', '行驶服务', '车身硬件服务', '伴我回家服务', '极客空间服务',
    ],
    '蓝牙电话模块': ['蓝牙电话服务'],
    '蓝牙设置模块': ['蓝牙设置服务'],
    '声音模块': ['声音服务'],
    '系统设置模块': [
        '本地配置存储服务', '本地开关服务', '按键服务', 'WIFI服务',
        '热点服务', '屏幕服务', '屏幕设置服务', '自动亮度服务',
    ],
    '长安云模块': [
        'AVAS业务服务', '下载服务', '主题服务', '壁纸服务',
        '主题音效服务', '特技音效服务', '香氛商城服务',
    ],
    '智慧id模块': ['智慧ID服务'],
    '子屏模块': ['子屏服务'],
    '业务模块': ['业务服务', '白天黑夜服务', '交互屏控制服务', '车控预设场景服务', '编排服务'],
    '行程提醒模块': ['行程提醒服务'],
    '语音模块': ['语音基础服务'],
    '地图模块': ['地图基础服务'],
    '网络鉴权模块': ['网络鉴权服务'],
    '消息事件模块': ['事件转发服务'],
}

BOILER = {
    '获取/监听', '获取', '设置', '返回值', '入参值', '调用示例', '接口调用',
    '说明', '名称', '类型', '值', '调用方法', '参数说明', 'json参数', 'JSON参数',
    '参数', '必填', '选填', '取值范围', '备注', '值说明', 'value类型', 'value说明',
    '获取/设置', '调用', '示例', '返回', '入参', '出参', '请求参数', '响应参数',
}

KEY_RE = re.compile(r'key\s*=\s*(Vehicle\s*\.\s*\w+\s*\.\s*\w+)\s*\.\s*key\s*\(\s*\)')
CALL_RE = re.compile(r'CaSdkManager\s*\.\s*getInstance\s*\(\s*\)\s*\.\s*(control\w+)\s*\(')
MAP_PUT_RE = re.compile(r'map\s*\.\s*put\s*\(\s*CtMapKey\s*\.\s*(\w+)\s*,\s*([^;]+?)\s*\)\s*;')
JSON_LIT_RE = re.compile(r'\{[^{}]{1,300}\}')


def strip_tags(s):
    s = re.sub(r'<br\s*/?>', ' ', s, flags=re.I)
    s = re.sub(r'<[^>]+>', '', s)
    return html.unescape(s)


def norm_space(s):
    return re.sub(r'\s+', ' ', s).strip()


class Block:
    __slots__ = ('kind', 'text', 'rows')

    def __init__(self, kind, text='', rows=None):
        self.kind = kind
        self.text = text
        self.rows = rows


def parse_blocks(doc_html):
    pat = re.compile(r'<(p|h[1-6]|pre|table)\b[^>]*>(.*?)</\1>', re.S | re.I)
    out = []
    for m in pat.finditer(doc_html):
        tag = m.group(1).lower()
        inner = m.group(2)
        if tag == 'table':
            rows = []
            for tr in re.findall(r'<tr\b[^>]*>(.*?)</tr>', inner, re.S | re.I):
                cells = [norm_space(strip_tags(td)) for td in
                         re.findall(r'<t[dh]\b[^>]*>(.*?)</t[dh]>', tr, re.S | re.I)]
                if cells:
                    rows.append(cells)
            out.append(Block('table', rows=rows))
        elif tag == 'pre':
            out.append(Block('pre', norm_space(strip_tags(inner))))
        else:
            out.append(Block('h' if tag.startswith('h') else 'p', norm_space(strip_tags(inner))))
    return out


def parse_aar(aar_path):
    """controlXxx -> (module, service); Method 常量 -> 值; CtMapKey 常量 -> 值。"""
    tmp = tempfile.mkdtemp(prefix='ca-aar-')
    with zipfile.ZipFile(aar_path) as z:
        z.extract('classes.jar', tmp)
    with zipfile.ZipFile(os.path.join(tmp, 'classes.jar')) as z:
        z.extractall(tmp)
    jar_dir = os.path.join(tmp, 'classes')
    if not os.path.isdir(jar_dir):
        jar_dir = tmp

    def javap(cls, extra='-c'):
        try:
            p = subprocess.run(['javap', '-classpath', tmp, '-p', extra, cls],
                               capture_output=True, text=True, encoding='utf-8', errors='replace')
            return p.stdout
        except FileNotFoundError:
            return ''

    control = {}
    text = javap('com.incall.apps.casdkmanager.CaSdkManager', '-c')
    lines = text.splitlines()
    for i, line in enumerate(lines):
        m = re.match(r'\s*public java\.lang\.Object (control\w+)\(', line)
        if not m:
            continue
        name = m.group(1)
        strs = []
        for j in range(i + 1, min(i + 20, len(lines))):
            sm = re.search(r'// String (\S+)$', lines[j])
            if sm:
                strs.append(sm.group(1))
            if 'invokevirtual' in lines[j] and 'callService' in lines[j]:
                break
        if len(strs) >= 2:
            control[name] = {'module': strs[0], 'service': strs[1]}

    # Method 常量
    method_vals = {}
    class_dir = os.path.join(tmp, 'com', 'incall', 'apps', 'casdkmanager', 'methods')
    names = set()
    if os.path.isdir(class_dir):
        for name in os.listdir(class_dir):
            m = re.match(r'(Ct\w+Cpt)\$(\w+)\$Method\.class$', name)
            if m:
                names.add((m.group(1), m.group(2)))
    for cpt, svc in sorted(names):
        cls = 'com.incall.apps.casdkmanager.methods.%s$%s$Method' % (cpt, svc)
        t = javap(cls, '-constants')
        for line in t.splitlines():
            m = re.search(r'String (\w+) = "(.*)";', line)
            if m:
                method_vals[svc + '|' + m.group(1)] = m.group(2)

    mapkey = {}
    t = javap('com.incall.apps.casdkmanager.constants.CtMapKey', '-constants')
    for line in t.splitlines():
        m = re.search(r'String (\w+) = "(.*)";', line)
        if m:
            mapkey[m.group(1)] = m.group(2)
    return control, method_vals, mapkey


def is_cjk(s):
    return bool(re.search(r'[\u4e00-\u9fff]', s))


def clean_label(t):
    t = t.strip(' :：，,。;；')
    t = re.sub(r'^(获取/监听|获取/设置|获取|设置|监听|读取|设置/获取)\s*', '', t).strip()
    if not t or t in BOILER or not is_cjk(t):
        return ''
    t = re.split(r'[，,。；;：:]', t)[0].strip()
    if len(t) > 24:
        t = t[:24]
    return t


def label_of(blocks, idx, same_text=''):
    # 同一段里 key 前面的中文就是标签，例如“获取/监听 音效播报偏移 key = ...”
    if same_text:
        left = same_text.split('key', 1)[0]
        lab = clean_label(left)
        if lab:
            return lab
    for j in range(idx - 1, max(-1, idx - 12), -1):
        b = blocks[j]
        if b.kind not in ('p', 'h'):
            continue
        lab = clean_label(b.text)
        if lab:
            return lab
    return ''


def section_of(blocks, idx):
    for j in range(idx - 1, max(-1, idx - 60), -1):
        b = blocks[j]
        if b.kind == 'h':
            t = b.text.strip()
            if t and is_cjk(t) and t not in BOILER:
                return t
    return ''


def desc_of(rows):
    best = ''
    for row in rows:
        low = [c.lower() for c in row]
        if 'value' in low or '取值' in low or '返回' in low:
            for c in reversed(row):
                if is_cjk(c) or len(c) > len(best):
                    best = c
                    break
    if not best:
        for row in rows:
            for c in row:
                if is_cjk(c) and len(c) > len(best):
                    best = c
    return best


def unit_of(desc):
    m = re.search(r'单位\s*[:：]\s*([^，,。；;）)\s]+)', desc)
    if m:
        return m.group(1)
    return ''


def parse_json_literal(s):
    s = s.strip()
    if not s:
        return None
    s = s.replace('\\"', '"')
    s = re.sub(r'([{,]\s*)([A-Za-z_]\w*)\s*:', r'\1"\2":', s)
    try:
        return json.loads(s)
    except Exception:
        return None


def literal_value(s):
    s = s.strip()
    if re.fullmatch(r'-?\d+', s):
        return int(s)
    if re.fullmatch(r'-?\d+\.\d+', s):
        return float(s)
    if s in ('true', 'false'):
        return s == 'true'
    m = re.fullmatch(r'"(.*)"', s)
    if m:
        return m.group(1)
    return None


def setter_label(blocks, idx, comment):
    if comment and len(comment) <= 40 and is_cjk(comment) \
            and not re.match(r'^(参数|注意|如|使用|返回|示例|map|json)', comment):
        lab = clean_label(comment)
        if lab:
            return lab
    for j in range(idx - 1, max(-1, idx - 10), -1):
        b = blocks[j]
        if b.kind == 'h':
            lab = clean_label(b.text)
            if lab:
                return lab
    for j in range(idx - 1, max(-1, idx - 6), -1):
        b = blocks[j]
        if b.kind == 'p':
            lab = clean_label(b.text)
            if lab:
                return lab
    return ''


def collect_params(blocks, idx):
    rows = []
    for k in range(idx + 1, min(idx + 7, len(blocks))):
        b = blocks[k]
        if b.kind == 'pre':
            break
        if b.kind == 'table':
            rows.extend(b.rows or [])
            if len(rows) >= 8:
                break
        elif b.kind == 'p' and 'key =' in b.text:
            break
    parts = []
    for r in rows:
        if r and not (len(r) >= 3 and r[0] in ('名称', 'key', '名称 ')):
            parts.append(' / '.join(x for x in r if x))
    return '；'.join(parts)[:300]


def parse_param_name(raw, mapkey):
    raw = raw.strip()
    m = re.match(r'^(?:CtMapKey\.)?([A-Za-z_]\w*)\s*(?:[（(]([^)）]*)[)）])?', raw)
    if not m:
        return raw, ''
    const = m.group(1)
    label = (m.group(2) or '').strip()
    if raw.startswith('CtMapKey.'):
        return mapkey.get(const, const), label
    return const, label


def norm_punct(s):
    return (s.replace('，', ',').replace('；', ';').replace('：', ':')
             .replace('（', '(').replace('）', ')')
             .replace('～', '~').replace('–', '-').replace('—', '-'))


def parse_range(desc):
    """从说明里找数值范围，如 0-100 百分比 / 0~127（单位：A） / -10~20。"""
    s = norm_punct(desc)
    # 空调温度这种 "17.5-LO ... 32.5-HI"
    lo = re.search(r'(-?\d+(?:\.\d+)?)\s*-\s*LO\b', s)
    hi = re.search(r'(-?\d+(?:\.\d+)?)\s*-\s*HI\b', s)
    if lo and hi:
        a = float(lo.group(1)); b = float(hi.group(1))
        if b > a:
            return a, b
    for m in re.finditer(r'(-?\d+(?:\.\d+)?)\s*(?:[-~]|到|至)\s*(-?\d+(?:\.\d+)?)', s):
        a = float(m.group(1)); b = float(m.group(2))
        if b > a and (b - a) <= 100000:
            return a, b
    return None


def _num(s):
    if re.fullmatch(r'0x[0-9a-fA-F]+', s):
        return int(s, 16)
    if re.fullmatch(r'-?\d+', s):
        return int(s)
    try:
        return float(s)
    except Exception:
        return None


def parse_options(desc, typ=''):
    """解析枚举说明，返回 [(值字符串, 标签)]；非枚举返回 []。"""
    s = norm_punct(desc)
    opts = []
    seen = set()

    def add(v, label):
        v = v.strip().strip('"\'“”')
        label = label.strip().strip('"\'“”、,;。 ')
        if not v or not label:
            return
        # 1-100 百分比 这类“范围”会被误拆，标签以数字开头就丢掉
        if re.match(r'^[\d.]+', label):
            return
        if v in seen:
            return
        seen.add(v)
        opts.append((v, label))

    def parse_clause(c):
        c = c.strip()
        if not c:
            return
        # 空格分隔的多组：0:关闭 1:开启
        parts = re.split(r'\s+(?=["“]?(?:0x[0-9a-fA-F]+|\d+(?:\.\d+)?)["”]?\s*[:=])', c)
        if len(parts) > 1:
            for p in parts:
                parse_clause(p)
            return
        # “值、标签” 还是 “值-标签、值-标签”？看 、 后面是否又出现 值+分隔符
        if '、' in c:
            after = c.split('、', 1)[1]
            if re.search(r'(?:^|、)\s*["“]?(?:0x[0-9a-fA-F]+|\d+(?:\.\d+)?)["”]?\s*(?:[:=\-]|、)', after):
                for p in c.split('、'):
                    parse_clause(p)
                return
        # 范围+冒号标签：1-8 : 风量档位1-8档
        mr = re.match(r'^\s*["“]?(\d+)\s*[-~]\s*(\d+)["”]?\s*[:=]\s*(.+)$', c)
        if mr:
            a, b = int(mr.group(1)), int(mr.group(2))
            lab = mr.group(3).strip()
            if 0 < b - a <= 12:
                base = re.sub(r'\d+.*$', '', lab).strip() or '档位'
                for v in range(a, b + 1):
                    add(str(v), '%s%d' % (base, v) if base else str(v))
                return
        # 值 + 分隔符(: = - 或 、) + 标签
        m = re.match(r'^\s*["“]?(["\']?)(0x[0-9a-fA-F]+|-?\d+(?:\.\d+)?)\1["”]?\s*'
                     r'(?:[:=]|[-]|、)\s*(.+)$', c)
        if m:
            add(m.group(2), m.group(3))
            return
        # 位掩码式：1只锁右前 2只锁左后 4只锁右后 ...（值后面跟中文标签）
        bitpairs = re.findall(
            r'(?:^|\s)(\d+)\s*([A-Za-z\u4e00-\u9fff].*?)(?=\s+\d+\s*[A-Za-z\u4e00-\u9fff]|$)', c)
        if len(bitpairs) >= 2 and all(len(lab.strip()) >= 2 for _, lab in bitpairs):
            for v, lab in bitpairs:
                add(v, lab.strip())
            return
        # 0关 / 1开 / 51开 这种没有分隔符的（可能连写）
        KW_ALT = r'关闭|开启|关|开|锁定|解锁|锁|停止|暂停|启用|禁用|有效|无效|成功|失败'
        KW = '(?:' + KW_ALT + ')'
        m = re.fullmatch(r'\s*["“]?(0x[0-9a-fA-F]+|\d+)["”]?\s*' + KW + r'\s*', c)
        if m:
            mm = re.match(r'\s*["“]?(0x[0-9a-fA-F]+|\d+)["”]?\s*(' + KW_ALT + r')', c)
            if mm:
                add(mm.group(1), mm.group(2))
            return
        pairs = re.findall(r'["“]?(0x[0-9a-fA-F]+|\d+)["”]?\s*(' + KW_ALT + r')', c)
        if len(pairs) >= 2:
            for v, lab in pairs:
                add(v, lab)
            return
        # 最后一个：空格分隔 "1 吹脸"
        m = re.match(r'^\s*["“]?(0x[0-9a-fA-F]+|\d+)["”]?\s+([^\d\s].+)$', c)
        if m:
            add(m.group(1), m.group(2))

    for c in re.split(r'[,;\n。]+', s):
        parse_clause(c)

    if len(opts) < 2:
        return []
    return opts


def extract_unit(desc):
    s = norm_punct(desc)
    if '百分比' in s or '%' in s:
        return '%'
    if '摄氏度' in s or '℃' in s:
        return '℃'
    m = re.search(r'单位\s*(?:是|为)?\s*:?\s*([A-Za-z%℃/]+)', s)
    if m:
        return m.group(1)
    m = re.search(r'\(\s*([A-Za-z%℃/]{1,6})\s*\)\s*$', s)
    if m:
        return m.group(1)
    return ''


def build_param(row, mapkey, example):
    cells = [c.strip() for c in row if c is not None and c.strip() != '']
    if len(cells) < 2:
        return None
    if cells[0] in ('名称', 'key', '参数', '参数名', '字段', '字段名', '值') or cells[0].startswith('参数'):
        return None
    if len(cells) >= 4 and (cells[1].lower() in ('类型',) or '类型' in cells[1]):
        return None
    name, typ, desc, req = cells[0], '', '', ''
    if len(cells) >= 4:
        typ, desc, req = cells[1], cells[2], cells[3]
    elif len(cells) == 3:
        typ, desc = cells[1], cells[2]
    elif len(cells) == 2:
        # [name, desc] 或 [name, type]
        if re.fullmatch(r'(int|float|double|String|boolean|bool|int\[\]|json|jsonString|long)', cells[1], re.I):
            typ = cells[1]
        else:
            desc = cells[1]
    key, label = parse_param_name(name, mapkey)
    if not key or key in ('名称', '参数名'):
        return None
    tl = typ.lower()
    if tl in ('int', 'integer', 'long'):
        ptype = 'int'
    elif tl in ('double', 'float', 'number'):
        ptype = 'number'
    elif tl in ('boolean', 'bool'):
        ptype = 'bool'
    elif tl in ('string', 'str') or not tl:
        ptype = 'string'
    else:
        ptype = 'json'
    opts = parse_options(desc, ptype)
    rng = parse_range(desc)
    kind = 'text'
    if ptype == 'bool':
        kind = 'bool'
        if not opts:
            opts = [('true', '开'), ('false', '关')]
    elif ptype == 'number' and rng and not (opts and len(opts) > 6):
        # 温度这类：有范围就滑动条，忽略“1:加 2:减”那类附带说明
        opts = []
        kind = 'slider'
    elif opts:
        # 整数 + 范围 + 其他枚举（如风量 1-8 + 9加/10减）：把范围展开成选项
        if ptype == 'int' and rng and 0 < rng[1] - rng[0] <= 12 and len(opts) < 12:
            have = set(o[0] for o in opts)
            extra = []
            for v in range(int(rng[0]), int(rng[1]) + 1):
                if str(v) not in have:
                    extra.append((str(v), '档位%d' % v))
            opts = extra + opts
        kind = 'options'
    elif rng and ptype in ('int', 'number'):
        kind = 'slider'
    elif ptype in ('int', 'number'):
        kind = 'number'
    elif ptype == 'json':
        kind = 'json'
    out = {
        'key': key,
        'label': label or key,
        'type': ptype,
        'desc': desc[:180],
        'kind': kind,
        'required': ('必' in req) or (not req and False),
    }
    if opts:
        out['options'] = [[v, l] for v, l in opts]
    if rng:
        out['min'] = rng[0]
        out['max'] = rng[1]
        if kind == 'slider':
            if ptype == 'int':
                out['step'] = 1
            else:
                span = rng[1] - rng[0]
                out['step'] = 0.5 if span <= 60 else 1
    unit = extract_unit(desc)
    if unit:
        out['unit'] = unit
    if isinstance(example, dict) and key in example:
        out['example'] = example[key]
    elif opts:
        ev = _num(opts[0][0])
        out['example'] = ev if ev is not None else opts[0][0]
    elif rng:
        ev = rng[0]
        out['example'] = int(ev) if ptype == 'int' else ev
    return out


def attach_params(keys, sets, blocks, mapkey):
    """给每个控制方法补参数表，并把控制方法与它后面的可读 key 对上。"""
    for i, s in enumerate(sets):
        bi = s.get('_bi', 0)
        next_set_bi = sets[i + 1].get('_bi', 10 ** 9) if i + 1 < len(sets) else 10 ** 9
        # 本控制方法到它的第一个 key（或下一个控制方法）之间的表就是入参表
        key_blocks = [k.get('_bi', 10 ** 9) for k in keys
                      if bi < k.get('_bi', -1) < next_set_bi]
        end_bi = min(key_blocks) if key_blocks else next_set_bi
        rows = []
        for b in blocks[bi + 1:end_bi]:
            if b.kind in ('p', 'h') and ('返回' in b.text or '获取/监听' in b.text):
                break
            if b.kind == 'table' and b.rows:
                rows.extend(b.rows)
        try:
            example = json.loads(s.get('json') or '{}')
        except Exception:
            example = {}
        params = []
        seen = set()
        for r in rows:
            p = build_param(r, mapkey, example if isinstance(example, dict) else {})
            if p and p['key'] not in seen:
                # 文档里 CtMapKey.STR_FUNC_KEY 是服务端自动补的，示例 JSON 没有它就不放表单
                if p['key'] == 'funcKey' and not (isinstance(example, dict) and 'funcKey' in example):
                    continue
                seen.add(p['key'])
                params.append(p)
        if not params and isinstance(example, dict) and 0 < len(example) <= 6:
            for k, v in example.items():
                if isinstance(v, (dict, list)):
                    continue
                if isinstance(v, bool):
                    pt, kind = 'bool', 'bool'
                elif isinstance(v, int):
                    pt, kind = 'int', 'number'
                elif isinstance(v, float):
                    pt, kind = 'number', 'number'
                else:
                    pt, kind = 'string', 'text'
                params.append({'key': k, 'label': k, 'type': pt, 'desc': '',
                               'kind': kind, 'required': False, 'example': v})
        s['params'] = params
        s['params_text'] = '；'.join(
            ' / '.join(x for x in r if x)
            for r in rows if r and r[0] not in ('名称', 'key', '值'))[:400]
        # 复杂嵌套表（int[] 数组、下标/位数这类）不做表单，回退 JSON 方式
        bad = any(p['key'].isdigit() or p['key'] in ('下标', '位数') for p in params)
        if bad or len(params) > 8 or (params and all(p.get('type') == 'json' for p in params)):
            params = []
            s['params'] = params
        # key 关联：控制方法后面的第一批 key（异常/故障类状态 key 不作为控制入口）
        ks = [k for k in keys
              if bi < k.get('_bi', -1) < next_set_bi
              and not any(w in k.get('label', '') for w in ('异常', '错误', '故障', '报警'))]
        mapped = []
        n = len(params)
        if n == 0:
            if ks:
                ks[0]['set'] = i
                ks[0]['param'] = -1
                mapped.append(ks[0]['k'])
        elif n == 1:
            if ks:
                ks[0]['set'] = i
                ks[0]['param'] = 0
                params[0]['key_name'] = ks[0]['k']
                mapped.append(ks[0]['k'])
        elif len(ks) == n:
            for j, k in enumerate(ks):
                k['set'] = i
                k['param'] = j
                params[j]['key_name'] = k['k']
                mapped.append(k['k'])
        elif n < len(ks):
            for j in range(n):
                k = ks[j]
                k['set'] = i
                k['param'] = j
                params[j]['key_name'] = k['k']
                mapped.append(k['k'])
        else:
            # 参数比 key 多（比如风口 7 个参数只有 4 个 key）：只按标签匹配，不硬凑
            taken = set()
            for j, p in enumerate(params):
                best = None
                for k in ks:
                    if k['k'] in taken:
                        continue
                    if p['label'] and p['label'] in k['label']:
                        best = k
                        break
                if best is not None:
                    taken.add(best['k'])
                    best['set'] = i
                    best['param'] = j
                    p['key_name'] = best['k']
                    mapped.append(best['k'])
        s['keys'] = mapped

        # 参数表没写说明时，用对应 key 的返回值说明补全范围/枚举
        for j, k in enumerate(ks):
            ki = k.get('param')
            if ki is None or ki < 0 or ki >= len(params):
                continue
            p = params[ki]
            if p.get('options') or p.get('min') is not None:
                continue
            if p.get('kind') not in ('number', 'text'):
                continue
            kd = k.get('desc', '')
            if not kd:
                continue
            o = parse_options(kd, p.get('type', ''))
            if o:
                p['options'] = [[a, b] for a, b in o]
                p['kind'] = 'options'
                continue
            r = parse_range(kd)
            if r and p.get('type') in ('int', 'number'):
                p['min'], p['max'] = r
                p['kind'] = 'slider'
                p['step'] = 1 if p.get('type') == 'int' else (0.5 if r[1] - r[0] <= 60 else 1)
            u = extract_unit(kd)
            if u and not p.get('unit'):
                p['unit'] = u


def build_setters(blocks, control, method_vals, mapkey):
    sets = []
    for bi, b in enumerate(blocks):
        if b.kind != 'pre':
            continue
        code = b.text
        for m in CALL_RE.finditer(code):
            control_name = m.group(1)
            start = m.end() - 1
            depth = 0
            end = -1
            for p in range(start, len(code)):
                ch = code[p]
                if ch == '(':
                    depth += 1
                elif ch == ')':
                    depth -= 1
                    if depth == 0:
                        end = p
                        break
            if end < 0:
                continue
            arg_text = code[start + 1:end]
            args = []
            d = 0
            cur = ''
            for ch in arg_text:
                if ch == '(':
                    d += 1
                elif ch == ')':
                    d -= 1
                if ch == ',' and d == 0:
                    args.append(cur)
                    cur = ''
                else:
                    cur += ch
            args.append(cur)
            if len(args) < 2:
                continue
            mm = re.search(r'Method\s*\.\s*(\w+)', args[0])
            if not mm:
                continue
            const = mm.group(1)
            cls = re.search(r'Ct\w*Cpt\s*\.\s*(\w+)\s*\.\s*Method', args[0])
            svc_cls = cls.group(1) if cls else ''
            method = method_vals.get(svc_cls + '|' + const) or const.lower()

            # 网关里 get/is/query 这类是查询接口，不是控制接口；先不放进“设置”列表
            if method.startswith(('get', 'is', 'query', 'has', 'fetch', 'list', 'read')):
                continue

            info = control.get(control_name)
            if not info:
                continue

            # 用同一段代码里、本次调用之前的 map.put 还原示例 JSON
            before = code[:m.start()]
            puts = list(MAP_PUT_RE.finditer(before))
            data = {}
            for pm in puts:
                val = literal_value(pm.group(2))
                if val is not None:
                    data[mapkey.get(pm.group(1), pm.group(1))] = val
            json_text = json.dumps(data, ensure_ascii=False, separators=(',', ':')) if data else ''

            if not json_text:
                for k in range(bi + 1, min(bi + 6, len(blocks))):
                    nb = blocks[k]
                    if nb.kind not in ('p', 'pre'):
                        continue
                    for lit in JSON_LIT_RE.findall(nb.text):
                        val = parse_json_literal(lit)
                        if isinstance(val, dict):
                            json_text = json.dumps(val, ensure_ascii=False, separators=(',', ':'))
                            break
                    if json_text:
                        break
            if '+value+' in json_text or 'value+' in json_text:
                json_text = ''

            comment = ''
            lines = before.split('\n')
            for line in reversed(lines[-4:]):
                cm = re.search(r'//\s*(.+)', line)
                if cm and is_cjk(cm.group(1)):
                    comment = cm.group(1).strip()
                    break
            label = setter_label(blocks, bi, comment) or (svc_cls + ' / ' + method)
            key = control_name + '|' + method
            if any(s['k'] == key for s in sets):
                for s in sets:
                    if s['k'] == key and not s.get('json') and json_text:
                        s['json'] = json_text
                continue

            sets.append({
                'k': key,
                'label': label,
                'control': control_name,
                'module': info['module'],
                'service': info['service'],
                'method': method,
                'json': json_text,
                '_bi': bi,
            })
    return sets


def main():
    data = json.load(open(DOCS, encoding='utf-8'))
    docs = {d['title']: d for d in data['docs']}
    control, method_vals, mapkey = parse_aar(AAR)
    print('control methods: %d, method constants: %d, map keys: %d'
          % (len(control), len(method_vals), len(mapkey)))

    modules = []
    total_keys = total_sets = 0
    for mod_name in MODULE_ORDER:
        svc_names = DOC_ORDER.get(mod_name, [])
        services = []
        for svc_name in svc_names:
            doc = docs.get(svc_name)
            if not doc:
                continue
            blocks = parse_blocks(doc['html'])
            keys = []
            seen = set()
            pending = None
            rows = []

            def flush():
                nonlocal pending, rows
                if pending is None:
                    return
                desc = desc_of(rows)
                pending['desc'] = desc[:300]
                pending['unit'] = unit_of(desc)
                rows = []
                pending = None

            for bi, b in enumerate(blocks):
                if b.kind in ('p', 'h'):
                    km = KEY_RE.search(b.text)
                    if km:
                        flush()
                        k = re.sub(r'\s+', '', km.group(1))
                        if k in seen:
                            continue
                        seen.add(k)
                        pending = {
                            'k': k,
                            'label': label_of(blocks, bi, b.text) or k.split('.')[-2] + '.' + k.split('.')[-1],
                            'section': section_of(blocks, bi),
                            'desc': '',
                            'unit': '',
                            '_bi': bi,
                            '_got_table': False,
                        }
                        keys.append(pending)
                elif b.kind == 'table' and pending is not None and not pending.get('_got_table'):
                    rows.extend(b.rows or [])
                    pending['_got_table'] = True
            flush()

            sets = build_setters(blocks, control, method_vals, mapkey)
            attach_params(keys, sets, blocks, mapkey)
            for k in keys:
                k.pop('_bi', None)
                k.pop('_got_table', None)
            for s in sets:
                s.pop('_bi', None)
            summary = ''
            for b in blocks:
                if b.kind not in ('p', 'h') or not b.text or 'key =' in b.text:
                    continue
                t = b.text.strip()
                if t in BOILER or t.startswith('CaSdkManager') or 'map.put' in t:
                    continue
                if is_cjk(t) and len(t) >= 8:
                    summary += ('；' if summary else '') + t
                    if len(summary) >= 160:
                        break
            total_keys += len(keys)
            total_sets += len(sets)
            services.append({'name': svc_name, 'summary': summary[:220], 'keys': keys, 'sets': sets})
            print('  %-10s keys=%-3d sets=%-3d' % (svc_name, len(keys), len(sets)))
        modules.append({'name': mod_name, 'services': services})

    model = {
        'version': 2,
        'source': 'changan-docs-all.json',
        'modules': modules,
    }
    with open(OUT, 'w', encoding='utf-8') as f:
        json.dump(model, f, ensure_ascii=False, separators=(',', ':'))
    print('saved %s  %.1f KB  keys=%d sets=%d'
          % (OUT, os.path.getsize(OUT) / 1024.0, total_keys, total_sets))


if __name__ == '__main__':
    main()
