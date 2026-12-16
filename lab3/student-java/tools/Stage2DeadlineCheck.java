import lab3.Aggregator;
import lab3.Answer;
import lab3.Flight;
import lab3.Kit;
import lab3.Search;
import lab3.StudentAggregator;
import lab3.VirtualAggregator;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Run after build.sh: java -cp out tools/Stage2DeadlineCheck.java */
public class Stage2DeadlineCheck {
    public static void main(String[] args) throws Exception {
        var kit = new Kit(null, null, Map.of(), Map.of());
        expiredSearchIsUnpriced(new StudentAggregator(kit));
        expiredSearchIsUnpriced(new VirtualAggregator(kit));
        System.out.println("2/2 aggregators return UNPRICED for an expired search");
    }

    private static void expiredSearchIsUnpriced(Aggregator aggregator) throws Exception {
        var flight = new Flight(1, "AA", "AAA", "BBB", 1, 2, 100);
        var routes = List.of(new Search.Route(List.of(flight)));
        var search = new Search(1, "AAA", "BBB", 0, routes, System.nanoTime() - 1);

        try (aggregator) {
            var answer = aggregator.search(search).get(1, TimeUnit.SECONDS);
            if (!answer.routes().equals(List.of(Answer.RouteResult.UNPRICED))) {
                throw new AssertionError("expired search with no prices should return UNPRICED");
            }
        }
    }
}
