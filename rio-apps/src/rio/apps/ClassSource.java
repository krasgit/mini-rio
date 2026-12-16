package rio.apps;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps a Java class name from the debugger (or a word under the editor caret)
 * to the source file and 1-based line that declares it.
 *
 * <p>The class name comes from the Kava runtime's descriptors, so it is a
 * binary name such as {@code java.util.ArrayList} or {@code Outer$Inner}.  A
 * lookup tries the workspace first (so a debugged project wins over a copy in
 * the toolchain), then the configured corelib.  Only when both direct package
 * candidates miss does it build a file-name index, which keeps the common case
 * cheap even on a large workspace.
 */
public final class ClassSource {

    /** A resolved Java declaration. */
    public static final class Decl {
        public final Path path;
        public final int line;
        public Decl(Path path, int line) {
            this.path = path;
            this.line = line;
        }
    }

    private static final Pattern IMPORT = Pattern.compile(
            "(?m)^\\s*import\\s+(?:static\\s+)?([\\w.$*]+)\\s*;");
    private static final Pattern PACKAGE = Pattern.compile(
            "(?m)^\\s*package\\s+([\\w.$]+)\\s*;");
    private static final Pattern CLASS_DECL = Pattern.compile(
            "(?m)\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)\\b");
    // A method declaration: modifiers, a return type, then name(...). Deliberately
    // does not match call sites such as "new Repo().save()" or "Console.println(x)".
    private static final String METHOD_PREFIX =
            "(?m)^[ \\t]*(?:(?:public|private|protected|static|final|abstract|synchronized|native|strictfp|default)\\s+)*"
            + "(?:<[^>\\n]+>\\s*)?(?:[\\w$.\\[\\]<>?,]+\\s+)+";

    private final Path workspaceRoot;
    private final List<Path> roots = new ArrayList<>();
    private final Map<String, Decl> cache = new HashMap<>();
    private Map<String, Path> fileNameIndex;

    public ClassSource(Path workspaceRoot, String corelib, String kavaRoot) {
        this.workspaceRoot = workspaceRoot == null ? null : workspaceRoot.toAbsolutePath().normalize();
        Set<Path> seen = new LinkedHashSet<>();
        addRoot(seen, this.workspaceRoot);
        addRoot(seen, this.workspaceRoot == null ? null : this.workspaceRoot.resolve("src"));
        addRoot(seen, this.workspaceRoot == null ? null : this.workspaceRoot.resolve("src/main/java"));
        addRoot(seen, this.workspaceRoot == null ? null : this.workspaceRoot.resolve("corelib/src"));
        addRoot(seen, corelib == null ? null : Path.of(corelib));
        addRoot(seen, kavaRoot == null ? null : Path.of(kavaRoot).resolve("corelib/src"));
        addRoot(seen, kavaRoot == null ? null : Path.of(kavaRoot).resolve("corelib"));
        roots.addAll(seen);
    }

    private static void addRoot(Set<Path> seen, Path p) {
        if (p == null) return;
        Path abs = p.toAbsolutePath().normalize();
        if (Files.isDirectory(abs)) seen.add(abs);
    }

    /**
     * Resolve a bare word from the editor.  {@code currentText} supplies the
     * package and imports of the file the caret is in, so {@code ArrayList}
     * resolves through {@code import java.util.ArrayList} and short names in
     * the same package need no fully qualified form.
     */
    public synchronized Decl resolve(String word, String currentPath, String currentText) {
        String w = clean(word);
        if (w.isEmpty()) return null;

        // A name declared in the current file wins: F12 on an inner class or on
        // a method should not jump to another file that shares the simple name.
        if (currentPath != null && !currentPath.isEmpty() && currentText != null
                && declaresAny(currentText, simpleOf(w))) {
            Decl here = declInPath(currentPath, simpleOf(w), currentText);
            if (here != null) return here;
        }

        List<String> candidates = new ArrayList<>();
        if (w.indexOf('.') >= 0) candidates.add(w);
        if (currentText != null && !currentText.isEmpty()) {
            String pkg = match(PACKAGE, currentText);
            Matcher m = IMPORT.matcher(currentText);
            while (m.find()) {
                String imp = m.group(1);
                if (imp.endsWith(".*")) {
                    candidates.add(imp.substring(0, imp.length() - 1) + w);
                } else if (imp.endsWith("." + w)) {
                    candidates.add(imp);
                }
            }
            if (!pkg.isEmpty()) candidates.add(pkg + "." + w);
        }
        candidates.add(w);
        for (String candidate : new LinkedHashSet<>(candidates)) {
            Decl d = resolveClass(candidate);
            if (d != null) return d;
        }
        return null;
    }

    /** Resolve a binary class name such as {@code java.util.ArrayList$Itr}. */
    public synchronized Decl resolveClass(String className) {
        String name = clean(className);
        if (name.isEmpty()) return null;
        while (name.endsWith("[]")) name = name.substring(0, name.length() - 2);
        if (name.isEmpty() || isPrimitive(name)) return null;
        Decl hit = cache.get(name);
        if (hit != null) return hit;

        int dollar = name.indexOf('$');
        String inner = dollar >= 0 ? name.substring(dollar + 1) : "";
        String outer = dollar >= 0 ? name.substring(0, dollar) : name;
        int dot = outer.lastIndexOf('.');
        String pkg = dot >= 0 ? outer.substring(0, dot) : "";
        String simple = dot >= 0 ? outer.substring(dot + 1) : outer;
        if (simple.isEmpty()) return null;

        Path file = findFile(pkg, simple);
        if (file == null && fileNameIndex() != null) {
            file = fileNameIndex.get(simple);
        }
        if (file == null || !Files.isRegularFile(file)) return null;
        String target = inner.isEmpty() ? simple : lastSegment(inner);
        int line = declarationLine(file, target);
        if (line <= 0 && !inner.isEmpty()) line = declarationLine(file, simple);
        if (line <= 0) line = 1;
        Decl decl = new Decl(file.toAbsolutePath().normalize(), line);
        cache.put(name, decl);
        return decl;
    }

