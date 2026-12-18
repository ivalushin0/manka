# План: ИИ-доступ через Smart DNS (отдельно от Xray) + автолечение

Статус: в работе (ветка `feature/ai-smart-dns`). Документ — рабочий чек-лист: по нему сверяемся при разработке и проверках на телефоне.

## 1. Цель и границы

- **Xray-прокси для приложений** остаётся как есть: пользователь вставляет свой ключ (VLESS / Trojan / Shadowsocks / Amnezia / Xray JSON) и выбирает приложения или сайты. Это «свой ключ».
- **Smart DNS для ИИ** — отдельный режим без ключа: пользователь выбирает ИИ-сервисы (ChatGPT, Gemini, Claude, Grok, Copilot, Perplexity, Cursor и т.д.), приложение подбирает для каждого сервиса лучший по задержке и работоспособности бесплатный DoH-провайдер и пропускает через него только домены этого сервиса.
- Режимы **не конфликтуют**: приложения, выбранные в Xray, идут через ключ Xray; Smart DNS применяется к остальному системному DNS и к приложениям, не перехваченным Xray. Внутри Xray DNS всегда обычный (без ИИ-правил), поэтому Xray не может случайно уйти в Smart DNS-провайдера.
- Никаких ручных адресов от пользователя: каталоги сервисов и провайдеров встроены, обновляются из репозитория; свой DoH можно добавить при желании.
- Если провайдер отвалился — пользователь нажимает «Проверить» (и/или ждёт фоновую проверку), Manka сама перебирает провайдеров и выбирает лучшего для каждого сервиса.

## 2. Архитектура

```
netd (UID 0) ── :53 ──► iptables MANKA_DNS ──► 127.0.0.1:10854  (aidns, только при AI_DNS=1)
                                                   │  доменные правила:
                                                   │  домены ChatGPT  → DoH лучшего провайдера для ChatGPT
                                                   │  домены Gemini   → DoH лучшего провайдера для Gemini
                                                   │  остальное       → обычный DoH (8.8.8.8 / 1.1.1.1)
                                                   ▼
                                          обычный интернет идёт напрямую

выбранные в Xray приложения ── TCP ──► iptables MANKA_PRX ──► Xray (dokodemo-door + sniffing)
                                                   │  DNS Xray → 127.0.0.1:10853 (обычный dnsproxy БЕЗ ИИ-правил)
                                                   ▼
                                          VLESS/Trojan/... ключ пользователя
```

- **Обычный резолвер `dnsproxy` (10853)** — без ИИ-правил. Им пользуются Xray (`tcp://127.0.0.1:10853`) и TG WS Proxy (fallback). При включённом AI он тоже поднимается, даже если в настройках выбран системный/plain DNS, чтобы Xray всегда имел рабочий резолвер.
- **ИИ-резолвер `aidns` (10854)** — второй экземпляр того же `dnsproxy` с `--bootstrap 8.8.8.8 --bootstrap 1.1.1.1`, `--upstream-mode=parallel`, обычными DoH-апстримами по умолчанию (`DNS_DOH` или `https://8.8.8.8/dns-query https://1.1.1.1/dns-query`) и доменными правилами из `/data/adb/manka/ai/upstreams.txt`:
  `[/chatgpt.com/api.openai.com/.../]https://us.geohide.ru/dns-query`
