package app.tinyasr;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class PcmChunkQueueTest {
    @Test
    public void drainsEveryAcceptedBlockInOrder() throws Exception {
        List<Integer> received = new ArrayList<>();
        PcmChunkQueue queue = new PcmChunkQueue(2, 4,
                (samples, count) -> {
                    for (int i = 0; i < count; i++) received.add((int) samples[i]);
                });
        queue.start();
        queue.submit(new float[]{1, 2, 3}, 3);
        queue.submit(new float[]{4, 5}, 2);
        queue.closeAndJoin();
        assertEquals(java.util.Arrays.asList(1, 2, 3, 4, 5), received);
    }

    @Test
    public void producerBackpressureDoesNotLoseOrReorderBlocks() throws Exception {
        List<Integer> received = java.util.Collections.synchronizedList(new ArrayList<>());
        PcmChunkQueue queue = new PcmChunkQueue(2, 1, (samples, count) -> {
            try { Thread.sleep(1); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
            received.add((int) samples[0]);
        });
        queue.start();
        for (int i = 0; i < 200; i++) queue.submit(new float[]{i}, 1);
        queue.closeAndJoin();
        assertEquals(200, received.size());
        for (int i = 0; i < 200; i++)
            assertEquals("PCM order changed at index " + i, i, (int) received.get(i));
    }

    @Test
    public void oversizedBlockIsRejectedWithoutBreakingShutdown() throws Exception {
        PcmChunkQueue queue = new PcmChunkQueue(2, 2, (samples, count) -> {});
        queue.start();
        try {
            queue.submit(new float[]{1, 2, 3}, 3);
            fail("Expected oversized block rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("exceeds"));
        }
        queue.closeAndJoin();
    }

    @Test
    public void sinkFailureIsReportedAndShutdownCompletes() throws Exception {
        PcmChunkQueue queue = new PcmChunkQueue(2, 4,
                (samples, count) -> { throw new IllegalStateException("sink failed"); });
        queue.start();
        queue.submit(new float[]{1}, 1);
        try {
            queue.closeAndJoin();
            fail("Expected sink failure");
        } catch (IllegalStateException expected) {
            assertEquals("sink failed", expected.getMessage());
        }
    }

    @Test
    public void exposesQueuePressureAndDeliveryCounters() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        PcmChunkQueue queue = new PcmChunkQueue(2, 1, (samples, count) -> {
            try { Thread.sleep(2); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
            delivered.addAndGet(count);
        });
        queue.start();
        for (int i = 0; i < 80; i++) queue.submit(new float[]{i}, 1);
        queue.closeAndJoin();

        assertEquals(80, delivered.get());
        assertEquals(80L, queue.submittedBlocks());
        assertEquals(80L, queue.consumedBlocks());
        assertTrue(queue.maxReadyDepth() >= 1);
        assertTrue(queue.maxReadyDepth() <= 2);
        assertTrue(queue.producerWaitMillis() >= 0L);
    }

    @Test
    public void interruptedShutdownStillSendsEndMarkerAndJoins() throws Exception {
        CountDownLatch sinkEntered = new CountDownLatch(1);
        CountDownLatch releaseSink = new CountDownLatch(1);
        AtomicInteger consumed = new AtomicInteger();
        PcmChunkQueue queue = new PcmChunkQueue(2, 4, (samples, count) -> {
            sinkEntered.countDown();
            if (!releaseSink.await(3, TimeUnit.SECONDS))
                throw new AssertionError("test did not release sink");
            consumed.addAndGet(count);
        });
        queue.start();
        queue.submit(new float[]{1}, 1);
        assertTrue("consumer did not enter sink",
                sinkEntered.await(2, TimeUnit.SECONDS));

        CountDownLatch closeStarted = new CountDownLatch(1);
        AtomicInteger closeResult = new AtomicInteger();
        Thread closer = new Thread(() -> {
            closeStarted.countDown();
            try {
                queue.closeAndJoin();
            } catch (Exception e) {
                closeResult.set(1);
            }
        }, "TinyASR-test-closer");
        closer.start();
        assertTrue(closeStarted.await(1, TimeUnit.SECONDS));
        Thread.sleep(100);
        closer.interrupt();
        releaseSink.countDown();

        closer.join(3000);
        assertFalse("closeAndJoin remained blocked", closer.isAlive());
        assertEquals("closeAndJoin unexpectedly failed", 0, closeResult.get());
        assertEquals("not all accepted PCM blocks were consumed", 1, consumed.get());
    }
}
