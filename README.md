# mini-rio

Web-базиран desktop, моделиран като resource-oriented система в духа на
Plan 9's `rio`: прозорците, събитията и повърхностите за рисуване са
всичките *ресурси*, монтирани в йерархичен namespace, а не просто DOM
елементи или обекти в паметта на браузъра.

```
/rio
  /win/<id>      -- прозорец, wctl-подобен control file (resize/move/close)
  /draw/<id>     -- character-grid Surface; клиентът само я рисува
  /session/<id>  -- HTTP-достъпен snapshot на цялата сесия (виж /res, /ls)
```

## Архитектура

```
rio-core/    Resource, Namespace, Window, WindowManager, Event/Mouse/Key, Surface
rio-ui/      Widget, Button, Checkbox, Label, TextField, Panel -- server-side toolkit
rio-apps/    App интерфейс + Terminal, Editor (Zed), FileBrowser, Git, Search, Chat,
             WidgetDemo, NewProject (wizard), Debugger (жив gdb), Playground,
             плюс KAF compile-time разширенията на компилатора
rio-server/  HttpServer (static + REST) и суров WebSocketServer (чист JDK, RFC 6455)
             RioSession -- една WS връзка = едно rio "desktop" (собствен Namespace)
rio-browser/ index.html, rio.css, rio.js -- тъп клиент, рисува surface-дъмповете
```

Ключовата идея: **приложенията (`rio-apps`) никога не пипат браузъра.**
`Terminal`, `Editor` и `FileBrowser` четат/пишат единствено в `Window.surface`
(символна решетка), точно както Plan 9 клиентите рисуват през `/dev/draw`
без да знаят дали дисплеят е локален или отдалечен през `drawterm`. Целият
браузърен рендъринг е "глупав" — той просто взима текстов дъмп на решетката
и го показва в `<pre>`.

## Всичко е widgets — само Java, никога JS/CSS

Голяма архитектурна крачка: `GitApp`, `SearchApp`, `ChatApp` и `ZedEditor`
вече **не** строят собствен wire формат на ръка — всичките композират
`Panel` от `rio-ui` widget-и, точно като `WidgetDemo`:

- **`GitApp`** → `Label` + `ActionList` (status, всеки ред с stage/unstage/
  revert бутони) + `TextField`+`Button` (commit) + `TextBlock` (diff/log)
- **`SearchApp`** → `TextField` (заявка) + `ActionList` (резултати) +
  `TextField`+`Button` (replace)
- **`ChatApp`** → `ActionList` (история, badge = цветна точка на автора) +
  `TextField` + `Button`
- **`ZedEditor`** → `CodeEditorWidget` + `FileTreeWidget` (новите два
  widget-а формализират точния wire формат, който редакторът вече
  ползваше — сега е част от toolkit-а, не bespoke код на ZedEditor)

Два нови общи widget-а направиха това възможно: **`TextBlock`**
(read-only многоредов текст, с `kind("diff")` за оцветяване) и
**`ActionList`** (списък с badge + до няколко action бутона на ред,
всеки може да носи `confirm` съобщение — декларативно, не изисква клиентски код).

**Резултат**: добавяне на нова функционалност (нов таб, нов панел,
нов ред с action бутони) вече изисква **само Java** — `rio.js`/`rio.css`
не се пипат. Разчисти се и доста мъртъв код: `renderGitPanel`,
`renderSearchPanel`, `renderChatPanel` и трите съответни bespoke wire
типа изчезнаха изцяло.

### Инстансен стил вместо статичен CSS

`AbstractWidget` дава на всеки widget `Map<String,String> styles`,
merge-нат в `describe()` като `style=` поле, приложен от клиента като
inline CSS. Решава два проблема:

1. **Немодулярност** — нов widget тип вече не изисква ръчна `rio.css`
   промяна, за да изглежда като нещо (`ImageWidget` например задава
   `width`/`height`/`object-fit`/`border-radius` директно в конструктора си).
2. **Без инстансен контрол** — сега два `ImageWidget`-а могат да
   изглеждат различно (`img.style("border-radius", "12px")` на единия,
   `img.style("border-radius", "0")` на другия), без да пипаш CSS файл.

```java
ImageWidget img = new ImageWidget(0, 0, 20, dataUrl);
img.style("border-radius", "12px");
img.style("border", "2px solid blue");
```

Механизмът е генеричен — работи за **всеки** widget (`Button`, `Table`,
каквото добавиш утре), не само `Image`.

## rio-ui — базов widget toolkit, с два независими рендер пътя

`rio-ui` е малък, чисто сървърен UI toolkit в духа на Plan 9's `libdraw`/`tk`.
Всеки `Widget` знае как да се опише по два начина — приложението не се
интересува кой от двата клиентът избира да ползва:

1. **ASCII / text-grid** (`paint(Surface)`) — рисува се като символи
   директно в решетката на прозореца; hit-testing е row/col аритметика.
   Ползва се от `Terminal`, `Editor`, `FileBrowser`.
2. **DOM/CSS** (`describe(id)` + `onAction(op, value)`) — сървърът праща
   само декларативно описание (тип, позиция, label, checked, value), а
   браузърът строи истински `<button>`, `<input type="checkbox">`,
   `<input type="text">`, стилизирани с rio9 CSS. Приложения, които искат
   този режим, имплементират `DomApp` в допълнение на `App`.

