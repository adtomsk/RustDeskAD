#!/usr/bin/env python3
"""RustDeskAD: наложить наши настройки и значки на исходники RustDesk (корень checkout = cwd или --root).

Решения владельца 06.12.2026 (PR-40, #57): сервер rdid.3dkv.ru и наш публичный ключ вшиты,
API https://rd.3dkv.ru, логин НЕ вшивается; своё имя пакета Android и название RustDeskAD;
значки владельца (ad/assets) поверх стандартных при каждой сборке; баннер и запуск на Android TV.

Каждая замена проверяет, что исходный текст найден ровно один раз: если upstream изменил
код — ошибка (STOP), а не тихий пропуск. Повторный запуск безопасен (уже применённое пропускается).
Секретов не содержит: публичный ключ сервера — открытые данные.
"""
import argparse
import shutil
import sys
from pathlib import Path

ID_SERVER = 'rdid.3dkv.ru'
PUB_KEY = 'Uq4QRONrgl3tgMWx18RC6U3W+2TWoQqdvrfPyngDJnU='
API_SERVER = 'https://rd.3dkv.ru'
APP_LABEL = 'RustDeskAD'
APPLICATION_ID = 'ru.adtomsk.rustdeskad'

INPUT_SERVICE = 'flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/InputService.kt'
DPAD_FUNC = '''    // RustDeskAD (PR-40): Android TV без сенсора — стрелки и Enter с клавиатуры управляющей стороны
    // передаются как кнопки пульта через GLOBAL_ACTION_DPAD_* (API 33+). Enter = «ОК».
    private fun tryHandleDpadKeyEvent(keyEvent: KeyEvent): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val code = if (keyEvent.hasControlKey()) when (keyEvent.getControlKey()) {
            hbb.MessageOuterClass.ControlKey.UpArrow -> KeyEventAndroid.KEYCODE_DPAD_UP
            hbb.MessageOuterClass.ControlKey.DownArrow -> KeyEventAndroid.KEYCODE_DPAD_DOWN
            hbb.MessageOuterClass.ControlKey.LeftArrow -> KeyEventAndroid.KEYCODE_DPAD_LEFT
            hbb.MessageOuterClass.ControlKey.RightArrow -> KeyEventAndroid.KEYCODE_DPAD_RIGHT
            hbb.MessageOuterClass.ControlKey.Return -> KeyEventAndroid.KEYCODE_ENTER
            else -> 0
        } else KeyEventConverter.toAndroidKeyEvent(keyEvent).keyCode
        val action = when (code) {
            KeyEventAndroid.KEYCODE_DPAD_UP -> GLOBAL_ACTION_DPAD_UP
            KeyEventAndroid.KEYCODE_DPAD_DOWN -> GLOBAL_ACTION_DPAD_DOWN
            KeyEventAndroid.KEYCODE_DPAD_LEFT -> GLOBAL_ACTION_DPAD_LEFT
            KeyEventAndroid.KEYCODE_DPAD_RIGHT -> GLOBAL_ACTION_DPAD_RIGHT
            KeyEventAndroid.KEYCODE_DPAD_CENTER, KeyEventAndroid.KEYCODE_ENTER -> GLOBAL_ACTION_DPAD_CENTER
            else -> return false
        }
        if (keyEvent.getDown() || keyEvent.getPress()) {
            performGlobalAction(action)
        }
        return true
    }

'''

OVERLAY = 'flutter/lib/common/widgets/overlay.dart'
PAD_HELPER = '''  // RustDeskAD (PR-40): remote-control pad for Android TV (arrows + OK -> D-pad on the TV side)
  final void Function(String key)? onKeyPressed;

  Widget _padButton(String key, IconData icon) => IconButton(
      color: Colors.white,
      onPressed: () => onKeyPressed?.call(key),
      splashRadius: kDesktopIconButtonSplashRadius,
      icon: Icon(icon),
      iconSize: 24 * scale);

'''
PAD_ROW = '''                    child: Column(
                      mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                      children: [
                    if (onKeyPressed != null)
                      Row(
                        mainAxisAlignment: MainAxisAlignment.spaceAround,
                        children: [
                          _padButton('VK_LEFT', Icons.keyboard_arrow_left),
                          _padButton('VK_UP', Icons.keyboard_arrow_up),
                          _padButton('VK_DOWN', Icons.keyboard_arrow_down),
                          _padButton('VK_RIGHT', Icons.keyboard_arrow_right),
                          _padButton('VK_RETURN', Icons.radio_button_checked),
                        ],
                      ),
                    Row(
'''

