// RustDeskAD #111: "Проверить обновление" for Windows — our fork's releases only (no rustdesk.com, no GitHub REST API).
// Check: releases.atom of adtomsk/RustDeskAD -> highest tag rustdeskad-A.B.C.N, compared with this build
// (version + AD_BUILD from --dart-define). Update (only on the user's click): the x86_64 exe of that release is
// downloaded to a temp folder; its SHA-256 from the release page is checked here and again by
// update_to_verified (Rust, key "rdad-update-me"), which runs "exe --update" with the UAC prompt.
// Anything unclear -> the release page opens, the user downloads by hand.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_hbb/common.dart';
import 'package:flutter_hbb/models/platform_model.dart';
import 'package:http/http.dart' as http;
import 'package:url_launcher/url_launcher.dart';

const String kRdadRepo = 'https://github.com/adtomsk/RustDeskAD';
const String kRdadBuild = String.fromEnvironment('AD_BUILD');
const String _kUpdateMe = 'update-me';
final RegExp _tagRe = RegExp(r'releases/tag/rustdeskad-(\d+)\.(\d+)\.(\d+)\.(\d+)');

/// Parses "1.5.5" + "7" -> [1, 5, 5, 7]; missing parts are 0.
List<int> rdadParse(String v, [String build = '']) {
  final p = v.split('.').map((s) => int.tryParse(s.trim()) ?? 0).toList();
  while (p.length < 3) {
    p.add(0);
  }
  return [p[0], p[1], p[2], int.tryParse(build.trim()) ?? 0];
}

int rdadCompare(List<int> a, List<int> b) {
  for (var i = 0; i < 4; i++) {
    if (a[i] != b[i]) return a[i] < b[i] ? -1 : 1;
  }
  return 0;
}

/// Highest rustdeskad-A.B.C.N tag in the releases feed, or null.
List<int>? rdadLatestFromAtom(String atom) {
  List<int>? best;
  for (final m in _tagRe.allMatches(atom)) {
    final v = [for (var i = 1; i <= 4; i++) int.parse(m.group(i)!)];
    if (best == null || rdadCompare(v, best) > 0) best = v;
  }
  return best;
}

/// (url, sha256) of the Windows x86_64 exe on the release's assets page, or null.
(String, String)? rdadExeFromAssets(String html) {
  for (final li in RegExp(r'<li.*?</li>', dotAll: true).allMatches(html)) {
    final s = li.group(0)!;
    final a = RegExp(r'href="(/adtomsk/RustDeskAD/releases/download/rustdeskad-[0-9.]+/[A-Za-z0-9._-]+-x86_64\.exe)"')
        .firstMatch(s);
    final h = RegExp(r'sha256:([0-9a-f]{64})').firstMatch(s);
    if (a != null && h != null) return ('https://github.com${a.group(1)}', h.group(1)!);
  }
  return null;
}

String _fmt(List<int> v) => v[3] > 0 ? v.join('.') : v.take(3).join('.');

Future<void> rdadCheckUpdate() async {
  final dm = gFFI.dialogManager;
  final current = rdadParse(version, kRdadBuild);
  List<int>? latest;
  try {
    final r = await http.get(Uri.parse('$kRdadRepo/releases.atom')).timeout(const Duration(seconds: 20));
    if (r.statusCode == 200) latest = rdadLatestFromAtom(r.body);
  } catch (_) {}
  if (latest == null) {
    _info(dm, 'Не удалось проверить обновление', 'Нет связи с GitHub. Откройте страницу выпусков вручную.',
        openPage: '$kRdadRepo/releases');
    return;
  }
  final tag = 'rustdeskad-${latest.join('.')}';
  if (rdadCompare(latest, current) <= 0) {
    _info(dm, 'Обновление не нужно', 'У вас последняя версия: ${_fmt(current)}.');
    return;
  }
  final page = '$kRdadRepo/releases/tag/$tag';
  dm.show((setState, close, context) => CustomAlertDialog(
        title: const Text('Доступна новая версия'),
        content: Text('Новая версия: ${latest!.join('.')}\nУ вас: ${_fmt(current)}'
            '${kRdadBuild.isEmpty ? ' (номер сборки неизвестен)' : ''}'),
        actions: [
          dialogButton('Страница выпуска', onPressed: () {
            close();
            launchUrl(Uri.parse(page));
          }, isOutline: true),
          dialogButton('Обновить', onPressed: () {
            close();
            _download(tag, page);
          }),
        ],
        onCancel: close,
      ));
}