```java
Panel panel = new Panel();
panel.add(new Label(0, 0, "здравей"));
panel.add(new Button(2, 0, "click me", () -> System.out.println("натиснато")));
panel.add(new Checkbox(4, 0, "опция", false, checked -> { ... }));
panel.add(new TextField(6, 0, 20));

// ASCII режим (App.onOpen / onMouse / onKey):
panel.paint(window.surface);
panel.click(row, col);   // row = mouseY/16, col = mouseX/8
panel.key(keyEvent);

// DOM режим (DomApp.describeWidgets / action):
String wire = panel.describeAll();     // -> изпраща се като WIDGETS съобщение
panel.action(widgetId, op, value);     // op: "click" | "toggle" | "change"
```

`WidgetDemo` имплементира и двата пътя едновременно (`App` + `DomApp`) от
един и същ `Panel` — RioSession решава кой `kind` (`dom`/`surface`) да
обяви в `WIN` съобщението според `app instanceof DomApp`, а клиентът
показва или `<pre class="surface">`, или `<div class="domwidgets">` с
реални контроли, в зависимост от това поле.

Опитай го през **+ Widgets** в тулбара — виждаш реален бутон, checkbox и
текстово поле (не ASCII арт), но hit-testing-ът пак минава изцяло през
сървъра: DOM елементите изпращат `ACTION id=<win> widget=<idx> op=...`,
сървърът мутира `Panel`-а и връща обновено `WIDGETS` съобщение.
Reconciliation-ът на клиента внимава да не пипа стойността на текстово
поле, докато е фокусирано (`document.activeElement`), за да не губи
курсора при всяко натискане на клавиш.

## Wire протокол

Текстов, по WebSocket, по един ред на съобщение.

Клиент → сървър:
```
OPEN app=term x=40 y=40 w=400 h=260
KEY id=3 key=a shift=0 ctrl=0 alt=0
MOUSE id=3 type=down x=12 y=44 button=0
RESIZE id=3 w=400 h=300
MOVE id=3 x=10 y=10
CLOSE id=3
```

Сървър → клиент:
```
WIN id=3 title=term x=40 y=40 w=400 h=260 cols=50 rows=16 kind=surface
SURFACE id=3 data=<base64 текст> attr=<base64 битова карта, '1'=inverse video>
WIDGETS id=5 data=<base64, ред-по-ред: "button id=0 row=4 col=0 w=13 label=increment">
CLOSED id=3
```

Клиент → сървър (допълнително, за DOM-mode widget-и):
```
ACTION id=5 widget=0 op=click
ACTION id=5 widget=2 op=toggle
ACTION id=5 widget=3 op=change value=Ivan
```

## HTTP resource API (в допълнение на WebSocket канала)

```
GET /res?path=/rio/win/1        -> прочита wctl метаданните на прозорец 1
GET /res?path=/rio/draw/1       -> прочита текущия текстов дъмп на surface 1
GET /ls?path=/rio/win           -> списък на отворените прозорци (като `ls`)
GET /res?path=/rio/session/1    -> пълен дъмп на namespace-а на сесия 1
```

Това директно осъществява диаграмата от заявката — `/win`, `/event`,
`/draw` не са абстрактни имена, а реални пътища, резолвани през
`Namespace.resolve()`.

## Build & run

Няма нито една външна runtime зависимост — WebSocket handshake/framing-ът е
имплементиран на ръка върху суровия `Socket` API на JDK. `vendor/corelib/src`
съдържа само source-level `mini.platform.Sys` stub, за да компилира JVM пътят
без Kava; native buildът ползва corelib от инсталираната дистрибуция.

### JVM (автономно, офлайн)

```bash
bash build.sh          # чист javac, работи офлайн с JDK 17+
bash test.sh           # 68 прости тестове, без JUnit
bash run.sh 8099       # стартира на http://localhost:8099
```

Отвори `http://localhost:8099` в браузъра. Плъзни по празния сив фон,
за да "sweep"-неш нов прозорец, или ползвай бутоните горе.
Опционална парола: `RIO_PASSCODE=your-secret bash run.sh 8099 .`.

### Native (външна Kava дистрибуция)

`mini-rio` може да се компилира директно до нативен ELF изпълним файл — без
JVM по време на изпълнение, без Maven, без `javac`. Нужен е само един
преносим Kava prefix (`bin/mini-compiler-all.jar`, `corelib/`, `lib/`):

```bash
git clone https://github.com/krasgit/mini-compiler.git ../mini-compiler
git clone https://github.com/krasgit/mini-mvn.git ../mini-mvn
export MINI_MVN=$PWD/../mini-mvn/mini-mvn
sh ../mini-compiler/scripts/mini-mvn install --to /path/to/kava-dist
export KAVA_HOME=/path/to/kava-dist
```

След това:

```bash
sh ./mini-rio build        # компилира 71 изходни файла до out/rio-server
sh ./mini-rio run 8099     # build (ако трябва) + стартира нативния сървър
sh ./mini-rio demo         # build + свободен порт + старт
sh ./mini-rio clean
```