- `setup_dns` перенаправляет системный :53 на `10854`, если `AI_DNS=1` и `aidns` реально слушает порт; иначе на `10853` (как раньше). IPv6 DNS по-прежнему отклоняется.
- `MANKA_PRX` (Xray) не меняется. Приложения из `PROXY_UIDS` резолвятся самим Xray через `10853`.
- **Почему не per-app DNS для Smart DNS**: системный резолвер netd работает под root, поэтому iptables не может отличить DNS-запросы одного приложения от другого. Разделение по доменам ИИ — это ровно то, что делает COMSS AI (NRPT) и CHERION «Два DNS»; остальной интернет и DNS не затрагиваются. Xray-приложения исключаются из Smart DNS автоматически, так как Xray резолвит домены через обычный `10853`.
- В модуле: новый `lib/aidns.sh` (старт/стоп/рестарт `aidns`, ожидание порта, сигнатура конфига), `settings.conf` получает `AI_DNS=1` и `AI_DNS_PORT=10854`; `Applier` пишет `/data/adb/manka/ai/upstreams.txt` (по строке на правило) и флаг.
- Супервизор: `aidns` — обычный демон (`start_daemon aidns ...`), при падении перезапускается; в `cmd_net_apply` добавляем `restart_ai_dns`, чтобы DoH-сокеты пережили смену сети. В `cmd_status` — `ai_dns=1`, `ai_dns_running=1`, `ai_dns_port=10854`, CPU/память `aidns`.
- Если ИИ-резолвер не поднялся, система остаётся на обычном `10853` и интернет не ломается.

## 3. Каталог сервисов и провайдеров

### 3.1. Сервисы (`app/src/main/res/raw/ai_services.json`, обновляемый `net/ai-services.json`)

Каждый сервис: `id`, `name`, `domains[]` (полный список для правил), `probeDomains[]` (2–4 ключевых домена для проверки покрытия), `probeHost`, `probePath`, `probeMode` (`trace` / `title` / `status`), `expect` (строка заголовка/статус), `default` (выбран по умолчанию).

Стартовый набор (аудит сервисов, недоступных/ограниченных из России; проверяется динамически, поэтому в UI честно показывается «нет рабочего DNS»):

| id | Название | Ключевые домены | Проба |
|---|---|---|---|
| `chatgpt` | ChatGPT (OpenAI) | chatgpt.com, ab/ws/realtime/codex-cloud-backend.chatgpt.com, api/auth/auth0/chat.openai.com, platform.openai.com, oaistatic.com, cdn/persistent.oaistatic.com, oaiusercontent.com, files.oaiusercontent.com | `chatgpt.com/cdn-cgi/trace`, 200, loc ≠ RU |
| `gemini` | Gemini (Google AI) | gemini.google.com, bard.google.com, robinfrontend-pa, signaler-pa, subscriptionsfirstparty-pa, proactivebackend-pa, jnn-pa, geller-pa, generativelanguage, alkalimakersuite-pa, aistudio.google.com, aisandbox-pa, aitestkitchen, notebooklm-pa, notebooklm.google.com, labs.google, cloudcode-pa, daily-cloudcode-pa, aicode/businessaicode.googleapis.com, antigravity.google, flow.google.com | `gemini.google.com/`, 200, title «Google Gemini» |
| `claude` | Claude (Anthropic) | claude.ai, claude.com, anthropic.com, api/console.anthropic.com, claudeusercontent.com | `claude.ai/cdn-cgi/trace`, 200, loc ≠ RU |
| `grok` | Grok (xAI) | grok.com, accounts.x.ai, assets/auth.grok.com, grokusercontent.com, x.ai, api.x.ai, grok-v2/v3.x.ai | `grok.com/`, 200, title «Grok» |
| `copilot` | Microsoft Copilot | copilot.microsoft.com, copilot.com, sydney.bing.com, edgeservices.bing.com | `copilot.microsoft.com/`, ответ 200–399 |
| `perplexity` | Perplexity | perplexity.ai, www.perplexity.ai, api.perplexity.ai, pplx.ai | `www.perplexity.ai/`, title/200 |
| `cursor` | Cursor | cursor.com, cursor.sh, api2/api3.cursor.sh, agent/agentn.api5.cursor.sh, prod.authentication.cursor.sh | `cursor.com/`, title/200 |
| `github_copilot` | GitHub Copilot | githubcopilot.com, api.githubcopilot.com, copilot-proxy.githubusercontent.com | `githubcopilot.com/`, ответ 200–399 |
| `adobe_firefly` | Adobe Firefly | firefly.adobe.com, adobe.io | `firefly.adobe.com/` |
| `midjourney` | Midjourney | midjourney.com, www/api/cdn.midjourney.com | `www.midjourney.com/`, title/200 |
| `suno` | Suno | suno.com, suno.ai, app/studio-api/cdn1.suno.ai | `suno.com/`, title/200 |
| `elevenlabs` | ElevenLabs | elevenlabs.io, api.elevenlabs.io | `elevenlabs.io/`, title/200 |
| `notion` | Notion AI | notion.so, notion.com, notion.ai, api.notion.com | `www.notion.so/`, title/200 |

