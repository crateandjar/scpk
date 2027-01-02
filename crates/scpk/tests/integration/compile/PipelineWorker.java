// Test-only entry point. Hold the real Zinc callback until the entire diamond has
// compiled, including on two cores where only one slot remains for all readers.
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.*;
import scpk.worker.*;
import scala.runtime.BoxedUnit;

class PipelineWorker {
    public static void main(String[] args) {
        Output out = new Output(System.out);
        System.setOut(System.err);
        ZincCompiler zinc = new ZincCompiler(ZincCompiler::jdkFeature);
        var barriers = new ConcurrentHashMap<Path, CountDownLatch>();
        CompileService service = (id, params, cancelled, emit) -> {
            Path root = Path.of(params.rootPaths().apply("WS"));
            Path hold = root.resolve("hold");
            if (!Files.exists(hold)) return zinc.compile(id, params, cancelled, emit);
            var barrier = barriers.computeIfAbsent(root, key -> new CountDownLatch(1));
            var result = zinc.compile(id, params, cancelled, event -> {
                emit.apply(event);
                if (params.target().startsWith("base@") && event instanceof Event.EarlyOutput e && e.success()) {
                    try {
                        if (!barrier.await(60, TimeUnit.SECONDS)) throw new AssertionError("no speculative join");
                        Files.createFile(root.resolve("overlap"));
                        switch (Files.readString(hold)) {
                            case "cancel" -> cancelled.set(true);
                            case "disconnect" -> Runtime.getRuntime().halt(3);
                        }
                    } catch (Exception ex) {
                        throw new AssertionError(ex);
                    }
                }
                return BoxedUnit.UNIT;
            });
            if (params.target().startsWith("join@") && result.status().toString().equals("Ok")) {
                for (String module : new String[]{"left", "right", "join"}) {
                    Path dir = root.resolve(".scpk/out/" + module + "@jvm-3");
                    if (Files.exists(dir.resolve("fingerprint")) || Files.exists(dir.resolve("analysis.zip")))
                        throw new AssertionError("premature publication for " + module);
                }
                barrier.countDown();
            }
            return result;
        };
        new Server(out, service, code -> {
            System.exit((Integer) code);
            return BoxedUnit.UNIT;
        }).serve(System.in);
    }
}
