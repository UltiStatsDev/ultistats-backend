# Ultimate Frisbee Stats

**Ultimate Frisbee Stats** — веб-приложение для ведения статистики по алтимат-фрисби в реальном времени.
Система ориентирована на стафф матча: быстрый ввод событий, пересчёт статистики и API для интеграций.

## Лицензия

Проект распространяется по [PolyForm Noncommercial License 1.0.0](LICENSE).

Разрешены некоммерческое использование, изменение и распространение проекта. Коммерческое использование требует отдельного разрешения правообладателя.

---

## Быстрый старт

Приложение использует PostgreSQL как единственное хранилище данных. Самый простой запуск — через Docker Compose:

```bash
docker compose up -d
```

После запуска:
- **API:** http://localhost:8080/api/v1/
- **Swagger UI:** http://localhost:8080/swagger-ui.html

Остановка:

```bash
docker compose down
```

Обычный `docker compose down`, перезапуск и пересоздание контейнера сохраняют
данные PostgreSQL и загруженные фотографии в именованных volumes
`postgres_data` и `uploads_data`.

Чтобы безвозвратно удалить базу данных и загруженные фотографии:

```bash
docker compose down -v
```

---

## Локальный запуск без Docker Compose

Сначала поднимите PostgreSQL:

```bash
docker run -d --name ultistats-postgres \
  -e POSTGRES_DB=ultistats \
  -e POSTGRES_USER=ultistats \
  -e POSTGRES_PASSWORD=ultistats \
  -p 5432:5432 \
  -v ultistats_postgres_data:/var/lib/postgresql/data \
  postgres:16-alpine
```

Затем запустите приложение:

```bash
./gradlew bootRun
```

Настройки подключения можно переопределить переменными окружения:

| Переменная | По умолчанию | Описание |
|------------|--------------|----------|
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/ultistats` | JDBC URL |
| `DATABASE_USERNAME` | `ultistats` | Имя пользователя |
| `DATABASE_PASSWORD` | `ultistats` | Пароль |
| `APP_STORAGE_ROOT` | `uploads` | Директория загруженных файлов |

---

## Резервное копирование данных матча

Для согласованной резервной копии остановите только приложение, оставив
PostgreSQL запущенным. Для локального Compose имя сервиса приложения —
`ultistats`:

```bash
mkdir -p backups
docker compose stop ultistats
docker compose exec -T postgres \
  pg_dump --username ultistats --dbname ultistats --format custom \
  > backups/ultistats.dump
```

Узнайте фактическое имя uploads volume и сохраните его содержимое:

```bash
APP_CONTAINER="$(docker compose ps --all -q ultistats)"
UPLOADS_VOLUME="$(docker inspect "$APP_CONTAINER" \
  --format '{{range .Mounts}}{{if eq .Destination "/app/uploads"}}{{.Name}}{{end}}{{end}}')"
test -n "$UPLOADS_VOLUME"
docker run --rm \
  --volume "$UPLOADS_VOLUME:/data:ro" \
  --volume "$PWD/backups:/backup" \
  alpine:3.20 \
  tar -czf /backup/uploads.tar.gz -C /data .
docker compose start ultistats
```

Для production выполняйте те же действия из `/opt/ultistats`, заменив команды
`docker compose` на `docker compose --env-file .env -f compose.prod.yml`, а имя
сервиса `ultistats` — на `app`. Перед изменением production deployment уже
создаёт PostgreSQL dump и tar-снимок непустой директории `/app/uploads` в
`/opt/ultistats/backups`.

### Восстановление

Восстановление заменяет текущее состояние и должно выполняться только при
остановленном приложении. Сначала сохраните дополнительную резервную копию.

```bash
docker compose stop ultistats
docker compose exec -T postgres \
  pg_restore --clean --if-exists --exit-on-error --no-owner \
  --username ultistats --dbname ultistats \
  < backups/ultistats.dump

APP_CONTAINER="$(docker compose ps --all -q ultistats)"
UPLOADS_VOLUME="$(docker inspect "$APP_CONTAINER" \
  --format '{{range .Mounts}}{{if eq .Destination "/app/uploads"}}{{.Name}}{{end}}{{end}}')"
test -n "$UPLOADS_VOLUME"
docker run --rm \
  --volume "$UPLOADS_VOLUME:/data" \
  --volume "$PWD/backups:/backup:ro" \
  alpine:3.20 \
  sh -c 'find /data -mindepth 1 -delete && tar -xzf /backup/uploads.tar.gz -C /data'
