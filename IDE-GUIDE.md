# Ръководство за Rio IDE

Практическо въведение в Rio IDE — работен плот, редактор, LSP, debugger и Git.
Примерите са от тестовия сървър на порт **8131** с workspace `/tmp/riotest4`.
Снимките са реални, направени от браузъра, не са илюстрации.

![Rio desktop — отворени файлове, терминал, git и debugger](docs/screenshots/01-desktop.png)

---

## 1. Стартиране

Rio е чист Java 17 сървър — без Maven, без външни runtime зависимости.

```bash
cd ~/Videos/mini/mini-rio
bash build.sh          # компилира в out/
bash test.sh           # 68 теста, без JUnit
bash run.sh 8131 /tmp/riotest4
```

Отвори <http://localhost:8131>. Първото свързване създава **нов `clientId`** в
`localStorage`, затова се появява стандартният desktop (files + терминал +
редактор + git + debugger). Ако сървърът е стартиран с парола, добави я като
четвърти аргумент или чрез `RIO_PASSCODE`.

За пълна IDE среда с LSP (както е на 8131):

```bash
RIO_LSP_JAR=~/Videos/mini/mini-lsp/target/lsp-server/mini-lsp.jar \
MINI_HOME=~/Videos/mini/mini-compiler/dist \
setsid nohup bash run.sh 8131 /tmp/riotest4 "" /tmp/rio-8131-ws.log \
  >/tmp/rio-8131.out 2>&1 </dev/null &
```

Статусът горе вляво (`свързан` / `свързване...`) показва дали WebSocket каналът е жив.

---

## 2. Работен плот

- **Горна лента** — `☰` отваря страничната лента с приложения; менюто
  `File / Edit / View / Go / Run` съдържа реални команди (нови прозорци,
  workspace, export, затваряне); дясната част показва името на workspace-а,
  състоянието на връзката и часа; `?` показва клавишните съчетания.
- **Десктоп** — влачи по празния фон, за да създадеш нов прозорец ("sweep"),
  или използвай контекстното меню с десен клик.
- **Taskbar** — долу; клик върху чип превключва/фокусира прозорец.
- **Тема** — `☰ → Toggle theme` сменя light/dark; редакторът остава тъмен
  нарочно.
- **Импорт/експорт** — `☰ → Export workspace (.zip)` сваля цялата работна
  директория (без `.git`, `out`, `node_modules`).

---

## 3. Workspace и смяна на проект

![File меню — Open Folder / Switch Workspace и скорошни workspace-и](docs/screenshots/02-workspace-menu.png)

- **File → Open Folder / Switch Workspace…** пита за абсолютен път. Прозорците
  се затварят и се отварят наново върху новия root — VFS, LSP, Git и debugger
  се пренасочват в същия прозорец (hot-switch).
- **File → Recent workspaces** показва последните използвани пътища. Списъкът
  се пази в `~/.mini-rio/recent-workspaces.txt` (максимум 12 записа).
- Клик върху `workspace` чипа горе също стартира смяна.
- LSP ползва текущия workspace root. Ако отвориш Java файл извън него (напр.
  corelib), сървърът инферира source root от самия файл — diagnostics и
  навигацията продължават да работят.

---

## 4. Файлово дърво, табове и редактор

![Отворени табове, избран файл в дървото и подсветка на кода](docs/screenshots/03-editor-tree-tabs.png)

- Клик върху файл в дървото го отваря в Zed редактора; до името в дървото
  остава маркер за избрания/отворен файл.
- Всеки отворен файл е таб; активният таб се отличава с акцентна линия.
  Малка точка показва несъхранен буфер. `Ctrl/Cmd+S` записва в `Vfs`-а.
- **Курсор и scroll се пазят по файл** в `localStorage` (`rio.editorpos.v1`),
  ключовани по `workspace + път`. При повторно отваряне (и след refresh)
  редакторът връща caret и позицията на скрола. Явен `jump` или debug stop
  винаги има приоритет.
- **Сгъване** — `Ctrl/Cmd+Shift+[` / `]` за ред при курсора;
  `Ctrl/Cmd+K` → `Ctrl+0` / `Ctrl+J` за всички. Състоянието е в
  `localStorage["rio.folds.v1"]` и оцелява презареждане.
- Диагностиките слагат `●N` / `▲N` до файла в дървото и маркери в gutter-а.

---

## 5. LSP — навигация и редакция

![LSP hover показва типа на символа](docs/screenshots/04-lsp-hover.png)

Задържане на мишката върху символ показва подпис/тип (на снимката:
`public static final PrintStream out - java.lang.System`). Докато debugger-ът
е спрян на ред, hover показва вместо това стойността на променливата.