Вместо `KAVA_HOME` можеш да подадеш `--prefix <dir>`. Старият `make rio` в
`mini-compiler` е премахнат — използвай тези команди директно.
Ако предпочиташ Maven: `pom.xml` е наличен, но тегли
`build-helper-maven-plugin` от мрежата. `build.sh` е тестваният офлайн път.

### Docker

```bash
docker compose up --build
# или директно:
docker build -t mini-rio . && docker run -p 8099:8099 -v $(pwd):/workspace mini-rio
```

`-v <твоя-repo>:/workspace` сочи `Vfs`/`GitApp` към реален git repo на
твоята машина вместо към mini-rio проекта самия себе си.

### Docker — Alpine AArch64 (нативен, статичен)

mini-rio може да върви в Alpine arm64 контейнер **без JVM** — като нативен,
статично линкнат aarch64 бинар, компилиран от Kava компилатора.

```bash
KAVA_HOME=/path/to/kava-dist sh ./docker-alpine-aarch64.sh build
KAVA_HOME=/path/to/kava-dist sh ./docker-alpine-aarch64.sh test
KAVA_HOME=/path/to/kava-dist sh ./docker-alpine-aarch64.sh run
```

Нужни са `aarch64-linux-gnu-*` крос тулчейнът и Kava `dist/`. На x86-64 хост
първо регистрирай QEMU binfmt:

```bash
docker run --privileged --rm tonistiigi/binfmt --install arm64
```

#### Истински musl (`aarch64-alpine-linux-musl`)

Вторият път строи C runtime-а, corelib-а и mini-rio вътре в Alpine arm64 с
нативния musl `gcc`. Освен `KAVA_HOME` изисква `KAVA_SRC` — Kava checkout с
`rules/`, `corelib/` и `runtime-native/`:

```bash
KAVA_HOME=/path/to/kava-dist KAVA_SRC=/path/to/mini-compiler \
  sh ./docker-alpine-aarch64-musl.sh test
```

Скриптът сглобява временен Docker context и проверява `ld-musl` + HTTP 200.

Сравнение: static-glibc е по-прост (строи се на хоста, нула runtime зависимости),
musl е по-малък и „нативен за Alpine", но изисква целият build да мине в
контейнера с musl тулчейна.

### Тестове

Без JUnit (няма мрежов достъп да се тегли) — прост, зависимост-свободен
harness в `rio-tests/`, компилира се отделно от `out/` (не влиза в runtime
classpath-а на `run.sh`):

```bash
./test.sh
```

Покрива `Namespace` (mount/resolve/list/unmount), `Wire` (percent-encoding
round-trip, съвместимост с JS `decodeURIComponent`), `Surface` (writeText/
wrap/clear/reverse-video), `WindowManager` (open/close, wctl-style control
команди), `Collab` (subscribe/broadcast/unsubscribe, presence).

## Zed-стил редактор

`ZedEditor` е трети, различен подход спрямо `Editor`/`Terminal`: вместо
ASCII текст-решетка, той е чист `DomApp` — праща едно-единствено
`codeeditor` widget описание (език, файл, съдържание), а браузърът си
разгръща истински `<textarea>` с редова номерация и синтактично
оцветяване (comment/string/number/keyword), рисувано на клиента върху
подложен `<pre>`, синхронизиран по scroll с textarea-та. Курсор,
селекция, undo — всичко е нативно на браузъра, не минава през сървъра.

- `Ctrl/Cmd+S` праща `ACTION ... op=save` — записва буфера обратно в `Vfs`.
- Всяко натискане праща целия текущ буфер (`op=change`), сървърът пази
  каноничното състояние; клиентът не презаписва фокусирано поле при ехо.
- Отваряй файлове през **Files** — вече води директно в Zed редактора
  (не в ASCII `Editor`, който остава достъпен само през sweep менюто
  като "Edit (ascii)", за сравнение).

Целият визуален слой (`rio.css`) е преобразуван в тъмна тема, близка до
съвременните editor-и (Zed/VS Code): заоблени прозорци, меки сенки,
приглушени граници вместо резките черно-бели Acme граници — вместо
Plan 9 rio/acme естетиката от по-ранната версия.

## Git интеграция

`GitApp` шелва истинския `git` бинар през `ProcessBuilder` срещу реална
директория на диска (не срещу in-memory `Vfs`-а, който ползват
Terminal/ZedEditor). Няма мрежови извиквания — `status`/`diff`/`log`/
`add`/`restore`/`commit` са изцяло локални операции на repo-то.

- **Работна директория**: подава се като 3-ти аргумент на `run.sh`,
  по подразбиране е самата `mini-rio` папка (`./run.sh 8099` използва `.`).
  Ако там няма `git init`-нат repo, панелът просто показва грешката
  от `git` вместо да гърми.
- **Статус списък** — всеки променен файл с цветен badge (M/A/??/D),
  клик избира файл за diff, бутон stage/unstage до всеки ред.
- **Commit** — текстово поле + бутон, праща `git commit -m <съобщение>`.
  Съобщението отива директно като аргумент на процеса (не през shell),
  така че не може да инжектира допълнителни команди дори с необичайни
  символи.
