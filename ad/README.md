# RustDeskAD

Сборка клиента [RustDesk](https://github.com/rustdesk/rustdesk) (AGPL-3.0) с настройками нашего сервера:
ID/relay-сервер `rdid.3dkv.ru`, его публичный ключ, API `https://rd.3dkv.ru`. Логин не вшивается.
Android: имя пакета `ru.adtomsk.rustdeskad` (ставится рядом с официальным), название RustDeskAD,
баннер и запуск на Android TV. Значки — свой логотип (`ad/assets`), не логотип RustDesk.

Ветка `ad` = тег upstream + наши правки:
- `libs/hbb_common` — обычные файлы вместо подмодуля (правка `config.rs` хранится здесь);
- `ad/apply.py` — все правки и значки; при каждом выпуске проверяется в CI (`--check`);
- `ad/trim_workflow.py` — из `flutter-build.yml` оставлены только Android arm64/armv7 и Windows x64;
  остальные workflow upstream удалены.

Обновление до новой версии upstream: новая ветка от тега → hbb_common из подмодуля в файлы →
`python3 ad/apply.py` → `python3 ad/trim_workflow.py` → удалить лишние workflow → push.
Источник скриптов и значков — вики infra (`templates/rustdeskad/`, проект PR-40, задача #57).
