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
import hashlib
import shutil
import sys
from pathlib import Path

ID_SERVER = 'rdid.3dkv.ru'
PUB_KEY = 'Uq4QRONrgl3tgMWx18RC6U3W+2TWoQqdvrfPyngDJnU='
API_SERVER = 'https://rd.3dkv.ru'
APP_LABEL = 'RustDeskAD'
APPLICATION_ID = 'ru.adtomsk.rustdeskad'

INPUT_SERVICE = 'flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/InputService.kt'
DPAD_FUNC_V1 = '''    // RustDeskAD (PR-40): Android TV без сенсора — стрелки и Enter с клавиатуры управляющей стороны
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

# Android TV ниже 13 (09.12.2026, спальня Dune Pro Vision 4K, Android 11): GLOBAL_ACTION_DPAD_* нет —
# стрелки двигают фокус через специальные возможности, Enter нажимает выбранный элемент. Только на TV
# (leanback / UI_MODE_TYPE_TELEVISION); в поле ввода и на телефонах — как upstream. API 33+ не меняется.
DPAD_LT33_OLD = '        if (Build.VERSION.SDK_INT < 33) return false\n'
DPAD_LT33_NEW = '        // RustDeskAD: API < 33 — tryHandleDpadByFocus (ниже, после вычисления code)\n'
DPAD_LT33_CALL_OLD = '            else -> 0\n        } else KeyEventConverter.toAndroidKeyEvent(keyEvent).keyCode\n'
DPAD_LT33_CALL_NEW = (DPAD_LT33_CALL_OLD +
                      '        if (Build.VERSION.SDK_INT < 33) {  // RustDeskAD: Android TV < 13\n'
                      '            return tryHandleDpadByFocus(code, keyEvent.getDown() || keyEvent.getPress())\n'
                      '        }\n')
DPAD_FOCUS_FUNC = '''    // RustDeskAD (PR-40): Android TV ниже 13 (нет GLOBAL_ACTION_DPAD_*) — стрелки двигают фокус ввода
    // через специальные возможности, Enter = нажатие выбранного элемента. Не TV и поле ввода — как upstream.
    private val adIsTv: Boolean by lazy {
        packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) ||
            (getSystemService(UI_MODE_SERVICE) as android.app.UiModeManager).currentModeType ==
                android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    }

    private fun tryHandleDpadByFocus(code: Int, isDown: Boolean): Boolean {
        if (!adIsTv) return false
        val direction = when (code) {
            KeyEventAndroid.KEYCODE_DPAD_UP -> android.view.View.FOCUS_UP
            KeyEventAndroid.KEYCODE_DPAD_DOWN -> android.view.View.FOCUS_DOWN
            KeyEventAndroid.KEYCODE_DPAD_LEFT -> android.view.View.FOCUS_LEFT
            KeyEventAndroid.KEYCODE_DPAD_RIGHT -> android.view.View.FOCUS_RIGHT
            KeyEventAndroid.KEYCODE_DPAD_CENTER, KeyEventAndroid.KEYCODE_ENTER -> 0
            else -> return false
        }
        try {
            val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return false
            if (!isDown) return true
            if (focused == null) {
                adFirstFocusable(rootInActiveWindow)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                return true
            }
            if (direction == 0) {
                var node: AccessibilityNodeInfo? = focused
                while (node != null && !node.isClickable) node = node.parent
                (node ?: focused).performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return true
            }
            val next = focused.focusSearch(direction)
            if (next != null && next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return true
            var scroll: AccessibilityNodeInfo? = focused.parent
            while (scroll != null && !scroll.isScrollable) scroll = scroll.parent
            scroll?.performAction(
                if (direction == android.view.View.FOCUS_DOWN || direction == android.view.View.FOCUS_RIGHT)
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        } catch (e: Exception) {
            Log.d(logTag, "dpad by focus failed: $e")
        }
        return true
    }

    private fun adFirstFocusable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 500) {
            val node = queue.removeFirst()
            seen++
            if (node.isFocusable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

'''
# DPAD_FUNC_V1 — как в выпуске 1.5.3.7 (на ветке ad до 09.12.2026); DPAD_FUNC_V2 — выпуск 1.5.3.8
DPAD_FUNC_V2 = DPAD_FOCUS_FUNC + DPAD_FUNC_V1.replace(DPAD_LT33_OLD, DPAD_LT33_NEW, 1).replace(
    DPAD_LT33_CALL_OLD, DPAD_LT33_CALL_NEW, 1)
assert DPAD_LT33_OLD not in DPAD_FUNC_V2 and DPAD_LT33_CALL_NEW in DPAD_FUNC_V2

# Dune HD (09.12.2026, #110): оболочка Dune рисуется сама — в дереве доступности нет фокусируемых узлов,
# фокус двигать нечем. У Dune есть IP Control (HTTP на порту 80 самой приставки): cmd=ir_code эмулирует
# кнопку пульта (коды NEC 00 BF xx, dune-hd.com/support/ir, в обратном порядке байт). Режим включается
# сам: только TV, только Android < 13, и только если 127.0.0.1:80 отвечает как Dune IP Control
# (protocol_version). Иначе — прежняя ветка (фокус доступности). Android 13+ (зал) не затрагивается.
# HTTP — через сокет: http-клиенты Android запрещают cleartext без настройки сети в манифесте.
DUNE_IP_FUNC = '''    // RustDeskAD (PR-40, #110): Dune HD (Android < 13) — стрелки/Enter → Dune IP Control на этой же
    // приставке (127.0.0.1:80, cmd=ir_code — как кнопки пульта). Включается сам, если порт отвечает как Dune.
    @Volatile private var adDuneIp: Boolean? = null
    private val adDuneExec by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    private fun adDuneGet(query: String): String? = try {
        java.net.Socket().use { s ->
            s.connect(java.net.InetSocketAddress("127.0.0.1", 80), 300)
            s.soTimeout = 1500
            s.getOutputStream().write("GET /cgi-bin/do?$query HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\n\\r\\n".toByteArray())
            String(s.getInputStream().readBytes(), Charsets.UTF_8)
        }
    } catch (e: Exception) {
        null
    }

    private fun tryHandleDpadByDuneIp(code: Int, isDown: Boolean): Boolean {
        if (!adIsTv || adDuneIp == false) return false
        val ir = when (code) {
            KeyEventAndroid.KEYCODE_DPAD_UP -> "EA15BF00"
            KeyEventAndroid.KEYCODE_DPAD_DOWN -> "E916BF00"
            KeyEventAndroid.KEYCODE_DPAD_LEFT -> "E817BF00"
            KeyEventAndroid.KEYCODE_DPAD_RIGHT -> "E718BF00"
            KeyEventAndroid.KEYCODE_DPAD_CENTER, KeyEventAndroid.KEYCODE_ENTER -> "EB14BF00"
            else -> return false
        }
        try {
            val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return false  // поле ввода — как upstream
        } catch (e: Exception) {
        }
        if (!isDown) return adDuneIp == true
        adDuneExec.execute {
            if (adDuneIp == null) {
                adDuneIp = adDuneGet("cmd=status")?.contains("protocol_version") == true
                Log.d(logTag, "Dune IP Control: $adDuneIp")
            }
            if (adDuneIp == true) {
                val ok = adDuneGet("cmd=ir_code&ir_code=$ir")?.contains("value=\\"ok\\"") == true
                Log.d(logTag, "dune ir $ir ok:$ok")
            } else {
                Handler(Looper.getMainLooper()).post { tryHandleDpadByFocus(code, true) }
            }
        }
        return true
    }

'''
DPAD_DUNE_CALL_OLD = '            return tryHandleDpadByFocus(code, keyEvent.getDown() || keyEvent.getPress())\n'
DPAD_DUNE_CALL_NEW = ('            if (tryHandleDpadByDuneIp(code, keyEvent.getDown() || keyEvent.getPress())) return true\n'
                      + DPAD_DUNE_CALL_OLD)

# Медиакнопки (09.12.2026, #104, выбор владельца для 1.5.3.9): в протоколе RustDesk нет медиаклавиш —
# Pause / PageUp / PageDown управляющей стороны (и кнопки экранного пульта) → воспроизведение/пауза,
# перемотка назад/вперёд активного плеера (AudioManager.dispatchMediaKeyEvent, без особых прав). Только TV;
# в поле ввода — как upstream.
MEDIA_FUNC = '''    // RustDeskAD (PR-40, #104): медиакнопки — Pause / PageUp / PageDown управляющей стороны → пауза и
    // перемотка активного плеера (в протоколе RustDesk нет медиаклавиш). Только TV, не в поле ввода.
    private fun tryHandleMediaKey(code: Int, isDown: Boolean): Boolean {
        if (!adIsTv) return false
        val media = when (code) {
            KeyEventAndroid.KEYCODE_MEDIA_PLAY_PAUSE, KeyEventAndroid.KEYCODE_BREAK ->
                KeyEventAndroid.KEYCODE_MEDIA_PLAY_PAUSE
            KeyEventAndroid.KEYCODE_MEDIA_REWIND, KeyEventAndroid.KEYCODE_PAGE_UP ->
                KeyEventAndroid.KEYCODE_MEDIA_REWIND
            KeyEventAndroid.KEYCODE_MEDIA_FAST_FORWARD, KeyEventAndroid.KEYCODE_PAGE_DOWN ->
                KeyEventAndroid.KEYCODE_MEDIA_FAST_FORWARD
            else -> return false
        }
        try {
            val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return false
        } catch (e: Exception) {
        }
        if (isDown) {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEventAndroid(KeyEventAndroid.ACTION_DOWN, media))
            am.dispatchMediaKeyEvent(KeyEventAndroid(KeyEventAndroid.ACTION_UP, media))
            Log.d(logTag, "media key $media")
        }
        return true
    }

'''
MEDIA_MAP_OLD = '            hbb.MessageOuterClass.ControlKey.Return -> KeyEventAndroid.KEYCODE_ENTER\n'
MEDIA_MAP_NEW = (MEDIA_MAP_OLD +
                 '            hbb.MessageOuterClass.ControlKey.Pause -> KeyEventAndroid.KEYCODE_MEDIA_PLAY_PAUSE\n'
                 '            hbb.MessageOuterClass.ControlKey.PageUp -> KeyEventAndroid.KEYCODE_MEDIA_REWIND\n'
                 '            hbb.MessageOuterClass.ControlKey.PageDown -> KeyEventAndroid.KEYCODE_MEDIA_FAST_FORWARD\n')
MEDIA_CALL_OLD = '        if (Build.VERSION.SDK_INT < 33) {  // RustDeskAD: Android TV < 13\n'
MEDIA_CALL_NEW = ('        if (tryHandleMediaKey(code, keyEvent.getDown() || keyEvent.getPress())) return true'
                  '  // RustDeskAD: медиакнопки\n' + MEDIA_CALL_OLD)
# DPAD_FUNC_V3 — выпуск 1.5.3.9 и ветка ad-next до 11.12.2026 (медиакнопки только dispatchMediaKeyEvent)
DPAD_FUNC_V3 = MEDIA_FUNC + DUNE_IP_FUNC + DPAD_FUNC_V2.replace(DPAD_DUNE_CALL_OLD, DPAD_DUNE_CALL_NEW, 1).replace(
    MEDIA_MAP_OLD, MEDIA_MAP_NEW, 1).replace(MEDIA_CALL_OLD, MEDIA_CALL_NEW, 1)
assert DPAD_DUNE_CALL_NEW in DPAD_FUNC_V3 and MEDIA_MAP_NEW in DPAD_FUNC_V3 and MEDIA_CALL_NEW in DPAD_FUNC_V3
# #106 (11.12.2026): медиакнопки — сначала настоящее нажатие через помощника AdHelper (MX Player и др. без
# медиасессии), иначе как раньше — AudioManager.dispatchMediaKeyEvent
MEDIA_DISPATCH_OLD = ('            val am = getSystemService(AUDIO_SERVICE) as AudioManager\n'
                      '            am.dispatchMediaKeyEvent(KeyEventAndroid(KeyEventAndroid.ACTION_DOWN, media))\n'
                      '            am.dispatchMediaKeyEvent(KeyEventAndroid(KeyEventAndroid.ACTION_UP, media))\n')
MEDIA_DISPATCH_NEW = ('            if (!AdInput.key(this, media)) {  // RustDeskAD #106: real key via helper\n'
                      '                val am = getSystemService(AUDIO_SERVICE) as AudioManager\n'
                      '                am.dispatchMediaKeyEvent(KeyEventAndroid(KeyEventAndroid.ACTION_DOWN, media))\n'
                      '                am.dispatchMediaKeyEvent(KeyEventAndroid(KeyEventAndroid.ACTION_UP, media))\n'
                      '            }\n')
assert DPAD_FUNC_V3.count(MEDIA_DISPATCH_OLD) == 1
# DPAD_FUNC_V4 — ветка ad-next 11.12.2026 до настоящих клавиш (14181ab)
DPAD_FUNC_V4 = DPAD_FUNC_V3.replace(MEDIA_DISPATCH_OLD, MEDIA_DISPATCH_NEW)
# #106 (11.12.2026): клавиши управляющей стороны на ТВ — настоящими нажатиями через помощника (стрелки и ОК
# в WebView/Лампе на Android 11, буквы и Backspace в полях); нет помощника, режим «Спецвозможности»,
# громкость/питание, не-ASCII текст — AdInput.keyEvent возвращает false, дальше прежний путь
KEYS_HELPER_CALL = ('        if (AdInput.keyEvent(this, code, KeyEventConverter.toAndroidKeyEvent(keyEvent).metaState,\n'
                    '                keyEvent.getDown(), keyEvent.getPress(),\n'
                    '                if (keyEvent.hasSeq()) keyEvent.getSeq()\n'
                    '                else if (keyEvent.getMode() == KeyboardMode.Legacy && keyEvent.hasChr() &&\n'
                    '                    (keyEvent.getDown() || keyEvent.getPress())) String(Character.toChars(keyEvent.getChr()))\n'
                    '                else null)) return true  // RustDeskAD #106: real keys via helper\n')
assert DPAD_FUNC_V4.count(MEDIA_CALL_NEW) == 1
DPAD_FUNC = DPAD_FUNC_V4.replace(MEDIA_CALL_NEW, KEYS_HELPER_CALL + MEDIA_CALL_NEW)

# #106 (11.12.2026): аэромышь — мышь управляющей стороны на Android TV → виртуальная UHID-мышь помощника
# AdHelper (ad/assets: AdHelper.java, AdAdb.java, AdInput.java); помощник запускается сам (su или ADB на
# себя). Нет помощника — AdInput.onMouse возвращает false и работает прежний путь upstream, без сообщений.
MOUSE_HOOK_OLD = '    fun onMouseInput(mask: Int, _x: Int, _y: Int) {\n'
MOUSE_HOOK_NEW = (MOUSE_HOOK_OLD +
                  '        if (AdInput.onMouse(this, mask, _x, _y, SCREEN_INFO.scale)) {  // RustDeskAD #106: air mouse\n'
                  '            return\n'
                  '        }\n')
# «Недавние» без помощника: GLOBAL_ACTION_RECENTS Google TV игнорирует — на ТВ двойное «Домой» (AdInput.recents)
RECENTS_HOOK_OLD = ('                    performGlobalAction(GLOBAL_ACTION_RECENTS)\n'
                    '                    recentActionTask = null\n')
RECENTS_HOOK_NEW = ('                    if (!AdInput.recents(this@InputService)) {  // RustDeskAD #106: TV recents\n'
                    '                        performGlobalAction(GLOBAL_ACTION_RECENTS)\n'
                    '                    }\n'
                    '                    recentActionTask = null\n')
# #104 (11.12.2026): «Домой» с пульта — домашнее приложение по умолчанию явным запуском (AdInput.home): прошивка
# Dune отдаёт системный HOME оболочке Dune даже при выбранном Android TV Home. Не ТВ / нет единственного
# лаунчера — как upstream (GLOBAL_ACTION_HOME).
HOME_HOOK_OLD = ('                recentActionTask!!.cancel()\n'
                 '                performGlobalAction(GLOBAL_ACTION_HOME)\n')
HOME_HOOK_NEW = ('                recentActionTask!!.cancel()\n'
                 '                if (!AdInput.home(this)) {  // RustDeskAD #104: default home app\n'
                 '                    performGlobalAction(GLOBAL_ACTION_HOME)\n'
                 '                }\n')
# Видимость пакетов (Android 11+): лаунчеры (HOME) и Android TV Home — для AdInput.home / isLauncher
MANIFEST_QUERIES_OLD = '    </queries>\n'
MANIFEST_QUERIES_NEW = ('        <!-- RustDeskAD #104/#106: home apps for "Home" and the launcher check -->\n'
                        '        <intent>\n'
                        '            <action android:name="android.intent.action.MAIN" />\n'
                        '            <category android:name="android.intent.category.HOME" />\n'
                        '        </intent>\n'
                        '        <package android:name="ru.adtomsk.tvhome" />\n'
                        '        <package android:name="com.google.android.tvlauncher" />\n'
                        '    </queries>\n')
# #106 (11.12.2026, владелец: отладку между сеансами выключать): WRITE_SECURE_SETTINGS — выдаётся один раз
# box_provision.py (pm grant), приложение включает отладку только на время сеанса (AdInput.startAdb/restoreAdb)
MANIFEST_WSS_OLD = '    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />\n'
MANIFEST_WSS_NEW = (MANIFEST_WSS_OLD +
                    '    <!-- RustDeskAD #106: debugging on for the session only (granted by adb once) -->\n'
                    '    <uses-permission android:name="android.permission.WRITE_SECURE_SETTINGS"\n'
                    '        tools:ignore="ProtectedPermissions" />\n')
# #106 (11.12.2026, владелец: «тумблер клавиатуры сразу добавь, и сразу клавиатуру»): своя клавиатура AdIme
# (без экранной части) — текст с клавиатуры управляющей стороны на любом языке; описание — res/xml/rdad_ime.xml
MANIFEST_IME_OLD = '        <service\n            android:name=".FloatingWindowService"\n'
MANIFEST_IME_NEW = ('        <!-- RustDeskAD #106: own keyboard for text from the remote (any language) -->\n'
                    '        <service\n'
                    '            android:name=".AdIme"\n'
                    '            android:exported="true"\n'
                    '            android:label="RustDeskAD"\n'
                    '            android:permission="android.permission.BIND_INPUT_METHOD">\n'
                    '            <intent-filter>\n'
                    '                <action android:name="android.view.InputMethod" />\n'
                    '            </intent-filter>\n'
                    '            <meta-data\n'
                    '                android:name="android.view.im"\n'
                    '                android:resource="@xml/rdad_ime" />\n'
                    '        </service>\n\n' + MANIFEST_IME_OLD)
# #106 (11.12.2026, сборка 19 на спальне Dune): R8 выкинул AdHelper — его запускает только app_process по имени
# класса (ClassNotFoundException и через su, и через adb); держим класс и main
PROGUARD = 'flutter/android/app/proguard-rules'
PROGUARD_OLD = '# Keep rustls-platform-verifier classes for JNI\n'
PROGUARD_NEW = ('# RustDeskAD #106: helper started by app_process by class name (not referenced from code)\n'
                '-keep class com.carriez.flutter_hbb.AdHelper { public static void main(java.lang.String[]); }\n'
                '\n' + PROGUARD_OLD)
# #104 (11.12.2026): падения Java/Kotlin — в файл приложения Android/data/<пакет>/files/crash.log (AdCrash),
# наружу ничего не отправляется
MAIN_APP = 'flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/MainApplication.kt'
CRASH_HOOK_OLD = '        super.onCreate()\n        Log.d(TAG, "App start")\n'
CRASH_HOOK_NEW = ('        super.onCreate()\n'
                  '        AdCrash.install(this)  // RustDeskAD #104: crash log in the app files\n'
                  '        Log.d(TAG, "App start")\n')
MAIN_SERVICE = 'flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/MainService.kt'
STOP_HOOK_OLD = '                Log.d(logTag, "from rust:stop_capture")\n                stopCapture()\n'
STOP_HOOK_NEW = STOP_HOOK_OLD + '                AdInput.stop()  // RustDeskAD #106: session over — helper and virtual mouse go away\n'

# Переходы со старых версий наших правок (на ветке ad они уже закоммичены): было → стало.
# В отличие от REPLACEMENTS, отсутствие «было» не ошибка (чистый upstream или переход уже сделан).
MIGRATIONS = [
    (INPUT_SERVICE, DPAD_FUNC_V1, DPAD_FUNC),
    (INPUT_SERVICE, DPAD_FUNC_V2, DPAD_FUNC),
    (INPUT_SERVICE, DPAD_FUNC_V3, DPAD_FUNC),
    (INPUT_SERVICE, DPAD_FUNC_V4, DPAD_FUNC),
]  # экранный пульт и его высота — ниже, после REMOTE_UI

OVERLAY = 'flutter/lib/common/widgets/overlay.dart'
# экранный пульт: при подключении к Android плавающая панель «Назад/Домой/Недавние» заменяется пультом
REMOTE_UI = '''  final VoidCallback? onHidePressed;
  // RustDeskAD (PR-40): on-screen TV remote (D-pad + OK, back/home, volume) for Android peers
  final void Function(String key)? onKeyPressed;
  final VoidCallback? onVolumeUp;
  final VoidCallback? onVolumeDown;

  Widget _remoteButton(IconData icon, VoidCallback? onPressed, {double size = 26}) => IconButton(
      color: Colors.white,
      onPressed: onPressed,
      splashRadius: kDesktopIconButtonSplashRadius,
      icon: Icon(icon),
      iconSize: size * scale);

  Widget _dpad(String key, IconData icon) =>
      _remoteButton(icon, () => onKeyPressed?.call(key), size: 34);

  Widget _buildRemote() {
    return Draggable(
        position: position,
        width: scale * width,
        height: scale * height,
        builder: (_, onPanUpdate) {
          return GestureDetector(
              onPanUpdate: onPanUpdate,
              child: Card(
                  color: Colors.transparent,
                  shadowColor: Colors.transparent,
                  child: Container(
                    decoration: BoxDecoration(
                        color: Colors.black.withOpacity(0.6),
                        borderRadius:
                            BorderRadius.all(Radius.circular(30 * scale))),
                    child: Column(
                      mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                      children: [
                        Row(
                            mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                            children: [
                              _remoteButton(Icons.arrow_back, onBackPressed),
                              _remoteButton(Icons.home, onHomePressed),
                              _remoteButton(Icons.close, onHidePressed, size: 20),
                            ]),
                        _dpad('VK_UP', Icons.keyboard_arrow_up),
                        Row(
                            mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                            children: [
                              _dpad('VK_LEFT', Icons.keyboard_arrow_left),
                              _dpad('VK_RETURN', Icons.radio_button_checked),
                              _dpad('VK_RIGHT', Icons.keyboard_arrow_right),
                            ]),
                        _dpad('VK_DOWN', Icons.keyboard_arrow_down),
                        Row(
                            mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                            children: [
                              _remoteButton(Icons.volume_down, onVolumeDown),
                              _remoteButton(Icons.more_horiz, onRecentPressed),
                              _remoteButton(Icons.volume_up, onVolumeUp),
                            ]),
                      ],
                    ),
                  )));
        });
  }

  @override
  Widget build(BuildContext context) {
    if (onKeyPressed != null) return _buildRemote();
    return Draggable(
'''
# REMOTE_UI_V1 — экранный пульт выпусков 1.5.3.7–1.5.3.8; REMOTE_UI — с рядом медиакнопок (#104, 1.5.3.9):
# перемотка назад / пауза / вперёд → VK_PRIOR / VK_PAUSE / VK_NEXT (на приставке — tryHandleMediaKey)
REMOTE_UI_V1 = REMOTE_UI
REMOTE_VOLUME_ROW = '''                              _remoteButton(Icons.volume_up, onVolumeUp),
                            ]),
'''
REMOTE_MEDIA_ROW = '''                        Row(
                            mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                            children: [
                              _remoteButton(Icons.fast_rewind, () => onKeyPressed?.call('VK_PRIOR')),
                              _remoteButton(Icons.play_arrow, () => onKeyPressed?.call('VK_PAUSE')),
                              _remoteButton(Icons.fast_forward, () => onKeyPressed?.call('VK_NEXT')),
                            ]),
'''
assert REMOTE_UI_V1.count(REMOTE_VOLUME_ROW) == 1
REMOTE_UI = REMOTE_UI_V1.replace(REMOTE_VOLUME_ROW, REMOTE_VOLUME_ROW + REMOTE_MEDIA_ROW)
OVERLAY_SIZE_OLD = '    const double overlayW = 200;\n    const double overlayH = 45;\n'
OVERLAY_SIZE_V1 = '    const double overlayW = 180;  // RustDeskAD: on-screen TV remote\n    const double overlayH = 280;\n'
OVERLAY_SIZE = '    const double overlayW = 180;  // RustDeskAD: on-screen TV remote\n    const double overlayH = 325;\n'
MIGRATIONS += [
    (OVERLAY, REMOTE_UI_V1, REMOTE_UI),
    ('flutter/lib/common.dart', OVERLAY_SIZE_V1, OVERLAY_SIZE),
]

# #106 (11.12.2026, план владельца 09.12): «выпадающий список способов ввода в экранном пульте: зелёные —
# доступные, серые — недоступные». Приставка сообщает способы при подключении (Rust: platform_additions
# «rdad_input» ← MainService.rustGetByName → AdInput.describe: {"avail":[…],"rec":n,"mode":n,"via":"su|adb|"}),
# выбор уходит на приставку отпусканием кнопки мыши «вперёд» с x = код способа (0 Авто, 1 Root, 2 ADB,
# 3 Спецвозможности); upstream на Android эту кнопку не использует, AdInput.onMouse её перехватывает.
REMOTE_UI_V2 = REMOTE_UI
REMOTE_FIELDS_OLD = '  final VoidCallback? onVolumeDown;\n\n'
REMOTE_FIELDS_NEW = '''  final VoidCallback? onVolumeDown;
  // RustDeskAD #106: input methods of the TV box (JSON from platform_additions) and the choice callback
  final String? inputInfo;
  final void Function(int mode)? onInputMode;
  static final ValueNotifier<int> _inputMode = ValueNotifier<int>(-1);
  static const List<String> _inputNames = ['Авто', 'Root', 'ADB', 'Спецвозможности'];

  Widget _inputMenu() {
    Map<String, dynamic> info = {};
    try {
      info = jsonDecode(inputInfo ?? '') as Map<String, dynamic>;
    } catch (_) {}
    final avail = ((info['avail'] as List?) ?? const []).map((e) => e as int).toSet();
    final rec = info['rec'] as int? ?? 0;
    final infoMode = info['mode'] as int? ?? 0;
    return ValueListenableBuilder<int>(
        valueListenable: _inputMode,
        builder: (_, chosen, __) {
          final cur = chosen >= 0 ? chosen : infoMode;
          return PopupMenuButton<int>(
            tooltip: 'Способ ввода',
            color: Colors.black87,
            onSelected: (m) {
              _inputMode.value = m;
              onInputMode?.call(m);
            },
            itemBuilder: (_) => [
              for (var i = 0; i < _inputNames.length; i++)
                PopupMenuItem<int>(
                  value: i,
                  enabled: avail.contains(i),
                  child: Text(
                      '${i == cur ? '✓ ' : '   '}${_inputNames[i]}${i == rec ? ' (рекомендуется)' : ''}',
                      style: TextStyle(
                          color: avail.contains(i) ? Colors.lightGreenAccent : Colors.grey)),
                ),
            ],
            child: Text('Ввод: ${_inputNames[cur.clamp(0, _inputNames.length - 1)]} ▾',
                style: TextStyle(color: Colors.white, fontSize: 13 * scale)),
          );
        });
  }

'''
REMOTE_MENU_ROW = '''                        if (inputInfo != null && inputInfo!.isNotEmpty) _inputMenu(),
'''
assert REMOTE_UI_V2.count(REMOTE_FIELDS_OLD) == 1 and REMOTE_UI_V2.count(REMOTE_MEDIA_ROW) == 1
REMOTE_UI = REMOTE_UI_V2.replace(REMOTE_FIELDS_OLD, REMOTE_FIELDS_NEW).replace(
    REMOTE_MEDIA_ROW, REMOTE_MEDIA_ROW + REMOTE_MENU_ROW)
OVERLAY_SIZE_V2 = OVERLAY_SIZE
OVERLAY_SIZE = '    const double overlayW = 180;  // RustDeskAD: on-screen TV remote\n    const double overlayH = 360;\n'
OVERLAY_CTOR_V1 = '      this.onHidePressed,\n      this.onKeyPressed,\n      this.onVolumeUp,\n      this.onVolumeDown,\n'
OVERLAY_CTOR = OVERLAY_CTOR_V1 + '      this.inputInfo,\n      this.onInputMode,\n'
OVERLAY_IMPORT_OLD = "import 'package:auto_size_text/auto_size_text.dart';\n"
OVERLAY_IMPORT_NEW = "import 'dart:convert';  // RustDeskAD #106\n" + OVERLAY_IMPORT_OLD
COMMON_ARGS_V1 = ('      onHidePressed: onHide,\n      onKeyPressed: (k) => session.inputModel.inputKey(k),\n'
                  '      onVolumeUp: session.inputModel.onMobileVolumeUp,\n'
                  '      onVolumeDown: session.inputModel.onMobileVolumeDown,\n')
COMMON_ARGS = COMMON_ARGS_V1 + (
    "      inputInfo: session.ffiModel.pi.platformAdditions['rdad_input']?.toString(),\n"
    "      onInputMode: (m) => bind.sessionSendMouse(\n"
    "          sessionId: session.sessionId,\n"
    "          msg: json.encode({'type': 'up', 'buttons': 'forward', 'x': '$m', 'y': '0'})),\n")
MIGRATIONS += [
    (OVERLAY, REMOTE_UI_V2, REMOTE_UI),
    ('flutter/lib/common.dart', OVERLAY_SIZE_V2, OVERLAY_SIZE),
    (OVERLAY, OVERLAY_CTOR_V1, OVERLAY_CTOR),
    ('flutter/lib/common.dart', COMMON_ARGS_V1, COMMON_ARGS),
]
# #106 (11.12.2026, владелец: «мышь надо вынести на кнопку… тумблер в пульте»): рядом со списком способов —
# тумблер «Мышь» (зелёная мышь = виртуальная мышь, серая рука = касания upstream). Уходит тем же каналом,
# x = 100 выключить / 101 включить (AdInput.setMouse; Ctrl+Alt+M делает то же); начальное состояние —
# поле "mouse" из AdInput.describe. Там же тумблер «Клавиатура»: x = 102 прежняя / 103 своя AdIme (кириллица),
# поля "kbd" (своя сейчас) и "kbdOk" (есть WRITE_SECURE_SETTINGS или su); после сеанса — прежняя клавиатура.
REMOTE_UI_V3 = REMOTE_UI
REMOTE_MOUSE_ANCHOR = '  Widget _inputMenu() {\n'
REMOTE_MOUSE_FIELDS = '''  static final ValueNotifier<int> _mouseOn = ValueNotifier<int>(-1);
  static String _mouseFor = '';  // choice belongs to this connection (describe has its uptime)

  Widget _mouseToggle() {
    int infoMouse = 1;
    try {
      infoMouse = (jsonDecode(inputInfo ?? '') as Map<String, dynamic>)['mouse'] as int? ?? 1;
    } catch (_) {}
    return ValueListenableBuilder<int>(
        valueListenable: _mouseOn,
        builder: (_, chosen, __) {
          final on = (chosen >= 0 && _mouseFor == inputInfo ? chosen : infoMouse) == 1;
          return IconButton(
              tooltip: on ? 'Мышь включена (нажать — касания)' : 'Касания (нажать — мышь)',
              color: on ? Colors.lightGreenAccent : Colors.grey,
              splashRadius: kDesktopIconButtonSplashRadius,
              iconSize: 22 * scale,
              icon: Icon(on ? Icons.mouse : Icons.touch_app),
              onPressed: () {
                _mouseFor = inputInfo ?? '';
                _mouseOn.value = on ? 0 : 1;
                onInputMode?.call(on ? 100 : 101);
              });
        });
  }

  static final ValueNotifier<int> _kbdOn = ValueNotifier<int>(-1);
  static String _kbdFor = '';

  Widget _kbdToggle() {
    Map<String, dynamic> info = {};
    try {
      info = jsonDecode(inputInfo ?? '') as Map<String, dynamic>;
    } catch (_) {}
    final ok = (info['kbdOk'] as int? ?? 0) == 1;
    final infoKbd = info['kbd'] as int? ?? 0;
    return ValueListenableBuilder<int>(
        valueListenable: _kbdOn,
        builder: (_, chosen, __) {
          final on = ok && (chosen >= 0 && _kbdFor == inputInfo ? chosen : infoKbd) == 1;
          return IconButton(
              tooltip: !ok
                  ? 'Клавиатура RustDeskAD недоступна (нет прав)'
                  : on
                      ? 'Клавиатура RustDeskAD: текст на любом языке (нажать — прежняя)'
                      : 'Прежняя клавиатура (нажать — RustDeskAD, кириллица)',
              color: on ? Colors.lightGreenAccent : Colors.grey,
              splashRadius: kDesktopIconButtonSplashRadius,
              iconSize: 22 * scale,
              icon: Icon(on ? Icons.keyboard : Icons.keyboard_hide),
              onPressed: !ok
                  ? null
                  : () {
                      _kbdFor = inputInfo ?? '';
                      _kbdOn.value = on ? 0 : 1;
                      onInputMode?.call(on ? 102 : 103);
                    });
        });
  }

'''
REMOTE_MENU_ROW_V2 = REMOTE_MENU_ROW + '''                        if (inputInfo != null && inputInfo!.isNotEmpty)
                          Row(
                              mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                              children: [_mouseToggle(), _kbdToggle()]),
'''
assert REMOTE_UI_V3.count(REMOTE_MOUSE_ANCHOR) == 1 and REMOTE_UI_V3.count(REMOTE_MENU_ROW) == 1
REMOTE_UI = REMOTE_UI_V3.replace(REMOTE_MOUSE_ANCHOR, REMOTE_MOUSE_FIELDS + REMOTE_MOUSE_ANCHOR).replace(
    REMOTE_MENU_ROW, REMOTE_MENU_ROW_V2)
OVERLAY_SIZE_V3 = OVERLAY_SIZE
OVERLAY_SIZE = '    const double overlayW = 180;  // RustDeskAD: on-screen TV remote\n    const double overlayH = 405;\n'
MIGRATIONS += [
    (OVERLAY, REMOTE_UI_V3, REMOTE_UI),
    ('flutter/lib/common.dart', OVERLAY_SIZE_V3, OVERLAY_SIZE),
]
# #106 (11.12.2026, владелец после сборки 24: «понравился относительный режим… прикрепим к нажатию иконки
# мыши», клавиатурный тумблер «эффекта не даёт»; проверка планшета UHID на Homatics — ядро создаёт event,
# узла /dev/input нет, Android устройство не видит): значок мыши в пульте = относительный режим upstream
# (только ПК-клиент; виртуальная мышь включается x = 101), тумблер клавиатуры убран (AdIme остаётся в коде).
REMOTE_UI_V4 = REMOTE_UI
REMOTE_MOUSE_FIELDS_V4 = '''  Widget _mouseToggle() {
    final rel = relativeMouse;
    final toggle = onRelativeMouse;
    if (rel == null || toggle == null) return const SizedBox.shrink();
    return Obx(() => IconButton(
        tooltip: rel.value
            ? 'Мышь управляет приставкой (выход: Ctrl+Alt)'
            : 'Управлять курсором приставки мышью',
        color: rel.value ? Colors.lightGreenAccent : Colors.white,
        splashRadius: kDesktopIconButtonSplashRadius,
        iconSize: 22 * scale,
        icon: const Icon(Icons.mouse),
        onPressed: () {
          onInputMode?.call(101);
          toggle();
        }));
  }

'''
REMOTE_MENU_ROW_V3 = REMOTE_MENU_ROW + '''                        if (inputInfo != null && inputInfo!.isNotEmpty)
                          Row(
                              mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                              children: [_mouseToggle()]),
'''
assert REMOTE_UI_V4.count(REMOTE_MOUSE_FIELDS) == 1 and REMOTE_UI_V4.count(REMOTE_MENU_ROW_V2) == 1
REMOTE_UI = REMOTE_UI_V4.replace(REMOTE_MOUSE_FIELDS, REMOTE_MOUSE_FIELDS_V4).replace(
    REMOTE_MENU_ROW_V2, REMOTE_MENU_ROW_V3)
REMOTE_FIELDS_V4_OLD = '  final void Function(int mode)? onInputMode;\n'
REMOTE_FIELDS_V4_NEW = REMOTE_FIELDS_V4_OLD + (
    '  // RustDeskAD #106: relative mouse mode of the desktop client (null on phones)\n'
    '  final RxBool? relativeMouse;\n'
    '  final VoidCallback? onRelativeMouse;\n')
assert REMOTE_UI.count(REMOTE_FIELDS_V4_OLD) == 1
REMOTE_UI = REMOTE_UI.replace(REMOTE_FIELDS_V4_OLD, REMOTE_FIELDS_V4_NEW)
OVERLAY_CTOR_V2 = OVERLAY_CTOR
OVERLAY_CTOR = OVERLAY_CTOR_V2 + '      this.relativeMouse,\n      this.onRelativeMouse,\n'
COMMON_ARGS_V2 = COMMON_ARGS
COMMON_ARGS = COMMON_ARGS_V2 + (
    '      relativeMouse: isDesktop ? session.inputModel.relativeMouseMode : null,\n'
    '      onRelativeMouse: isDesktop ? session.inputModel.toggleRelativeMouseMode : null,\n')
MIGRATIONS += [
    (OVERLAY, REMOTE_UI_V4, REMOTE_UI),
    (OVERLAY, OVERLAY_CTOR_V2, OVERLAY_CTOR),
    ('flutter/lib/common.dart', COMMON_ARGS_V2, COMMON_ARGS),
]
# Телефон (11.12, владелец: «при переносе пальца попадает в случайное место… если курсор бы не передвигался
# при пальце»): для приставки Android телефон всегда в режиме касаний — касание шлёт точку пальца. Значок мыши
# и на телефоне включает относительный режим; пока он включён, телефон — тачпад (режим «мышь» upstream:
# ведение пальцем — смещение, касание — щелчок там, где курсор), без абсолютных перемещений курсора.
COMMON_ARGS_V3 = COMMON_ARGS
# новые строки — сразу после onHidePressed: так ни одна прежняя версия (V1–V3) не входит в новую целиком
# и старые миграции не срабатывают повторно
_HIDE = '      onHidePressed: onHide,\n'
assert COMMON_ARGS_V2.startswith(_HIDE)
COMMON_ARGS = _HIDE + (
    '      relativeMouse: session.inputModel.relativeMouseMode,\n'
    '      onRelativeMouse: session.inputModel.toggleRelativeMouseMode,\n') + COMMON_ARGS_V2[len(_HIDE):]
MIGRATIONS += [('flutter/lib/common.dart', COMMON_ARGS_V3, COMMON_ARGS)]
REMOTE_INPUT = 'flutter/lib/common/widgets/remote_input.dart'
MOBILE_REL = [
    (REMOTE_INPUT,
     '  bool get handleTouch => (isDesktop || isWebDesktop) || ffiModel.touchMode;\n',
     '  // RustDeskAD #106: in relative mouse mode a phone is a touchpad (mouse mode), not touch\n'
     '  bool get handleTouch => (isDesktop || isWebDesktop) ||\n'
     '      (ffiModel.touchMode && !inputModel.relativeMouseMode.value);\n'),
    (REMOTE_INPUT,
     '      if (!visible.contains(Offset(cursorX, cursorY))) {\n',
     '      if (!inputModel.relativeMouseMode.value &&  // RustDeskAD #106: no absolute jump\n'
     '          !visible.contains(Offset(cursorX, cursorY))) {\n'),
]
MOBILE_REMOTE_PAGE = 'flutter/lib/mobile/pages/remote_page.dart'
MOBILE_HINT_ANCHOR = '  Widget withKeyHelpTools(Widget body) => Stack(children: [\n        Positioned.fill(child: body),\n'
MOBILE_HINT = '''        // RustDeskAD #106: visible hint while relative mouse mode is on
        Positioned(
            top: 8,
            left: 0,
            right: 0,
            child: IgnorePointer(
                child: Obx(() => gFFI.inputModel.relativeMouseMode.value
                    ? Center(
                        child: Container(
                            padding: const EdgeInsets.symmetric(
                                horizontal: 12, vertical: 5),
                            decoration: BoxDecoration(
                                color: Colors.black.withOpacity(0.45),
                                borderRadius: BorderRadius.circular(8)),
                            child: const Text(
                                'Палец — тачпад · выход: значок мыши в пульте',
                                style: TextStyle(
                                    color: Colors.white70, fontSize: 13))))
                    : const SizedBox.shrink()))),
'''
# Постоянная полупрозрачная надпись в окне сеанса, пока включён относительный режим (upstream — только toast).
DESKTOP_REMOTE_PAGE = 'flutter/lib/desktop/pages/remote_page.dart'
REL_HINT_ANCHOR = '                  child: getBodyForDesktop(context))),\n'
REL_HINT = '''          // RustDeskAD #106: visible hint while relative mouse mode is on
          Positioned(
              top: 12,
              left: 0,
              right: 0,
              child: IgnorePointer(
                  child: Obx(() => _ffi.inputModel.relativeMouseMode.value
                      ? Center(
                          child: Container(
                              padding: const EdgeInsets.symmetric(
                                  horizontal: 14, vertical: 6),
                              decoration: BoxDecoration(
                                  color: Colors.black.withOpacity(0.45),
                                  borderRadius: BorderRadius.circular(8)),
                              child: Text(
                                  'Мышь управляет приставкой · выход: ${isMacOS ? 'Cmd+G' : 'Ctrl+Alt'}',
                                  style: const TextStyle(
                                      color: Colors.white70, fontSize: 14))))
                      : const SizedBox.shrink()))),
'''
# Сборка 27 (11.12, владелец: «в виндусе мышь не активна, включается после нажатия на кнопку»; «на телефоне
# обычное касание работает ужасно… отключим»; «рядом с иконкой мыши заведем вторую»): на ТВ-приставке
# обычная (абсолютная) мышь по умолчанию выключена (AdInput.absOn, x 105/104 — второй значок «стрелка»,
# только ПК); ПК — относительный режим только по значку мыши, надпись «мышь выключена»; телефон — тачпад
# включается сам при подключении к ТВ-приставке, значка мыши на телефоне нет.
RDAD_ABS_ANCHOR = '// This function must be kept the same as the one in rust and sciter code.\n'
RDAD_ABS = '''
// RustDeskAD #106: "plain mouse" (absolute) chosen for this TV connection; TV = the box sent rdad_input
final RxBool rdadAbsMouse = false.obs;
String rdadAbsFor = '';
bool rdadAbsOn(String? info) => rdadAbsMouse.value && rdadAbsFor == (info ?? '');
bool rdadIsTv(FFI ffi) => ffi.ffiModel.pi.platformAdditions['rdad_input'] != null;
'''
REMOTE_UI_V5 = REMOTE_UI
REMOTE_MOUSE_FIELDS_V5 = REMOTE_MOUSE_FIELDS_V4.replace(
    '    if (rel == null || toggle == null) return const SizedBox.shrink();\n',
    '    if (!isDesktop || rel == null || toggle == null) return const SizedBox.shrink();  // phone: always touchpad\n'
) + '''  Widget _absToggle() {
    if (!isDesktop || onInputMode == null) return const SizedBox.shrink();
    return Obx(() {
      final on = rdadAbsOn(inputInfo);
      return IconButton(
          tooltip: on
              ? 'Обычная мышь включена (на ТВ неточно; нажать — выключить)'
              : 'Обычная мышь (на ТВ неточно)',
          color: on ? Colors.lightGreenAccent : Colors.white,
          splashRadius: kDesktopIconButtonSplashRadius,
          iconSize: 22 * scale,
          icon: const Icon(Icons.near_me),
          onPressed: () {
            rdadAbsFor = inputInfo ?? '';
            rdadAbsMouse.value = !on;
            onInputMode?.call(on ? 104 : 105);
          });
    });
  }

'''
assert '!isDesktop || rel == null' in REMOTE_MOUSE_FIELDS_V5
REMOTE_MENU_ROW_V4 = REMOTE_MENU_ROW_V3.replace('children: [_mouseToggle()]),', 'children: [_mouseToggle(), _absToggle()]),')
assert REMOTE_UI_V5.count(REMOTE_MOUSE_FIELDS_V4) == 1 and REMOTE_UI_V5.count(REMOTE_MENU_ROW_V3) == 1
REMOTE_UI = REMOTE_UI_V5.replace(REMOTE_MOUSE_FIELDS_V4, REMOTE_MOUSE_FIELDS_V5).replace(
    REMOTE_MENU_ROW_V3, REMOTE_MENU_ROW_V4)
MIGRATIONS += [(OVERLAY, REMOTE_UI_V5, REMOTE_UI)]
REL_HINT_V1 = REL_HINT
REL_HINT = '''          // RustDeskAD #106: visible hint while relative mouse mode is on; TV box: plain mouse is off
          Positioned(
              top: 12,
              left: 0,
              right: 0,
              child: IgnorePointer(
                  child: Obx(() {
                final rel = _ffi.inputModel.relativeMouseMode.value;
                final tv = _ffi.ffiModel.pi.isSet.value && rdadIsTv(_ffi);
                final abs = rdadAbsOn(
                    _ffi.ffiModel.pi.platformAdditions['rdad_input']?.toString());
                final text = rel
                    ? 'Мышь управляет приставкой · выход: ${isMacOS ? 'Cmd+G' : 'Ctrl+Alt'}'
                    : (tv && !abs ? 'Мышь выключена · включить — значок мыши в пульте' : '');
                if (text.isEmpty) return const SizedBox.shrink();
                return Center(
                    child: Container(
                        padding: const EdgeInsets.symmetric(
                            horizontal: 14, vertical: 6),
                        decoration: BoxDecoration(
                            color: Colors.black.withOpacity(0.45),
                            borderRadius: BorderRadius.circular(8)),
                        child: Text(text,
                            style: const TextStyle(
                                color: Colors.white70, fontSize: 14))));
              }))),
'''
MIGRATIONS += [(DESKTOP_REMOTE_PAGE, REL_HINT_V1, REL_HINT)]
MOBILE_HINT_V1 = MOBILE_HINT
MOBILE_HINT = '''        // RustDeskAD #106: TV box — the phone is a touchpad (relative mode turns on by itself), with a hint
        Positioned(
            top: 8,
            left: 0,
            right: 0,
            child: IgnorePointer(child: Obx(() {
              final rel = gFFI.inputModel.relativeMouseMode.value;
              final tv = gFFI.ffiModel.pi.isSet.value && rdadIsTv(gFFI);
              if (tv && !rel && gFFI.inputModel.isRelativeMouseModeSupported) {
                WidgetsBinding.instance.addPostFrameCallback((_) {
                  if (!gFFI.inputModel.relativeMouseMode.value) {
                    gFFI.inputModel.setRelativeMouseMode(true);
                  }
                });
              }
              if (!rel) return const SizedBox.shrink();
              return Center(
                  child: Container(
                      padding: const EdgeInsets.symmetric(
                          horizontal: 12, vertical: 5),
                      decoration: BoxDecoration(
                          color: Colors.black.withOpacity(0.45),
                          borderRadius: BorderRadius.circular(8)),
                      child: const Text('Палец — тачпад',
                          style: TextStyle(
                              color: Colors.white70, fontSize: 13))));
            }))),
'''
MIGRATIONS += [(MOBILE_REMOTE_PAGE, MOBILE_HINT_V1, MOBILE_HINT)]
# Rust: способы ввода приставки в platform_additions (на Android upstream их не заполняет)
CONN_RS = 'src/server/connection.rs'
CONN_ADDITIONS_OLD = ('        #[cfg(any(target_os = "linux", target_os = "windows", target_os = "macos"))]\n'
                      '        if !platform_additions.is_empty() {\n'
                      '            pi.platform_additions = serde_json::to_string(&platform_additions).unwrap_or("".into());\n'
                      '        }\n')
CONN_ADDITIONS_NEW = CONN_ADDITIONS_OLD + (
    '        // RustDeskAD #106: input methods of this TV box (AdInput.describe) for the remote\'s list\n'
    '        #[cfg(target_os = "android")]\n'
    '        if let Ok(v) = scrap::android::call_main_service_get_by_name("rdad_input") {\n'
    '            if !v.is_empty() {\n'
    '                let mut additions = serde_json::Map::new();\n'
    '                additions.insert("rdad_input".into(), json!(v));\n'
    '                pi.platform_additions = serde_json::to_string(&additions).unwrap_or_default();\n'
    '            }\n'
    '        }\n')
SERVICE_GET_OLD = '            "is_start" -> {\n                isStart.toString()\n            }\n'
SERVICE_GET_NEW = SERVICE_GET_OLD + '            "rdad_input" -> AdInput.describe(this)  // RustDeskAD #106\n'

# Запуск службы без вопроса о папке журналов (09.12.2026, #104, просьба владельца «чтоб не просила»):
# upstream 1.5.3 при каждом запуске просит выбрать Android → media через системный проводник (SAF). На Dune
# вместо DocumentsUI сторонний TV File Picker — выбор не принимается, каждый раз ошибка. Не спрашиваем:
# уже выданная папка работает как раньше; без неё журналы только в logcat (файлы в папке приложения — позже).
LOG_PROMPT_OLD = '      if (ready) return true;\n      if (!await _confirmLogFolder()) return false;\n'
LOG_PROMPT_NEW = ('      if (ready) return true;\n'
                  '      // RustDeskAD: do not ask for a log folder on service start (TV pickers are often unusable)\n'
                  '      if (ready == false) return false;\n'
                  '      if (!await _confirmLogFolder()) return false;\n')

# Проверка обновлений на api.rustdesk.com выключена (#104): иначе клиент предлагает официальный RustDesk,
# который заменил бы наши правки. Обновления — наши выпуски (Obtainium; для ПК — #111).
UPDATE_CHECK_OLD = 'pub fn check_software_update() {\n    if is_custom_client() {\n'
UPDATE_CHECK_NEW = ('pub fn check_software_update() {\n'
                    '    // RustDeskAD: no update check against api.rustdesk.com (our releases only)\n'
                    '    if true || is_custom_client() {\n')

# Ссылка на страницу выпусков в Windows-версии (просьба владельца 10.12.2026: «ссылку на страницу загрузки
# новых версий вставь в виндус версию»). Проверка обновлений rustdesk.com отключена (выше), встроенное
# скачивание/установка upstream привязано к rustdesk/rustdesk — не используем (автообновление не согласовано).
# Под логотипом главного окна — ссылка, открывает выпуски форка в браузере; только Windows.
RELEASES_URL = 'https://github.com/adtomsk/RustDeskAD/releases'
DESKTOP_HOME = 'flutter/lib/desktop/pages/desktop_home_page.dart'
RELEASES_LINK_OLD = ('        child: loadLogo(),\n'
                     '      ),\n'
                     '      buildTip(context),\n')
RELEASES_LINK_NEW = ('        child: loadLogo(),\n'
                     '      ),\n'
                     '      if (isWindows)  // RustDeskAD: link to our releases page\n'
                     '        Align(\n'
                     '          alignment: Alignment.center,\n'
                     '          child: InkWell(\n'
                     f"            onTap: () => launchUrl(Uri.parse('{RELEASES_URL}')),\n"
                     '            child: Text(\n'
                     "              'Новые версии RustDeskAD',\n"
                     '              style: const TextStyle(\n'
                     '                  fontSize: 12, decoration: TextDecoration.underline),\n'
                     '            ),\n'
                     '          ),\n'
                     '        ),\n'
                     '      buildTip(context),\n')
# #111 (11.12.2026, «кнопку проверить обновление и обновить … либо обнови сам, либо скачай»): рядом со ссылкой —
# «Проверить обновление» (ad/assets: flutter/lib/desktop/widgets/rdad_update.dart). Только выпуски форка
# (releases.atom, без api.github.com); «Обновить» — только по нажатию: скачать x86_64 exe, SHA-256 со страницы
# выпуска, установка upstream-функцией update_to_verified (ключ rdad-update-me в main_set_common, запрос UAC);
# иначе — страница выпуска. Номер сборки N — --dart-define=AD_BUILD в build.py.
RELEASES_LINK_V1 = RELEASES_LINK_NEW
RELEASES_LINK_NEW = ('        child: loadLogo(),\n'
                     '      ),\n'
                     '      if (isWindows)  // RustDeskAD: our releases page and update check (#111)\n'
                     '        Align(\n'
                     '          alignment: Alignment.center,\n'
                     '          child: Wrap(spacing: 12, children: [\n'
                     '            InkWell(\n'
                     f"              onTap: () => launchUrl(Uri.parse('{RELEASES_URL}')),\n"
                     '              child: Text(\n'
                     "                'Новые версии RustDeskAD',\n"
                     '                style: const TextStyle(\n'
                     '                    fontSize: 12, decoration: TextDecoration.underline),\n'
                     '              ),\n'
                     '            ),\n'
                     '            InkWell(\n'
                     '              onTap: () => rdadCheckUpdate(),\n'
                     '              child: Text(\n'
                     "                'Проверить обновление',\n"
                     '                style: const TextStyle(\n'
                     '                    fontSize: 12, decoration: TextDecoration.underline),\n'
                     '              ),\n'
                     '            ),\n'
                     '          ]),\n'
                     '        ),\n'
                     '      buildTip(context),\n')
MIGRATIONS += [(DESKTOP_HOME, RELEASES_LINK_V1, RELEASES_LINK_NEW)]  # ссылка 10.12 -> ссылка + проверка
RDAD_IMPORT_OLD = "import 'package:flutter_hbb/desktop/widgets/update_progress.dart';\n"
RDAD_IMPORT_NEW = RDAD_IMPORT_OLD + "import 'package:flutter_hbb/desktop/widgets/rdad_update.dart';  // RustDeskAD #111\n"
BUILD_PY = 'build.py'
BUILD_WIN_OLD = "    system2('flutter build windows --release')\n"
BUILD_WIN_NEW = ("    # RustDeskAD #111: build number N for the update check\n"
                 "    system2('flutter build windows --release --dart-define=AD_BUILD=' + os.environ.get('AD_BUILD', ''))\n")
FLUTTER_FFI = 'src/flutter_ffi.rs'
UPDATE_ME_OLD = '    if _key == "remove-downloader" {\n'
UPDATE_ME_NEW = ('    // RustDeskAD #111: update from our fork releases: the exe was downloaded by rdad_update.dart; size and\n'
                 '    // SHA-256 (from the release page) are checked again by update_to_verified, which runs "exe --update".\n'
                 '    #[cfg(target_os = "windows")]\n'
                 '    if _key == "rdad-update-me" {\n'
                 '        let v: serde_json::Value = serde_json::from_str(&_value).unwrap_or_default();\n'
                 '        let file = v["file"].as_str().unwrap_or_default().to_owned();\n'
                 '        let sha256 = v["sha256"].as_str().unwrap_or_default().to_lowercase();\n'
                 '        let res: hbb_common::ResultType<()> = (|| {\n'
                 '            if !file.to_lowercase().ends_with(".exe") {\n'
                 '                hbb_common::bail!("not an exe: {}", file);\n'
                 '            }\n'
                 '            if sha256.len() != 64 || !sha256.chars().all(|c| c.is_ascii_hexdigit()) {\n'
                 '                hbb_common::bail!("bad sha256");\n'
                 '            }\n'
                 '            let size = std::fs::metadata(&file)?.len();\n'
                 '            crate::platform::update_to_verified(&file, &sha256, size)\n'
                 '        })();\n'
                 '        if let Err(e) = res {\n'
                 '            log::error!("RustDeskAD update failed: {}", e);\n'
                 '            push_update_me_error(format!("RustDeskAD update: {}", e));\n'
                 '        }\n'
                 '    }\n'
                 + UPDATE_ME_OLD)

# (файл, было, стало)
FLOATING_SERVICE = 'flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/FloatingWindowService.kt'

REPLACEMENTS = [
    (FLOATING_SERVICE, '    @SuppressLint("ClickableViewAccessibility")\n    private fun createView(windowManager: WindowManager) {\n',
     '    private val isTvOverlay by lazy {\n        packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)\n    }\n\n    private fun createTvDot(windowManager: WindowManager) {\n        val dp = resources.displayMetrics.density\n        val size = (8 * dp + 0.5f).toInt().coerceAtLeast(1)\n        val inset = (24 * dp + 0.5f).toInt()\n        floatingView.background = android.graphics.drawable.GradientDrawable().apply {\n            shape = android.graphics.drawable.GradientDrawable.OVAL\n            setColor(0x99FFFFFF.toInt())\n        }\n        floatingView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO\n        layoutParams = WindowManager.LayoutParams(\n            size, size,\n            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)\n                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY\n            else WindowManager.LayoutParams.TYPE_PHONE,\n            FLAG_LAYOUT_IN_SCREEN or FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,\n            PixelFormat.TRANSLUCENT\n        ).apply {\n            gravity = Gravity.TOP or Gravity.RIGHT\n            x = inset\n            y = inset\n        }\n        keepScreenOn = when (FFI.getLocalOption("keep-screen-on").lowercase()) {\n            "never" -> KeepScreenOn.NEVER\n            "service-on" -> KeepScreenOn.SERVICE_ON\n            else -> KeepScreenOn.DURING_CONTROLLED\n        }\n        updateKeepScreenOnLayoutParams()\n        windowManager.addView(floatingView, layoutParams)\n        viewCreated = true\n    }\n\n    @SuppressLint("ClickableViewAccessibility")\n    private fun createView(windowManager: WindowManager) {\n'),
    (FLOATING_SERVICE, '        floatingView = ImageView(this)\n        viewCreated = true\n',
     '        floatingView = ImageView(this)\n        if (isTvOverlay) {\n            createTvDot(windowManager)\n            return\n        }\n        viewCreated = true\n'),
    (FLOATING_SERVICE, '        super.onConfigurationChanged(newConfig)\n',
     '        super.onConfigurationChanged(newConfig)\n        if (isTvOverlay) return\n'),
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
    # экранный пульт (07.12.2026, просьба владельца «прям имитацией пульта»): крестовина + ОК,
    # Назад/Домой, громкость, Недавние, скрыть — вместо панели «Назад/Домой/Недавние» (ПК и телефон)
    (OVERLAY, '      this.onHidePressed,\n', OVERLAY_CTOR),
    (OVERLAY, OVERLAY_IMPORT_OLD, OVERLAY_IMPORT_NEW),
    (OVERLAY,
     '  final VoidCallback? onHidePressed;\n\n  @override\n  Widget build(BuildContext context) {\n'
     '    return Draggable(\n',
     REMOTE_UI),
    ('flutter/lib/common.dart', OVERLAY_SIZE_OLD, OVERLAY_SIZE),
    ('flutter/lib/common.dart', '      onHidePressed: onHide,\n', COMMON_ARGS),
    (CONN_RS, CONN_ADDITIONS_OLD, CONN_ADDITIONS_NEW),
    (MAIN_SERVICE, SERVICE_GET_OLD, SERVICE_GET_NEW),
]

# Версия RustDeskAD (решение владельца 07.12.2026): версия upstream + 4-я цифра — номер нашей сборки,
# 1.5.3.N (N = номер запуска workflow RustDeskAD). versionCode = код upstream из pubspec × 1000 + N —
# растёт с каждой сборкой и при переходе на новый upstream. Выпуск — свой тег rustdeskad-1.5.3.N
# (Obtainium видит каждую сборку как обновление). Без входа ad-build сборка как у upstream.
WORKFLOW = '.github/workflows/flutter-build.yml'
AD_ARGS = ('              AD_ARGS=()  # RustDeskAD: версия ${VERSION}.N, versionCode = код pubspec * 1000 + N\n'
           '              if [ -n "${AD_BUILD}" ]; then AD_ARGS=(--build-name "${VERSION}.${AD_BUILD}" '
           '--build-number "$(( $(sed -n \'s/^version: .*+//p\' pubspec.yaml) * 1000 + AD_BUILD ))"); fi\n')
FLUTTER_APK = '              flutter build apk "--${{ matrix.job.reltype }}" --target-platform %s --split-per-abi'
AD_INPUT_META = '      publish-update-metadata:\n        type: boolean\n        default: false\n'
AD_INPUT_BUILD = '      ad-build:  # RustDeskAD: номер сборки N для версии ${VERSION}.N\n        type: string\n        default: ""\n'
# тестовая сборка без выпуска (10.12.2026): ad-release: "no" → шаги выпуска пропускаются
# (условие ставит ad/trim_workflow.py), Obtainium на приставках её не увидит
AD_INPUT_RELEASE = ('      ad-release:  # RustDeskAD: "no" — тестовая сборка, только файлы в Actions, без выпуска\n'
                    '        type: string\n        default: ""\n')
# env: AD_BUILD (номер сборки) и AD_RELEASE (тестовая сборка без выпуска) — перед NDK_VERSION
AD_ENV_NEW = '\n  AD_BUILD: "${{ inputs.ad-build }}"\n  AD_RELEASE: "${{ inputs.ad-release }}"\n  NDK_VERSION: "'
MIGRATIONS += [  # ветка ad до 10.12.2026: без AD_RELEASE
    (WORKFLOW, '\n  AD_BUILD: "${{ inputs.ad-build }}"\n  NDK_VERSION: "', AD_ENV_NEW),
    (WORKFLOW, AD_INPUT_META + AD_INPUT_BUILD, AD_INPUT_META + AD_INPUT_BUILD + AD_INPUT_RELEASE),
]
REPLACEMENTS += [
    (WORKFLOW, AD_INPUT_META, AD_INPUT_META + AD_INPUT_BUILD + AD_INPUT_RELEASE),
    # якорь без номера версии upstream: AD_BUILD/AD_RELEASE встают перед NDK_VERSION (сразу после VERSION)
    (WORKFLOW, '\n  NDK_VERSION: "', AD_ENV_NEW),
] + [
    (WORKFLOW, FLUTTER_APK % plat + '\n', AD_ARGS + FLUTTER_APK % plat + ' "${AD_ARGS[@]}"\n')
    for plat in ('android-arm64', 'android-arm')
]

# Звук по умолчанию выключен (решение владельца 09.12.2026: «нам по умолчанию звук не нужен»). Запись звука
# экрана создаётся только после явного включения в приложении (локальная настройка ad-enable-audio = Y).
# Причина: прошивка Dune Pro Vision 4K (Android 11) аварийно завершает процесс в AudioRecord.getMinBufferSize
# (48 кГц, stereo, PCM_FLOAT) — upstream создаёт запись на Android 11+ независимо от настройки звука.
AUDIO_HANDLE = 'flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/AudioRecordHandle.kt'
AUDIO_GATE_OLD = ('    fun createAudioRecorder(inVoiceCall: Boolean, mediaProjection: MediaProjection?): Boolean {\n'
                  '        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {\n'
                  '            return false\n'
                  '        }\n')
AUDIO_GATE_NEW = (AUDIO_GATE_OLD +
                  '        // RustDeskAD: sound is off by default — capture only after an explicit toggle in the app\n'
                  '        if (!inVoiceCall && FFI.getLocalOption("ad-enable-audio") != "Y") {\n'
                  '            Log.d(logTag, "createAudioRecorder skipped: audio off (RustDeskAD default)")\n'
                  '            return false\n'
                  '        }\n')
SERVER_MODEL = 'flutter/lib/models/server_model.dart'
REPLACEMENTS += [
    (AUDIO_HANDLE, AUDIO_GATE_OLD, AUDIO_GATE_NEW),
    (SERVER_MODEL,
     "      _audioOk = audioOption != 'N';\n",
     "      // RustDeskAD: sound off by default, on only after an explicit toggle in the app\n"
     "      _audioOk = audioOption != 'N' &&\n"
     "          bind.mainGetLocalOption(key: 'ad-enable-audio') == 'Y';\n"
     "      if (!_audioOk) bind.mainSetOption(key: kOptionEnableAudio, value: 'N');\n"),
    (SERVER_MODEL,
     "        key: kOptionEnableAudio, value: _audioOk ? defaultOptionYes : 'N');\n",
     "        key: kOptionEnableAudio, value: _audioOk ? defaultOptionYes : 'N');\n"
     "    bind.mainSetLocalOption(key: 'ad-enable-audio', value: _audioOk ? 'Y' : 'N');\n"),
]

# #103 (11.12.2026, владелец: «делаем брендинг»): видимые надписи «RustDesk» → «RustDeskAD». APP_NAME НЕ меняем:
# от него зависят каталог настроек Android (ID, ключи), is_custom_client, пути и служба Windows. Поэтому и ярлыки
# Windows («RustDesk.lnk», «RustDesk Tray.lnk») остаются: их имя строит установщик из APP_NAME, и по тому же
# имени их удаляют обновление и деинсталляция — переименование оставило бы мёртвые ярлыки. Текст интерфейса —
# rdadBrand() при показе перевода (ключи переводов с {RustDesk} не трогаем); «RustDeskAD» не удваивается.
RDAD_BRAND_FUNC = ("\n// RustDeskAD #103: shown name of the app (APP_NAME stays RustDesk: settings dir, paths, service)\n"
                   "String rdadBrand(String s) => s.replaceAll(RegExp(r'RustDesk(?![A-Za-z])'), 'RustDeskAD');\n")
K_DIR = 'flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/'
BRANDING = [
    ('flutter/android/app/src/main/AndroidManifest.xml',
     '            android:label="RustDesk Input"\n', '            android:label="RustDeskAD Input"\n'),
    ('flutter/android/app/src/main/res/values/strings.xml',
     '    <string name="app_name">RustDesk</string>\n', '    <string name="app_name">RustDeskAD</string>\n'),
    ('flutter/android/app/src/main/res/values/strings.xml',
     'using virtual touch, when RustDesk screen sharing is established', 'using virtual touch, when RustDeskAD screen sharing is established'),
    (K_DIR + 'BootReceiver.kt',
     'Toast.makeText(context, "RustDesk is Open", Toast.LENGTH_LONG)', 'Toast.makeText(context, "RustDeskAD is Open", Toast.LENGTH_LONG)'),
    (K_DIR + 'FloatingWindowService.kt',
     'translate("Show RustDesk"))\n', 'translate("Show RustDesk").replace("RustDesk", "RustDeskAD"))  // RustDeskAD #103\n'),
    (K_DIR + 'MainService.kt',
     'const val DEFAULT_NOTIFY_TITLE = "RustDesk"\n', 'const val DEFAULT_NOTIFY_TITLE = "RustDeskAD"  // RustDeskAD #103\n'),
    (K_DIR + 'MainService.kt',
     '            val channelName = "RustDesk Service"\n', '            val channelName = "RustDeskAD Service"\n'),
    (K_DIR + 'MainService.kt',
     '                description = "RustDesk Service Channel"\n', '                description = "RustDeskAD Service Channel"\n'),
    ('flutter/lib/common.dart',
     '  return platformFFI.translate(name, localeName);\n}\n',
     '  return rdadBrand(platformFFI.translate(name, localeName));  // RustDeskAD #103\n}\n' + RDAD_BRAND_FUNC),
    ('flutter/lib/common.dart',
     '  final name = bind.mainGetAppNameSync();\n  switch (overrideType ?? kWindowType) {\n',
     '  final name = rdadBrand(bind.mainGetAppNameSync());  // RustDeskAD #103: window title\n'
     '  switch (overrideType ?? kWindowType) {\n'),
    ('flutter/lib/main.dart',
     '              : bind.mainGetAppNameSync(),\n', '              : rdadBrand(bind.mainGetAppNameSync()),  // RustDeskAD #103\n'),
    ('flutter/lib/mobile/pages/home_page.dart',
     '    return Text(bind.mainGetAppNameSync());\n', '    return Text(rdadBrand(bind.mainGetAppNameSync()));  // RustDeskAD #103\n'),
    ('src/tray.rs',
     '                crate::get_app_name(),\n                translate("Service is running".to_owned()),\n',
     '                crate::get_app_name() + "AD",  // RustDeskAD #103: tray tooltip\n'
     '                translate("Service is running".to_owned()),\n'),
    ('src/tray.rs',
     '                crate::get_app_name(),\n                translate("Ready".to_owned()),\n',
     '                crate::get_app_name() + "AD",  // RustDeskAD #103\n                translate("Ready".to_owned()),\n'),
]

REPLACEMENTS += BRANDING
REPLACEMENTS += [
    ('flutter/lib/utils/android_documents.dart', LOG_PROMPT_OLD, LOG_PROMPT_NEW),
    ('src/common.rs', UPDATE_CHECK_OLD, UPDATE_CHECK_NEW),
    (DESKTOP_HOME, RELEASES_LINK_OLD, RELEASES_LINK_NEW),
    (DESKTOP_HOME, RDAD_IMPORT_OLD, RDAD_IMPORT_NEW),
    (BUILD_PY, BUILD_WIN_OLD, BUILD_WIN_NEW),
    (FLUTTER_FFI, UPDATE_ME_OLD, UPDATE_ME_NEW),
    (INPUT_SERVICE, MOUSE_HOOK_OLD, MOUSE_HOOK_NEW),
    (INPUT_SERVICE, RECENTS_HOOK_OLD, RECENTS_HOOK_NEW),
    (INPUT_SERVICE, HOME_HOOK_OLD, HOME_HOOK_NEW),
    (MAIN_APP, CRASH_HOOK_OLD, CRASH_HOOK_NEW),
    ('flutter/android/app/src/main/AndroidManifest.xml', MANIFEST_QUERIES_OLD, MANIFEST_QUERIES_NEW),
    ('flutter/android/app/src/main/AndroidManifest.xml', MANIFEST_WSS_OLD, MANIFEST_WSS_NEW),
    ('flutter/android/app/src/main/AndroidManifest.xml', MANIFEST_IME_OLD, MANIFEST_IME_NEW),
    (PROGUARD, PROGUARD_OLD, PROGUARD_NEW),
    (MAIN_SERVICE, STOP_HOOK_OLD, STOP_HOOK_NEW),
]

# Do not log input payloads or accessibility nodes: both can contain private text.
REPLACEMENTS += [
    (INPUT_SERVICE, '        Log.d(logTag, "onKeyEvent $keyEvent textToCommit:$textToCommit")\n',
     '        // RustDeskAD: omit private input log 1.\n'),
    (INPUT_SERVICE, '                    Log.d(logTag, "possibleNodes:$possibleNodes")\n',
     '                    // RustDeskAD: omit private input log 2.\n'),
    (INPUT_SERVICE, '        Log.d(logTag, "focusInput:$focusInput focusAccessibilityInput:$focusAccessibilityInput rootInActiveWindow:$rootInActiveWindow")\n',
     '        // RustDeskAD: omit private input log 3.\n'),
    (INPUT_SERVICE, '        Log.d(logTag, "childFromFocusInput:$childFromFocusInput")\n',
     '        // RustDeskAD: omit private input log 4.\n'),
    (INPUT_SERVICE, '        Log.d(logTag, "childFromFocusAccessibilityInput:$childFromFocusAccessibilityInput")\n',
     '        // RustDeskAD: omit private input log 5.\n'),
    (INPUT_SERVICE, '        Log.d(logTag, "existing text:$text textToCommit:$textToCommit textSelectionStart:$textSelectionStart textSelectionEnd:$textSelectionEnd")\n',
     '        // RustDeskAD: omit private input log 6.\n'),
]


# Send plain text only on an explicit desktop click, through the existing session.
DESKTOP_TOOLBAR = 'flutter/lib/desktop/widgets/remote_toolbar.dart'
PASTE_ANCHOR = '    toolbarItems.add(_ChatMenu(id: widget.id, ffi: widget.ffi));\n'
PASTE_BUTTON = """    if (!isWeb && widget.ffi.connType == ConnType.defaultConn &&
        pi.platform == kPeerPlatformAndroid) {
      // No Obx: keyboard/viewOnly are ChangeNotifier fields, Obx without Rx throws (gray screen).
      toolbarItems.add(Builder(builder: (context) {
        final ffi = widget.ffi;
        final model = ffi.ffiModel;
        if (model.keyboard && !model.viewOnly) {
          return IconButton(
            tooltip: 'Вставить текст',
            icon: const Icon(Icons.content_paste),
            onPressed: () async {
              final data = await Clipboard.getData(Clipboard.kTextPlain);
              final text = data?.text;
              if (!mounted || widget.ffi != ffi || !model.keyboard ||
                  model.viewOnly || text == null || text.isEmpty) return;
              bind.sessionInputString(sessionId: ffi.sessionId, value: text);
            },
          );
        }
        return const Offstage();
      }));
    }
"""
REPLACEMENTS += [(DESKTOP_TOOLBAR, PASTE_ANCHOR, PASTE_BUTTON + PASTE_ANCHOR)]
REPLACEMENTS += [(DESKTOP_REMOTE_PAGE, REL_HINT_ANCHOR, REL_HINT_ANCHOR + REL_HINT)]
REPLACEMENTS += MOBILE_REL + [(MOBILE_REMOTE_PAGE, MOBILE_HINT_ANCHOR, MOBILE_HINT_ANCHOR + MOBILE_HINT)]
REPLACEMENTS += [('flutter/lib/common.dart', RDAD_ABS_ANCHOR, RDAD_ABS.lstrip('\n') + '\n' + RDAD_ABS_ANCHOR)]

MAIN_ACTIVITY = 'flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/MainActivity.kt'
SERVER_PAGE = 'flutter/lib/mobile/pages/server_page.dart'
HELP_NATIVE_ANCHOR = '            when (call.method) {\n                "init_service" -> {\n'
HELP_NATIVE = """            when (call.method) {
                "rustdeskad_is_tv" -> result.success(packageManager.hasSystemFeature(
                    android.content.pm.PackageManager.FEATURE_LEANBACK
                ))
                "rustdeskad_help_open" -> {
                    val tv = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
                    if (!tv) {
                        result.success(false)
                    } else {
                        RustDeskHelpActivity.rememberId(this, call.arguments as? String)
                        startActivity(Intent(this, RustDeskHelpActivity::class.java))
                        result.success(true)
                    }
                }
                "rustdeskad_help_id" -> {
                    val tv = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
                    if (tv) RustDeskHelpActivity.rememberId(this, call.arguments as? String)
                    result.success(tv)
                }
                "init_service" -> {
"""
HELP_PAGE_ANCHOR = '                        const PermissionChecker(),\n'
HELP_PAGE = """                        const PermissionChecker(),
                        if (isAndroid) const _RustDeskAdHelpButton(),
"""
HELP_WIDGET_ANCHOR = '\nvoid checkService() async {\n'
HELP_WIDGET = """
class _RustDeskAdHelpButton extends StatefulWidget {
  const _RustDeskAdHelpButton();
  @override
  State<_RustDeskAdHelpButton> createState() => _RustDeskAdHelpButtonState();
}

class _RustDeskAdHelpButtonState extends State<_RustDeskAdHelpButton> {
  bool _isTv = false;

  @override
  void initState() {
    super.initState();
    _configure();
  }

  Future<void> _configure() async {
    try {
      final tv = await gFFI.invokeMethodWithResult<bool>('rustdeskad_is_tv');
      if (!mounted || tv != true) return;
      setState(() => _isTv = true);
      final id = await bind.mainGetMyId();
      if (mounted) await gFFI.invokeMethod('rustdeskad_help_id', id);
    } catch (_) {
      // Do not log request data or expand visibility on failure.
    }
  }

  @override
  Widget build(BuildContext context) => !_isTv
      ? const SizedBox.shrink()
      : ElevatedButton.icon(
          icon: const Icon(Icons.help_outline),
          label: const Text('Позвать на помощь'),
          onPressed: () async {
            try {
              final id = await bind.mainGetMyId();
              if (mounted) await gFFI.invokeMethod('rustdeskad_help_open', id);
            } catch (_) {
              if (mounted) showToast('Не удалось открыть запрос помощи');
            }
          },
        );
}
"""
MANIFEST_PATH = 'flutter/android/app/src/main/AndroidManifest.xml'
HELP_ACTIVITY_ANCHOR = '    </application>\n'
HELP_ACTIVITY = """        <activity
            android:name=".RustDeskHelpActivity"
            android:banner="@mipmap/tv_banner"
            android:exported="true"
            android:label="Позвать на помощь"
            android:launchMode="singleTop"
            android:theme="@android:style/Theme.Material.NoActionBar">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LEANBACK_LAUNCHER" />
            </intent-filter>
        </activity>
"""
REPLACEMENTS += [
    (MAIN_ACTIVITY, HELP_NATIVE_ANCHOR, HELP_NATIVE),
    (SERVER_PAGE, HELP_PAGE_ANCHOR, HELP_PAGE),
    (SERVER_PAGE, HELP_WIDGET_ANCHOR, HELP_WIDGET + HELP_WIDGET_ANCHOR),
    (MANIFEST_PATH, HELP_ACTIVITY_ANCHOR, HELP_ACTIVITY + HELP_ACTIVITY_ANCHOR),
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


CRLF, LF = b'\r\n', b'\n'


def check_asset_sums(assets: Path):
    """10.12.2026: в .gitignore upstream есть «*png» — новые PNG молча не попадают в коммит форка, а без
    исходного файла копировать нечего и --check проходил. Каждый файл из ad/assets/SHA256SUMS должен быть
    на месте и совпадать по sha256; нет списка — STOP."""
    sums = assets / 'SHA256SUMS'
    if not sums.is_file():
        raise ApplyError(f'нет {sums} — набор ресурсов не проверить')
    bad = []
    for line in sums.read_text(encoding='utf-8').splitlines():
        if not line.strip():
            continue
        digest, name = line.split(None, 1)
        f = assets / name.strip().removeprefix('./')
        if not f.is_file():
            bad.append(f'нет {f.relative_to(assets).as_posix()}')
        elif digest not in (hashlib.sha256(f.read_bytes()).hexdigest(),
                            hashlib.sha256(f.read_bytes().replace(CRLF, LF)).hexdigest()):
            # текстовые файлы в рабочей копии Windows/форка могут быть с CRLF
            bad.append(f'sha256 {f.relative_to(assets).as_posix()}')
    if bad:
        raise ApplyError(f'ресурсы ad/assets не совпадают с SHA256SUMS ({len(bad)}): ' + ', '.join(bad[:5]))


def apply(root: Path, assets: Path, dry=False):
    check_asset_sums(assets)  # до любых правок
    changed = []
    for rel, old, new in REPLACEMENTS:
        p = root / rel
        if not p.is_file():
            raise ApplyError(f'нет файла {rel}')
        raw = p.read_bytes().decode('utf-8')
        crlf = '\r\n' in raw
        text = raw.replace('\r\n', '\n')
        before = text
        for mrel, mold, mnew in MIGRATIONS:
            if mrel == rel and mnew not in text and text.count(mold) == 1:
                text = text.replace(mold, mnew)
        text, did = replace_once(text, old, new, rel)
        did = did or text != before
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
