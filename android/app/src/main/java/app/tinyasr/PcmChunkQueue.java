package app.tinyasr;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fixed-capacity producer/consumer queue for decoded PCM.
 * The decoder submits into preallocated blocks; one consumer owns ASR/JNI calls.
 */
final class PcmChunkQueue {
    interface Sink {
        void accept(float[] samples, int count) throws Exception;
    }

    private static final class Block {
        final float[] samples;
        int count;
        Block(int size) { samples = new float[size]; }
    }

    private final ArrayBlockingQueue<Block> ready;
    private final ArrayBlockingQueue<Block> free;
    private final Block end = new Block(0);
    private final Sink sink;
    private final int blockSamples;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final AtomicInteger maxReadyDepth = new AtomicInteger();
    private final AtomicLong submittedBlocks = new AtomicLong();
    private final AtomicLong consumedBlocks = new AtomicLong();
    private final AtomicLong producerWaitNanos = new AtomicLong();
    private Thread consumer;
    private volatile boolean closed;
    private boolean endSent;

    PcmChunkQueue(int capacity, int blockSamples, Sink sink) {
        if (capacity < 2 || blockSamples <= 0 || sink == null)
            throw new IllegalArgumentException("Invalid PCM queue configuration");
        this.sink = sink;
        this.blockSamples = blockSamples;
        ready = new ArrayBlockingQueue<>(capacity);
        free = new ArrayBlockingQueue<>(capacity);
        for (int i = 0; i < capacity; i++) free.add(new Block(blockSamples));
    }

    void start() {
        if (consumer != null) throw new IllegalStateException("PCM consumer already started");
        consumer = new Thread(this::consume, "TinyASR-PcmConsumer");
        consumer.setDaemon(true);
        consumer.start();
    }

    void submit(float[] samples, int count) throws Exception {
        if (closed) throw new IllegalStateException("PCM queue is closed");
        if (count <= 0) return;
        if (count > blockSamples)
            throw new IllegalArgumentException("PCM block exceeds queue block size");
        checkFailure();
        long waitStarted = System.nanoTime();
        Block block;
        try {
            block = free.take();
        } finally {
            producerWaitNanos.addAndGet(System.nanoTime() - waitStarted);
        }
        System.arraycopy(samples, 0, block.samples, 0, count);
        block.count = count;
        try {
            long putStarted = System.nanoTime();
            try {
                ready.put(block);
            } finally {
                producerWaitNanos.addAndGet(System.nanoTime() - putStarted);
            }
            submittedBlocks.incrementAndGet();
            int depth = ready.size();
            maxReadyDepth.accumulateAndGet(depth, Math::max);
        } catch (InterruptedException e) {
            free.offer(block);
            Thread.currentThread().interrupt();
            throw e;
        }
        checkFailure();
    }

    synchronized void closeAndJoin() throws Exception {
        closed = true;
        if (consumer == null) return;

        // Once closed is published, always deliver the terminal marker and join
        // the consumer even if the decoder thread is interrupted. Otherwise an
        // interrupted ready.put(end) could leave the consumer waiting forever,
        // while later cleanup sees closed=true and never retries the marker.
        boolean interrupted = false;
        while (!endSent) {
            try {
                ready.put(end);
                endSent = true;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        while (consumer.isAlive()) {
            try {
                consumer.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        checkFailure();
    }

    private void consume() {
        try {
            for (;;) {
                Block block = ready.take();
                if (block == end) break;
                sink.accept(block.samples, block.count);
                consumedBlocks.incrementAndGet();
                block.count = 0;
                free.put(block);
            }
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
            // Keep draining until producer sends END; this prevents a producer
            // blocked on a full queue from deadlocking during error cleanup.
            try {
                for (;;) {
                    Block pending = ready.take();
                    if (pending == end) break;
                    pending.count = 0;
                    free.offer(pending);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    int maxReadyDepth() { return maxReadyDepth.get(); }
    long submittedBlocks() { return submittedBlocks.get(); }
    long consumedBlocks() { return consumedBlocks.get(); }
    long producerWaitMillis() { return producerWaitNanos.get() / 1_000_000L; }

    private void checkFailure() throws Exception {
        Throwable t = failure.get();
        if (t == null) return;
        if (t instanceof Exception) throw (Exception) t;
        throw new RuntimeException(t);
    }
}