По умолчанию включены `chatgpt`, `gemini`, `claude`. Список сервисов и домены можно пополнять без выпуска APK (JSON обновляется из `raw.githubusercontent.com/.../net/ai-services.json`, кэш на сутки; встроенная копия — fallback). Все домены валидируются регуляркой, URL провайдеров — только `https://.../dns-query` (или допустимый https-путь), чтобы ничего нельзя было подставить в аргументы dnsproxy.

### 3.2. Провайдеры (`net/ai-providers.json` + встроенный `res/raw/ai_providers.json`)

Только DoH (чтобы не было петли с перехватом :53 и работало шифрование). Стартовый список (по результатам проверки 18.12.2026):

| id | Имя | DoH | Статус на 18.12 |
|---|---|---|---|
| `geohide_us` | GeoHide US | `https://us.geohide.ru/dns-query` | ChatGPT/Claude/Grok/Gemini — лучший |
| `dagami` | Dagami | `https://dns.dagami.ru/dns-query` | ChatGPT/Claude/Gemini — рабочий |
| `geodema` | GeoDema | `https://dns.geodema.love/dns-query` | ChatGPT/Claude/Grok; Gemini не покрывает |
| `wlrus` | WLRus | `https://dns.wlrus.cfd/dns-query` | ChatGPT/Grok/Claude trace; Gemini подменяет, но HTTPS не прошёл |
| `tamaev` | Tamaev DNS | `https://tamaev-gifts.xyz/dns-query` | ChatGPT/Grok/Claude trace; Gemini HTTPS не прошёл |
| `pereval` | Pereval | `https://free.pereval.top/dns-query` | Claude/Gemini/Grok; ChatGPT IP мёртв |
| `zapret` | Zapret DNS | `https://dns.zapret.moe/dns-query` | частично (trace OK, большие страницы рвутся) |
| `bezmezhau` | Bezmezhau | `https://dns.bezmezhau.com/dns-query` | частично |
| `magicdns` | MagicDNS | `https://dns.magicdns.ru/dns-query` | частично |
| `geohide_eu` | GeoHide EU | `https://eu.geohide.ru/dns-query` | сейчас таймаут, оставлен для автопроверки |
| `custom` | Свой DoH | из настроек пользователя | если пользователь добавил |

UDP-only (Zombiez и т.п.) и узлы Comss AI в эту версию не включаем: первые требуют обхода перехвата :53 для самого резолвера, вторые — приватный allowlist Comss. Их можно добавить позже как отдельные типы провайдеров. Telemetry/логи сторонних DNS: предупреждение в UI.

## 4. Алгоритм проверки, выбора и автолечения