| Действие | Клавиши |
|---|---|
| Definition (отваря точния файл/ред) | `F12` или `Ctrl/Cmd+Click` |
| References | `Shift+F12` |
| Rename | `F2` |
| Outline (символи в текущия файл) | `Ctrl/Cmd+Shift+O` |
| Workspace symbols | `Ctrl/Cmd+T` |
| Go to Implementation | `Ctrl+F12` |
| Type hierarchy | `Shift+Alt+T` |
| Call hierarchy | `Shift+Alt+H` |
| Format | `Ctrl/Cmd+Shift+F` |
| Organize imports | `Shift+Alt+O` |
| Problems (диагностики от всички файлове) | `Ctrl/Cmd+Shift+M` |
| Fold / Unfold | `Ctrl/Cmd+Shift+[` / `]` |
| Fold all / Unfold all | `Ctrl/Cmd+K` → `Ctrl+0` / `Ctrl+J` |

Допълнително: signature help при `(`/`,`, import completion, quick fixes (`+`
в gutter-а), occurrences highlight при движение на курсора, semantic tokens,
code lens с брой референции и inlay hints (`ⓘ callee(param, …)`).

Статусният chip `LSP` се клика за рестарт на language server-а; при липсващ
jar показва `LSP off`.

---

## 6. Debugger

Composite IDE workbench се отваря от desktop иконата **IDE**, File менюто или
`OPEN app=ide`. От activity rail-а избери **Debugger**, за да се появи dock-ът.

![IDE workbench с debugger dock](docs/screenshots/05-ide-debugger.png)

- Сложи breakpoint с клик върху gutter реда; бутоните са **Build & Run**,
  **Continue**, **Step Into**, **Next**, **Step Out**, **Stop**.
- Клик върху ред от **call stack**-а отваря точния source файл на линията —
  включително файлове от corelib извън workspace-а.
- Дясната част показва locals, watches, threads и gdb конзолата; долу има
  stdin и филтър за конзолата.

### Аргументи за `main(String[] args)`

![Debugger launch.settings — програмни аргументи, env и cwd](docs/screenshots/06-debugger-args.png)

1. В реда `saved args: …` натисни **Edit**.
2. В полето **program args:** въведи аргументите, напр. `x y` или `"a b"`.
3. Натисни **Apply**, после **Build & Run / Restart** — настройките се
   прилагат при нов старт, не на живо.

Rio сам добавя разделителя `--`, ако го няма: mini runtime-ът разделя argv на
първия `--` и всичко след него става `String[] args`. Ако ти трябват и runtime
опции, използвай `--gc immix -- x y`. За стойност с интервал ползвай кавички.

Настройката се пази в `<workspace>/.rio-debug/debug-settings` по двойката
`(projectDir, mainClass)`. Същите възможности имат **env** (`K=V;K2=V2`) и **cwd**
(празно = проекта).

---

## 7. Git

![Git панел](docs/screenshots/07-git.png)

Git панелът работи върху **реален git repo** на диска (за разлика от `Vfs`-а
на редактора). От него се извършват `add`, `restore`, `commit` и преглед на
diff — локално, без мрежа. Отвори го от desktop иконата/панела `git` или от
`File → New Git panel`.

---

## 8. Какво оцелява при refresh и рестарт

| Състояние | Къде се пази | Refresh | Рестарт на сървъра |
|---|---|---|---|
| Layout (прозорци, размери, панели) | `<workspace>/.rio-layouts/<client>.layout` | ✅ | ✅ |
| Отворени табове и активен файл (IdeApp + Zed) | същия layout snapshot | ✅ | ✅ |
| Избран файл в дървото | същия layout snapshot | ✅ | ✅ |
| Курсор и scroll по файл | `localStorage["rio.editorpos.v1"]` | ✅ | ✅ |
| Сгънати блокове | `localStorage["rio.folds.v1"]` | ✅ | ✅ |
| Тема, `clientId`, кратки пътища | `localStorage` | ✅ | ✅ |
| **Несъхранен съдържим буфер** | — | ✅ (в същия таб) | ❌ |

При рестарт се възстановяват отворените файлове и позицията в тях, но не и
текстът на незаписан буфер — запиши с `Ctrl/Cmd+S` преди рестарт.

---

## 9. Полезни команди и клавишни съчетания

- `Ctrl/Cmd+P` — fuzzy file finder (бързо намиране на файл по име).
- `Ctrl/Cmd+Shift+P` — command palette (нови прозорци, команди).
- `Ctrl/Cmd+S` — запис на текущия файл.
- `Ctrl/Cmd+W` — затваряне на активния прозорец.
- `?` горе вдясно — пълният списък с клавишни съчетания (layout-safe през
  `e.code`, работят и на българска подредба).

За технически детайли и пълния списък възможности виж [README.md](README.md).
