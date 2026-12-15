# VisualDesigner

Qt-Designer-style form designer for Rio. Open it from the Designer icon on the desktop.

- Widget Box (left), form canvas, Object Inspector and Property Editor (right).
- Drag/resize/multi-select, grid + snap, align/order, undo/redo, preview.
- `designs/<name>.rio-ui` is the text format (`rio-ui 2`; `rio-ui 1` files still load).
- Containers: **GroupBox** and **TabWidget**. Drop or drag widgets into them; moving a container moves
  its contents, deleting it deletes them. Click a tab on the canvas to edit that page; a widget on another
  tab is selected (and its tab shown) from the Object Inspector. In the file a child has
  `parent=<name>` (and `page=<n>` in a TabWidget) and x/y relative to the parent.
- Layouts, as in Qt: select widgets and press **H** / **V** / **Grid** (Ctrl+1 / Ctrl+2 / Ctrl+5) to wrap
  them in a borderless `horizontalLayout1` / `verticalLayout1` / `gridLayout1`; with nothing selected the
  form gets the layout, with one container selected that container does. **Break** (Ctrl+0) undoes it.
  A laid-out widget has no resize handles; dragging it reorders the layout, dragging it out frees it.
  `spacing`, `margin` and `columns` are in the Property Editor (group Layout).
- The generated code stays one flat `Panel` with absolute positions; `updatePages()` shows only the
  widgets of each TabWidget's current tab.

## Java, like Qt's uic

`Save Java` writes two files into `designs/`:

| file | rewritten? | what it is |
|---|---|---|
| `<Form>Base.java` | every time | members, geometry, one empty `protected` method per signal, and the whole design in a `@RioForm` annotation |
| `<Form>.java` | never (created once) | your code: `extends <Form>Base`, override the signals here |

`Open Java` reads a `*Base` file back into the designer (type its name, e.g. `MainFormBase`, in the
file box). The design comes from the `@RioForm` annotation; nothing is compiled or executed.
`@RioForm` lives in `rio-ui` (`rio.ui.RioForm`).

## Build and test

    bash build.sh   # compile against ../rio-core ../rio-ui ../rio-apps
    bash test.sh