- **Diff** — показва `git diff --cached` за staged файлове или обикновен
  `git diff` за unstaged, с оцветени `+`/`-`/`@@` редове.
- **Log** — последните 20 commit-а (`git log --oneline -20`).

Пробвай: `git init && git add -A && git commit -m init` в тази папка,
после промени нещо в `main.c` и отвори **+ Git** — ще видиш реален статус.

## Persistence & real files (⚠️ пряк запис на диска)

`Vfs` вече **не** е синтетично in-memory дърво — `Vfs.loadFromDisk(root)`
сканира реална директория на диска (същата, която ползва `GitApp`) и
всеки прозорец Files/Zed/Terminal показва **истинските ти файлове**.

**Важно**: редакторът държи промените в споделения in-memory buffer и ги
записва на диска само при **Ctrl+S** (или експлицитен save). Докато има
незаписани промени, табът показва малка точка; при затваряне на мръсен таб
или прозорец се появява диалог **Save / Discard / Cancel**. `Collab.persist()`
пише директно във файла, без междинен въпрос — ако насочиш `mini-rio` към
директория, която ти пука за нея, Save е незабавна и не-undo операция извън
нативния undo на самата `<textarea>`. По подразбиране `run.sh` сочи към
самата `mini-rio` папка — редактираш реалните source файлове на проекта.
Explicit операции като Search-replace и Git checkout също пишат направо и
чистят dirty флага.

Скрити файлове (`.git`, dotfiles) и `out/`, `node_modules/`, `target/`,
`build/` се прескачат при зареждане, за да остане дървото четимо.
Файлове >1MB или нечетими като UTF-8 текст не се зареждат в паметта
(показва се placeholder вместо съдържание).

Точно това подравняване (`Vfs` пътища == реални пътища) е предпоставката
за следващото:

## Git-diff gutter markers

Вече изпълними, защото `ZedEditor` и `GitApp` гледат **едно и също**
дърво на диска. `GitDiffUtil.gutterMarks()` пуска `git diff` за текущо
отворения файл и оцветява редовете вляво в редактора: зелена лента за
добавени редове, жълта за променени, червена за изтрити (маркер на
реда, пред който е станало изтриването). Класификацията е честна
евристика (групиране на +/- поредици от unified diff), не точен
line-alignment — вижда се *че* нещо се е променило, не винаги прецизно
*кой точно стар ред* е станал *кой нов*.

## Presence (кой друг редактира)

Всяка сесия получава цвят от малка палитра при свързване. Докато си
отворил файл в Zed прозорец, `Collab.viewers()` следи кои други сесии
(по `sessionId`) гледат същия път и праща цветни точки, показани горе
вдясно в редактора (с tooltip "session N editing"). Няма live курсори
на чуждите позиции — само "кой е тук", не "къде точно пише".



Всички сесии вече споделят **един и същ** `Vfs` (виж `Collab.java`) —
двама души (или два таба) отворили `main.c` виждат промените си един на
друг на живо, без "save" стъпка: всеки keystroke пише директно в
`Vfs.Node.content` и се broadcast-ва през `Collab.broadcastChange()` до
всеки друг прозорец (в която и да е сесия), абониран за същия път.

**Честно за ограниченията**: това е last-write-wins върху целия буфер,
не CRDT/operational-transform. Клиентът пази locale edits, докато
`<textarea>`-та е фокусирана (не приема входящи актуализации, за да не
ти отреже курсора по средата на дума), но ако двама пишат в един и същ
файл в един и същи момент, единият може да изгуби промените си. Достатъчно
добро за демонстрация; не е истински collaborative-editing алгоритъм.

Добавени "лесни" функции върху `ZedEditor`:
- **Табове** — няколко файла в един прозорец, click за смяна, `×` за затваряне
- **Command palette** (`Ctrl/Cmd+Shift+P`) — нов Zed/Term/Files/Git/Search/Widgets прозорец
- **Fuzzy file finder** (`Ctrl/Cmd+P`) — subsequence-match по всички файлове,
  отваря избрания директно в текущия (или нов) Zed прозорец
- **Bracket/quote auto-close** — `(`, `[`, `{`, `"`, `'` автоматично се
  чифтосват; писане върху вече поставена затваряща скоба просто прескача
  курсора през нея, вместо да дублира
- **Project-wide search & replace** (`+ Search`) — търси по всички файлове
  в споделения `Vfs`, клик на резултат отваря файла и скролва близо до реда;
  "Replace All" пренаписва всички съвпадения и broadcast-ва промяната

## Code folding

Редакторът има езиково-осъзнато сгъване на блокове:
- **C / Java / JS / JSON / CSS и родни езици** (`.c`, `.h`, `.cpp`, `.java`,
  `.js`, `.ts`, `.json`, `.css`, …) — brace-скенер, който разбира
  `//`/`/* */` коментари, стрингове, template literals и `#`-preprocessor
  редове, така че скоби вътре в тях не създават фалшиви блокове.
- **Python / YAML / Shell / Markdown / текст** — indentation модел (tab = 4
  за Python, 2 за останалите).
- Допълнително се сгъват `// region` … `// endregion`, `#region` …
  `#endregion`, `#if/#ifdef` … `#endif` и многоредови `/* … */` коментари.
