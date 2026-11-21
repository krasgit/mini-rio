package rio.apps;

import rio.core.KeyEvent;
import rio.core.MouseEvent;
import rio.core.Window;
import rio.ui.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Showcases the rio-ui widget toolkit: buttons, checkbox, text field, labels,
 *  slider, radio group, dropdown, progress bar, divider.
 *  Implements DomApp so the client can render it either as ASCII (Surface) or
 *  as real DOM controls -- the same Panel drives both render paths. */
public class WidgetDemo implements App, DomApp {

    private final Map<Long, Panel> panels = new HashMap<>();
    private final Map<Long, Integer> counters = new HashMap<>();

    @Override public String name() { return "widgets"; }

    @Override
    public void onOpen(Window w) {
        counters.put(w.id, 0);
        Panel panel = new Panel();

        Label title = new Label(0, 0, "rio-ui demo -- click things, type in the field");
        Label status = new Label(2, 0, "count: 0");

        panel.add(title);
        panel.add(status);
        panel.add(new Button(4, 0, "increment", () -> {
            int n = counters.merge(w.id, 1, Integer::sum);
            status.setText("count: " + n);
        }));
        panel.add(new Button(4, 16, "reset", () -> {
            counters.put(w.id, 0);
            status.setText("count: 0");
        }));
        panel.add(new Checkbox(6, 0, "loud mode", false, checked ->
                status.setText("count: " + counters.getOrDefault(w.id, 0) + (checked ? "  [LOUD]" : ""))));

        TextField field = new TextField(8, 0, 22);
        panel.add(new Label(8, 24, "<- your name"));
        panel.add(field);
        panel.add(new Button(10, 0, "greet", () -> {
            String v = field.value();
            status.setText(v.isEmpty() ? "count: " + counters.getOrDefault(w.id, 0) : "hello, " + v + "!");
        }));

        panel.add(new Divider(12, 0, 40));

        Label sliderLabel = new Label(13, 0, "volume: 50");
        panel.add(sliderLabel);
        panel.add(new Slider(14, 0, 26, 0, 100, 50, "volume", v -> sliderLabel.setText("volume: " + v)));

        Label radioLabel = new Label(16, 0, "theme: dark");
        panel.add(radioLabel);
        List<String> themeOptions = List.of("dark", "light", "system");
        panel.add(new RadioGroup(17, 0, themeOptions, 0, i -> radioLabel.setText("theme: " + themeOptions.get(i))));

        Label dropdownLabel = new Label(21, 0, "lang: java");
        panel.add(dropdownLabel);
        List<String> langOptions = List.of("java", "python", "go", "rust");
        panel.add(new Dropdown(22, 0, 16, langOptions, 0, i -> dropdownLabel.setText("lang: " + langOptions.get(i))));

        ProgressBar progress = new ProgressBar(24, 0, 30, 66);
        panel.add(new Label(24, 32, "build progress"));
        panel.add(progress);

        panel.add(new Divider(26, 0, 40));

        Label tabsLabel = new Label(27, 0, "tab: overview");
        panel.add(tabsLabel);
        List<String> tabNames = List.of("overview", "details", "settings");
        panel.add(new Tabs(28, 0, tabNames, 0, i -> tabsLabel.setText("tab: " + tabNames.get(i))));

        panel.add(new Label(30, 0, "recent commits:"));
        List<String> headers = List.of("hash", "author", "message");
        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of("a1b2c3d", "glenda", "add rio-ui widgets"));
        rows.add(List.of("e4f5a6b", "ken", "fix gutter alignment"));
        rows.add(List.of("7c8d9e0", "rob", "wire git integration"));
        panel.add(new Table(31, 0, headers, rows));

        panel.add(new Label(33, 0, "images -- same widget, different instance style:"));
        String svg1 = svgDataUri("cornflowerblue", "rio-ui");
        ImageWidget img1 = new ImageWidget(34, 0, 15, svg1);
        img1.alt("blue rounded");
        img1.style("border-radius", "16px"); // overrides the 4px default
        panel.add(img1);

        String svg2 = svgDataUri("indianred", "no radius");
        ImageWidget img2 = new ImageWidget(34, 17, 15, svg2);
        img2.alt("red square");
        img2.style("border-radius", "0");
        img2.style("border", "2px solid white"); // overrides nothing by default -- pure addition
        panel.add(img2);

        panels.put(w.id, panel);
        redraw(w);
    }

    @Override
    public void onKey(Window w, KeyEvent e) {
        Panel p = panels.get(w.id);
        if (p == null) return;
        p.key(e);
        redraw(w);
    }

    @Override
    public void onMouse(Window w, MouseEvent e) {
        if (e.type != MouseEvent.Type.DOWN) return;
        Panel p = panels.get(w.id);
        if (p == null) return;
        int row = e.y / 16;
        int col = e.x / 8;
        p.click(row, col);
        redraw(w);
    }

    private void redraw(Window w) {
        w.surface.clear();
        Panel p = panels.get(w.id);
        if (p != null) p.paint(w.surface);
    }

    /** Tiny inline SVG data URI, avoids shipping a binary asset just for a demo swatch. */
    private static String svgDataUri(String fillColor, String caption) {
        return "data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg' width='120' height='80'>"
                + "<rect width='120' height='80' fill='" + fillColor + "'/>"
                + "<text x='10' y='45' fill='white' font-family='monospace' font-size='13'>" + caption + "</text>"
                + "</svg>";
    }

    @Override
    public String describeWidgets(Window w) {
        Panel p = panels.get(w.id);
        return p == null ? "" : p.describeAll();
    }

    @Override
    public void action(Window w, int widgetId, String op, String value) {
        Panel p = panels.get(w.id);
        if (p != null) p.action(widgetId, op, value);
    }
}
