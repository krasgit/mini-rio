package rio.apps;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The on-disk {@code .playground} project: its location and the default sample.
 *
 * <p>Playground writes this project when the user presses Run/Debug, but the
 * Profiler and Tracer in the Agents panel can also be used first. To make that
 * work out of the box they call {@link #ensure(Path)} and get the same sample
 * project without having to open Playground. An existing project is never
 * overwritten.</p>
 */
public final class PlaygroundProject {

    /** Default Kava sample, shared by the Playground editor and auto-created projects. */
    public static final String SAMPLE =
            "public class Main {\n"
            + "    public static void main(String[] args) {\n"
            + "        int sum = 0;\n"
            + "        for (int i = 1; i <= 5; i++) {\n"
            + "            sum = sum + i;\n"
            + "        }\n"
            + "        System.out.println(\"sum 1..5 = \" + sum);\n"
            + "    }\n"
            + "}\n";

    private PlaygroundProject() { }

    /** Project directory under the workspace root. */
    public static Path dir(Path workspaceRoot) {
        return workspaceRoot.resolve(".playground");
    }

    /**
     * Creates {@code .playground/src/Main.java} from {@link #SAMPLE} when the
     * project has no {@code src} directory yet, and returns {@code true} in that
     * case. Existing projects are never touched or extended -- if {@code src}
     * already exists the caller gets the same "no .java" / compile error it
     * would have seen before this helper existed.
     */
    public static boolean ensure(Path workspaceRoot) throws IOException {
        Path src = dir(workspaceRoot).resolve("src");
        if (Files.exists(src)) return false;
        Files.createDirectories(src);
        Path main = src.resolve("Main.java");
        try {
            Files.writeString(main, SAMPLE, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return true;
        } catch (FileAlreadyExistsException raced) {
            // Another Profile/Trace click won the race; it wrote the same sample.
            return false;
        }
    }
}
