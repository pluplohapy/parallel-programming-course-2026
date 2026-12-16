package lab3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Blocking price requests on a fixed pool of platform threads. */
public class StudentAggregator implements Aggregator {
    private static final long ANSWER_MARGIN_NS = TimeUnit.MILLISECONDS.toNanos(15);

    private final Kit kit;
    private final ExecutorService workers;
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, Semaphore> airlineSlots = new ConcurrentHashMap<>();

    public StudentAggregator(Kit kit) {
        this(kit, Executors.newFixedThreadPool(kit.intOption("pool", 200)));
    }

    StudentAggregator(Kit kit, ExecutorService workers) {
        this.kit = kit;
        this.workers = workers;
    }

    @Override public CompletableFuture<Answer> search(Search search) {
        Set<PriceKey> keys = new LinkedHashSet<>();
        for (Search.Route route : search.routes()) {
            for (Flight flight : route.flights()) keys.add(flight.priceKey());
        }

        PendingSearch pending = new PendingSearch(search, keys.size());
        long remaining = pending.remainingNanos();
        if (keys.isEmpty() || remaining <= 0) {
            pending.expire();
            return pending.answer;
        }

        deadlines.schedule(pending::expire, remaining, TimeUnit.NANOSECONDS);
        for (PriceKey key : keys) workers.execute(() -> pending.fetch(key));
        return pending.answer;
    }

    private PriceResult request(PriceKey key, long searchId, long cutoff) throws InterruptedException {
        Semaphore slots = airlineSlots.computeIfAbsent(key.airline(),
                airline -> new Semaphore(kit.limit(airline), true));
        long remaining = cutoff - System.nanoTime();
        if (remaining <= 0 || !slots.tryAcquire(remaining, TimeUnit.NANOSECONDS)) return null;

        try {
            while ((remaining = cutoff - System.nanoTime()) > 0) {
                PriceResult result = kit.client().get(key, searchId, Duration.ofNanos(remaining));
                if (result.kind() != PriceResult.Kind.ERR) return result;
            }
            return null;
        } finally {
            // get has received the response or sent CANCEL before the slot is reused.
            slots.release();
        }
    }

    @Override public void close() {
        deadlines.close();
        workers.close();
    }

    private final class PendingSearch {
        private final Search search;
        private final long cutoff;
        private final CompletableFuture<Answer> answer = new CompletableFuture<>();
        private final Map<PriceKey, PriceResult> prices = new HashMap<>();

        private int pending;
        private int active;
        private boolean expired;
        private boolean answering;

        PendingSearch(Search search, int pending) {
            this.search = search;
            this.cutoff = search.deadlineNanos() - ANSWER_MARGIN_NS;
            this.pending = pending;
        }

        long remainingNanos() {
            return cutoff - System.nanoTime();
        }

        private synchronized boolean startRequest() {
            if (expired || remainingNanos() <= 0) return false;
            active++;
            return true;
        }

        void fetch(PriceKey key) {
            if (!startRequest()) return;
            PriceResult result = null;
            try {
                result = request(key, search.id(), cutoff);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                boolean ready;
                synchronized (this) {
                    if (result != null && result.ok()) prices.put(key, result);
                    active--;
                    pending--;
                    ready = claimAnswer();
                }
                if (ready) completeAnswer();
            }
        }

        void expire() {
            boolean ready;
            synchronized (this) {
                expired = true;
                ready = claimAnswer();
            }
            if (ready) completeAnswer();
        }

        private boolean claimAnswer() {
            // Wait for each started get to return, including any network cancellation.
            if (answering || active != 0 || (!expired && pending != 0)) return false;
            answering = true;
            return true;
        }

        private void completeAnswer() {
            List<Answer.RouteResult> routes = new ArrayList<>(search.routes().size());
            for (Search.Route route : search.routes()) routes.add(routeResult(route, prices));
            answer.complete(Answer.of(search, routes));
        }
    }

    private static Answer.RouteResult routeResult(Search.Route route, Map<PriceKey, PriceResult> prices) {
        int total = 0;
        boolean missing = false;
        for (Flight flight : route.flights()) {
            PriceResult result = prices.get(flight.priceKey());
            if (result == null) {
                missing = true;
                continue;
            }

            int price = result.priceOf(flight.id());
            if (price < 0) return Answer.RouteResult.NO_SEATS;
            total += price;
        }
        return missing ? Answer.RouteResult.UNPRICED : Answer.RouteResult.priced(total);
    }
}
