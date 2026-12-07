package dev.unbox.cli;

import org.junit.jupiter.api.Test;
import picocli.CommandLine;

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
}
