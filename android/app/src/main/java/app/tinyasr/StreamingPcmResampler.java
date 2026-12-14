package app.tinyasr;

/**
 * Streaming mono PCM resampler. A 64-tap Hamming-windowed sinc FIR suppresses
 * aliasing before downsampling. State is retained across MediaCodec output buffers.
 * The object is owned by one background worker thread.
 */
final class StreamingPcmResampler {
    private static final int TAPS = 64;
    private final int inputRate;
    private final int outputRate;
    private final float[] coefficients = new float[TAPS];
    private final float[] history = new float[TAPS];
    private int historyPos;
    private long phase;
    private float previousFiltered;

    StreamingPcmResampler(int inputRate, int outputRate) {
        if (inputRate < 8000 || inputRate > 192000 || outputRate <= 0)
            throw new IllegalArgumentException("Unsupported PCM sample rate: " + inputRate);
        this.inputRate = inputRate;
        this.outputRate = outputRate;
        buildLowPass();
    }

    /** Writes zero, one, or more output samples into out; returns the number written. */
    int process(float sample, float[] out) {
        history[historyPos] = sample;
        float filtered = 0f;
        int p = historyPos;
        for (int i = 0; i < TAPS; i++) {
            filtered += coefficients[i] * history[p];
            if (--p < 0) p = TAPS - 1;
        }
        if (++historyPos == TAPS) historyPos = 0;

        phase += outputRate;
        int produced = 0;
        while (phase >= inputRate) {
            phase -= inputRate;
            if (produced >= out.length) break;
            if (inputRate > outputRate) {
                out[produced++] = filtered;
            } else {
                // For common 8 kHz speech sources, interpolate the filtered signal
                // between adjacent input samples rather than dropping/duplicating frames.
                float fraction = 1f - (float) phase / outputRate;
                out[produced++] = previousFiltered + (filtered - previousFiltered) * fraction;
            }
        }
        previousFiltered = filtered;
        return produced;
    }

    private void buildLowPass() {
        double cutoff = 0.45 * Math.min(1.0, (double) outputRate / inputRate);
        double center = (TAPS - 1) * 0.5;
        double sum = 0.0;
        for (int i = 0; i < TAPS; i++) {
            double x = i - center;
            double sinc = x == 0.0 ? 2.0 * cutoff
                    : Math.sin(2.0 * Math.PI * cutoff * x) / (Math.PI * x);
            double window = 0.54 - 0.46 * Math.cos(2.0 * Math.PI * i / (TAPS - 1));
            coefficients[i] = (float) (sinc * window);
            sum += coefficients[i];
        }
        for (int i = 0; i < TAPS; i++) coefficients[i] /= (float) sum;
    }
}