void _info(OverlayDialogManager dm, String title, String text, {String? openPage}) {
  dm.show((setState, close, context) => CustomAlertDialog(
        title: Text(title),
        content: Text(text),
        actions: [
          if (openPage != null)
            dialogButton('Страница выпуска', onPressed: () {
              close();
              launchUrl(Uri.parse(openPage));
            }, isOutline: true),
          dialogButton('OK', onPressed: close),
        ],
        onCancel: close,
      ));
}

Future<void> _download(String tag, String page) async {
  final dm = gFFI.dialogManager;
  final progress = ValueNotifier<String>('Подготовка…');
  var cancelled = false;
  dm.show((setState, close, context) => CustomAlertDialog(
        title: const Text('Обновление RustDeskAD'),
        content: ValueListenableBuilder<String>(valueListenable: progress, builder: (_, v, __) => Text(v)),
        actions: [
          dialogButton('Отмена', onPressed: () {
            cancelled = true;
            close();
          }, isOutline: true),
        ],
      ), tag: 'rdad-update');
  void fail(String why) {
    dm.dismissByTag('rdad-update');
    _info(dm, 'Обновление не выполнено', '$why\nСкачайте установщик со страницы выпуска.', openPage: page);
  }

  try {
    final a = await http.get(Uri.parse('$kRdadRepo/releases/expanded_assets/$tag')).timeout(const Duration(seconds: 30));
    final exe = a.statusCode == 200 ? rdadExeFromAssets(a.body) : null;
    if (exe == null) {
      fail('В выпуске нет установщика Windows (x86_64 .exe) с контрольной суммой.');
      return;
    }
    final (url, sha256) = exe;
    final dir = await Directory.systemTemp.createTemp('rustdeskad-update-');
    final file = File('${dir.path}${Platform.pathSeparator}${url.split('/').last}');
    final client = http.Client();
    try {
      final resp = await client.send(http.Request('GET', Uri.parse(url))).timeout(const Duration(seconds: 60));
      if (resp.statusCode != 200) {
        fail('Ошибка загрузки: HTTP ${resp.statusCode}.');
        return;
      }
      final total = resp.contentLength ?? 0;
      final sink = file.openWrite();
      var got = 0;
      await for (final chunk in resp.stream.timeout(const Duration(seconds: 60))) {
        if (cancelled) break;
        sink.add(chunk);
        got += chunk.length;
        progress.value = total > 0
            ? 'Скачивание: ${(got * 100 / total).floor()}% (${(got / 1048576).toStringAsFixed(1)} МБ)'
            : 'Скачивание: ${(got / 1048576).toStringAsFixed(1)} МБ';
      }
      await sink.close();
    } finally {
      client.close();
    }
    if (cancelled) {
      await dir.delete(recursive: true);
      return;
    }
    progress.value = 'Запуск установки… Подтвердите запрос Windows (UAC).';
    platformFFI.registerEventHandler(_kUpdateMe, 'rdad-update', (evt) async {
      platformFFI.unregisterEventHandler(_kUpdateMe, 'rdad-update');
      if (evt.containsKey('error')) fail(evt['error'] as String);
    }, replace: true);
    await bind.mainSetCommon(key: 'rdad-update-me', value: jsonEncode({'file': file.path, 'sha256': sha256}));
  } catch (e) {
    fail('Ошибка: $e');
  }
}
