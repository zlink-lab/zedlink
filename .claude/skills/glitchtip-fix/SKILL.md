---
name: glitchtip-fix
description: Read errors, crashes and request logs of ZLink (gateway, Android, iOS) from our GlitchTip (sen.m42.cx, Sentry-compatible API), find the cause in the code, fix it, commit to local main and close the GlitchTip issue with a comment. Use when the user asks to check, triage, fix or close GlitchTip/Sentry errors ("проверь ошибки", "что упало", "разбери глитчтип", "закрой проблемы", a trace id or a ZED-N short id).
---

# GlitchTip: прочитать → исправить → закоммитить → закрыть

GlitchTip — наш self-hosted сборщик ошибок с API как у Sentry (`/api/0/…`).
Инстанс `https://sen.m42.cx`, организация `m42`, проект `zed` (id 2). В него пишут гейтвей ZLink,
Android- и iOS-приложение. Формат данных (теги, trace id, логи) описан в `wiki/Telemetry.md` репозитория.

## Инструмент

Все запросы делай через `.claude/skills/glitchtip-fix/scripts/gt.sh` (из корня репозитория). Чтение идёт read-only токеном, запись полным.
Токены и настройки скрипт берёт из `.env` в корне репозитория (`GLITCHTIP_TOKEN_RO`, `GLITCHTIP_TOKEN_RW`, образец — `.env.example`).
`.env` в `.gitignore`, токены в git не попадают; переменные окружения с теми же именами важнее `.env`.
Если `.env` нет, попроси пользователя создать его по `.env.example`.
**Никогда не печатай токены** и не передавай их никуда, кроме `sen.m42.cx`.

```bash
GT=.claude/skills/glitchtip-fix/scripts/gt.sh
$GT list                                   # открытые, сначала недавние: id, ZED-N, уровень, счётчик, заголовок
$GT list 'is:unresolved level:error'       # фильтры: is:unresolved|resolved|ignored, level:, любой тег key:value
$GT list 'is:unresolved component:android' -count 50   # sort: -last_seen (по умолч.), -first_seen, -count, -priority
$GT show <id>                              # issue + теги + последнее событие: message, tags, extra (request/response body),
                                           #   exception со стеком, последние breadcrumbs (запросы перед ошибкой), trace_id
$GT events <id>                            # все события issue: время, release, trace_id, device.id
$GT trace <trace_id>                       # issues и логи одного запроса: телефон → гейтвей → вызовы в Zed
$GT logs '<текст или trace_id>' [limit]    # строки логов (полнотекстовый поиск по body; каждая строка кончается trace=<id>)
$GT comment <id> 'текст'                   # заметка в issue
$GT resolve <id> [id…]                     # закрыть (resolved)
$GT ignore <id> [id…]                      # шум: ignored
$GT reopen <id> [id…]                      # вернуть в unresolved
```

### Сырой API (если скрипта не хватает)

Заголовок `Authorization: Bearer <token>` (токен из `.env`), база `https://sen.m42.cx/api/0`. Всё ниже проверено 2026-12-07:

| Что | Запрос |
|---|---|
| Список issues | `GET /projects/m42/zed/issues/?query=is:unresolved&sort=-last_seen&limit=25` (или `/organizations/m42/issues/?project=2&query=…`). Пагинация через заголовок `Link`, `cursor=…` |
| Issue | `GET /issues/{id}/` (поля `shortId`, `title`, `level`, `status`, `count`, `firstSeen`, `lastSeen`, `permalink`) |
| Теги issue | `GET /issues/{id}/tags/` (`key`, `topValues[]`) |
| События | `GET /issues/{id}/events/` (snake_case: `date_created`, `event_id`), `GET /issues/{id}/events/latest/` (camelCase) |
| Внутри события | `tags[]` (`key`/`value`), `context` (это extra: `request.body`, `response.body`, `duration_ms`), `contexts.trace.trace_id`, `entries[]` с типами `exception` (`data.values[].stacktrace.frames[]`, последний кадр — место падения), `breadcrumbs`, `message` |
| Все события проекта | `GET /projects/m42/zed/events/` |
| Логи | `GET /organizations/m42/logs/?project=2&query=<текст>&limit=100`. Фильтра по trace id в API нет (`traceID=` игнорируется), ищи trace id текстом |
| Транзакции | `GET /organizations/m42/transaction-groups/?project=2` |
| Релизы | `GET /organizations/m42/releases/` (только полный токен) |
| Статус | `PUT /issues/{id}/` `{"status":"resolved"\|"unresolved"\|"ignored"}`, массово `PUT /organizations/m42/issues/?id=1&id=2` |
| Назначить | `PUT /issues/{id}/` `{"assignedTo":"admin@m42.cx"}`, снять: `{"assignedTo":""}` |
| Комментарии | `GET`/`POST /issues/{id}/comments/` `{"data":{"text":"…"}}`, `DELETE /issues/{id}/comments/{cid}/` |

Не работает: `/issues/{id}/tags/{key}/values/` и `/projects/…/tags/` (404). `sort=date`/`freq` дают 422.