1. **Кандидаты**: для каждого выбранного сервиса — все DoH-провайдеры каталога (+ свой). Если у сервиса ручное закрепление — оно имеет приоритет; «Авто» участвует в выборе.
2. **DoH-запрос**: POST `application/dns-message` на DoH провайдера (wire-format DNS, тип A) для каждого `probeDomain` сервиса; таймаут 4–6 с, параллельно с ограничением потоков. Ошибка/HTTP != 200 → провайдер не работает для сервиса.
3. **Эталон**: те же имена через локальный обычный резолвер `127.0.0.1:10853` (обычный DoH через обход; не через ИИ-резолвер!). Если он недоступен — через `InetAddress`/системный DNS, но при работающем модуле всегда доступен. Ответ провайдера считается подменой, если он непустой, не `0.0.0.0` и отличается от эталона (хотя бы один адрес не из эталона). Если для `probeDomains` подмены нет — сервис этим провайдером не покрывается.
4. **HTTPS-проба**: берём первый адрес из ответа провайдера для `probeHost`, открываем TLS-сокет на `IP:443` с SNI = `probeHost` (без проверки имени, только для теста), шлём GET `probePath` с `Host`/`Accept-Encoding: identity`, измеряем TTFB. Для `trace` — 200 и `loc != RU`; для `title` — 200 и заголовок содержит `expect`; для `status` — код 200..399. Таймаут 8 с. Это отсекает «DNS подменяет, а соединение не идёт» (WLRus/Tamaev Gemini).
5. **Оценка**: сервис+провайдер годен, если HTTPS-проба успешна и покрыты все `probeDomains` (как минимум — `probeHost`; для частичного покрытия показываем «частично», но выбираем только полное). Латентность = время DoH + TTFB (мс). Лучший = минимальная латентность среди годных; при равенстве — выше покрытие, потом порядок в каталоге.
6. **Ручное закрепление**: если для сервиса выбран конкретный провайдер и он годен — используем его; если не годен — сервис помечается «не работает», авто-режим не подменяет выбор пользователя без спроса (кнопка «Проверить» / «Авто»). В авто-режиме для каждого сервиса выбирается лучший отдельно — разные сервисы могут идти через разных провайдеров.
7. **Применение**: `AiState` (JSON в SharedPreferences) хранит `checkedAt`, `chosen` (service→providerId), результаты по каждому провайдеру/сервису (ok, ms, coverage, exitCountry, error). `Applier` строит `ai/upstreams.txt`: одна строка `[/d1/d2/.../]dohURL` на каждого выбранного сервиса с годным провайдером (или ручным). Группируем по провайдеру. Пишем `settings.conf` с `AI_DNS=1`. `manka.sh start` перезапускает только `aidns` при изменении файла (сигнатура md5), движок не трогает.
8. **Кнопка «Проверить»**: полный прогон выбранных сервисов по всем провайдерам, прогресс в UI (`проверяю ChatGPT · GeoHide US…`), по завершении — отчёт (лучший/ручной, мс, покрытие, ошибки), применение. Занимает ориентировочно 10–30 с; проверки параллельны.
9. **Автопроверка**: WorkManager `AiCheckWorker` каждые 30 минут при `aiEnabled && aiAutoCheck` (сеть обязательна): если текущий провайдер сервиса перестал быть годен или истекло время — перепроверяет и переключает на лучшего; при смене выбора — `applier.apply()`; при полном отказе — уведомление «Нет рабочего DNS для ChatGPT, Gemini…». Плюс проверка при включении и при изменении выбранных сервисов. Плюс `restart_ai_dns` в net-apply.
10. **Обновление каталога**: `AiCatalog.refresh()` раз в сутки тянет `net/ai-services.json` и `net/ai-providers.json` с GitHub raw (fallback — встроенные ресурсы), проверяет схему/домены/URL; при изменении — пересборка правил. Кнопка «Обновить каталог» в экране ИИ (иконка refresh) для ручного обновления.
11. **Свой DoH**: диалог «Свой DoH» (имя + URL `https://...`), хранится в prefs, участвует в проверке как провайдер `custom`; можно удалить.

## 5. UI/UX (Material 3 Expressive, текущая тема)