- **Gutter** `▸/▾` с tooltip, двоен клик върху gutter реда, chip
  `⋯ N lines` в края на свития ред (клик = разгъване), бутон
  `Fold/Unfold` и статус `· N folded`.
- **Shortcuts** (layout-safe през `e.code`, работят и на българска подредба):
  `Ctrl/Cmd+Shift+[` — fold при курсора, `Ctrl/Cmd+Shift+]` — unfold,
  `Ctrl/Cmd+K`, после `Ctrl+0` — fold all, `Ctrl/Cmd+K`, после `Ctrl+J` —
  unfold all. Същите команди ги има и в command palette-а.
- **Състояние по файл** — свитите блокове се пазят в
  `localStorage["rio.folds.v1"]` по файлов път и оцеляват смяна на таб,
  echo от сървъра и презареждане на страницата. Валидират се наново срещу
  актуалните блокове, така че след външна промяна не сочат към несъществуващ
  ред.
- **Редакция при свити блокове** — текстът в `<textarea>`-та е само видимата
  част; при писане редакцията се вмъква в пълния source (`_fullText`) и
  скритите редове никога не се губят. `Enter`/`Backspace`/`Delete` точно на
  ръба на свит блок, както и cut/замяна на селекция през блок, разгъват само
  засегнатия блок. LSP completion/quick-fix получават source позиция, а
  jump/debugger разгъват блока, който съдържа целевия ред.

**Съзнателно пропуснато** (за да не правя нещо наполовина):
- **Git-diff маркери в gutter-а** — `GitApp` работи върху *реален* git repo
  на диска, а `ZedEditor` редактира файлове от *in-memory* `Vfs`-а; двете са
  различни адресни пространства без естествено съответствие път-към-път.
  За да има смисъл, `Vfs` трябва да е backed от реални файлове — по-голяма
  архитектурна промяна, не "лесна" добавка.

## LSP: навигация и редакция

Същият mini-lsp сървър, който захранва completion и quick-fix, вече дава
и навигация по Java код:

- **Definition** — `F12` или `Ctrl/Cmd+Click` върху име пита
  `textDocument/definition` и отваря точния файл и ред. Работи и за
  файлове извън workspace-а (corelib), защото резултатът се предава на
  новия editor action `revealfile` вместо да се търси само в отворените
  табове. Ако сървърът не върне локация, се ползва старият вграден
  `ClassSource` resolver.
- **Hover** — задържане на мишката показва LSP подписа (тип, метод,
  параметри) в tooltip. Докато debugger-ът е спрян на ред, hover-ът
  продължава да показва стойността на променливата.
- **References** — `Shift+F12` отваря панел с всички места, където се
  ползва символът; клик върху ред отваря файла на точната позиция.
- **Rename** — `F2` върху локална променлива/поле/метод отваря поле за
  ново име; `Enter` прилага `textDocument/rename` върху всички файлове
  (включително неотворени — те се отварят и редактират).
- **Outline** — `Ctrl/Cmd+Shift+O` показва типовете и методите в текущия
  файл (`textDocument/documentSymbol`), с клик за скок.
- **Workspace symbols** — `Ctrl/Cmd+T` търси типове в целия проект;
  проектните типове са преди corelib в списъка.
- **Signature help** — при писане на `(` или `,` се показва подписът на
  метода/конструктора с откроен активен параметър.
- **Import completion** — в `import ` ред completion-ът предлага пакети и
  типове (`import java.util.Arr` → `java.util.ArrayList`), а accept
  заменя написаното с пълното име.
- **Quick fixes** — при диагностика в gutter-а има `+`; цък върху него
  (или десен клик на реда) показва наличните поправки. Освен съществуващите
  (импорт, липсващ метод/поле/конструктор, getter/setter) сървърът вече
  предлага и „Add return statement“ за метод с недовършен return път, и
  „Make 'x' public“ за private member, достъпен от друг тип.
- **Occurrences** — при движение на курсора върху локална променлива, поле
  или метод се открояват всички техни употреби в текущия файл
  (`textDocument/documentHighlight`), като записите са с по-силен цвят.
- **Format** — `Ctrl/Cmd+Shift+F` или `Shift+Alt+F` пуска
  `textDocument/formatting`; форматирането идва от JDT formatter-а в
  сървъра (4 интервала), а ако LSP не е налично, остава старият вграден
  formatter.
- **Organize imports** — `Shift+Alt+O` подрежда импортите и маха
  неизползваните (`source.organizeImports`), включително такива, които
  ECJ вече е маркирал като unused.
- **Call hierarchy** — `Shift+Alt+H` върху метод или негово извикване
  отваря панел с викащите го методи (`callHierarchy/incomingCalls`) и
  броя извиквания от всеки; последният ред превключва към извикваните
  от него методи (callees). Клик върху ред отваря файла на декларацията.
- **Go to Implementation** — `Ctrl+F12` върху тип или метод показва
  имплементациите/override-ите; при една се отваря директно, при няколко се
  показват в панела.
- **Type hierarchy** — `Shift+Alt+T` върху тип (клас, интерфейс, enum,
  record) отваря панел със supertypes/subtypes; последният ред превключва
  посоката. Клик върху ред отваря файла на декларацията.
