import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

final class StudentWorker {
    private record Order(String id, String category, long amount, boolean paid) {}

    static int partition(String category, int partitions) {
        CRC32 hash = new CRC32();
        hash.update(category.getBytes(StandardCharsets.UTF_8));
        return (int) (hash.getValue() % partitions);
    }

    private static Order parseOrder(String row) {
        String[] fields = row.split(",", -1);
        if (fields.length != 4 || fields[0].isBlank() || fields[1].isBlank()) {
            return null;
        }

        String status = fields[3];
        boolean paid = status.equals("PAID");
        if (!paid && !status.equals("PENDING") && !status.equals("CANCELLED")) {
            return null;
        }

        // parseLong также принимает знак и не-ASCII цифры, поэтому сначала проверяем формат.
        String amount = fields[2];
        if (amount.isEmpty()) {
            return null;
        }
        for (int i = 0; i < amount.length(); i++) {
            char digit = amount.charAt(i);
            if (digit < '0' || digit > '9') {
                return null;
            }
        }
        try {
            return new Order(fields[0], fields[1], Long.parseLong(amount), paid);
        } catch (NumberFormatException overflow) {
            return null;
        }
    }

    static void map(Broker.Chunk chunk, int partitions, int level, Broker broker) throws IOException {
        Map<String, Long> chunkTotals = new LinkedHashMap<>();
        for (String row : chunk.rows()) {
            Order order = parseOrder(row);
            if (order == null) {
                broker.dlq(row);
                continue;
            }
            if (!order.paid()) {
                continue;
            }

            String category = order.category();
            if (level == 1) {
                String key = Base64.getUrlEncoder().encodeToString(order.id().getBytes(StandardCharsets.UTF_8));
                broker.append(partition(category, partitions), key, category, order.amount());
            } else {
                chunkTotals.merge(category, order.amount(), Math::addExact);
            }
        }

        for (var entry : chunkTotals.entrySet()) {
            String category = entry.getKey();
            // При повторной доставке меняется tag, но не id пачки.
            String key = chunk.id() + ":" + category;
            broker.append(partition(category, partitions), key, category, entry.getValue());
        }
        broker.ack(chunk.tag());
    }

    static void reduce(int partition, int level, Broker broker) throws IOException, InterruptedException {
        Map<String, Long> totals = new HashMap<>();
        Set<String> seen = new HashSet<>();
        int nextOffset = broker.offset(partition);

        while (true) {
            Broker.Batch batch = broker.read(partition, nextOffset, 128);
            if (batch.state() == Broker.State.EOF) {
                break;
            }
            if (batch.state() == Broker.State.WAIT) {
                Thread.sleep(5);
                continue;
            }

            for (Broker.Record record : batch.records()) {
                if (level < 4 || seen.add(record.key())) {
                    totals.merge(record.category(), record.value(), Math::addExact);
                }
                // Дубликат тоже занимает позицию в журнале.
                nextOffset = record.offset() + 1;
            }
            broker.commit(partition, nextOffset);
        }

        for (var entry : totals.entrySet()) {
            if (entry.getValue() != 0) {
                broker.result(partition, entry.getKey(), entry.getValue());
            }
        }
    }
}
