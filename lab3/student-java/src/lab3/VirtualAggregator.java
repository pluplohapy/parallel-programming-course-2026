package lab3;

import java.util.concurrent.Executors;

/** One virtual thread per unique price key. Waiting does not occupy a platform worker. */
public final class VirtualAggregator extends StudentAggregator {
    public VirtualAggregator(Kit kit) {
        super(kit, Executors.newVirtualThreadPerTaskExecutor());
    }
}
