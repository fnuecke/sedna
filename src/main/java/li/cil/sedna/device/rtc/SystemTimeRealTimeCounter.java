package li.cil.sedna.device.rtc;

import li.cil.sedna.api.device.rtc.RealTimeCounter;

public final class SystemTimeRealTimeCounter implements RealTimeCounter {
    private static final int NANOSECONDS_PER_SECOND = 1_000_000_000;
    private static final int FREQUENCY = 10_000_000;
    private static final int NANOSECONDS_PER_TICK = NANOSECONDS_PER_SECOND / FREQUENCY;

    private static final SystemTimeRealTimeCounter INSTANCE = new SystemTimeRealTimeCounter();

    // Anchored to the wall clock once and advanced by the monotonic clock from there, because guests
    // assume mtime never goes backwards.
    private final long startTicks;
    private final long startNanos;

    private SystemTimeRealTimeCounter() {
        startTicks = System.currentTimeMillis() * (FREQUENCY / 1000);
        startNanos = System.nanoTime();
    }

    public static RealTimeCounter get() {
        return INSTANCE;
    }

    @Override
    public long getTime() {
        return startTicks + (System.nanoTime() - startNanos) / NANOSECONDS_PER_TICK;
    }

    @Override
    public int getFrequency() {
        return FREQUENCY;
    }
}
