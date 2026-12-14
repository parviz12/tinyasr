package app.tinyasr;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class PcmChunkQueueTest {
    @Test
    public void drainsEveryAcceptedBlockInOrder() throws Exception {
        AtomicInteger sum = new AtomicInteger();
        PcmChunkQueue queue = new PcmChunkQueue(2, 4,
                (samples, count) -> {
                    for (int i = 0; i < count; i++) sum.addAndGet((int) samples[i]);
                });
        queue.start();
        queue.submit(new float[]{1, 2, 3}, 3);
        queue.submit(new float[]{4, 5}, 2);
        queue.closeAndJoin();
        assertEquals(15, sum.get());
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
        queue.submit(new float[]{2}, 1);
        queue.submit(new float[]{3}, 1);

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
        assertEquals("not all accepted PCM blocks were consumed", 3, consumed.get());
    }
}
