package lab3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class RouteSearch {
    static final int DAY = 1440;
    private static final int MIN_CONNECTION = 60;
    private static final int MAX_CONNECTION = 360;
    private static final int TOP_SIZE = 10;

    private final int[] departure, arrival, destination, price;
    private final int[][] departures;
    private final int[][][] flightsBySegment;
    private final int[][] minSegmentPrice;

    RouteSearch(Schedule schedule) {
        int airports = schedule.nAirports;
        int flights = schedule.nFlights;
        departure = new int[flights];
        arrival = new int[flights];
        destination = new int[flights];
        price = new int[flights];
        departures = new int[airports][];
        flightsBySegment = new int[airports][airports][];
        minSegmentPrice = new int[airports][airports];

        int lastDeparture = 0;
        for (int id = 0; id < flights; id++) {
            departure[id] = schedule.dep(id);
            arrival[id] = schedule.arr(id);
            destination[id] = schedule.to(id);
            price[id] = schedule.price(id);
            lastDeparture = Math.max(lastDeparture, departure[id]);
        }

        int[][] minuteOffsets = new int[airports][lastDeparture + 1];
        int[][] segmentSizes = new int[airports][airports];
        for (int id = 0; id < flights; id++) {
            int from = schedule.from(id);
            minuteOffsets[from][departure[id]]++;
            segmentSizes[from][destination[id]]++;
        }
        for (int from = 0; from < airports; from++) {
            int size = 0;
            for (int minute = 0; minute <= lastDeparture; minute++) {
                int count = minuteOffsets[from][minute];
                minuteOffsets[from][minute] = size;
                size += count;
            }
            departures[from] = new int[size];
        }
        for (int id = 0; id < flights; id++) {
            int from = schedule.from(id);
            departures[from][minuteOffsets[from][departure[id]]++] = id;
        }
        for (int from = 0; from < airports; from++) {
            Arrays.fill(minSegmentPrice[from], Integer.MAX_VALUE);
            for (int to = 0; to < airports; to++) {
                flightsBySegment[from][to] = new int[segmentSizes[from][to]];
            }
            int[] next = new int[airports];
            for (int id : departures[from]) {
                int to = destination[id];
                flightsBySegment[from][to][next[to]++] = id;
                minSegmentPrice[from][to] = Math.min(minSegmentPrice[from][to], price[id]);
            }
        }
    }

    record Query(int from, int to, int start, int end) {}

    Query query(int from, int to, int day) {
        int[] flights = departures[from];
        return new Query(from, to, lowerBound(flights, day * DAY), lowerBound(flights, (day + 1) * DAY));
    }

    Result search(Query query, int start, int end) {
        Result result = new Result();
        if (query.from == query.to) return result;

        int[] firstFlights = departures[query.from];
        for (int i = start; i < end; i++) {
            int first = firstFlights[i];
            int firstStop = destination[first];
            if (firstStop == query.from) continue;
            if (firstStop == query.to) {
                result.count++;
                result.consider(price[first], arrival[first] - departure[first], first, -1, -1);
                continue;
            }
            int[] secondFlights = departures[firstStop];
            int secondStart = lowerBound(secondFlights, arrival[first] + MIN_CONNECTION);
            int secondEnd = lowerBound(secondFlights, arrival[first] + MAX_CONNECTION + 1);
            for (int j = secondStart; j < secondEnd; j++) {
                int second = secondFlights[j];
                int secondStop = destination[second];
                if (secondStop == query.from || secondStop == firstStop) continue;

                int prefixPrice = price[first] + price[second];
                if (secondStop == query.to) {
                    result.count++;
                    result.consider(prefixPrice, arrival[second] - departure[first], first, second, -1);
                    continue;
                }

                int[] thirdFlights = flightsBySegment[secondStop][query.to];
                int thirdStart = lowerBound(thirdFlights, arrival[second] + MIN_CONNECTION);
                int thirdEnd = lowerBound(thirdFlights, arrival[second] + MAX_CONNECTION + 1);
                result.count += thirdEnd - thirdStart;
                if (thirdStart == thirdEnd || !result.accepts(prefixPrice + minSegmentPrice[secondStop][query.to])) continue;
                for (int k = thirdStart; k < thirdEnd; k++) {
                    int third = thirdFlights[k];
                    result.consider(prefixPrice + price[third], arrival[third] - departure[first], first, second, third);
                }
            }
        }
        return result;
    }

    private int lowerBound(int[] flights, int minute) {
        int left = 0;
        int right = flights.length;
        while (left < right) {
            int middle = (left + right) >>> 1;
            if (departure[flights[middle]] < minute) left = middle + 1;
            else right = middle;
        }
        return left;
    }

    static final class Result {
        long count;
        final List<Route> top = new ArrayList<>(TOP_SIZE);

        boolean accepts(int price) {
            return top.size() < TOP_SIZE || price <= top.getLast().price;
        }

        void consider(int price, int duration, int first, int second, int third) {
            if (!accepts(price)) return;
            Route route = new Route(price, duration, first, second, third);
            int position = 0;
            while (position < top.size() && top.get(position).compareTo(route) <= 0) position++;
            if (position == TOP_SIZE) return;
            if (top.size() == TOP_SIZE) top.removeLast();
            top.add(position, route);
        }

        void merge(Result other) {
            count += other.count;
            for (Route route : other.top) {
                consider(route.price, route.duration, route.first, route.second, route.third);
            }
        }
    }

    record Route(int price, int duration, int first, int second, int third) implements Comparable<Route> {
        @Override public int compareTo(Route other) {
            int order = Integer.compare(price, other.price);
            if (order == 0) order = Integer.compare(duration, other.duration);
            if (order == 0) order = Integer.compare(first, other.first);
            if (order == 0) order = Integer.compare(second, other.second);
            if (order == 0) order = Integer.compare(third, other.third);
            return order;
        }

        @Override public String toString() {
            String ids = Integer.toString(first);
            if (second >= 0) ids += "-" + second;
            if (third >= 0) ids += "-" + third;
            return price + " " + duration + " " + ids;
        }
    }
}