docker compose start ultistats
```

Для production используйте тот же вариант команды Compose и сервис `app`, что
и при резервном копировании. После восстановления проверьте Swagger, получение
фотографий через `/uploads/**` и данные завершённого матча.

---

## Основные возможности

- Фиксация игровых событий в реальном времени: пасы, голы, потери, блоки, перехваты, кэллаханы и др.
- Персональная и командная статистика.
- Ведение лога событий с привязкой ко времени.
- Редактирование событий матча.
- API-документация через Swagger/OpenAPI.
- Персистентное хранение данных в PostgreSQL.
- Миграции БД через Flyway.

---

## Технологический стек

- **Backend:** Kotlin, Spring Boot 3, Gradle
- **Persistence:** Spring Data JPA, PostgreSQL, Flyway
- **Тесты:** JUnit 5, Spring MockMvc
- **Документация API:** springdoc-openapi
- **Контейнеризация:** Docker, Docker Compose

### Проверка списков на PostgreSQL

Обычный `./gradlew cleanTest build` использует H2. Для проверки SQL-пагинации,
фильтров, COUNT, NULL, Unicode и UUID-порядка на PostgreSQL 16 запустите
отдельную тестовую базу и выполните:

```bash
SPRING_PROFILES_ACTIVE=postgres-list \
TEST_POSTGRES_URL=jdbc:postgresql://localhost:54663/issue63 \
TEST_POSTGRES_USERNAME=postgres \
TEST_POSTGRES_PASSWORD=your-test-password \
./gradlew cleanTest test --tests '*ListPaginationIntegrationTest' \
  --tests '*ListSortingControllerTest' --tests '*ListQueryValidationControllerTest'
```

Профиль `postgres-list` применяет настоящие Flyway migrations. Используйте
выделенную тестовую базу: тесты создают и удаляют данные. Сортировка строк
сохраняет регистр и порядок UTF-16 Kotlin; NULL идут последними при ASC и
первыми при DESC. При равных значениях UUID всегда сравниваются по ASC,
как `java.util.UUID.compareTo` (оба 64-битных блока сравниваются со знаком).
SQL выбирает только текущую страницу, общее количество считает отдельным
COUNT с теми же фильтрами.

---

## Пагинация и фильтрация списков

Списки команд, игроков и матчей принимают `page` (целое число от 0, по умолчанию 0)
и `size` (целое число от 1 до 100, по умолчанию 20). Страница за пределами
результатов возвращает пустой `content`, сохраняя общее количество записей.

Фильтры команд: `name`; игроков: `name`, `teamId`; матчей: `teamId`, `status`,
`dateFrom`, `dateTo`. Поиск по имени/названию использует частичное совпадение.
`teamId` — UUID, `status` — `PLANNED`, `IN_PROGRESS` или `FINISHED`.

`dateFrom` и `dateTo` задают включительный диапазон **планового начала матча**
в формате ISO 8601, например `2026-01-02T12:00:00Z`. Можно передать одну границу;
при двух границах `dateFrom` не должен быть позже `dateTo`. Матчи без планового
начала исключаются, если задана хотя бы одна граница даты.

Необязательные параметры можно опустить. Переданный параметр должен иметь ровно
одно непустое значение: пустые/пробельные значения, повторы, формы вроде `page[]`
и `!page`, недопустимые типы и диапазоны возвращают `400 application/problem+json`
с кодом `INVALID_REQUEST` и указанием параметра в `detail`.

## Сортировка списков

Списки команд, игроков и матчей принимают отдельные query-параметры:

```http
GET /api/v1/teams?sortBy=NAME&sortDirection=DESC
GET /api/v1/players?sortBy=FIRST_NAME&sortDirection=ASC
GET /api/v1/matches?sortBy=STARTED_AT&sortDirection=DESC
```

| Ресурс | Значения `sortBy` | Поле по умолчанию |
|--------|------------------|------------------|
| `/api/v1/teams` | `NAME` | `NAME` |
| `/api/v1/players` | `LAST_NAME`, `FIRST_NAME` | `LAST_NAME` |
| `/api/v1/matches` | `PLANNED_START_TIMESTAMP`, `STARTED_AT`, `ENDED_AT`, `STATUS` | `PLANNED_START_TIMESTAMP` |

`sortDirection` — `ASC` (по умолчанию) или `DESC`. Новые значения регистрозависимы.
Параметры необязательны: одно направление применяется к полю по умолчанию,
одно поле — с направлением `ASC`. Сортировка выполняется до пагинации;
существующие фильтры, `page` и `size` не меняются. Для дат `null` остаётся
в конце при `ASC` и в начале при `DESC`; статусы сортируются по имени.

Старый `sort=lastName:desc` пока поддерживается, но помечен deprecated в Swagger.
В нём сохраняются прежние имена полей (`name`, `lastName`, `firstName`,
`plannedStartTimestamp`, `startedAt`, `endedAt`, `status` — только для своего ресурса),
необязательное направление и его регистронезависимость.
Нельзя совмещать `sort` с `sortBy` или `sortDirection`.
Неизвестные поля/направления, пустые и повторяющиеся параметры, некорректный
старый формат возвращают `400 application/problem+json` с кодом `INVALID_REQUEST`.

## Структура событий

- **Атака:** пуллы, передачи, голевые пасы, голы, потери, спасения.
- **Защита:** блок на маркере, блок в поле, перехват, кэллахан.
- **Системные:** таймауты, начало/конец перерыва.

Каждое событие содержит тип, время, команду и связанных игроков, если они нужны для выбранного типа события.

---

## Offline-first Events API v2

`GET /api/v2/matches/{matchId}/events` возвращает согласованный снимок:
`events` в порядке `sequenceNumber`, `lastSequenceNumber` (включая номера
удалённых событий) и `logRevision`. Для нового batch передайте оба значения
в `POST /api/v2/matches/{matchId}/events/batch`:

```json
{
  "expectedLastSequenceNumber": 0,
  "expectedLogRevision": 0,
  "events": [
    {
      "eventId": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
      "type": "PULL",
      "occurredAt": "2026-07-28T12:00:00Z",
      "participantId": "11111111-1111-1111-1111-111111111111"
    }
  ]
}
```

Замените UUID участника на `participantId` из состава матча. Каждый элемент
использует payload v1, но клиентский `eventId` обязателен. Допускается 1–100
событий. Сервер сохраняет их атомарно под lock матча и назначает номера
в порядке массива. Одинаковые timestamps допустимы; время назад — конфликт.

Новый batch возвращает `201`; точный повтор с исходными базами, UUID,
payload и порядком — `200`, исходные события и актуальную позицию журнала.
Последующие append не мешают retry. Любой успешный PATCH, DELETE или undo
после исходного batch инвалидирует его retry, включая PATCH без изменения
значений. Ревизия растёт один раз на команду изменения, не на каждый элемент;
retry её не увеличивает. Переставленный, частично сохранённый или сокращённый
batch не применяется.

При `409` остановите отправку зависимого хвоста, загрузите GET v2 и предложите
оператору reconciliation. `ProblemDetail` содержит `code`, `lastSequenceNumber`,
`logRevision`, а при ошибке конкретного события — `eventId` и нулевой
`eventIndex`. Основные коды: `EVENT_LOG_STALE`, `EVENT_BATCH_CONFLICT`,
`EVENT_IDEMPOTENCY_CONFLICT`, `EVENT_SEQUENCE_VIOLATION`; действуют также
существующие lifecycle/timestamp коды. Ошибки формы, отсутствующие UUID,
повтор UUID внутри запроса и неверные участники возвращают `400`.

В `application/problem+json` поле `instance` — URI reference (`uri-reference`
в raw OpenAPI), обычно относительный путь запроса, например
`/api/v1/players` или `/api/v2/matches/{matchId}/events/batch`.
Это относится к обычному `ProblemDetail` и batch-ошибкам. Malformed JSON
может вернуть общий `INVALID_REQUEST` без `lastSequenceNumber` и `logRevision`.
GET `/api/v2/matches/{matchId}/events` для несуществующего матча возвращает
`404` с **пустым телом и без заголовка Content-Type**; клиент не должен
ожидать JSON в этом ответе. Это существующее wire-поведение сохраняется.

### Replay-safe undo (v2)

Для одной отмены наблюдаемого хвоста сохраните весь envelope **до первого HTTP**:

```http
POST /api/v2/matches/{matchId}/events/undo
Content-Type: application/json

{"commandId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa","expectedLastEventId":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb","expectedLogRevision":7}
```

Identity — `(matchId,commandId)`, без TTL на lifetime матча. Parsed UUID и Long
привязывают identity к обоим preconditions, независимо от JSON formatting.
Под match lock сначала проверяется receipt. Точный повтор возвращает исторический
результат без записи, новой revision или SSE, даже после дальнейших изменений.
Новый запрос удаляет только указанный active tail при совпадении revision, соблюдая
обычные lifecycle/FINISHED правила. Счёт, invalidation batch retry, revision и
receipt фиксируются атомарно. Durable terminal rejection также привязывает identity.

`200` содержит `UndoCommandResponse`:

```json
{"matchId":"11111111-1111-1111-1111-111111111111","commandId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa","expectedLastEventId":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb","expectedLogRevision":7,"outcome":"APPLIED","resultLogRevision":8,"removedEventId":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb","removedSequenceNumber":6,"rejection":null}
```

Все поля обязательны. Для `REJECTED` removedEventId/removedSequenceNumber равны
`null`, rejection — `{code,detail}`. resultLogRevision — фактически наблюдавшаяся
revision транзакции отказа или committed revision успешной отмены, **не текущая
canonical position**. Новый и replayed `REJECTED` возвращают `409` ProblemDetail
с `code` и `commandResult: UndoCommandResponse`. Коды: `EVENT_LOG_STALE` при другом
UUID хвоста/revision; `UNDO_LOG_EMPTY` для пустого журнала; существующие
lifecycle/sequence коды. Другой payload того же ID возвращает
`409 UNDO_COMMAND_CONFLICT` **без commandResult**. `400 INVALID_REQUEST` означает
malformed body/UUID, отсутствующее/null поле или отрицательную revision; identity
не резервируется. `404 RESOURCE_NOT_FOUND` — отсутствующий/удалённый матч.

После потери ответа/reload используйте
`GET /api/v2/matches/{matchId}/events/undo/{commandId}`: `200` возвращает тот же
исторический `APPLIED` **или `REJECTED`**. `404 RESOURCE_NOT_FOUND` означает
отсутствие видимого receipt на момент lookup или недоступный матч; запрос ещё
может быть in flight. **Не создавайте новый ID, не снимайте unresolved guard**:
повторите исходный envelope с тем же ID/payload. После доказанного исхода отдельно
загрузите canonical `GET /api/v2/matches/{matchId}/events` перед возобновлением ввода.
Soft-deleted матч скрывает receipt; физически receipt не истекает. Старому
неизвестному результату v1 нельзя задним числом назначить commandId.

Legacy bodyless `POST /api/v1/matches/{matchId}/events/undo` сохраняет прежние
ответы и неидемпотентность. Транспорт может повторить POST без JS retry;
replay safety предоставляется только новым guarded v2 контрактом.

Events API v1 остаётся поддерживаемым и **не deprecated**. Backend v2 не означает,
что frontend уже мигрировал или прошёл полевые матчи: эти этапы #71 выполняются
отдельно; deprecated для v1 допустим только после их успешного завершения.

## Отмена последнего события

```http
POST /api/v1/matches/{matchId}/events/undo
```

Тело запроса не требуется. Сервер выбирает последнее **активное** событие по
`sequenceNumber` (не по `occurredAt`) и мягко удаляет его под блокировкой матча.
Счёт пересчитывается в той же транзакции. После commit подписчики SSE получают
`event-log-changed` с `operation=DELETED` и идентификатором отменённого события.

- `200 OK` — отменённое событие в обычном формате `EventResponse`, включая `id`,
  `sequenceNumber`, `type`, `occurredAt` и поля участников/команды.
- `404 Not Found` — матч отсутствует/удалён либо активных событий больше нет.
- `409 Conflict` — отмена нарушает правила состояния или последовательности событий.
  Например, последний гол завершённого матча отменить нельзя: его журнал должен
  оканчиваться завершённым розыгрышем. Матч автоматически не открывается заново.

Ошибки возвращаются в формате `application/problem+json`. Удалённые события
пропускаются при следующей отмене; номера остальных событий сохраняются,
а новые события получают новый номер без повторного использования старых.

**Операция неидемпотентна:** каждый успешный вызов отменяет ещё одно событие.
Не включайте автоматический retry при потере ответа. Сначала перечитайте журнал
через `GET /api/v1/matches/{matchId}/events` и сверяйте состояние интерфейса.

## OBS diagnostics

Для диагностической Browser Source страницы OBS откройте:

```text
http://<ultistats-host>:8080/obs-diagnostic.html?matchId=<uuid>
```

Страница сначала получает существование матча, затем подключается к SSE-потоку и только после события `connected` загружает начальный event log. Первая загрузка устанавливает тихую baseline-точку: она не воспроизводит историю как изменения. При переподключении страница сверяет свежий REST event log с сохраненной baseline-точкой и показывает пропущенные изменения; полная перезагрузка страницы также не воспроизводит историю. Событие `match-finished` закрывает SSE-поток после финальной REST-сверки.

Это диагностическая страница, а не финальный broadcast overlay. Текущий MVP-броадкастер process-local: для нескольких экземпляров приложения потребуются broker/outbox. Перед публичным размещением следует добавить read-only token для overlay.

---

## Production deployment

Обычный merge/push в `master` не запускает production delivery и не публикует
`latest`. Workflow `.github/workflows/cd.yml` запускается только вручную
(`workflow_dispatch`) с ветки `master` и обязательным `release_sha`: полный
40-символьный lowercase SHA commit, уже находящийся в истории `master`.
SHA ветки workflow не подменяет выбранный release SHA. Workflow:

1. собирает и тестирует приложение на Java 21;
2. публикует Linux AMD64 image в private GHCR только с тегом выбранного release SHA;
3. копирует на сервер только `deploy/compose.prod.yml` и `deploy/deploy.sh`;
4. создаёт PostgreSQL dump и резервную копию загруженных файлов;
5. до замены application-контейнера переносит старые файлы в новый persistent
   volume, затем разворачивает SHA-tagged image и проверяет минимальный `/health/ready`
   через Caddy (только200 с `{"status":"UP"}`);
6. при ошибке переноса сохраняет текущий контейнер, а при ошибке запуска/health
   check останавливает candidate app и создаёт приватный `MAINTENANCE_REQUIRED`.
   Предыдущий unauthenticated image автоматически не запускается. Пока marker
   не разобран владельцем, повторный deploy отклоняется до Docker-операций.

Перед резервным копированием скрипт требует минимум 1 GiB свободного места и
хранит не более 10 комплектов `pre-*.dump` и соответствующих
`pre-*-uploads.tar`. При повторных деплоях непустой uploads volume не
перезаписывается. Порог и retention можно переопределить серверными переменными
`DEPLOY_MIN_FREE_KB` и `DEPLOY_BACKUP_RETENTION`.

Авторитетная версия production — полный SHA-тег вида:

```text
ghcr.io/ultistatsdev/ultistats-backend:<40-character-commit-sha>
```

`latest` больше не публикуется этим workflow; старый registry tag может остаться,
но не является release и не используется для деплоя или rollback.

### Явная promotion и release gates

Текущее состояние CD — `disabled_manually`; сервера для этой доставки нет.
Изменение workflow не разрешает его включение, dispatch или изменение runtime.
Auth source merges разрешены после engineering gate #151, но сами по себе не
разрешают auth rollout.

Перед будущей отдельно разрешённой promotion владелец релиза должен:

1. Зафиксировать полный release SHA из `master` и связать его с успешными CI,
   независимым review и совместной Backend/Web QA + PO приёмкой этого релиза.
   GitHub input/checkbox или approval Environment не заменяют эти доказательства.
2. Проверить старые устройства и очереди перед auth/origin flip: синхронизировать
   их; при известных pending/uncertain операциях отложить релиз. Не удалять
   browser storage и не присваивать старые анонимные очереди новому аккаунту.
3. Подтвердить проверенные backup/restore, сохранность DB/uploads/receipt/profile,
   TLS/readiness/startup и план rollback в maintenance window. Для auth требуется
   доказательство synthetic upgrade 247/V9 → 71/V10 → auth; автоматический rollback
   application image не доказывает совместимость старого кода с новой DB.
4. Только после этих release gates и отдельного разрешения включить CD и открыть
   Actions → Promote production release → Run workflow: выбрать `master`, передать
   проверенный полный SHA в `release_sha`. Не использовать branch/tag/short SHA.
5. Проверить resolved SHA, SHA-tagged image и Environment `production` approval;
   deployment files, image tag и `DEPLOYED_REVISION` должны относиться к одному SHA.
   Сохранить результат backup/health/rollback и фактический deployed revision.

Resolver отвергает несуществующие commits, commits вне `master` и Git tree/tag
objects. До публикации выбранный исходник проходит build и deployment safety
checks; старый release без этих promotion checks не поддерживается этим workflow.
Для rollback используют ранее проверенный полный SHA с совместимой DB/maintenance
процедурой, а не плавающий tag. Этот runbook не исполняет release gates автоматически.

### GitHub Environment

В репозитории нужен Environment `production` с секретами:

| Секрет | Значение |
|--------|----------|
| `PROD_HOST` | DNS-имя или IP production VM |
| `PROD_USER` | SSH-пользователь (`appuser`) |
| `PROD_SSH_PRIVATE_KEY` | приватная часть отдельного deploy-only SSH-ключа |
| `PROD_SSH_KNOWN_HOSTS` | заранее проверенная строка host key для production VM |

Workflow использует встроенный `GITHUB_TOKEN` только для публикации image. Registry token сервера в GitHub Actions не передаётся.

### Однократная подготовка VM

Публичную часть отдельного deploy-ключа добавьте в `/home/appuser/.ssh/authorized_keys`. Сверьте fingerprint SSH host key по доверенному каналу и сохраните соответствующую строку `known_hosts` в `PROD_SSH_KNOWN_HOSTS`.

На VM создайте `/opt/ultistats/.env` с правами `0600`:

```dotenv
POSTGRES_PASSWORD=<existing-production-password>
APP_IMAGE=ghcr.io/ultistatsdev/ultistats-backend:<currently-deployed-sha>
```

Приватный GHCR image VM скачивает по отдельному token с минимальным `read:packages` scope:

```bash
printf '%s' "$GHCR_READ_TOKEN" | docker login ghcr.io \
  --username <github-user> \
  --password-stdin
```

Не добавляйте token в `.env`, Compose или репозиторий. После login он хранится в Docker credentials пользователя `appuser`.

Production layout:

```text
/opt/ultistats/
├── .env
├── Caddyfile
├── compose.prod.yml
├── deploy.sh
├── DEPLOYED_REVISION
└── backups/
```

Swagger production: `http://158.160.219.91/swagger-ui.html`. Машина публикует только Caddy на порту 80; приложение и PostgreSQL доступны лишь во внутренних Docker networks.

### Ручной rollback

Для возврата на известный исправный commit:

```bash
ssh appuser@158.160.219.91
/opt/ultistats/deploy.sh \
  ghcr.io/ultistatsdev/ultistats-backend:<previous-40-character-sha> \
  <previous-40-character-sha>
```

Скрипт перед выбранной promotion создаёт свежий dump и проверяет readiness. Он не восстанавливает прежний image автоматически. При `MAINTENANCE_REQUIRED` владелец сохраняет failure backup, проверяет schema/артефакт/закрытие writes и выбирает совместимое восстановление; лишь после этого вручную снимает marker. PostgreSQL не пересоздаётся.

Важно: rollback Docker image не отменяет уже применённую Flyway migration. Новые миграции должны быть обратно совместимы с предыдущей версией приложения. Восстановление БД из dump выполняется только вручную после остановки приложения, потому что это деструктивная операция.

---

## Потенциальные будущие разработки

- Интеграция с API Ultisport.
- События для фолов, пиков, диск-спейсов и других объявлений.
- API для OBS-оверлеев.
- Импорт/экспорт матчей и статистики.
- Авторизация и аутентификация.

### Нейтральная смена владельца диска

Отправьте в `POST /api/v2/matches/{matchId}/events/batch` событие
`{"type":"POSSESSION_SET","eventId":"<UUID>","occurredAt":"<ISO instant>","participantId":"<UUID>"}`
с текущими позициями журнала. В активном поинте после пулла можно назначить
участника из любой команды снимка, в том числе для свободного диска. Отдельное
объявление не меняет допустимость команды. Новый владелец получает последующее
активное время. Повторное назначение текущего владельца сохраняет одно удержание.
Событие не добавляет обычные игровые действия или очки.

`GET /api/v2/matches/{matchId}/events` возвращает
`X-UltiStats-Possession-Change-Enabled: true|false` и `Cache-Control: no-store`.
Флаг `ULTISTATS_POSSESSION_CHANGE_WRITE_ENABLED` выключен по умолчанию.
В этом режиме новая запись и исправление `POSSESSION_SET` возвращают
`409 POSSESSION_CHANGE_WRITE_DISABLED`. Чтение сохранённых событий, точный
повтор исходной записи и отмена работают через существующие операции журнала.
Для включения записи нужны клиенты, которые читают `POSSESSION_SET` в каноническом
журнале. После первой записи отключение флага сохраняет чтение в этой версии Backend.

### Перенос матчей между локальными установками (JSON)

`POST /api/v1/matches/export` принимает `{"matchIds":["<UUID>"]}` и скачивает
`ultistats-matches.json` (`application/json`). Порядок выбранных матчей сохраняется;
пустой список или повтор ID возвращает `400`, отсутствующий или удалённый матч — `404`.
Выборка читается из одного согласованного снимка базы.

Полученный JSON можно без преобразования отправить в `POST /api/v1/matches/import`
на другой установке. Пакет содержит обязательные поля `formatVersion`, `matches`,
`teams` и `players`. Версия определяется по всем выбранным матчам. Активный
`POINT_RESULT` требует версию 7, введённый временный запасной требует версию 6,
остальные активные замены `PLAYER_SUBSTITUTION` требуют версию 5. Далее применяются
версия 4 для подтверждённых составов поинтов, версия 3 для `POSSESSION_SET`,
версия 2 для отдельных объявлений и версия 1 для остальных пакетов.

Для экспорта и импорта версии 7 требуется заголовок `X-UltiStats-Point-Lineups: 4`.
Запрос без этой возможности получает `409 POINT_RESULT_CLIENT_REQUIRED`.
Импорт требует разрешение на перенос данных, CSRF и включённые флаги записи
для каждого типа данных в пакете. Флаг `ultistats.point-results.write-enabled`
по умолчанию выключен. В этом состоянии импорт версии 7 возвращает
`409 POINT_RESULT_WRITE_DISABLED`. Экспорт доступен при выключенных флагах.
Полные примеры версий 1, 5, 6 и 7 доступны в Swagger. Правила переноса описаны
в [контракте API](docs/api/point-substitutions.md#portable-match-transfer).
Матчи содержат `playersPerTeam`, временные отметки, две команды в исходном порядке,
исторические названия и участников, а также актуальный журнал событий.
Статус определяется сохранёнными `startedAt`/`endedAt`: поддерживаются PLANNED,
IN_PROGRESS и FINISHED, включая продолжение незавершённого матча после переноса.

Импорт **всегда создаёт независимые копии** с новыми UUID. Режимов skip/overwrite нет.
Общие команды и игроки остаются общими внутри одного пакета. Повторный импорт
создаёт ещё одну копию. Ответ `200` содержит отображения исходных ID в новые:
`matchIds`, `teamIds`, `playerIds`, `eventIds`, а также
`participantIds[исходныйMatchId][исходныйParticipantId]`, включая UNKNOWN.
Новые PLAYER participant IDs совпадают с новыми ID карточек игроков; UNKNOWN
пересоздаются отдельно в каждом матче. Отдельные объявления сохраняют UUID в новом
матче, точное время и открытое состояние. Ссылка на команду заменяется её новым ID,
неизвестная команда остаётся неизвестной. Старые локальные данные не изменяются.

Переносятся карточки только связанных команд/игроков, включая мягко удалённые
исходные карточки; новые карточки активны. При отсутствии карточки игрока используются
имя и фамилия из первого выбранного матча. Исторические имена и номера каждого матча
остаются отдельными снимками и не заменяются актуальными данными карточек.
Фотографии и локальные URL `/uploads/...`, текущие составы команд, удалённые события
и данные идемпотентности запросов **не переносятся**. Поэтому импортированные команды
имеют пустой текущий состав; исторические составы матчей сохраняются полностью.
Счёт пересчитывается из событий. Порядок и номера активных событий сохраняются,
включая промежутки номеров после удаления событий.

Пакет проверяется целиком: версия, обязательные поля и типы, уникальность ID,
полнота каталогов и ссылок, два UNKNOWN-слота каждой команды, номера участников,
категории и принадлежность участников событий, последовательность и время событий,
согласованность начала/окончания матча. Несовместимый или некорректный JSON возвращает
`400 application/problem+json` с `code: INVALID_REQUEST` и местом ошибки в `detail`.
Импорт выполняется одной транзакцией: при ошибке не сохраняется ни один матч или карточка.
Старый формат `PersistenceData` не поддерживается. Существующий ZIP/CSV экспорт
статистики и остальные API остаются доступными.

### Средняя длительность удержания диска

`teams[].participants[].time.averagePossessionTimeMs` — средняя активная длительность
**завершённых** удержаний участника в миллисекундах. PICKUP, приём PASS и INTERCEPTION
начинают удержание; передача, потеря диска или завершение поинта заканчивают его.
Таймаут вычитается из длительности, не разбивая удержание. Незавершённое удержание
в конце журнала исключается из числителя и знаменателя. Голевой приём и CALLAHAN
не создают дополнительного нулевого удержания. Например, 4, 6 и 2 секунды дают 4000 мс.
Знаменатель — число завершённых удержаний, а не `discPossessions` (его смысл сохранён).

Новым клиентам необходимо проверять `averagePossessionTimeAvailable`: `false`
означает отсутствие завершённых удержаний; числовой 0 тогда оставлен для совместимости
со старыми клиентами и не является измерением. Завершённое удержание нулевой
длительности даёт `true` и 0. Суммарное `possessionTimeMs` по-прежнему может включать
открытое удержание.

ZIP-экспорт сохраняет существующие CSV-файлы, названия и порядок прежних колонок.
В конце `participants.csv` добавлена `average_possession_time_available` (`true`/`false`)
с той же семантикой. Потребителям следует читать CSV по заголовкам и учитывать
дополнительные колонки. `average_possession_time_ms=0` без проверки доступности
нельзя трактовать как измеренный ноль.

## OBS battle log и общие настройки

Откройте `/obs-admin.html`, выберите матч из списка или укажите UUID. Скопируйте
ссылку вида `/obs-battle-log.html?matchId=<uuid>` в **OBS → Add → Browser Source**.
Рекомендуемый размер источника — **1920 × 1080**. Фон HTML прозрачный; перемещение
и масштабирование выполняются средствами OBS. Угол по умолчанию справа сверху,
новые плашки всегда сверху. `/obs-diagnostic.html` остаётся отдельной диагностикой.

Админка меняет **общие настройки всего сервиса**, сохранённые в PostgreSQL:
категории (гол, все блоки, перехват, кэллахан), 1–20 строк, TTL 1–60 секунд,
четыре угла, фон/текст `#RRGGBB` и ручные цвета до 500 команд по UUID.
По умолчанию включены все категории, 5 строк и 8 секунд. Сохранение применяется
ко всем открытым источникам без reload. Матч в ссылке каждого источника остаётся
прежним; выбор матча в админке меняет только preview и копируемую ссылку.

Автоакцент — доминирующий пригодный цвет same-origin фотографии команды;
прозрачные, почти белые/чёрные пиксели исключаются. При отсутствии фото, ошибке
или недоступном cross-origin изображении используется голубой fallback. Если автоматический акцент сливается с выбранным
фоном, renderer выбирает fallback с контрастом не ниже 3:1 (вплоть до белого/чёрного).
Ручной цвет важнее авто во всех матчах команды; кнопка «Авто» удаляет override.
Цвет команды используется на краях плашки, а текст проверяется на контраст
не ниже 4.5:1 к общему фону (при необходимости заменяется белым/чёрным).
Предпросмотр использует тот же renderer и сохранённые настройки. Тестовая плашка
передаётся только в preview iframe, не создаёт Event и не меняет счёт/статистику.

API (также в Swagger):

- `GET /api/v1/obs/config` — текущий объект настроек;
- `PUT /api/v1/obs/config` — полная замена объекта, последнее успешное сохранение
  побеждает; невалидные значения возвращают `400 application/problem+json`;
- `GET /api/v1/obs/config/stream` — совместимый отдельный SSE `connected` / `config-changed` без payload
  настроек, после сигнала клиент перечитывает GET. Уведомления только после commit,
  heartbeat каждые 15 секунд.
- `GET /api/v1/obs/stream` — общий OBS-only SSE для SharedWorker: `connected`,
  `config-changed`, `event-log-changed`, `match-finished`. Match-уведомления содержат
  `matchId` и маршрутизируются только соответствующим источникам. Это только
  invalidations после commit; canonical snapshot по-прежнему читается через REST.

Админка, preview и все Browser Source одного origin/browser context используют
один SharedWorker и **одно постоянное SSE-соединение** независимо от числа матчей.
Это оставляет HTTP/1.1 соединения для REST даже при шести и более источниках.
Требуется поддержка SharedWorker с общим context; capability проверена в настоящем
OBS 33.0.1 / CEF 154. Другие browser contexts независимо получают общий серверный
config. Скрытого fallback к двум SSE на источник нет. При недоступном SharedWorker
проверьте версию obs-browser; ошибки остаются в админке, эфирная область прозрачна.
Worker повторно сверяет config/матчи после reconnect, а новый порт получает свою
начальную baseline даже при уже открытом общем соединении. Закрытие источника
отписывает только его порты; ping/pong каждые 15 секунд удаляет не отвечающие порты
через 45 секунд, после последнего порта SSE закрывается. Ошибка/потеря worker
восстанавливается с backoff до 15 секунд, без новых per-source SSE.
Завершение матча отключает только match-порт: общий config остаётся live, включая
источник, открытый уже после FINISHED. История такого источника остаётся тихой.

Пример полного объекта:

```json
{
  "categories": ["GOAL", "BLOCK", "INTERCEPTION", "CALLAHAN"],
  "maxRows": 5,
  "ttlSeconds": 8,
  "corner": "TOP_RIGHT",
  "backgroundColor": "#17202e",
  "textColor": "#ffffff",
  "teamColors": {}
}
```

Остальные углы: `TOP_LEFT`, `BOTTOM_RIGHT`, `BOTTOM_LEFT`. В `teamColors`
ключ — UUID команды, значение — `#RRGGBB`; отсутствие ключа означает автоцвет.

Первый snapshot тихий. SSE событий служит invalidation-сигналом, данные читаются
из согласованного v2 REST snapshot. Reconnect/batch добавляют только последние
пропущенные подходящие события в пределах лимита. Видимые исправления сохраняют
исходный TTL; удалённые и истёкшие строки не воскресают. После `match-finished`
выполняется финальная сверка; временные ошибки REST повторяются с backoff,
даже если до получения финального snapshot плашек ещё нет. После успешной
финальной сверки ещё видимые плашки сверяются через REST раз в секунду, чтобы
исправления/удаления после завершения матча доходили до эфира. Это окно заканчивается,
когда плашек больше нет, либо через 60 секунд (максимальный TTL); повторы в окне
и таймеры отменяются при его окончании или закрытии страницы. Исправление не продлевает
TTL, истёкшие события не возвращаются. Во время матча основной канал — SSE,
постоянного polling нет; прежний отдельный SSE матча по-прежнему завершается после match-finished.
Технические ошибки видны только в админке.
SSE-потоки process-local, без durable replay: для нескольких экземпляров
нужен broker/outbox; полная перезагрузка источника снова устанавливает тихую baseline.

**Первая версия — для доверенной сети без авторизации.** Страницы и API настроек
не следует публиковать в интернете. Реальный OBS Browser Source требует отдельной
ручной проверки в окружении оператора; браузерный тест сам по себе её не заменяет.

Тесты браузерной логики без дополнительных зависимостей (в CI проверяется Node.js 22):

```bash
node --test src/test/js/*.test.mjs
```

Точность исходного времени событий, legacy fallback и совместимость V10 описаны в [event precision](docs/events-v2-precision.md).

Локальное сравнение журнала с Match Engine JVM описано в [инструкции теневого режима](docs/match-engine-shadow.md).

### Auth ingress и переход существующей установки

Опциональная топология LAN guest HTTP/staff HTTPS и Internet одного TLS origin:
[deploy/auth](deploy/auth/README.md). Private upstream только loopback в общем
namespace Caddy/app, без опубликованных API/DB портов; origins задаются явно.
Стандартный legacy workflow пока копирует только старый deployment layout:
он не является автоматическим установщиком opt-in auth topology. До реальной
доставки нужен проверенный matching deployment bundle, разрешённый owner scope
и общий QA/PO; CD остаётся выключенным.

[Auth upgrade](docs/deployment/auth-upgrade.md) описывает owner SYNC/preflight
старых profiles, private backup/restore,247/V9→71/V10→auth/V11 и maintenance
rollback. Known pending/uncertain означает DEFER. Старый unauth binary нельзя
возвращать с открытыми writes; V10 original metadata добавляет отдельный
no-write hold до возврата precision-aware writer.
