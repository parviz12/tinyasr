package app.tinyasr;

import java.util.concurrent.atomic.AtomicLong;

/** Invalidates queued work when a native batch is stopped or superseded. */
final class NativeBatchGate {
    private final AtomicLong generation = new AtomicLong();
    private volatile boolean stopped = true;

    synchronized long beginBatch() {
        stopped = false;
        return generation.incrementAndGet();
    }

    synchronized void stop() {
        stopped = true;
        generation.incrementAndGet();
    }

    synchronized boolean isCurrent(long token) {
        return !stopped && generation.get() == token;
    }
}
