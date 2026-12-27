import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/** Aggregate only the isolated worker's load interval, without exporting any request or system properties. */
public class ResearchFlightSummary {
    private static final String APP = "com.gying.movie.";
    private final Map<String, Map<String, Long>> metrics = new TreeMap<>();

    private void add(String metric, String key, long value) {
        metrics.computeIfAbsent(metric, ignored -> new HashMap<>()).merge(key, value, Long::sum);
    }

    private void sample(RecordedEvent event, boolean allocation) {
        RecordedThread thread = allocation ? event.getThread() : event.getThread("sampledThread");
        String name = thread == null ? "" : thread.getJavaName();
        String role = name != null && name.startsWith("http-") ? "http" : "other";
        String appFrame = "noApplicationFrame";
        String branch = "other";
        if (event.getStackTrace() != null) {
            for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                if (!frame.isJavaFrame()) continue;
                String owner = frame.getMethod().getType().getName();
                if (!owner.startsWith(APP)) continue;
                String method = frame.getMethod().getName();
                if (appFrame.equals("noApplicationFrame")) {
                    appFrame = owner.substring(APP.length()) + "." + method + ":" + frame.getLineNumber();
                }
                if (owner.endsWith(".CatalogResearchService")) {
                    if (method.equals("query")) branch = "query:" + frame.getLineNumber();
                    if (method.equals("catalogWatermark") || method.equals("reloadDatasetLocked")
                            || method.startsWith("lambda$triggerBackgroundRefresh")) role = "refresh";
                }
            }
        }
        String kind = allocation ? "allocationWeight" : "executionSamples";
        long amount = allocation ? event.getLong("weight") : 1;
        add(kind + ".role", role, amount);
        add(kind + "." + role + ".branch", branch, amount);
        add(kind + "." + role + ".frame", appFrame, amount);
        if (allocation) {
            add("allocationSamples", role, 1);
            add(kind + "." + role + ".class", event.getClass("objectClass").getName(), amount);
        }
    }

    private void read(Path file, Instant start, Instant end) throws Exception {
        boolean before = false;
        boolean after = false;
        try (RecordingFile recording = new RecordingFile(file)) {
            while (recording.hasMoreEvents()) {
                RecordedEvent event = recording.readEvent();
                Instant time = event.getStartTime();
                if (time.isBefore(start)) {
                    before = true;
                    continue;
                }
                if (!time.isBefore(end)) {
                    after = true;
                    continue;
                }
                switch (event.getEventType().getName()) {
                    case "jdk.ObjectAllocationSample" -> sample(event, true);
                    case "jdk.ExecutionSample" -> sample(event, false);
                    case "jdk.GarbageCollection" -> {
                        String gc = event.getString("name") + "/" + event.getString("cause");
                        add("gcCount", gc, 1);
                        add("gcPauseNanos", gc, event.getDuration("sumOfPauses").toNanos());
                    }
                    case "jdk.DataLoss" -> throw new IllegalArgumentException("JFR lost data during load");
                }
            }
        }
        if (!before || !after || !metrics.containsKey("allocationWeight.http.frame")
                || !metrics.containsKey("executionSamples.http.frame")) {
            throw new IllegalArgumentException("Recording does not cover HTTP workload");
        }
    }

    public static void main(String[] args) throws Exception {
        ResearchFlightSummary summary = new ResearchFlightSummary();
        summary.read(Path.of(args[0]), Instant.EPOCH.plusNanos(Long.parseLong(args[1])),
                Instant.EPOCH.plusNanos(Long.parseLong(args[2])));
        summary.metrics.forEach((metric, values) -> values.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(20).forEach(entry -> System.out.println(metric + "\t" + entry.getKey() + "\t" + entry.getValue())));
    }
}
