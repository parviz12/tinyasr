package app.tinyasr;

import org.junit.Test;
import static org.junit.Assert.*;

public class NativeBatchGateTest {
    @Test
    public void stopInvalidatesCurrentAndQueuedTokens() {
        NativeBatchGate gate = new NativeBatchGate();
        long token = gate.beginBatch();
        assertTrue(gate.isCurrent(token));
        gate.stop();
        assertFalse(gate.isCurrent(token));
    }

    @Test
    public void newBatchDoesNotReviveStaleTasks() {
        NativeBatchGate gate = new NativeBatchGate();
        long first = gate.beginBatch();
        gate.stop();
        long second = gate.beginBatch();
        assertNotEquals(first, second);
        assertFalse(gate.isCurrent(first));
        assertTrue(gate.isCurrent(second));
    }
}
