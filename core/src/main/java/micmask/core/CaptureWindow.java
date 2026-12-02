package micmask.core;

import java.util.Arrays;

/** Recorder-thread history. Each snapshot belongs to one asynchronous inference job. */
public final class CaptureWindow {
    private final float[] history;
    private int next;

    public CaptureWindow(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("empty capture window");
        history = new float[capacity];
    }

    public void clear() {
        Arrays.fill(history, 0f);
        next = 0;
    }

    public void append(short[] pcm, int offset, int count) {
        while (count > 0) {
            int n = Math.min(count, history.length - next);
            for (int i = 0; i < n; i++) history[next + i] = pcm[offset + i] / 32768f;
            offset += n;
            count -= n;
            next += n;
            if (next == history.length) next = 0;
        }
    }

    public float[] snapshot() {
        float[] window = new float[history.length];
        int tail = history.length - next;
        System.arraycopy(history, next, window, 0, tail);
        System.arraycopy(history, 0, window, tail, next);
        return window;
    }
}