- **Нижняя пилюля**: 5 вкладок `Главная · ИИ · Автоподбор · Магазин · Настройки`; «ИИ» с иконкой `AutoAwesome` (sparkles), выбранная раскрывается в капсулу «ИИ». Проверить, что пилюля не переполняется на 360 dp (уменьшить горизонтальные отступы пунктов при необходимости).
- **Главная**: сразу после hero-карточки — компактная кликабельная карточка-кнопка «ИИ-сервисы» (иконка sparkles в тональном квадрате, заголовок, подзаголовок статуса, `StatusPill` «Вкл»/«Выкл»/«Нужна проверка», шеврон). Тап → вкладка «ИИ». Дублирует отдельную вкладку, чтобы кнопка была видна с первого экрана.
- **Экран «ИИ»** (top-level, с нижней пилюлей):
  1. Hero-карточка: при включённом — `primaryContainer`, заголовок «ИИ через Smart DNS», подзаголовок «Работают N из M · проверено …», `Switch` включения, кнопки **«Проверить»** (filled, показывает прогресс/спиннер) и **«Отчёт»** (text/outlined). При выключенном — `surfaceContainerHigh`, «Доступ к ИИ без ключа», подзаголовок «Выберите сервисы — Manka подберёт рабочий DNS. Ключ Xray не нужен.», Switch. Если проверка идёт — строка прогресса `LinearProgressIndicator` + текст текущего шага.
  2. Карточка **«Способы доступа»** (разделение обязанностей): две строки:
     - `AutoAwesome` **Smart DNS** — «Только выбранные ИИ-сервисы. Без ключа и VPN.» + pill «Вкл»/«Выкл».
     - `VpnKey` **Xray-прокси** — статус из `proxyState(vm)` (например «не настроен» / «работает · 2 приложения») + кнопка/текст «Настроить» → существующий экран Xray.
     - Под ними Hint: «Приложения из Xray идут через ваш ключ. Smart DNS применяется к остальным приложениям и не конфликтует с Xray.»
  3. Карточка **«Сервисы»** (заголовок + `StatusPill` «работают X из Y» при включённом): строки сервисов из каталога. Каждая строка: `Checkbox`, название, подзаголовок-статус (зелёная/жёлтая/красная точка + «GeoHide US · 210 мс» / «проверяю…» / «нажмите Проверить» / «нет рабочего DNS» / «выключено»); у выбранного — маленькая тональная кнопка-чип с именем провайдера (или «Авто») и стрелкой, открывает диалог выбора провайдера для сервиса. Тап по строке (вне чипа) переключает выбор. Внизу карточки — `TextButton` «Выбрать все» / «Сбросить» (или «Рекомендуемые»).
  4. Карточка **«Подбор DNS»**: `SwitchRow` «Проверять автоматически» (каждые 30 мин + при смене сети; подзаголовок объясняет автопереключение на лучший по задержке); Hint про принцип «для каждого сервиса свой провайдер, выбирается самый быстрый из реально открывающих»; строка «Последняя проверка …»; `OutlinedButton` «Свой DoH» (открыть диалог; если добавлен — «Свой DoH: имя» и «Удалить»).
  5. Hint-карточка приватности/ограничений: только домены выбранных сервисов; остальное через обычный DNS; провайдер видит домены, но не HTTPS; аккаунт/регион/оплата не меняются; при проблемах — «Проверить» или ключ Xray.
- **Диалог выбора провайдера**: заголовок «ChatGPT — DNS-провайдер»; первый пункт «Авто (лучший)»; ниже провайдеры с результатом последней проверки (✓ 210 мс / ✗ причина / «не проверялся»); выбор сохраняет override и при включённом AI запускает проверку/применение.
- **Диалог «Отчёт проверки»**: моноширинный список по сервисам/провайдерам, выбранный провайдер, мс, покрытие, страна выхода, ошибки; кнопки «Копировать» и «Закрыть».
- **Диалог «Свой DoH»**: поля Имя, URL (`https://…/dns-query`), валидация, кнопки «Сохранить»/«Отмена»; если уже есть — «Удалить».
- **Xray-экран (`ProxyScreen`)**: добавить Hint о раздельности и карточку-переход «ИИ-сервисы (Smart DNS)» с кнопкой «Открыть ИИ» (переход на вкладку `ai`). В `proxyWholeApps`/`proxyDomains` логику не менять.
- Все строки — в `values/strings.xml` (EN) и `values-ru/strings.xml` (RU), без хардкода.

## 6. Файлы и классы (Android)