# (файл, было, стало)
REPLACEMENTS = [
    ('libs/hbb_common/src/config.rs',
     'pub const RENDEZVOUS_SERVERS: &[&str] = &["rs-ny.rustdesk.com"];',
     f'pub const RENDEZVOUS_SERVERS: &[&str] = &["{ID_SERVER}"];'),
    ('libs/hbb_common/src/config.rs',
     'pub const RS_PUB_KEY: &str = "OeVuKk5nlHiXp+APNn0Y3pC1Iwpwn44JGqrQCsWqmBw=";',
     f'pub const RS_PUB_KEY: &str = "{PUB_KEY}";'),
    # API по умолчанию (иначе запросы ушли бы на admin.rustdesk.com)
    ('src/common.rs',
     '    "https://admin.rustdesk.com".to_owned()\n}',
     f'    "{API_SERVER}".to_owned()\n}}'),
    ('flutter/android/app/build.gradle',
     'applicationId "com.carriez.flutter_hbb"',
     f'applicationId "{APPLICATION_ID}"'),
    ('flutter/android/app/src/main/AndroidManifest.xml',
     '        android:label="RustDesk"\n',
     f'        android:label="{APP_LABEL}"\n        android:banner="@mipmap/tv_banner"\n'),
    ('flutter/android/app/src/main/AndroidManifest.xml',
     '                <category android:name="android.intent.category.LAUNCHER" />\n',
     '                <category android:name="android.intent.category.LAUNCHER" />\n'
     '                <category android:name="android.intent.category.LEANBACK_LAUNCHER" />\n'),
    ('flutter/android/app/src/main/AndroidManifest.xml',
     '    <queries>\n',
     '    <uses-feature android:name="android.software.leanback" android:required="false" />\n'
     '    <uses-feature android:name="android.hardware.touchscreen" android:required="false" />\n\n'
     '    <queries>\n'),
    # Android TV без сенсора (07.12.2026, Homatics Box R 4K Plus): на API 33+ клавиши уходят только в поле
    # ввода, касания приставка не понимает — стрелки и Enter управляющей стороны → GLOBAL_ACTION_DPAD_*
    (INPUT_SERVICE,
     '        val keyEvent = KeyEvent.parseFrom(data)\n',
     '        val keyEvent = KeyEvent.parseFrom(data)\n'
     '        if (tryHandleDpadKeyEvent(keyEvent)) {  // RustDeskAD: стрелки/Enter как пульт\n'
     '            return\n'
     '        }\n'),
    (INPUT_SERVICE,
     '    private fun tryHandleVolumeKeyEvent(event: KeyEventAndroid): Boolean {\n',
     DPAD_FUNC + '    private fun tryHandleVolumeKeyEvent(event: KeyEventAndroid): Boolean {\n'),
    # экранный пульт (07.12.2026, просьба владельца): второй ряд ◀ ▲ ▼ ▶ ОК в плавающей панели
    # «Назад/Домой/Недавние», которую RustDesk показывает при подключении к Android (ПК и телефон)
    (OVERLAY,
     '      this.onHidePressed,\n',
     '      this.onHidePressed,\n      this.onKeyPressed,\n'),
    (OVERLAY,
     '  final VoidCallback? onHidePressed;\n\n',
     '  final VoidCallback? onHidePressed;\n' + PAD_HELPER),
    (OVERLAY,
     '                    child: Row(\n'
     '                      mainAxisAlignment: MainAxisAlignment.spaceAround,\n'
     '                      children: [\n'
     '                        IconButton(\n'
     '                            color: Colors.white,\n'
     '                            onPressed: onBackPressed,\n',
     PAD_ROW +
     '                      mainAxisAlignment: MainAxisAlignment.spaceAround,\n'
     '                      children: [\n'
     '                        IconButton(\n'
     '                            color: Colors.white,\n'
     '                            onPressed: onBackPressed,\n'),
    (OVERLAY,
     '                      ],\n                    ),\n                  )));\n',
     '                      ],\n                    ),\n                  ]),\n                  )));\n'),
    ('flutter/lib/common.dart',
     '    const double overlayW = 200;\n    const double overlayH = 45;\n',
     '    const double overlayW = 240;  // RustDeskAD: + remote pad row\n    const double overlayH = 100;\n'),
    ('flutter/lib/common.dart',
     '      onHidePressed: onHide,\n',
     '      onHidePressed: onHide,\n      onKeyPressed: (k) => session.inputModel.inputKey(k),\n'),
]

