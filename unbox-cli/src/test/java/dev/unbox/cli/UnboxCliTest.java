package dev.unbox.cli;

import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UnboxCliTest {

    @Test
    void parsesHeadersAndHelpCleanly() {
        Map<String, String> headers = UnboxCliApplication.parseHeaders(List.of("Authorization: Bearer abc", "X-Custom: 123"));
        assertEquals("Bearer abc", headers.get("Authorization"));
        assertEquals("123", headers.get("X-Custom"));

        CommandLine cmd = new CommandLine(new UnboxCliApplication());
        assertEquals(0, cmd.execute("--help"));
        assertTrue(cmd.getSubcommands().containsKey("get"));
        assertTrue(cmd.getSubcommands().containsKey("unpack"));
        assertTrue(cmd.getSubcommands().containsKey("list"));
        assertTrue(cmd.getSubcommands().containsKey("check"));
    }

    @Test
    void failuresPrintOneLineAndNoStackTraceWithoutDebug() {
        for (boolean debug : new boolean[]{false, true}) {
            StringWriter err = new StringWriter();
            CommandLine cmd = UnboxCliApplication.commandLine().setErr(new PrintWriter(err));
            String[] args = debug ? new String[]{"list", "no-such-file.zip", "--debug"}
                    : new String[]{"list", "no-such-file.zip"};
            assertEquals(1, cmd.execute(args));
            assertEquals(debug, err.toString().contains("\tat "), err.toString());
            if (!debug) {
                assertEquals(1, err.toString().strip().lines().count(), err.toString());
            }
        }
    }

    @Test
    void versionComesFromTheBuild() {
        StringWriter out = new StringWriter();
        assertEquals(0, UnboxCliApplication.commandLine().setOut(new PrintWriter(out)).execute("--version"));
        assertTrue(out.toString().strip().matches("Unbox CLI \\d+\\.\\d+\\.\\d+\\S*"), out.toString());
    }
}
