import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.ClassNameFilter;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.MethodFilter;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Runs tests again and again in one process, while other threads use up the processors, and says which failed
 * how often, how long each took, and whether open files, sockets or threads are left. repeat.py runs this.
 *
 * Repeat TIMES LOAD FOLDERS TEST PATTERN...
 */
public class Repeat {
    private static final class Runs {
        final List<Long> times = new ArrayList<>();
        final Map<String, Integer> failures = new TreeMap<>();
    }

    public static void main(String[] args) throws Exception {
        int times = Integer.parseInt(args[0]);
        for (int i = 0; i < Integer.parseInt(args[1]); i++) {
            Thread.ofPlatform().daemon().name("load").start(() -> {
                double x = 1;
                while (x != 0) x = Math.sin(x) + 2;
            });
        }
        Set<Path> folders = List.of(args[2].split(java.io.File.pathSeparator)).stream().map(Path::of).filter(Files::isDirectory).collect(Collectors.toSet());
        String[] patterns = List.of(args).subList(4, args.length).stream().map(p -> ".*" + p + ".*").toArray(String[]::new);
        LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClasspathRoots(folders))
            .filters(ClassNameFilter.includeClassNamePatterns(patterns), MethodFilter.includeMethodNamePatterns(".*" + args[3] + ".*")).build();
        // to look for them each time takes longer than most tests
        var classes = new java.util.LinkedHashSet<String>();
        LauncherFactory.create().discover(request).accept(new org.junit.platform.launcher.TestPlan.Visitor() {
            @Override
            public void visit(TestIdentifier test) {
                if (test.isTest() && test.getSource().orElse(null) instanceof MethodSource method) classes.add(method.getClassName());
            }
        });
        LauncherDiscoveryRequest found = LauncherDiscoveryRequestBuilder.request()
            .selectors(classes.stream().map(DiscoverySelectors::selectClass).toList())
            .filters(MethodFilter.includeMethodNamePatterns(".*" + args[3] + ".*")).build();
        Map<String, Runs> all = new TreeMap<>();
        PrintStream out = System.out;
        Launcher launcher = LauncherFactory.create();
        TestExecutionListener listener = new TestExecutionListener() {
            final Map<String, Long> started = new java.util.concurrent.ConcurrentHashMap<>();

            @Override
            public void executionStarted(TestIdentifier test) {
                started.put(test.getUniqueId(), System.nanoTime());
            }

            @Override
            public void executionFinished(TestIdentifier test, TestExecutionResult result) {
                var failure = result.getThrowable();
                if (!test.isTest() && failure.isEmpty()) return;
                String type = test.getUniqueId().replaceFirst(".*\\[class:([^\\]]*)\\].*", "$1");
                Runs runs = all.computeIfAbsent(type.substring(type.lastIndexOf('.') + 1) + "." + test.getDisplayName(), k -> new Runs());
                runs.times.add((System.nanoTime() - started.get(test.getUniqueId())) / 1_000_000);
                failure.ifPresent(e -> {
                    if (runs.failures.merge(String.valueOf(e), 1, Integer::sum) == 1) e.printStackTrace(out);
                });
            }
        };
        List<String> before = List.of();
        // the first runs load classes and start the threads that every later one uses as well
        int warm = Math.min(3, times);
        for (int i = 0; i < times; i++) {
            launcher.execute(found, listener);
            if (i + 1 == warm) before = left();
            if ((i + 1) % 50 == 0) out.println((i + 1) + " times");
        }
        if (all.isEmpty()) {
            out.println("no such test");
            System.exit(2);
        }
        // how often it failed, and its median and longest time
        boolean failed = false;
        StringBuilder list = new StringBuilder();
        for (var one : all.entrySet()) {
            Runs runs = one.getValue();
            Collections.sort(runs.times);
            int bad = runs.failures.values().stream().mapToInt(Integer::intValue).sum();
            failed |= bad > 0;
            list.append(String.format("%d of %d failed  %6d ms  %6d ms  %s%n", bad, runs.times.size(), runs.times.get(runs.times.size() / 2), runs.times.getLast(), one.getKey()));
            runs.failures.forEach((what, n) -> list.append("    " + n + " x " + what.lines().findFirst().orElse("") + "\n"));
        }
        List<String> after = left();
        for (int i = 0; i < 50 && after.size() > before.size(); i++) { // what ends by itself has five seconds for it
            Thread.sleep(100);
            System.gc();
            after = left();
        }
        if (times > warm && after.size() > before.size()) {
            failed = true;
            list.append("left behind: " + (after.size() - before.size()) + " more than after run " + warm + "\n");
            List<String> more = new ArrayList<>(after);
            before.forEach(more::remove);
            more.stream().limit(20).forEach(one -> list.append("    " + one + "\n"));
        }
        out.print(list);
        if (System.getenv("REPEAT_RESULTS") != null) Files.writeString(Path.of(System.getenv("REPEAT_RESULTS")), list);
        System.exit(failed ? 1 : 0);
    }

    /** The open files and sockets of this process, where the system says so, and the threads that keep it alive. */
    private static List<String> left() throws Exception {
        List<String> all = new ArrayList<>();
        Path folder = Path.of("/proc/self/fd");
        if (Files.isDirectory(folder)) {
            try (var each = Files.newDirectoryStream(folder)) {
                for (Path one : each) {
                    try {
                        String to = Files.readSymbolicLink(one).toString();
                        if (!to.endsWith(".jar") && !to.contains("/proc/")) all.add(to.replaceAll(":\\[\\d+\\]", ""));
                    } catch (java.io.IOException e) {
                        // it was closed since
                    }
                }
            }
        }
        for (Thread one : Thread.getAllStackTraces().keySet()) if (!one.isDaemon()) all.add("thread " + one.getName());
        return all;
    }
}
