#!/usr/bin/env python3
"""Resolve transitive deps of io.github.tim06 openvpn libs from google()/mavenCentral(), download aar/jar to libs-full/."""
import os, re, sys, urllib.request, xml.etree.ElementTree as ET
from collections import deque

NS = {'m': 'http://maven.apache.org/POM/4.0.0'}
REPOS = ['https://dl.google.com/dl/android/maven2', 'https://repo1.maven.org/maven2']
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'libs-full')
os.makedirs(OUT, exist_ok=True)

def fetch(url):
    req = urllib.request.Request(url, headers={'User-Agent': 'Mozilla/5.0'})
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.read()

def path(g, a, v):
    return f"{g.replace('.', '/')}/{a}/{v}/{a}-{v}"

def get_pom(g, a, v):
    for repo in REPOS:
        try:
            return fetch(f"{repo}/{path(g,a,v)}.pom")
        except Exception:
            continue
    return None

def text(el, tag):
    e = el.find(f'm:{tag}', NS)
    return e.text.strip() if e is not None and e.text else None

seen = {}   # (g,a) -> version (first wins, nearest)
queue = deque([
    ('io.github.tim06', 'openvpn', '1.1.3'),
    ('io.github.tim06', 'basevpnprotocols', '1.1.0'),
    ('io.github.tim06', 'vpnprotocolsnotification', '1.1.0'),
    ('androidx.lifecycle', 'lifecycle-runtime-android', '2.8.2'),
    ('org.jetbrains.kotlinx', 'kotlinx-coroutines-android', '1.7.3'),
])
artifacts = []
while queue:
    g, a, v = queue.popleft()
    v = v.strip('[]()')
    def vk(x):
        return [int(p) if p.isdigit() else 0 for p in re.split(r'[.-]', x)]
    if (g, a) in seen and vk(seen[(g, a)]) >= vk(v):
        continue
    seen[(g, a)] = v
    pom_bytes = get_pom(g, a, v)
    if pom_bytes is None:
        print('POM MISS', g, a, v); continue
    root = ET.fromstring(pom_bytes)
    props = {}
    pel = root.find('m:properties', NS)
    if pel is not None:
        for c in pel:
            props[c.tag.split('}')[1]] = (c.text or '').strip()
    props.update({'project.version': v, 'pom.version': v, 'project.groupId': g})
    packaging = text(root, 'packaging') or 'jar'
    artifacts.append((g, a, v, packaging))
    # dependencyManagement for version-less deps
    dm = {}
    dmel = root.find('m:dependencyManagement/m:dependencies', NS)
    if dmel is not None:
        for d in dmel.findall('m:dependency', NS):
            dm[(text(d, 'groupId'), text(d, 'artifactId'))] = text(d, 'version')
    deps = root.find('m:dependencies', NS)
    if deps is None:
        continue
    for d in deps.findall('m:dependency', NS):
        scope = text(d, 'scope') or 'compile'
        if scope in ('test', 'provided', 'system'):
            continue
        if (text(d, 'optional') or '') == 'true':
            continue
        dg, da, dv = text(d, 'groupId'), text(d, 'artifactId'), text(d, 'version')
        if dv is None:
            dv = dm.get((dg, da))
        if not dg or not da or not dv:
            continue
        for k, val in props.items():
            dv = dv.replace('${' + k + '}', val)
        if '${' in dv:
            print('UNRESOLVED VERSION', dg, da, dv); continue
        # exclusions ignored (none critical expected); type aar/jar both fine
        queue.append((dg, da, dv))

print(f'{len(artifacts)} artifacts')
for g, a, v, packaging in artifacts:
    ext = 'aar' if packaging == 'aar' else 'jar'
    dest = os.path.join(OUT, f'{a}-{v}.{ext}')
    if os.path.exists(dest) and os.path.getsize(dest) > 0:
        print('have', dest); continue
    ok = False
    for repo in REPOS:
        try:
            data = fetch(f"{repo}/{path(g,a,v)}.{ext}")
            open(dest, 'wb').write(data); ok = True
            print('got ', a, v, ext, len(data)); break
        except Exception as e:
            last = e
    if not ok:
        # try other ext
        ext2 = 'jar' if ext == 'aar' else 'aar'
        for repo in REPOS:
            try:
                data = fetch(f"{repo}/{path(g,a,v)}.{ext2}")
                open(os.path.join(OUT, f'{a}-{v}.{ext2}'), 'wb').write(data); ok = True
                print('got ', a, v, ext2, len(data)); break
            except Exception:
                pass
    if not ok:
        print('FAIL', g, a, v, packaging)
