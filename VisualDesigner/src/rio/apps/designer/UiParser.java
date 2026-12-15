package rio.apps.designer;

import rio.core.Wire;

import java.util.HashMap;
import java.util.Map;

/**
 * Reads "rio-ui 2" and the older "rio-ui 1" cell format. Throws IllegalArgumentException with a line
 * number for anything it cannot understand, so a bad file never half-loads.
 */
public final class UiParser {
    private UiParser() {}

    public static UiDocument parse(String text) {
        if (text == null) throw new IllegalArgumentException("empty document");
        String[] lines = text.replace("\r", "").split("\n", -1);
        String head = lines[0].trim();
        if (head.equals("rio-ui 2")) return parseV2(lines);
        if (head.equals("rio-ui 1")) return parseV1(lines);
        throw new IllegalArgumentException("line 1: expected header 'rio-ui 2' (or legacy 'rio-ui 1')");
    }

    private static IllegalArgumentException err(int line, String msg) {
        return new IllegalArgumentException("line " + line + ": " + msg);
    }

    private static UiDocument parseV2(String[] lines) {
        UiDocument d = new UiDocument();
        boolean sawForm = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            String[] tok = line.split(" +");
            String kind = tok[0];
            Map<String, String> kv = new HashMap<>();
            for (int t = 1; t < tok.length; t++) {
                int eq = tok[t].indexOf('=');
                if (eq <= 0) throw err(i + 1, "expected key=value, got '" + tok[t] + "'");
                String key = tok[t].substring(0, eq);
                if (kv.put(key, Wire.decode(tok[t].substring(eq + 1))) != null) throw err(i + 1, "duplicate key " + key);
            }
            UiComponent c;
            if (kind.equals("form")) {
                if (sawForm) throw err(i + 1, "second form line");
                sawForm = true;
                c = d.form();
            } else if (kind.equals("widget")) {
                String type = kv.remove("type");
                if (type == null || !UiTypes.exists(type)) throw err(i + 1, "unknown or missing type " + type);
                c = new UiComponent(d.takeId(), type, "tmp" + i);
            } else {
                throw err(i + 1, "expected 'form' or 'widget', got '" + kind + "'");
            }
            String parentName = kv.remove("parent"), pageText = kv.remove("page");
            if (kind.equals("form") && (parentName != null || pageText != null)) throw err(i + 1, "the form has no parent");
            boolean hasName = kv.containsKey("name");
            apply(d, c, kv, i + 1);
            if (!kind.equals("form")) {
                if (!hasName) throw err(i + 1, "missing name");
                if (d.byName(c.name()) != null) throw err(i + 1, "duplicate name " + c.name());
                if (parentName != null) {
                    UiComponent p = d.byName(parentName);
                    if (p == null || p.id() == 0) throw err(i + 1, "parent '" + parentName + "' must be a container defined on an earlier line");
                    if (!p.isContainer()) throw err(i + 1, "parent '" + parentName + "' is a " + p.type() + ", not a container");
                    int page = 0;
                    if (pageText != null) {
                        if (!p.type().equals("TabWidget")) throw err(i + 1, "page= is only valid inside a TabWidget");
                        try { page = Integer.parseInt(pageText); } catch (NumberFormatException e) { throw err(i + 1, "page must be a number"); }
                        if (page < 0 || page >= UiDocument.pageCount(p)) throw err(i + 1, "page " + page + " does not exist in " + p.name());
                    }
                    c.setParent(p.id(), page);
                } else if (pageText != null) {
                    throw err(i + 1, "page= without parent=");
                }
                d.addLoaded(c);
            }
        }
        d.normalize();
        d.applyLayouts();
        return d;
    }

    private static void apply(UiDocument d, UiComponent c, Map<String, String> kv, int line) {
        for (Map.Entry<String, String> e : kv.entrySet()) {
            UiTypes.Prop p = c.spec().prop(e.getKey());
            if (p == null) throw err(line, "unknown property '" + e.getKey() + "' for " + c.type());
            try {
                String v = UiTypes.normalize(p, e.getValue());
                c.setRaw(e.getKey(), v);
            } catch (IllegalArgumentException ex) {
                throw err(line, ex.getMessage());
            }
        }
    }

    // ---- legacy v1: "component id type x y w h urlencoded-text", cells of 8x16 px ----
    private static UiDocument parseV1(String[] lines) {
        UiDocument d = new UiDocument();
        int maxR = 0, maxB = 0;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            String[] p = line.split(" ", 8);
            if (p.length < 7 || !p[0].equals("component")) throw err(i + 1, "expected 'component id type x y w h [text]'");
            String type = p[2];
            if (!UiTypes.exists(type)) throw err(i + 1, "unknown type " + type);
            int x, y, w, h;
            try {
                x = Integer.parseInt(p[3]); y = Integer.parseInt(p[4]);
                w = Integer.parseInt(p[5]); h = Integer.parseInt(p[6]);
            } catch (NumberFormatException e) { throw err(i + 1, "not a number"); }
            if (x < 0 || y < 0) throw err(i + 1, "negative position");
            String text = "";
            try {
                text = p.length > 7 ? java.net.URLDecoder.decode(p[7], java.nio.charset.StandardCharsets.UTF_8) : "";
            } catch (IllegalArgumentException e) { throw err(i + 1, "bad text encoding"); }
            UiComponent c = d.add(type, x * 8, y * 16);
            c.setBounds(x * 8, y * 16, Math.max(w * 8, c.spec().minW), Math.max(h * 16, c.spec().minH));
            switch (type) {
                case "Dropdown": c.setRaw("items", text.isEmpty() ? c.get("items") : text); break;
                case "ProgressBar": try { c.setRaw("value", UiTypes.normalize(c.spec().prop("value"), text)); } catch (IllegalArgumentException e) { /* keep default */ } break;
                case "Divider": break;
                default: if (c.spec().prop("text") != null) c.setRaw("text", text);
            }
            maxR = Math.max(maxR, c.x() + c.width()); maxB = Math.max(maxB, c.y() + c.height());
        }
        d.form().setBounds(0, 0, Math.max(d.form().width(), maxR + 32), Math.max(d.form().height(), maxB + 32));
        return d;
    }
}
