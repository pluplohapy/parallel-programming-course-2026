package lab3;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.atomic.AtomicInteger;

import lab3.RouteSearch.Query;
import lab3.RouteSearch.Result;

public final class Stage1 {
    private enum Mode { SEQ, STATIC, FORKJOIN }

    private final RouteSearch routes;
    private final int threads, threshold;
    private final Mode mode;

    private Stage1(RouteSearch routes, Mode mode, int threads, int threshold) {
        this.routes = routes;
        this.mode = mode;
        this.threads = threads;
        this.threshold = threshold;
    }

    private Result search(Query query, ForkJoinPool pool, Map<String, Work> workers) throws Exception {
        return switch (mode) {
            case SEQ -> range(query, query.start(), query.end(), workers);
            case STATIC -> staticSearch(query, workers);
            case FORKJOIN -> pool.invoke(new SearchTask(query, query.start(), query.end(), workers));
        };
    }

    private Result staticSearch(Query query, Map<String, Work> workers) throws Exception {
        int size = query.end() - query.start();
        int slices = Math.min(threads, size);
        List<FutureTask<Result>> tasks = new ArrayList<>(slices);
        for (int i = 0; i < slices; i++) {
            int start = query.start() + size * i / slices;
            int end = query.start() + size * (i + 1) / slices;
            FutureTask<Result> task = new FutureTask<>(() -> range(query, start, end, workers));
            tasks.add(task);
            Thread.ofPlatform().name("static-" + (i + 1)).start(task);
        }
        Result result = new Result();
        for (FutureTask<Result> task : tasks) result.merge(task.get());
        return result;
    }

    private final class SearchTask extends RecursiveTask<Result> {
        private final Query query;
        private final int start, end;
        private final Map<String, Work> workers;

        SearchTask(Query query, int start, int end, Map<String, Work> workers) {
            this.query = query;
            this.start = start;
            this.end = end;
            this.workers = workers;
        }

        @Override protected Result compute() {
            if (end - start <= threshold) return range(query, start, end, workers);

            int middle = start + (end - start) / 2;
            SearchTask left = new SearchTask(query, start, middle, workers);
            left.fork();
            Result right = new SearchTask(query, middle, end, workers).compute();
            right.merge(left.join());
            return right;
        }
    }

    private Result range(Query query, int start, int end, Map<String, Work> workers) {
        if (workers == null) return routes.search(query, start, end);

        long startNanos = System.nanoTime();
        Result result = routes.search(query, start, end);
        Work work = new Work(System.nanoTime() - startNanos, result.count);
        workers.merge(Thread.currentThread().getName(), work,
                (a, b) -> new Work(a.nanos + b.nanos, a.routes + b.routes));
        return result;
    }

    private record Work(long nanos, long routes) {}
    private record NamedQuery(int number, String text, Query query) {}

