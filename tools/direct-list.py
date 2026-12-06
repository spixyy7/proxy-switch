#!/usr/bin/env python3
"""Writes app/src/main/assets/direct-cn.txt from the list "cn" of v2fly/domain-list-community.

    git clone --depth 1 https://github.com/v2fly/domain-list-community
    python tools/direct-list.py domain-list-community

The source format is the one that repository's README describes: a line is a domain (a name and everything under
it), `full:` a single name, `keyword:` or `regexp:` (neither is kept here: a suffix list cannot hold them), or
`include:other-list`, optionally filtered with `@attr` (only rules that carry it) and `@-attr` (only rules that do
not). `#` starts a comment, `@attr` after a rule tags it, `&list` after a rule also puts it into that list.

In the output a plain line is a name with everything under it and a line that starts with `=` is one name only.
A name already covered by a shorter one in the list is left out.
"""
import os
import subprocess
import sys


def parse(data, name, seen):
    """The rules of one list as (kind, value, attrs), includes resolved."""
    if name in seen:
        return []
    seen = seen | {name}
    rules = []
    with open(os.path.join(data, name), encoding='utf-8') as f:
        for raw in f:
            line = raw.split('#', 1)[0].strip()
            if not line:
                continue
            parts = line.split()
            head, tags = parts[0], parts[1:]
            attrs = {t[1:] for t in tags if t.startswith('@')}
            if head.startswith('include:'):
                want = {a for a in attrs if not a.startswith('-')}
                bar = {a[1:] for a in attrs if a.startswith('-')}
                for kind, value, has in parse(data, head[len('include:'):], seen):
                    if want <= has and not (bar & has):
                        rules.append((kind, value, has))
                continue
            kind, _, value = head.partition(':')
            if not value:
                kind, value = 'domain', kind
            rules.append((kind, value.lower(), attrs))
    return rules


def affiliated(data, target):
    """Rules that other lists put into `target` with `&target`."""
    rules = []
    for name in sorted(os.listdir(data)):
        with open(os.path.join(data, name), encoding='utf-8') as f:
            for raw in f:
                line = raw.split('#', 1)[0].strip()
                parts = line.split()
                if len(parts) > 1 and ('&' + target) in parts[1:] and not parts[0].startswith('include:'):
                    kind, _, value = parts[0].partition(':')
                    if not value:
                        kind, value = 'domain', kind
                    rules.append((kind, value.lower(), {t[1:] for t in parts[1:] if t.startswith('@')}))
    return rules


def main():
    repo = sys.argv[1]
    data = os.path.join(repo, 'data')
    out = sys.argv[2] if len(sys.argv) > 2 else os.path.join(os.path.dirname(__file__), '..', 'app', 'src', 'main', 'assets', 'direct-cn.txt')
    rules = parse(data, 'cn', frozenset()) + affiliated(data, 'cn') + affiliated(data, 'geolocation-cn')
    suffixes = {v for k, v, _ in rules if k == 'domain'}
    fulls = {v for k, v, _ in rules if k == 'full'}
    dropped = sum(1 for k, _, _ in rules if k not in ('domain', 'full'))

    def covered(name, itself):
        labels = name.split('.')
        return any('.'.join(labels[i:]) in suffixes for i in range(0 if itself else 1, len(labels)))

    suffixes_kept = sorted(s for s in suffixes if not covered(s, False))
    fulls_kept = sorted(f for f in fulls if not covered(f, True))
    commit = subprocess.run(['git', '-C', repo, 'log', '-1', '--format=%h %cs'], capture_output=True, text=True).stdout.strip()
    with open(out, 'w', encoding='utf-8', newline='\n') as f:
        f.write('# Names that are served from mainland China: the list "cn" of v2fly/domain-list-community (MIT),\n')
        f.write('# commit %s, written by tools/direct-list.py. A plain line is a name and everything under it,\n' % commit)
        f.write('# a line that starts with = is that one name only.\n')
        for s in suffixes_kept:
            f.write(s + '\n')
        for x in fulls_kept:
            f.write('=' + x + '\n')
    print('rules read %d | kept: %d names with everything under them, %d single names | left out: %d keyword/regexp rules, %d covered by a shorter name' % (
        len(rules), len(suffixes_kept), len(fulls_kept), dropped, len(suffixes) - len(suffixes_kept) + len(fulls) - len(fulls_kept)))


if __name__ == '__main__':
    main()