- `app/src/main/res/raw/ai_services.json`, `app/src/main/res/raw/ai_providers.json` — встроенные каталоги.
- `app/src/main/java/app/manka/ai/AiModels.kt` — `@Serializable` модели каталога/состояния/результатов.
- `AiCatalog.kt` — загрузка raw, обновление из `net/` (кэш в prefs на сутки), валидация.
- `AiProbe.kt` — DNS wire-edoH/локальный резолвер, HTTPS SNI-проба, замер TTFB.
- `AiManager.kt` — проверка, выбор, report, upstream-правила, кастомный DoH; `StateFlow` прогресса.
- `Prefs.kt` — `aiEnabled`, `aiServices`, `aiProviderOverride` (json), `aiAutoCheck`, `aiState` (json), `aiCustomName/aiCustomDoh`, `aiCatalogChecked`, `aiCatalog...`; бэкап исключает кэш/состояние проверок по аналогии.
- `Applier.kt` — `aiRules` в конструкторе/менеджере, запись `ai/upstreams.txt`, `AI_DNS`/`AI_DNS_PORT` в `settings.conf`.
- `module/lib/aidns.sh`, `module/lib/dns.sh`, `module/manka.sh`, `module/lib/netwatch.sh` (при необходимости) — `aidns`, выбор порта редиректа, restart на смене сети, status, stop/boot.
- `app/src/main/java/app/manka/ui/screens/AiScreen.kt` — экран и диалоги.
- `MainActivity.kt` — вкладка `ai`, маршрут, 5-вкладная пилюля.
- `HomeScreen.kt` — карточка-кнопка «ИИ-сервисы».
- `ProxyScreen.kt` — информационная карточка/переход.
- `MainViewModel.kt` — обёртки для проверки/включения/выбора/кастомного DoH, применение.
- `MankaApp.kt` — `ai` менеджер, `Applier`, запуск `AiCheckWorker`.
- `work/AiCheckWorker.kt` — фоновая проверка/автолечение.
- `app/src/test/java/app/manka/AiLogicTest.kt` — unit-тесты DNS wire, правил, выбора, оценки, каталога; добавить в команду тестов CI (`.github/workflows/build.yml`).

## 7. Риски и решения

- **DoH endpoint провайдеров с hostname**: dnsproxy требует bootstrap; передаём `--bootstrap 8.8.8.8 --bootstrap 1.1.1.1`; проверить на телефоне, что не возникает петли (bootstrap-запрос уходит в собственный :53, обслуживается обычным DoH по IP-адресу).
- **Провайдеры отвечают разными IP** (CDN/несколько прокси): для пробы берём первый A; если HTTPS не отвечает — пробуем остальные A (до 3). Если у провайдера несколько DoH-IP — используем URL, DNS-балансировка провайдера.
- **Cloudflare challenge на claude.ai**: для проверки используем `claude.ai/cdn-cgi/trace`, а не корень; в отчёте честно пишем «trace OK (страна X)». В браузере/приложении challenge может пройти, но это не гарантия; при проблемах — ключ Xray.
- **Gemini app/web зависит от аккаунта**: DNS не меняет страну аккаунта; в UI подсказка; проверяем на реальном телефоне.
- **Смена провайдера/правил требует перезапуска `aidns`**: `manka.sh start` перезапускает только `aidns` при изменении md5; системный DNS на мгновение может мигнуть; `setup_dns` ждёт готовности порта до редиректа.
- **Автопроверка в фоне**: WorkManager может задерживаться Doze; кнопка «Проверить» всегда доступна; net-apply перезапускает `aidns` при смене сети.
- **Провайдеры меняются**: каталог обновляется из `net/`; пользователь может добавить свой DoH; отчёт показывает, что именно умерло.
- **Безопасность**: только https-URL кастомного DoH (http запрещён), домены — строгая регулярка; `ai/upstreams.txt` не содержит секретов; в UI предупреждение о видимости доменов.

## 8. Чек-лист проверок

### До сборки
- [ ] `net/ai-services.json`, `net/ai-providers.json` и `res/raw/*` синхронны и валидны (JSON-схема, домены, https URL).
- [ ] Unit-тесты: DNS wire query/response parse (A, CNAME, NXDOMAIN), `classify` (normal/proxy/zero/empty), `rules` (группировка по провайдеру, валидные строки `[/.../]https://...`), выбор лучшего (латентность, покрытие, ручной override, failed), парсинг каталога/валидация, `claude trace`/`title`/`status` условия.
- [ ] `ProxyConfig.build` не изменился и по-прежнему указывает Xray DNS на `tcp://127.0.0.1:10853`.
- [ ] CI-сборка ветки `feature/ai-smart-dns` зелёная; `workflow_dispatch` (без релиза), артефакт `manka`.