- **Problems** — `Ctrl/Cmd+Shift+M` показва диагностиките от всички
  отворени файлове в nav панела; клик отива на точния ред. Explorer-ът
  също слага `●N` / `▲N` до файловете с грешки и предупреждения.
- **Semantic highlighting** — сървърът праща `textDocument/semanticTokens/full`
  при отваряне и след редакция; типовете, методите, полетата, параметрите
  и локалните променливи получават точни цветове, различни от вградената
  лексерна схема. `static` членовете са с наклонен шрифт. Токените се
  мапват през видимите редове, така че folded код не размества цветовете.
- **Code lens** — след декларация на метод или тип се показва малък chip с
  броя референции (`N references`). Клик върху него отваря панела с
  референциите, включително декларацията. Броят се обновява след редакция и
  вижда и промените в други отворени файлове.
- **Inlay hints** — при извикване на метод или конструктор след реда се
  показва `ⓘ callee(param, param)` с имената от декларацията, включително за
  corelib. Hint-ът е отделен chip и не размества текста, така че курсорът и
  селекцията остават върху истинския код. Varargs повтарят последното име, а
  аргумент със същото име като параметъра не се анотира.
- **Статус** — в статус бара има chip `LSP` (с версията на сървъра в
  tooltip). Клик върху него рестартира language server-а; при липсващ jar
  chip-ът показва `LSP off`. Rio праща `corelib` пътя като
  `initializationOptions`, за да не зависи сървърът от обхождане на
  директории.

## Още widget-и: Tabs, Table, Toast, Modal

`rio-ui` вече има 12 widget-а. `Tabs` и `Table` следват същия модел като
всичко останало (`describe(id)`/`onAction()`, работят и в ASCII, и в DOM) —
виж ги в `WidgetDemo`. `Toast` и `Modal` не се вписват в Panel/Widget модела
(overlay-и са, не позиционирани контроли), затова са отделен механизъм:

- **Toast** — `ToastSink` интерфейс, който App-ове (напр. `GitApp`, `SearchApp`)
  ползват да пратят кратко съобщение ("committed", "replaced in 3 files")
  без да държат референция към socket-а. Ново `TOAST` съобщение в протокола;
  клиентът показва изчезващ overlay горе вдясно в конкретния прозорец.
- **Modal** — чисто клиентски `showConfirmModal()`, без round-trip към
  сървъра за самия диалог. Wire-нат в Search "Replace All" — потвърждаваш
  преди действително destructive пренаписване на файлове.

## Chat, revert, shortcuts

- **`ChatApp`** — multiplayer чат между всички свързани сесии, изграден
  върху **същата** subscribe/broadcast машина на `Collab`, която вече
  ползва file-editing синхронизацията — чатът просто broadcast-ва на
  виртуален "път" (`Collab.CHAT_CHANNEL`) вместо истински файл. Без нова
  pub/sub система.
- **"Revert" бутон в `GitApp`** — `git checkout HEAD -- <path>` за отделен
  файл, зад confirm modal (реален destructive момент). След revert `Vfs`
  се презарежда от диска и broadcast-ва промяната, за да view-ащите
  редактори видят актуалното съдържание веднага.
- **Keyboard shortcuts cheatsheet** — бутон `?` в тулбара или "Keyboard
  shortcuts" от command palette-а.

## Android / mobile UI

Интерфейсът вече е преструктуриран за тесни екрани — плаващите прозорци
с drag-resize остават достъпни, но не са основният начин за навигация:

- **Desktop icons** — grid от tap targets горе вляво на десктопа (☰
  hamburger отваря и същия списък като sidebar, за момент когато
  десктопа е изцяло покрит от maximized прозорци)
- **Sidebar drawer** — slide-in меню от ляво (hamburger бутон в topbar),
  същият списък приложения + "Keyboard shortcuts"
- **Taskbar** — фиксиран долен бар с chip на всеки отворен прозорец;
  клик превключва фокуса (или възстановява минимизиран прозорец) —
  замества нуждата от drag, за да намериш прозорец, покрит от друг
- **Minimize / Maximize / Close** — три бутона в tag лентата на всеки
  прозорец (`─` / `⛶` / `del`). Minimize е чисто клиентско (CSS
  `display:none` + taskbar запис), не тревожи сървъра. Maximize праща
  реални `MOVE`/`RESIZE`, за да остане сървърът authoritative.
- **⌂ бутон** в taskbar-а — "покажи десктопа" (минимизира всички отворени
  прозорци наведнъж).
- **Context menu** — вече съществуващото long-press/десен-клик меню
  (sweep нов прозорец, прозоречно меню) остава без промяна.

## Reconnect layout, theme, auth, export, chat notifications

- **Layout преживява reconnect** — клиентът пази стабилен `clientId` в
  `localStorage` и го праща като `?client=` при всяко WS свързване.
  `LayoutStore` (сървър) пази последния layout (app тип + позиция/размер,
  плюс отворените табове/активен файл и избрания файл в дървото за Zed и IDE
  прозорци) по този id и го възстановява вместо default desktop-а при следващо
  свързване от същия браузър. Курсорът и scroll-ът на всеки файл се пазят в
  `localStorage` (`rio.editorpos.v1`), ключовани по workspace + път, и се
  връщат при повторно отваряне на файла (освен ако сървърът не поиска
  конкретен jump или debug stop).