    private void run(List<NamedQuery> queries, int warmup, int runs, PrintWriter timings, PrintWriter work) throws Exception {
        if (timings != null) timings.println("mode,threads,threshold,query,run,ms");
        if (work != null) work.println("mode,threads,threshold,query,worker,work,routes,run");

        AtomicInteger workerId = new AtomicInteger();
        try (ForkJoinPool pool = mode == Mode.FORKJOIN ? new ForkJoinPool(threads, owner -> {
            var worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(owner);
            worker.setName("forkjoin-" + workerId.incrementAndGet());
            return worker;
        }, null, false) : null) {
            for (int run = 1 - warmup; run <= runs; run++) {
                for (NamedQuery query : queries) {
                    Map<String, Work> workers = work != null && run > 0 ? new ConcurrentHashMap<>() : null;
                    long start = System.nanoTime();
                    Result result = search(query.query, pool, workers);
                    double ms = (System.nanoTime() - start) / 1e6;
                    if (run <= 0) continue;

                    String label = mode.name().toLowerCase(Locale.ROOT);
                    if (timings != null) timings.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%.6f%n",
                            label, threads, threshold, query.number, run, ms);
                    if (workers != null) {
                        for (int i = 1; i <= threads; i++) {
                            String name = mode == Mode.SEQ ? Thread.currentThread().getName() : label + "-" + i;
                            Work sample = workers.getOrDefault(name, new Work(0, 0));
                            work.printf(Locale.ROOT, "%s,%d,%d,%d,%s,%d,%d,%d%n",
                                    label, threads, threshold, query.number, name, sample.nanos, sample.routes, run);
                        }
                    }
                    if (run == runs) {
                        System.out.printf(Locale.ROOT, "Q%d %s count=%d ms=%.3f%n", query.number, query.text, result.count, ms);
                        for (var route : result.top) System.out.println("  " + route);
                    }
                }
            }
        }
        if ((timings != null && timings.checkError()) || (work != null && work.checkError())) {
            throw new java.io.IOException("could not write stage 1 measurements");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--help")) {
            System.out.println("Usage: run-stage1.sh [--data DIR] [--mode seq|static|forkjoin] [--threads N]"
                    + " [--threshold N] [--warmup N] [--runs N] [--select 1,2,6,11]"
                    + " [--measurements CSV] [--workers CSV]");
            return;
        }
        Set<String> flags = Set.of("--data", "--mode", "--threads", "--threshold", "--warmup", "--runs",
                "--select", "--measurements", "--workers");
        Map<String, String> options = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            if (!flags.contains(args[i]) || i + 1 == args.length) throw new IllegalArgumentException("bad option: " + args[i]);
            options.put(args[i], args[i + 1]);
        }

        Path data = Path.of(options.getOrDefault("--data", "../data"));
        Mode mode = Mode.valueOf(options.getOrDefault("--mode", "seq").toUpperCase(Locale.ROOT));
        int cpus = Runtime.getRuntime().availableProcessors();
        int threads = mode == Mode.SEQ ? 1 : Integer.parseInt(options.getOrDefault("--threads", Integer.toString(cpus)));
        int threshold = Integer.parseInt(options.getOrDefault("--threshold", "4"));
        int warmup = Integer.parseInt(options.getOrDefault("--warmup", "0"));
        int runs = Integer.parseInt(options.getOrDefault("--runs", "1"));
        if (threads < 1 || threshold < 1 || warmup < 0 || runs < 1) {
            throw new IllegalArgumentException("threads, threshold and runs must be positive, warmup must be nonnegative");
        }

        Schedule schedule = Schedule.open(data.resolve("schedule.bin"));
        RouteSearch routes = new RouteSearch(schedule);
        List<NamedQuery> queries = new ArrayList<>();
        List<Integer> selected = options.containsKey("--select")
                ? Arrays.stream(options.get("--select").split(",")).map(Integer::parseInt).toList() : List.of();
        int number = 0;
        for (String line : Files.readAllLines(data.resolve("queries.txt"))) {
            if (line.isBlank()) continue;
            number++;
            if (!selected.isEmpty() && !selected.contains(number)) continue;
            String[] fields = line.strip().split("\\s+");
            int from = schedule.airportId(fields[0]);
            int to = schedule.airportId(fields[1]);
            if (from < 0 || to < 0) throw new IllegalArgumentException("unknown airport in Q" + number);
            Query query = routes.query(from, to, Integer.parseInt(fields[2]));
            queries.add(new NamedQuery(number, line.strip(), query));
        }
        if (!selected.isEmpty() && queries.size() != selected.size()) throw new IllegalArgumentException("invalid query selection");

        try (PrintWriter timings = open(options.get("--measurements")); PrintWriter work = open(options.get("--workers"))) {
            new Stage1(routes, mode, threads, threshold).run(queries, warmup, runs, timings, work);
        }
    }

    private static PrintWriter open(String path) throws Exception {
        return path == null ? null : new PrintWriter(Files.newBufferedWriter(Path.of(path)));
    }
}
