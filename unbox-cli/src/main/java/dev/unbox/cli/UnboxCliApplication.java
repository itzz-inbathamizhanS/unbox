package dev.unbox.cli;

import dev.unbox.cli.ui.TerminalProgressRenderer;
import dev.unbox.core.archive.UnboxEngine;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.RemoteArchivePreview;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.model.UnboxResult;
import dev.unbox.core.util.UnboxUtils;
import dev.unbox.core.util.UnboxVersion;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Standalone Unbox CLI executable (zero shared daemon, embeds unbox-core directly).
 */
@Command(
        name = "unbox",
        mixinStandardHelpOptions = true,
        versionProvider = UnboxCliApplication.VersionProvider.class,
        description = "Zero-overhead streaming download extractor and in-place archive unpacker.",
        subcommands = {
                UnboxCliApplication.GetCommand.class,
                UnboxCliApplication.UnpackCommand.class,
                UnboxCliApplication.ListCommand.class,
                UnboxCliApplication.CheckCommand.class
        }
)
public class UnboxCliApplication implements Runnable {

    @Option(names = {"--debug"}, scope = CommandLine.ScopeType.INHERIT, description = "Show stack traces for errors")
    boolean debug;

    public static void main(String[] args) {
        int code = commandLine().execute(args);
        System.exit(code);
    }

    static CommandLine commandLine() {
        UnboxCliApplication app = new UnboxCliApplication();
        CommandLine cli = new CommandLine(app);
        cli.setExecutionExceptionHandler((ex, command, parsed) -> {
            if (app.debug) {
                ex.printStackTrace(command.getErr());
            } else {
                String message = ex.getMessage() == null ? ex.getClass().getSimpleName()
                        : ex.getMessage().replaceAll("\\s*\\R\\s*", " ");
                command.getErr().println("Error: " + message);
            }
            command.getErr().flush();
            return 1;
        });
        return cli;
    }