- **Light/dark theme** — `?` sidebar запис, превключва CSS custom
  properties (`:root[data-theme="light"]`), пази избора в `localStorage`.
  Само UI хромата се сменя — Zed редакторът остава тъмен нарочно (както
  повечето IDE-та пазят тъмен editor pane дори под светла тема).
- **Passcode auth** — `./run.sh 8099 . моята-парола` (или `$RIO_PASSCODE`)
  включва проверка. `GET /auth?pass=` е "предварителна" HTTP проверка,
  която клиентът ползва, за да покаже "грешна passcode" (WebSocket API-то
  няма начин да различи грешна парола от недостъпен сървър) — реалната
  защита е на самия WS upgrade, независимо от `/auth`.
- **Export** — sidebar бутон праща `GET /export`, който archive-ва
  `workspaceRoot` (пропускайки `.git`/`out`/`node_modules` и т.н.) като
  сваля се `workspace.zip`.
- **Browser нотификации за chat** — искат разрешение при отваряне на Chat
  прозорец; известие се показва само за съобщения от други хора, пристигнали
  докато табът е скрит (`document.hidden`).

## IDE: New Project, Playground, жив gdb debugger (Вариант А)

rio е и native IDE за самия Java-subset, който компилаторът поддържа — всичко работи
през същия WebSocket канал, без нова инфраструктура:

- **New Project wizard** (`NewProjectApp`) — скелет на subset проект (`src/Main.java`)
  в workspace-а, с бутони „Open in Zed" и „Debug".
- **Playground** (`PlaygroundApp`) — редактор + **Run**: компилира сниптета с
  mini-compiler, пуска произведения native binary като жив процес и стриймва
  stdout/stderr в изходен панел; бутон **Debug** подава същия код на дебъгера.
- **Жив gdb debugger** (`DebuggerApp` + `GdbMi`) — не е симулация: breakpoint-ите от
  gutter-а на Zed карат истински `gdb --interpreter=mi2` върху native binary (с DWARF),
  през живи stdin/stdout pipes. Reader нишка парсва MI записите и стриймва към браузъра
  текущата позиция, локалните променливи и call stack-а; бутоните са Run/Continue/Step Into/
  Next/Step Out/Stop. Step Into автоматично прескача runtime C frame-ове (напр.
  `mini_alloc_class`) и се връща в Java кода, вместо да показва `mini_mutator.c`.
  Zed toolbar-ът има 🐞 Debug бутон за текущия файл.

Това стъпи върху **жив процес в runtime-а** (`mini.platform.Proc.spawn`/`waitpid`/`kill`
+ `Process` live режим със stdin/stdout/stderr pipes) и върху **concurrency-устойчив
native сървър** (поправени SIGPIPE, alloc-lock в GC плановете, dead-thread entry,
BLOCKED около блокиращи syscalls).

## Composite IDE workbench (`IdeApp`)

`IdeApp` е един сървърен workbench вместо отделни плаващи прозорци: activity rail,
sidebar (Explorer/Search/Git/Chat), code editor, terminal, status bar и десен dock за
Debugger/Agents. Отваря се от desktop иконата **IDE**, File менюто, context менюто или
command palette-а (`OPEN app=ide`).

Layout-ът е изцяло сървърен. `rio-ui` добавя `Scene`, `Box` и `Split` — nested дърво,
което `Scene.describeAll()` сериализира в същия един-ред-на-widget wire формат, плюс
`parent=` и `grow=`. Клиентът само строи flex DOM контейнери; не решава IDE layout.
Изключение са размерите на панелите: gutter-ите между sidebar/dock/terminal се
дърпат в браузъра, пращат се към сървъра (`panel-resize`) и се пазят в
`IdeApp.State`. `IdeApp.layoutState()` ги включва в layout snapshot-а на клиента
(`<workspace>/.rio-layouts/<client>.layout`), така че оцеляват reconnect и рестарт
на сървъра. `rebuild()` ги връща като inline `flex`/`width`/`height`, а
клиентът ги прилага след всеки сървърен repaint, за да не ги нулира
`describeWidgets()`. `localStorage` (`rio.layout`) е само локално кеширано
огледало за първоначалния paint. Double-click на gutter връща default размера
(280 / 380 / 190 px).
Всеки панел е reusable `View` (`EditorView`, `GitView`, `SearchView`, `ChatView`,
`DebuggerView`, `AgentsView`) с `View.Host` за `repaint`/`toast`/`openFile`, така че
същият view работи и в самостоятелен прозорец, и в dock-а на `IdeApp`.

Debugger и Agents се създават лениво при първо избиране от activity rail-а. Ако
сървърът върви под JVM вместо като native binary, GC мониторът показва „unavailable"
вместо да хвърли `UnsatisfiedLinkError` (native `Sys` методите не съществуват в JVM).

## KAF — compile-time разширения (Lombok / AOP / transform hooks)

`mini.compiler.kaf` е AOT-native заместител на JVM механизмите, които native таргетът
не може да хоства (reflection, bytecode, class loader, `premain` agents). Трансформира
сорса преди lowering, адитивно и **без да мести редове** (за да работи дебъгерът):