### На телефоне (Xiaomi 13 Ultra, TrapHata Wi-Fi; по возможности LTE)
- [ ] Установить APK + модуль из артефакта ветки; проверить `manka.sh status`: `ai_dns=1`, `ai_dns_running=1`, `dns_running=1`, `engine_running=1`, `failed=`; `ps`/логи `aidns.log` без ошибок; порт `10854` слушается.
- [ ] Включить Smart DNS (по умолчанию ChatGPT+Gemini+Claude), нажать «Проверить»: прогресс идёт, отчёт заполнен, для каждого сервиса выбран провайдер с мс; повторить после перезапуска приложения — состояние сохраняется.
- [ ] Проверить DNS на телефоне: `nslookup`/`curl` через локальный резолвер: `chatgpt.com`, `claude.ai`, `gemini.google.com` → адреса провайдера (не обычные); `ya.ru`/`gosuslugi.ru` → обычные; `ai/upstreams.txt` содержит ожидаемые строки.
- [ ] Реальное приложение: **Gemini** (и/или ChatGPT — попросить пользователя установить, либо проверить через Chrome/приложение, которое есть) открывает сервис и отвечает; скриншот; проверить вход/ответ; при неудаче — отчёт и переключение на другого провайдера/ключ.
- [ ] Проверка отсутствия конфликта с Xray: при выключенном Xray Smart DNS работает; при включённом Xray (если есть рабочий ключ / тестовый) приложения из `PROXY_UIDS` идут через Xray (или проверяем, что Xray DNS = 10853 и не использует ИИ-правила; `ai` резолвер слушает только 10854); системный DNS по-прежнему 10854; `manka.sh status` показывает оба; отключение Xray не ломает Smart DNS и наоборот.
- [ ] Автолечение: вручную закрепить заведомо мёртвого провайдера (GeoHide EU) → «Проверить» помечает нерабочим / авто-режим выбирает живого; убить `aidns` (`kill`) → супервизор поднимает; имитировать смену сети (`net-apply`) → `aidns` перезапускается, правила целы; выключить Smart DNS → системный DNS возвращается на обычный резолвер, `ai_dns=0`, `aidns` остановлен, интернет не сломан.
- [ ] UI: скриншоты Главной (карточка ИИ + 5-вкладная пилюля), экрана ИИ (выкл/вкл/проверка/результат), диалога выбора провайдера, отчёта, диалога «Свой DoH», Xray-экрана с переходами; проверить 360 dp/тёмную тему, отсутствие обрезаний, читаемость, русский и английский.
- [ ] Фоновая проверка: `AiCheckWorker` запланирован, при выключенном Smart DNS не шумит; повторный запуск не плодит работы.
- [ ] Регрессия: обычный обход/Telegram/WhatsApp/магазин/автоподбор работают как раньше; `ProxyConfig` и Xray старые настройки не сломаны; при выключенном Smart DNS `settings.conf` без `AI_DNS=1`, файл правил пуст.

### После проверки
- [ ] Обновить `docs/WORKLOG.md` (что сделано, результаты на телефоне, грабли).
- [ ] Смёржить ветку в `main` только после успешной проверки; обновить `latest`; поставить финальную сборку на телефон.
- [ ] Написать `docs/PC-PROMPT-AI.md` — подробный промпт для переноса «пункта ИИ» в Manka UI (ПК): архитектура MankaHubd/локального DNS, сервисы/провайдеры, алгоритм, UI, проверки, список источников/адресов и текущих статусов.
- [ ] Финальный отчёт пользователю: что работает, как пользоваться, что делать при сбое, какие ограничения (аккаунт/оплата, UDP-only провайдеры, Comss AI nodes), где логи/отчёт.
