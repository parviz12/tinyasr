package app.tinyasr;

import org.junit.Test;
import static org.junit.Assert.*;

public class StreamingPcmResamplerTest {
    @Test
    public void convertsOneSecondAtCommonRatesToSixteenKhz() {
        int[] rates = {8000, 16000, 44100, 48000, 96000, 192000};
        for (int rate : rates) {
            StreamingPcmResampler resampler = new StreamingPcmResampler(rate, 16000);
            float[] out = new float[2];
            long produced = 0;
            for (int i = 0; i < rate; i++) produced += resampler.process(0.1f, out);
            assertEquals("Unexpected output sample count at " + rate,
                    16000L, produced);
        }
    }

    @Test
    public void preservesPhaseAcrossInputBufferBoundaries() {
        int rate = 44100;
        float[] input = new float[rate + 137];
        for (int i = 0; i < input.length; i++)
            input[i] = (float) Math.sin(2.0 * Math.PI * 440.0 * i / rate);

        StreamingPcmResampler whole = new StreamingPcmResampler(rate, 16000);
        StreamingPcmResampler split = new StreamingPcmResampler(rate, 16000);
        float[] scratchA = new float[2];
        float[] scratchB = new float[2];
        float[] a = new float[input.length * 2];
        float[] b = new float[input.length * 2];
        int countA = 0, countB = 0;

        for (float sample : input) {
            int n = whole.process(sample, scratchA);
            for (int j = 0; j < n; j++) a[countA++] = scratchA[j];
        }
        for (int base = 0; base < input.length; base += 997) {
            int end = Math.min(input.length, base + 997);
            for (int i = base; i < end; i++) {
                int n = split.process(input[i], scratchB);
                for (int j = 0; j < n; j++) b[countB++] = scratchB[j];
            }
        }
        assertEquals(countA, countB);
        for (int i = 0; i < countA; i++)
            assertEquals("Output changed at sample " + i, a[i], b[i], 0f);
    }

    @Test
    public void rejectsOutputBufferTooSmallForUpsampling() {
        StreamingPcmResampler resampler = new StreamingPcmResampler(8000, 16000);
        try {
            resampler.process(0.25f, new float[1]);
            fail("Expected insufficient output buffer exception");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("too small"));
        }
    }
}