- **Lombok**: `@Getter`/`@Setter`/`@ToString`/`@*ArgsConstructor`/`@Data`.
- **AOP**: `@Aspect` клас с `@Before`/`@After`/`@Around` advice, вплетени по pointcut
  (`@Anno`, `name:foo`, `*`).
- **Transform hooks ("agents")**: всеки `KafProcessor` обявен през `META-INF/services`
  на класпътя се включва автоматично чрез `ServiceLoader`.

Пълният дизайн е в [`docs/ARCHITECTURE.md`](../docs/ARCHITECTURE.md) (секции „KAF",
„Live processes and the gdb debugger").

## Известни ограничения / следващи стъпки

- `Editor` прерисува целия surface при всяко натискане на клавиш —
  достатъчно за демонстрация, но не diff-ва промените.
- Няма persistence — файловата система (`Vfs`) е чисто in-memory и се
  губи при рестарт на сесията.
- WebSocket имплементацията поддържа само текстови фреймове (достатъчно
  за нашия протокол), без fragmentation на много големи съобщения.
- Истински 9P (мрежов протокол за файлови системи) не е имплементиран —
  `Resource`/`Namespace` носят само неговата *философия* (path-адресируеми
  read/write ресурси), не самия wire protocol.
- `GitApp` праска нов `git` процес при всяко `describeWidgets()` (включително
  при всеки `select`/`stage`/`commit`) — за демо мащаб е достатъчно бързо,
  но не е оптимизирано за огромни repo-та.
- `ZedEditor` също праска `git diff` при **всеки keystroke** (за gutter
  маркерите) — двоен разход спрямо GitApp-а, приемливо за демо, не и за
  продукция с голям файл или бавен диск.
- Rename-и (`git status` реда "R  old -> new") не се парсват отделно —
  третират се като обикновен ред и може да не се покажат коректно.
- **Дебъгерът** иска JDK + mini-compiler jar + `gdb` да са откриваеми от сървъра
  (търсят се нагоре от workspace-а: `target/compiler/mini-compiler.jar` и `corelib`);
  работи само за x86-64 native таргета.
- **GC мониторът в Agents** чете native `mini.platform.Sys` броячи. Под JVM сървър
  (напр. `bash run.sh`) те не са налични и панелът показва „unavailable"; пълните
  стойности искат native `rio-server` от `mini-rio run`.
- **KAF `@Around`** е before+after, не истински `proceed()` wrapper (истинският би
  преименувал метода и би разместил редове → счупен line-mapping на дебъгера).
- Класически runtime Java agents (bytecode instrumentation) са невъзможни без VM —
  KAF дава compile-time еквивалента (source weaving + `ServiceLoader` hooks).


## Mini-rio Web Desktop UI

The browser client is the desktop shell: movable windows, desktop app icons, a taskbar, sidebar launcher, dark/light themes, and responsive mobile layout. It is plain HTML/CSS/JavaScript with no frontend build step. The Java server owns window/session state and app resources.

JVM path:

```bash
bash build.sh
bash test.sh
bash run.sh 8099 .
RIO_PASSCODE=your-secret bash run.sh 8099 .
```

Native path (after `KAVA_HOME` is set):

```bash
sh ./mini-rio clean
sh ./mini-rio build
sh ./mini-rio run 8099
sh ./mini-rio run 8099 --workspace /path/to/dir
sh ./mini-rio build --prefix /opt/kava
sh ./mini-rio --help
```

Open `http://localhost:8099` and stop with Ctrl+C. Do not expose the server to an untrusted network until the HTTP endpoints and file path validation have been hardened.

Toolchain notes for the in-app Debug/Run and LSP panels:

- `KAVA_HOME` (or `RIO_KAVA_HOME`) points to a Kava dist; `KAVA_SRC` (or `RIO_KAVA_SRC`) points to a Kava source checkout. `MINI_HOME` is also accepted for the dist.
- Optional overrides: `RIO_KAVA_JAR`, `RIO_KAVA_CORELIB`, `RIO_KAVA_DEPS`, `RIO_LSP_JAR` (or `MINI_LSP_JAR`).
- Without these, the app still walks up from the workspace looking for the old in-tree `target/compiler/`, `corelib/` and `lsp-server/target/` layout.
- For LSP completion, build the [mini-lsp](https://github.com/krasgit/mini-lsp) checkout with `mini-mvn`: `MINI_MVN=/path/to/mini-mvn sh "$MINI_MVN" build` inside `mini-lsp/`. This produces `mini-lsp/target/lsp-server/mini-lsp.jar`, which is auto-discovered from a sibling checkout (`../mini-lsp`, or `mini-lsp/` under the workspace). Alternatively place the jar in `$MINI_HOME/bin/mini-lsp.jar` or point `RIO_LSP_JAR` at it.
- The LSP child gets `MINI_CORELIB` derived from `MINI_HOME`/`RIO_KAVA_HOME`/`KAVA_HOME` (`corelib/src` or `corelib`), so class completion resolves the dist corelib. Set `MINI_CORELIB` explicitly to override.
- The JVM server needs JDK 17+; `scripts/find-jdk17.sh` is used by the native launcher.