# каталоги ad/assets, которые копируются поверх одноимённых путей исходников (слияние файлов)
ASSET_TREES = ('flutter', 'res')
# не копировать: каталоги, которых нет в репозитории upstream (flutter/web генерируется; веб-версию не собираем)
ASSET_SKIP = ('flutter/web/',)


class ApplyError(Exception):
    pass


def replace_once(text, old, new, where):
    if new in text:
        return text, False  # уже применено (new может содержать old — проверяем new первым)
    n = text.count(old)
    if n != 1:
        raise ApplyError(f'{where}: ожидалось 1 вхождение, найдено {n}: {old[:70]!r}')
    return text.replace(old, new), True


def apply(root: Path, assets: Path, dry=False):
    changed = []
    for rel, old, new in REPLACEMENTS:
        p = root / rel
        if not p.is_file():
            raise ApplyError(f'нет файла {rel}')
        raw = p.read_bytes().decode('utf-8')
        crlf = '\r\n' in raw
        text = raw.replace('\r\n', '\n')
        text, did = replace_once(text, old, new, rel)
        if did:
            changed.append(rel)
            if not dry:
                out = text.replace('\n', '\r\n') if crlf else text
                p.write_bytes(out.encode('utf-8'))
    copied = 0
    for tree in ASSET_TREES:
        src = assets / tree
        if not src.is_dir():
            raise ApplyError(f'нет каталога ресурсов {src}')
        for f in sorted(src.rglob('*')):
            rel = f.relative_to(assets).as_posix()
            if f.is_file() and not rel.startswith(ASSET_SKIP):
                dst = root / f.relative_to(assets)
                if dst.is_file() and dst.read_bytes() == f.read_bytes():
                    continue  # уже на месте
                changed.append(str(f.relative_to(assets)).replace('\\', '/'))
                if not dry:
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(f, dst)
                copied += 1
    return changed, copied


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument('--root', default='.', help='корень исходников RustDesk')
    ap.add_argument('--assets', default=None, help='каталог ресурсов (по умолчанию ad/assets)')
    ap.add_argument('--dry', action='store_true', help='только проверить, ничего не писать')
    ap.add_argument('--check', action='store_true',
                    help='для CI: ничего не писать; код 1, если какая-то правка ещё не наложена')
    a = ap.parse_args(argv)
    root = Path(a.root).resolve()
    assets = Path(a.assets).resolve() if a.assets else root / 'ad' / 'assets'
    try:
        changed, copied = apply(root, assets, a.dry or a.check)
    except ApplyError as e:
        print(f'STOP: {e}', file=sys.stderr)
        return 2
    print(f'изменено файлов: {len(set(changed))} ({", ".join(sorted(set(changed))) or "—"}); ресурсов: {copied}'
          + (' [dry]' if a.dry else ''))
    if a.check and changed:
        print('STOP: правки RustDeskAD не наложены — запустите ad/apply.py и закоммитьте', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
