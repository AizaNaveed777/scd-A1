import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;

public class ProjectPlanner {
    // ---- Models -------------------------------------------------------------
    static class Task {
        final int id;
        final String title;
        final LocalDateTime start;
        final LocalDateTime end;
        final List<Integer> dependencies; // task IDs this depends on

        Task(int id, String title, LocalDateTime start, LocalDateTime end, List<Integer> dependencies) {
            this.id = id;
            this.title = title;
            this.start = start;
            this.end = end;
            this.dependencies = Collections.unmodifiableList(new ArrayList<>(dependencies));
            if (!end.isAfter(start)) {
                throw new IllegalArgumentException("Task "+id+" has non-positive duration.");
            }
        }

        long durationHours() {
            return Duration.between(start, end).toHours();
        }

        boolean timeOverlaps(Task other) {
            // [a,b) overlaps [c,d) iff a < d && c < b
            return this.start.isBefore(other.end) && other.start.isBefore(this.end);
        }

        @Override public String toString() {
            return String.format("[%d] %s (%s → %s)", id, title,
                    start.format(FMT_OUT), end.format(FMT_OUT));
        }
    }

    static class Resource {
        final String name;
        // taskId -> allocation percent (0..100)
        final Map<Integer, Integer> allocations = new LinkedHashMap<>();

        Resource(String name) { this.name = name; }

        void addAllocation(int taskId, int percent) {
            if (percent < 0 || percent > 100) throw new IllegalArgumentException("Invalid % for "+name);
            allocations.put(taskId, percent);
        }

        double totalEffortHours(Map<Integer, Task> tasks) {
            double sum = 0.0;
            for (var e : allocations.entrySet()) {
                Task t = tasks.get(e.getKey());
                if (t == null) continue; // ignore unknown task ids gracefully
                double pct = e.getValue() / 100.0;
                sum += t.durationHours() * pct;
            }
            return sum;
        }

        @Override public String toString() { return name; }
    }

    static class Project {
        final Map<Integer, Task> tasks;  // id -> Task
        final List<Resource> resources;

        Project(Map<Integer, Task> tasks, List<Resource> resources) {
            this.tasks = tasks;
            this.resources = resources;
        }

        LocalDateTime projectStart() {
            return tasks.values().stream().map(t -> t.start).min(LocalDateTime::compareTo).orElse(null);
        }

        LocalDateTime projectEnd() {
            return tasks.values().stream().map(t -> t.end).max(LocalDateTime::compareTo).orElse(null);
        }

        Duration projectDuration() {
            return Duration.between(projectStart(), projectEnd());
        }

        // ii) Overlaps: tasks that start before a dependency completes and share time window
        List<String> findDependencyOverlaps() {
            List<String> overlaps = new ArrayList<>();
            for (Task t : tasks.values()) {
                for (int depId : t.dependencies) {
                    Task d = tasks.get(depId);
                    if (d == null) continue;
                    if (t.timeOverlaps(d) && t.start.isBefore(d.end)) {
                        overlaps.add(String.format("Task %d '%s' overlaps dependency %d '%s' between %s and %s",
                                t.id, t.title, d.id, d.title,
                                max(t.start, d.start).format(FMT_OUT),
                                min(t.end, d.end).format(FMT_OUT)));
                    }
                }
            }
            return overlaps;
        }

        // iii) Team for task
        List<Resource> teamForTask(int taskId) {
            return resources.stream()
                    .filter(r -> r.allocations.containsKey(taskId) && r.allocations.get(taskId) > 0)
                    .collect(Collectors.toList());
        }

        // iv) Effort per resource (hours)
        Map<String, Double> effortPerResource() {
            Map<String, Double> m = new LinkedHashMap<>();
            for (Resource r : resources) {
                m.put(r.name, round2(r.totalEffortHours(tasks)));
            }
            return m;
        }

        private static LocalDateTime max(LocalDateTime a, LocalDateTime b) { return a.isAfter(b) ? a : b; }
        private static LocalDateTime min(LocalDateTime a, LocalDateTime b) { return a.isBefore(b) ? a : b; }
    }

    // ---- Parsing ------------------------------------------------------------
    private static final DateTimeFormatter FMT_A = DateTimeFormatter.ofPattern("yyyyMMdd'+'HHmm");
    private static final DateTimeFormatter FMT_B = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    private static final DateTimeFormatter FMT_C = DateTimeFormatter.ofPattern("yyyyMMdd");
    static final DateTimeFormatter FMT_OUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    static LocalDateTime parseWhen(String s) {
        String t = s.trim();
        List<DateTimeFormatter> fmts = List.of(FMT_A, FMT_B, FMT_C);
        for (DateTimeFormatter f : fmts) {
            try {
                if (f == FMT_C) return LocalDate.parse(t, f).atStartOfDay();
                return LocalDateTime.parse(t, f);
            } catch (DateTimeParseException ignored) {}
        }
        throw new IllegalArgumentException("Cannot parse datetime: '"+s+"'. Expect YYYYMMDD+HHmm");
    }