    static class VersionProvider implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            return new String[]{"Unbox CLI " + UnboxVersion.VERSION};
        }
    }

    @Override
    public void run() {
        CommandLine.usage(this, System.out);
    }

    static Map<String, String> parseHeaders(List<String> rawHeaders) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawHeaders != null) {
            for (String h : rawHeaders) {
                int idx = h.indexOf(':');
                if (idx > 0) {
                    map.put(h.substring(0, idx).trim(), h.substring(idx + 1).trim());
                }
            }
        }
        return map;
    }

    static void printWarnings(UnboxResult result) {
        result.warnings().forEach(w -> System.err.println("WARNING: " + w));
    }

    static Set<String> toSelectedSet(List<String> only) {
        if (only == null || only.isEmpty()) {
            return null;
        }
        return new LinkedHashSet<>(only);
    }

    @Command(name = "get", description = "Stream-extract a remote archive URL directly to disk without saving the archive.")
    static class GetCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Archive URL (http/https)")
        String url;

        @Option(names = {"-o", "--out"}, defaultValue = ".", description = "Output folder")
        Path outDir;

        @Option(names = {"-t", "--threads"}, defaultValue = "4", description = "Parallel stream threads")
        int threads;

        @Option(names = {"-p", "--password"}, description = "Archive password")
        String password;

        @Option(names = {"-H", "--header"}, description = "Custom HTTP header ('Name: Value')")
        List<String> headers;

        @Option(names = {"--only"}, description = "Extract only matching files or folder prefixes")
        List<String> only;

        @Option(names = {"--no-resume"}, description = "Disable resuming from existing .unbox-journal")
        boolean noResume;

        @Override
        public Integer call() throws Exception {
            UnboxEngine engine = new UnboxEngine();
            JobControl control = new JobControl();
            Runtime.getRuntime().addShutdownHook(new Thread(control::cancel));

            UnboxOptions opts = UnboxOptions.builder(outDir)
                    .threads(threads)
                    .password(password)
                    .headers(parseHeaders(headers))
                    .selectedEntries(toSelectedSet(only))
                    .resume(!noResume)
                    .build();

            System.out.println("Streaming from: " + url);
            UnboxResult res = engine.extractRemote(URI.create(url), opts, new TerminalProgressRenderer(), control);
            System.out.println(res.message());
            printWarnings(res);
            System.out.println("Archive space skipped on disk: " + UnboxUtils.formatBytes(res.archiveBytesFreedOrSaved()));
            return res.success() ? 0 : 1;
        }
    }

    @Command(name = "unpack", description = "Extract a local archive in place, shrinking it as files extract.")
    static class UnpackCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Path to local archive (.zip, .7z, .rar, .tar.*, .001)")
        Path archivePath;

        @Option(names = {"-o", "--out"}, defaultValue = ".", description = "Output folder")
        Path outDir;

        @Option(names = {"-y", "--yes"}, description = "Confirm in-place shrinking/deletion without prompting")
        boolean yes;

        @Option(names = {"--keep-archive"}, description = "Standard extraction without modifying source archive")
        boolean keepArchive;

        @Option(names = {"-p", "--password"}, description = "Archive password")
        String password;

        @Option(names = {"--only"}, description = "Extract only specific files or folders (automatically keeps archive)")
        List<String> only;

        @Option(names = {"--no-resume"}, description = "Ignore previous .unbox-journal checkpoint")
        boolean noResume;

        @Override
        public Integer call() throws Exception {
            UnboxEngine engine = new UnboxEngine();
            boolean effectiveKeep = keepArchive || (only != null && !only.isEmpty());

            PreflightReport report = engine.checkLocal(archivePath, outDir, password);
            System.out.println(report.summary());
            for (String w : report.warnings()) {
                System.out.println("  [!] " + w);
            }
            if (!effectiveKeep && !report.feasible()) {
                System.err.println("Aborted: not enough free space even with in-place shrinking.");
                return 2;
            }

            boolean confirmed = yes || effectiveKeep;
            if (!confirmed) {
                System.out.print("Proceed with in-place shrink extraction (source archive will be emptied & deleted)? [y/N]: ");
                String ans = new Scanner(System.in).nextLine().trim().toLowerCase();
                confirmed = ans.equals("y") || ans.equals("yes");
                if (!confirmed) {
                    System.out.println("Cancelled. Nothing modified.");
                    return 0;
                }
            }

            JobControl control = new JobControl();
            Runtime.getRuntime().addShutdownHook(new Thread(control::cancel));

            UnboxOptions opts = UnboxOptions.builder(outDir)
                    .password(password)
                    .selectedEntries(toSelectedSet(only))
                    .confirmShrinkInPlace(confirmed)
                    .keepArchive(effectiveKeep)
                    .resume(!noResume)
                    .build();

            UnboxResult res = engine.extractLocalInPlace(archivePath, opts, new TerminalProgressRenderer(), control);
            System.out.println(res.message());
            printWarnings(res);
            System.out.println("Space freed from archive: " + UnboxUtils.formatBytes(res.archiveBytesFreedOrSaved()));
            return res.success() ? 0 : 1;
        }
    }

    @Command(name = "list", description = "Preview entries inside a remote URL or local archive.")
    static class ListCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Remote URL or local archive path")
        String target;

        @Option(names = {"-p", "--password"}, description = "Archive password")
        String password;

        @Option(names = {"-H", "--header"}, description = "Custom HTTP header ('Name: Value')")
        List<String> headers;

        @Override
        public Integer call() throws Exception {
            UnboxEngine engine = new UnboxEngine();
            if (target.startsWith("http://") || target.startsWith("https://")) {
                RemoteArchivePreview preview = engine.listRemote(
                        URI.create(target),
                        UnboxOptions.builder(Path.of(".")).password(password).headers(parseHeaders(headers)).build()
                );
                System.out.println("Format: " + preview.format() + " | " + preview.note());
                printEntries(preview.entries());
            } else {
                List<ArchiveEntryInfo> entries = engine.listLocal(Path.of(target), password);
                printEntries(entries);
            }
            return 0;
        }

        private void printEntries(List<ArchiveEntryInfo> entries) {
            long total = 0;
            for (ArchiveEntryInfo e : entries) {
                System.out.printf("  %-12s  %s%n",
                        e.directory() ? "<DIR>" : UnboxUtils.formatBytes(e.safeUncompressedSize()),
                        e.name());
                total += e.safeUncompressedSize();
            }
            System.out.println("Total entries: " + entries.size() + " | Uncompressed size: " + UnboxUtils.formatBytes(total));
        }
    }

    @Command(name = "check", description = "Run a preflight space check on a local archive without modifying anything.")
    static class CheckCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Path to local archive")
        Path archivePath;

        @Option(names = {"-o", "--out"}, defaultValue = ".", description = "Planned output folder")
        Path outDir;

        @Option(names = {"-p", "--password"}, description = "Archive password")
        String password;

        @Override
        public Integer call() throws Exception {
            UnboxEngine engine = new UnboxEngine();
            PreflightReport report = engine.checkLocal(archivePath, outDir, password);
            System.out.println(report.summary());
            System.out.println("Largest single entry: " + UnboxUtils.formatBytes(report.largestSingleEntryBytes()));
            for (String w : report.warnings()) {
                System.out.println("  [!] " + w);
            }
            return report.feasible() ? 0 : 2;
        }
    }
}
