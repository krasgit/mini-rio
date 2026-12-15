# VisualDesigner

Самостоятелен проект: визуален UI дизайнер за Rio. Ползва `rio-core`, `rio-ui`
и `App`/`DomApp` от съседните mini-rio модули през `-sourcepath`.
Пакетите (`rio.apps`, `rio.apps.designer`) са запазени, за да се слее лесно обратно.

    bash build.sh   # -> out/
    bash test.sh

Не е регистриран в сървъра. За да го отвориш в Rio, добави в `RioSession.createApp`:
`case "designer": return new VisualDesignerApp();` и включи `VisualDesigner/src`
в build-а.

Известни проблеми на прототипа: вж. бележките в чата (редакция на текст, canvas
без истински preview, няма parse/запис на файл).
