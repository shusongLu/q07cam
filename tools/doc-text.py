import json, html, re, sys, os

d = json.load(open('recon/changan-docs-all.json', encoding='utf-8'))
title = sys.argv[1]
doc = [x for x in d['docs'] if x['title'] == title][0]
t = html.unescape(re.sub('<[^>]+>', '\n', doc['html']))
t = re.sub(r'\n\s*\n+', '\n', t)
out = os.path.join(os.environ['TEMP'], 'doc-%s.txt' % title)
open(out, 'w', encoding='utf-8').write(t)
print(out, len(t))
