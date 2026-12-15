# VisualDesigner

Qt-Designer-style form designer for Rio. Open it from the Designer icon on the desktop.

- Widget Box (left), form canvas, Object Inspector and Property Editor (right).
- Drag/resize/multi-select, grid + snap, align/order, undo/redo, preview.
- `designs/<name>.rio-ui` is the text format (`rio-ui 2`; `rio-ui 1` files still load).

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
