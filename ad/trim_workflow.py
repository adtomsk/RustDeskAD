#!/usr/bin/env python3
"""RustDeskAD: урезать upstream .github/workflows/flutter-build.yml до наших сборок.

Решение владельца 06.12.2026: только Android (arm64, armv7 — приставки и телефоны) и Windows x64;
Linux, macOS, iOS, web, Windows ARM, sciter не собираем. Работает по тексту (YAML не
переформатируется): задания верхнего уровня — строки вида «  имя:» внутри jobs:, элементы
матрицы — блоки «- {» … «}». Неизвестная структура → ошибка (STOP), а не тихая порча.
"""
import re
import sys
from pathlib import Path

KEEP_JOBS = ('validate-update-metadata-keys', 'generate-bridge', 'build-RustDeskTempTopMostWindow',
             'build-for-windows-flutter', 'build-rustdesk-android')
# элементы матрицы, которые убрать: (задание, подстрока внутри блока)
DROP_MATRIX = (('build-RustDeskTempTopMostWindow', 'windows-11-arm'),
               ('build-for-windows-flutter', 'aarch64-pc-windows-msvc'),
               ('build-rustdesk-android', 'x86_64-linux-android'))

JOB_RE = re.compile(r'^  ([A-Za-z0-9_-]+):\s*$')


class TrimError(Exception):
    pass


def split_jobs(lines):
    try:
        start = lines.index('jobs:\n') + 1
    except ValueError:
        raise TrimError('нет строки jobs:')
    head, jobs, cur = lines[:start], [], None
    for ln in lines[start:]:
        m = JOB_RE.match(ln)
        if m:
            cur = [m.group(1), [ln]]
            jobs.append(cur)
        elif cur is None:
            head.append(ln)
        else:
            cur[1].append(ln)
    return head, jobs


def drop_matrix_entry(body, marker, job):
    out, i, dropped = [], 0, 0
    while i < len(body):
        ln = body[i]
        if re.match(r'^\s+- \{\s*$', ln):
            j = i
            while j < len(body) and not re.match(r'^\s+\}\s*$', body[j]):
                j += 1
            if j == len(body):
                raise TrimError(f'{job}: незакрытый элемент матрицы')
            block = body[i:j + 1]
            if any(marker in b for b in block):
                dropped += 1
            else:
                out.extend(block)
            i = j + 1
            continue
        out.append(ln)
        i += 1
    if dropped != 1:
        raise TrimError(f'{job}: элемент матрицы с {marker!r} найден {dropped} раз (ожидался 1)')
    return out


def trim(text):
    lines = text.splitlines(keepends=True)
    head, jobs = split_jobs(lines)
    names = [n for n, _ in jobs]
    missing = [k for k in KEEP_JOBS if k not in names]
    if missing:
        raise TrimError(f'нет заданий: {missing}')
    kept = {n: b for n, b in jobs if n in KEEP_JOBS}
    for job, marker in DROP_MATRIX:
        kept[job] = drop_matrix_entry(kept[job], marker, job)
    out = head[:]
    for n in names:
        if n in kept:
            out.extend(kept[n])
    res = ''.join(out)
    # needs: только на оставшиеся задания
    for m in re.finditer(r'needs:\s*\[([^\]]*)\]', res):
        for dep in (d.strip() for d in m.group(1).split(',')):
            if dep and dep not in KEEP_JOBS:
                raise TrimError(f'оставшееся задание зависит от удалённого: {dep}')
    return res, [n for n in names if n not in KEEP_JOBS]


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    path = Path(argv[0] if argv else '.github/workflows/flutter-build.yml')
    try:
        res, removed = trim(path.read_text(encoding='utf-8'))
    except TrimError as e:
        print(f'STOP: {e}', file=sys.stderr)
        return 2
    path.write_text(res, encoding='utf-8', newline='\n')
    print(f'оставлено: {", ".join(KEEP_JOBS)}; удалено заданий: {len(removed)}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