    static Project readProject(Path tasksFile, Path resourcesFile) throws IOException {
        Map<Integer, Task> tasks = new LinkedHashMap<>();
        List<String> taskLines = Files.readAllLines(tasksFile);
        int lineNo = 0;
        for (String raw : taskLines) {
            lineNo++;
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            // split on commas, preserving empty tokens
            String[] parts = line.split(",");
            if (parts.length < 4) throw new IllegalArgumentException("Bad task line "+lineNo+": "+line);
            int id = Integer.parseInt(parts[0].trim());
            String title = parts[1].trim();
            LocalDateTime start = parseWhen(parts[2].trim());
            LocalDateTime end = parseWhen(parts[3].trim());
            List<Integer> deps = new ArrayList<>();
            for (int i = 4; i < parts.length; i++) {
                String tok = parts[i].trim();
                if (tok.isEmpty()) continue;
                // dependencies may have stray spaces
                for (String maybe : tok.split("\\s+")) {
                    String clean = maybe.replaceAll("[^0-9]", "").trim();
                    if (!clean.isEmpty()) deps.add(Integer.parseInt(clean));
                }
            }
            Task t = new Task(id, title, start, end, deps);
            if (tasks.putIfAbsent(id, t) != null) throw new IllegalArgumentException("Duplicate task id: "+id);
        }

        List<Resource> resources = new ArrayList<>();
        for (String raw : Files.readAllLines(resourcesFile)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split(",");
            String name = parts[0].trim();
            Resource r = new Resource(name);
            for (int i = 1; i < parts.length; i++) {
                String tok = parts[i].trim();
                if (tok.isEmpty()) continue;
                String[] kv = tok.split(":");
                if (kv.length != 2) continue; // ignore malformed, keep going
                int taskId = Integer.parseInt(kv[0].trim());
                int pct = Integer.parseInt(kv[1].trim());
                r.addAllocation(taskId, pct);
            }
            resources.add(r);
        }
        return new Project(tasks, resources);
    }

    // ---- Reporting ----------------------------------------------------------
    static void printSummary(Project p, Integer teamTaskIdOpt) {
        System.out.println("=== PROJECT SUMMARY ===");
        System.out.println("Tasks: " + p.tasks.size());
        System.out.println("Resources: " + p.resources.size());
        System.out.println();

        var start = p.projectStart();
        var end = p.projectEnd();
        var dur = p.projectDuration();
        long days = dur.toDays();
        long hoursRemainder = dur.minusDays(days).toHours();
        System.out.printf("i) Completion: %s (Duration: %d days %d hours)\n", end.format(FMT_OUT), days, hoursRemainder);

        System.out.println();
        System.out.println("ii) Overlapping tasks (vs. dependencies):");
        List<String> overlaps = p.findDependencyOverlaps();
        if (overlaps.isEmpty()) System.out.println("  None");
        else overlaps.forEach(s -> System.out.println("  - "+s));

        System.out.println();
        if (teamTaskIdOpt != null) {
            System.out.println("iii) Team for task " + teamTaskIdOpt + ":");
            List<Resource> team = p.teamForTask(teamTaskIdOpt);
            if (team.isEmpty()) System.out.println("  (no resources assigned)");
            else {
                for (Resource r : team) {
                    int pct = r.allocations.get(teamTaskIdOpt);
                    System.out.printf("  - %s (%d%%)\n", r.name, pct);
                }
            }
        } else {
            System.out.println("iii) Teams per task:");
            for (Task t : p.tasks.values()) {
                List<Resource> team = p.teamForTask(t.id);
                String members = team.isEmpty() ? "(none)" : team.stream()
                        .map(r -> r.name + " (" + r.allocations.get(t.id) + "%)")
                        .collect(Collectors.joining(", "));
                System.out.printf("  - Task %d '%s': %s\n", t.id, t.title, members);
            }
        }

        System.out.println();
        System.out.println("iv) Total effort per resource (hours):");
        p.effortPerResource().forEach((name, hrs) -> System.out.printf("  - %s: %.2f h\n", name, hrs));

        System.out.println();
        System.out.println("(Project window: " + start.format(FMT_OUT) + " → " + end.format(FMT_OUT) + ")");
    }

    // helpers
    static double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    // ---- Main ---------------------------------------------------------------
    public static void main(String[] args) {
        if (args.length < 2 || args.length > 3) {
            System.err.println("Usage: java ProjectPlanner <tasksFile> <resourcesFile> [taskIdForTeam]");
            System.exit(1);
        }
        Path tasksPath = Paths.get(args[0]);
        Path resourcesPath = Paths.get(args[1]);
        Integer teamTaskId = (args.length == 3) ? Integer.parseInt(args[2]) : null;

        try {
            Project p = readProject(tasksPath, resourcesPath);
            printSummary(p, teamTaskId);
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            e.printStackTrace();
            System.exit(2);
        }
    }
}