### Теги, по которым искать

`component` (gateway|android|ios), `release` (`zedlink-gateway@…`, `zlink-android@0.5.3+24`, `zlink-ios@…`),
`environment` (production|debug), `app.version`, `app.build`, `ui.revision`, `gateway.build`, `gateway.id`, `device.id`,
`session.id`, `rpc.method`, `rpc.code`, `rpc.request_id`, `target.id`, `thread.id`, `trace_id`, `http.path`, `http.status`.
Группировка: `["rpc", method, code]` для запросов, `["notice", шаблон]` для ошибок на экране,
`["line", шаблон]` для строк журнала гейтвея, `["events", код]` для live-стрима.

## Порядок работы

1. **Собери список.** `$GT list` и, если пользователь назвал область, добавь фильтр (`component:`, `level:error`, `release:`).
   Отбрось `environment:debug` и тестовый мусор (`m42_test`, `SELFTEST`, `zlink probe`), если о них не спрашивали.
   Начинай с crash/fatal/error, потом с самых частых (`-count`), потом со свежих.
2. **Разбери каждое issue.** Выполни `$GT show <id>`, затем `$GT trace <trace_id>` последнего события: увидишь запрос
   телефона, ответ гейтвея и вызовы в Zed с телами. Если нужно, посмотри `$GT events <id>`: на каких релизах
   и устройствах это повторяется и не исправлено ли уже в более новом release.
3. **Найди причину в коде.** Где искать в этом репозитории, по тегу `component`:
   - `gateway`: `gateway/src/` (`main.rs`, RPC-обработчик `rpc`, middleware `telemetry_layer`, `autopilot.rs`, `zed_*.rs`).
     `rpc.code` со стороны Zed (`THREAD_NOT_LOADED`, `INSTANCE_UNAVAILABLE`…) приходит из bridge (патч Zed в `/prj/zed/work/zed-zedlink`).
   - `android`: `android/app/src/main/java/dev/zedlink/app/` (`GatewayClient.kt`, `ZedLinkViewModel.kt`). Стек читаем: R8 сохраняет имена.
   - `ios`: `ios/ZedLink/` (`GatewayClient.swift`, `SessionManager.swift`).

   Причину подтверди фактом (стек, тело ответа, повторяемость), а не похожестью.
   **Ожидаемое поведение** (например, `THREAD_NOT_EXPOSED` после удаления треда или отмена пользователем) не чини:
   объясни в комментарии и поставь `ignore`.
4. **Исправь.** Работай поверх локального `main`: если текущий checkout не на `main`, найди worktree с `main`
   (`git worktree list`) или переключись туда. Перед правкой выполни `git status`: в worktree работают и другие сессии,
   поэтому трогай и коммить только свои хунки. Соблюдай `AGENTS.md`: при изменении APK подними versionCode/versionName/UI_REVISION на Android.
   Нативные сборки запускай по одной под `flock /tmp/claude-zlink/build.lock`: у машины 16 ГБ RAM.
5. **Проверь.** Запусти минимум проверки затронутой части:
   - gateway: `cargo fmt -- --check`, `cargo test --locked` (при нехватке памяти `-j2`);
   - android: `ANDROID_HOME=~/Android/Sdk ./gradlew --no-daemon testDebugUnitTest assembleDebug lintDebug`;
   - iOS локально не собирается, это только CI; так и напиши.

   Если ошибку можно воспроизвести (тестовый гейтвей на свободном порту, юнит-тест), воспроизведи до и после правки.
6. **Закоммить в локальный `main`.** Одно исправление — один коммит. В сообщении: что видел пользователь и что изменилось,
   плюс строка `GlitchTip: ZED-N`. **Не пушь**, пока пользователь не попросит.
7. **Закрой в GlitchTip** только после зелёных проверок:
   `$GT comment <id> 'Fixed in <hash> (main, not pushed/released yet): <причина в одну строку>'`, затем `$GT resolve <id>`.
   Если фикс ещё не выпущен, issue может снова открыться, когда старые версии пришлют новые события. Это нормально:
   проверь `release` нового события, прежде чем считать фикс неудачным.
8. **Отчитайся.** Таблица: ZED-N → причина → коммит → что проверено → статус (resolved/ignored/оставлено и почему).
   Отдельно перечисли, что не проверено (iOS без CI, не запускалось на телефоне) и что нужно для релиза
   (push, `gateway-vN`, `android-v…`, TestFlight).

## Правила

- Ничего не закрывай без фикса или явного объяснения, почему это не ошибка. Не удаляй issues.
- Не выдумывай причину. Если данных мало, напиши, чего не хватает (например, нужен лог устройства или другой тег),
  оставь issue открытым и добавь комментарий с тем, что уже проверено.
- Тела запросов в GlitchTip могут содержать текст переписки. Не цитируй их пользователю целиком без нужды
  и не выноси за пределы машины.
- Секреты в событиях уже заменены на `[redacted]`. Если увидел живой токен или ключ, это баг редактирования:
  исправь redaction и сообщи пользователю.