    private Path findFile(String pkg, String simple) {
        String rel = pkg.replace('.', '/');
        for (Path root : roots) {
            Path p = rel.isEmpty() ? root.resolve(simple + ".java")
                    : root.resolve(rel).resolve(simple + ".java");
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    /** Lazily index workspace .java files by simple class name (fallback only). */
    private Map<String, Path> fileNameIndex() {
        if (fileNameIndex != null) return fileNameIndex;
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) return null;
        Map<String, Path> index = new HashMap<>();
        try (java.util.stream.Stream<Path> stream = Files.walk(workspaceRoot, 12)) {
            stream.filter(p -> p.getFileName() != null
                            && p.getFileName().toString().endsWith(".java")
                            && !skipped(p))
                    .limit(50000)
                    .forEach(p -> {
                        String n = p.getFileName().toString();
                        index.putIfAbsent(n.substring(0, n.length() - 5), p);
                    });
        } catch (IOException | RuntimeException ignored) { }
        fileNameIndex = index;
        return index;
    }

    private boolean skipped(Path p) {
        for (Path part : workspaceRoot.relativize(p)) {
            String s = part.toString();
            if (s.equals(".git") || s.equals("out") || s.equals("build") || s.equals("target")
                    || s.equals("node_modules") || s.equals(".rio-debug") || s.equals(".playground")) {
                return true;
            }
        }
        return false;
    }

    private Decl declInPath(String path, String simple) {
        return declInPath(path, simple, null);
    }

    private Decl declInPath(String path, String simple, String text) {
        try {
            Path p = path.startsWith(EditorView.EXTERNAL_PREFIX)
                    ? Path.of(path.substring(EditorView.EXTERNAL_PREFIX.length()))
                    : Path.of(path);
            if (!Files.isRegularFile(p) && workspaceRoot != null) {
                // Normal case: the editor passes a VFS path like /project/src/Main.java.
                p = workspaceRoot.resolve(path.startsWith("/") ? path.substring(1) : path);
            }
            if (!Files.isRegularFile(p)) return null;
            int line = text == null ? -1 : declarationLine(text, simple);
            if (line <= 0) line = declarationLine(p, simple);
            return line > 0 ? new Decl(p.toAbsolutePath().normalize(), line) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static int declarationLine(Path file, String simple) {
        try {
            return declarationLine(Files.readString(file, StandardCharsets.UTF_8), simple);
        } catch (IOException ignored) { }
        return -1;
    }

    /** 1-based line of a class, method or constructor declaration named {@code simple}. */
    private static int declarationLine(String text, String simple) {
        if (text == null || text.isEmpty() || simple.isEmpty()) return -1;
        Matcher classDecl = Pattern.compile("\\b(?:class|interface|enum|record)\\s+"
                + Pattern.quote(simple) + "\\b").matcher(text);
        if (classDecl.find()) return lineAt(text, classDecl.start());
        Matcher method = Pattern.compile(METHOD_PREFIX + Pattern.quote(simple) + "\\s*\\(").matcher(text);
        if (method.find()) return lineAt(text, method.start());
        Matcher ctor = Pattern.compile("(?m)^[ \\t]*" + Pattern.quote(simple) + "\\s*\\(").matcher(text);
        if (ctor.find()) return lineAt(text, ctor.start());
        return -1;
    }

    private static int lineAt(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset; i++) if (text.charAt(i) == '\n') line++;
        return line;
    }

    private static boolean declares(String text, String simple) {
        Matcher m = CLASS_DECL.matcher(text);
        while (m.find()) if (simple.equals(m.group(1))) return true;
        return false;
    }

    private static boolean declaresAny(String text, String simple) {
        if (declares(text, simple)) return true;
        if (Pattern.compile(METHOD_PREFIX + Pattern.quote(simple) + "\\s*\\(").matcher(text).find()) return true;
        return Pattern.compile("(?m)^[ \\t]*" + Pattern.quote(simple) + "\\s*\\(").matcher(text).find();
    }

    private static String match(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private static String clean(String s) {
        if (s == null) return "";
        String name = s.trim();
        int lt = name.indexOf('<');
        if (lt >= 0) name = name.substring(0, lt);
        return name;
    }

    private static String simpleOf(String name) {
        int dot = name.lastIndexOf('.');
        String simple = dot >= 0 ? name.substring(dot + 1) : name;
        int dollar = simple.lastIndexOf('$');
        return dollar >= 0 ? simple.substring(dollar + 1) : simple;
    }

    private static String lastSegment(String name) {
        int dot = name.lastIndexOf('.');
        String s = dot >= 0 ? name.substring(dot + 1) : name;
        int dollar = s.lastIndexOf('$');
        return dollar >= 0 ? s.substring(dollar + 1) : s;
    }

    private static boolean isPrimitive(String name) {
        switch (name) {
            case "byte": case "short": case "int": case "long": case "char":
            case "boolean": case "float": case "double": case "void":
                return true;
            default:
                return false;
        }
    }
}
