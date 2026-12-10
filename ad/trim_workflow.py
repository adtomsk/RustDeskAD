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
TAG_RE = re.compile(r'^(\s+)tag_name: \$\{\{ env\.TAG_NAME \}\}\s*$')
PIN = 'target_commitish: ${{ github.sha }}'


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


def pin_release_commit(text):
    """#57: тег выпуска — на собранный коммит ветки ad, а не на голову ветки по умолчанию (master).

    После каждой строки «tag_name: ${{ env.TAG_NAME }}» шага softprops/action-gh-release вставляет
    «target_commitish: ${{ github.sha }}» с тем же отступом. Повторный запуск ничего не меняет.
    """
    lines = text.splitlines(keepends=True)
    out, found = [], 0
    for i, ln in enumerate(lines):
        out.append(ln)
        m = TAG_RE.match(ln)
        if m:
            found += 1
            nxt = lines[i + 1] if i + 1 < len(lines) else ''
            if nxt.strip() != PIN:
                out.append(f'{m.group(1)}{PIN}\n')
    if not found:
        raise TrimError('нет шагов выпуска с tag_name: ${{ env.TAG_NAME }}')
    return ''.join(out)


RELEASE_USES_RE = re.compile(r'^\s+uses: softprops/action-gh-release@')
STEP_RE = re.compile(r'^(\s+)- name: ')
IF_RE = re.compile(r'^(\s+)if: (.*?)\s*$')
GATE = "env.AD_RELEASE != 'no'"


def gate_releases(text):
    """Тестовая сборка без выпуска (10.12.2026, переход на 1.5.5): Obtainium на приставках берёт любой
    выпуск форка, включая предварительные, поэтому при AD_RELEASE=no шаги softprops/action-gh-release
    пропускаются (файлы сборки остаются в Actions). Условие добавляется к «if:» шага или вставляется перед
    «uses:». Повторный запуск ничего не меняет; нет шагов выпуска — STOP.
    """
    lines = text.splitlines(keepends=True)
    starts = [i for i, ln in enumerate(lines) if STEP_RE.match(ln)] + [len(lines)]
    found = 0
    for a, b in zip(reversed(starts[:-1]), reversed(starts[1:])):
        step = lines[a:b]
        u = next((k for k, ln in enumerate(step) if RELEASE_USES_RE.match(ln)), None)
        if u is None:
            continue
        found += 1
        k = next((k for k, ln in enumerate(step) if IF_RE.match(ln)), None)
        if k is None:
            indent = re.match(r'^(\s+)', step[u]).group(1)
            step.insert(u, f'{indent}if: {GATE}\n')
        else:
            m = IF_RE.match(step[k])
            if GATE not in m.group(2):
                step[k] = f'{m.group(1)}if: ({m.group(2)}) && {GATE}\n'
        lines[a:b] = step
    if not found:
        raise TrimError('нет шагов softprops/action-gh-release')
    return ''.join(lines)


UNZIP_STEP_NAME = 'Provide unzip for flutter-action'
FLUTTER_INSTALL_WIN = '      - name: Install flutter\n        id: flutter\n'
# Шаг из upstream (ветки e2e rustdesk, декабрь 2026; в выпуске 1.5.5 его ещё нет): в части образов
# windows-2022 нет unzip, subosito/flutter-action «успешно» ничего не ставит за ~9 с, и следующий шаг
# «Replace engine with rustdesk custom flutter engine» падает за 2 с (сборки ad-next №13, №14).
UNZIP_STEP = '''      - name: Provide unzip for flutter-action
        # RustDeskAD: copied from upstream - some windows-2022 images lack unzip, which fails flutter-action's setup.sh.
        shell: bash
        run: |
          if command -v unzip >/dev/null; then exit 0; fi
          mkdir -p "$RUNNER_TEMP/unzip-shim"
          cat > "$RUNNER_TEMP/unzip-shim/unzip" <<'SHIM'
          #!/usr/bin/env bash
          dest=.; zip=
          while [ $# -gt 0 ]; do
            case "$1" in
              -d) dest=$2; shift 2 ;;
              -*) shift ;;
              *) zip=$1; shift ;;
            esac
          done
          exec 7z x -y "-o$dest" "$zip" >/dev/null
          SHIM
          chmod +x "$RUNNER_TEMP/unzip-shim/unzip"
          echo "$RUNNER_TEMP/unzip-shim" >> "$GITHUB_PATH"

'''


def unzip_shim(text):
    """Перед установкой Flutter в задании Windows — заглушка unzip через 7z (как в upstream). Шаг уже есть
    (наш или upstream) — без изменений; нет якоря «Install flutter / id: flutter» — STOP."""
    if UNZIP_STEP_NAME in text:
        return text
    if text.count(FLUTTER_INSTALL_WIN) != 1:
        raise TrimError('нет единственного шага Install flutter (id: flutter) задания Windows')
    return text.replace(FLUTTER_INSTALL_WIN, UNZIP_STEP + FLUTTER_INSTALL_WIN)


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
    return unzip_shim(gate_releases(pin_release_commit(res))), [n for n in names if n not in KEEP_JOBS]


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    pin_only = '--pin' in argv  # уже урезанный файл форка: закрепить коммит выпуска и условие AD_RELEASE
    argv = [a for a in argv if a != '--pin']
    path = Path(argv[0] if argv else '.github/workflows/flutter-build.yml')
    try:
        if pin_only:
            path.write_text(unzip_shim(gate_releases(pin_release_commit(path.read_text(encoding='utf-8')))),
                            encoding='utf-8', newline='\n')
            print('выпуск закреплён на github.sha; шаги выпуска пропускаются при AD_RELEASE=no; unzip для Windows')
            return 0
        res, removed = trim(path.read_text(encoding='utf-8'))
    except TrimError as e:
        print(f'STOP: {e}', file=sys.stderr)
        return 2
    path.write_text(res, encoding='utf-8', newline='\n')
    print(f'оставлено: {", ".join(KEEP_JOBS)}; удалено заданий: {len(removed)}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
