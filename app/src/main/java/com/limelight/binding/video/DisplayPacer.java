package com.limelight.binding.video;

import java.util.Arrays;

/**
 * Sunshine01 lab extension: measures this screen so a Sunshine01 host can capture in step with it.
 *
 * <p>A 60 fps stream against a screen that really refreshes at, say, 59.87 Hz drifts slowly in and
 * out of phase. While decoded frames finish close to the moment the screen takes its next frame,
 * small timing changes leave one refresh with no new frame (the old one is shown twice) and the
 * next with two (one is thrown away). On a Galaxy A50 that showed up as bursts of dropped and
 * repeated frames every ~8 seconds.</p>
 *
 * <p>This class learns the real refresh period and grid from the on-screen timestamps that
 * MediaCodec reports, and for each decoded frame how long before the next refresh it finished
 * decoding (the "lead"). Every ~0.5 s it hands a report to a {@link Sender}; the host then
 * captures once per refresh and moves its capture times until the lead sits at its target.</p>
 *
 * <p>All times are System.nanoTime() (CLOCK_MONOTONIC), the clock of MediaCodec's render
 * timestamps. This class has no Android dependencies so it can be tested on a plain JVM.
 * Methods are synchronized: the decoder thread, the render callback and the report thread call in.</p>
 */
public class DisplayPacer {
    /** Receives the reports (the app sends them to the host). */
    public interface Sender {
        /** @return true when the report went out. */
        boolean send(Report report);
    }

    /** Receives log lines (the app forwards them to LimeLog). */
    public interface Logger {
        void log(String message);
    }

    /** One report, as it goes to the host. */
    public static final class Report {
        public long displayPeriodNs;
        public long tickPeriodNs;
        public int framesPerRefresh;
        public int leadMedianUs;
        public int leadSpreadUs;
        public int samples;
        public int framesDecoded;
        public int framesRendered;

        @Override
        public String toString() {
            return String.format(java.util.Locale.ROOT,
                    "screen %.3f Hz (%d ns), capture every %d ns (%d per refresh), lead %d us (spread %d) over %d frames, rendered %d of %d decoded",
                    1e9 / displayPeriodNs, displayPeriodNs, tickPeriodNs, framesPerRefresh, leadMedianUs, leadSpreadUs,
                    samples, framesRendered, framesDecoded);
        }
    }

    public static final long REPORT_INTERVAL_NS = 500_000_000L;
    static final int PERIOD_WINDOW = 300;         // refresh intervals kept for the period estimate
    static final int MIN_PERIOD_REFRESHES = 30;   // refreshes needed before the first report
    static final int MAX_LEAD_SAMPLES = 30;       // newest frames used for one report
    static final int MIN_LEAD_SAMPLES = 8;
    static final long STALE_RENDER_NS = 1_000_000_000L; // no on-screen timestamps for this long: don't report
    static final long SUMMARY_INTERVAL_NS = 10_000_000_000L;

    private final float streamFps;
    private final Sender sender;
    private final Logger logger;

    // Period estimate from consecutive on-screen timestamps: sum of intervals / sum of refresh counts
    private double periodNs;
    private final long[] intervalNs = new long[PERIOD_WINDOW];
    private final int[] intervalRefreshes = new int[PERIOD_WINDOW];
    private int intervalHead;
    private int intervalCount;
    private long sumIntervalNs;
    private long sumRefreshes;
    private long lastRenderNs = -1;
    private long renderCallbacks;

    // Leads of the newest decoded frames (ns), ring buffer
    private final double[] leads = new double[MAX_LEAD_SAMPLES];
    private int leadHead;
    private int leadCount;

    private int decodedSinceReport;
    private int renderedSinceReport;
    private long lastReportNs = -1;
    private long lastSummaryNs = -1;
    private int reportsSent;
    private int reportsFailed;
    private Report lastReport;
    private String lastSkipReason;

    /**
     * @param streamFps frame rate of the stream
     * @param nominalDisplayHz refresh rate Android reports for the screen (a first guess only)
     */
    public DisplayPacer(float streamFps, float nominalDisplayHz, Sender sender, Logger logger) {
        this.streamFps = streamFps;
        this.periodNs = 1e9 / (nominalDisplayHz > 1 ? nominalDisplayHz : 60);
        this.sender = sender;
        this.logger = logger;
    }

    /** A frame came out of the decoder at {@code decodeEndNs}. */
    public synchronized void onFrameDecoded(long decodeEndNs) {
        decodedSinceReport++;
        if (lastRenderNs < 0 || intervalCount < MIN_PERIOD_REFRESHES) {
            return;
        }
        int perRefresh = framesPerRefresh();
        if (perRefresh <= 0) {
            return;
        }
        double tick = periodNs / perRefresh;
        double sinceGrid = floorMod(decodeEndNs - lastRenderNs, tick);
        leads[leadHead] = tick - sinceGrid;
        leadHead = (leadHead + 1) % MAX_LEAD_SAMPLES;
        if (leadCount < MAX_LEAD_SAMPLES) {
            leadCount++;
        }
    }

    /** MediaCodec says a frame reached the screen at {@code renderTimeNs}. */
    public synchronized void onFrameRendered(long renderTimeNs) {
        renderedSinceReport++;
        renderCallbacks++;
        if (lastRenderNs >= 0) {
            long d = renderTimeNs - lastRenderNs;
            if (d <= 0) {
                return; // out of order or duplicate; keep the newer anchor
            }
            long n = Math.round(d / periodNs);
            // Keep only intervals that sit on the refresh grid (1 to 8 refreshes apart)
            if (n >= 1 && n <= 8 && Math.abs(d - n * periodNs) < periodNs * 0.25) {
                if (intervalCount == PERIOD_WINDOW) {
                    sumIntervalNs -= intervalNs[intervalHead];
                    sumRefreshes -= intervalRefreshes[intervalHead];
                }
                else {
                    intervalCount++;
                }
                intervalNs[intervalHead] = d;
                intervalRefreshes[intervalHead] = (int) n;
                intervalHead = (intervalHead + 1) % PERIOD_WINDOW;
                sumIntervalNs += d;
                sumRefreshes += n;
                if (intervalCount >= MIN_PERIOD_REFRESHES) {
                    periodNs = (double) sumIntervalNs / sumRefreshes;
                }
            }
        }
        lastRenderNs = renderTimeNs;
    }

    /**
     * Sends a report when one is due. Call it regularly (every 50-100 ms) from a background thread.
     *
     * @return the report that was handed to the sender, or null
     */
    public Report poll(long nowNs) {
        Report report;
        synchronized (this) {
            if (lastReportNs >= 0 && nowNs - lastReportNs < REPORT_INTERVAL_NS) {
                return null;
            }
            report = buildReport(nowNs);
            lastReportNs = nowNs;
            decodedSinceReport = 0;
            renderedSinceReport = 0;
            leadCount = 0;
        }
        if (report == null) {
            return null;
        }
        // Send outside the lock: it goes through JNI and the network code
        boolean ok = sender.send(report);
        String summary = null;
        synchronized (this) {
            if (ok) {
                reportsSent++;
            }
            else {
                reportsFailed++;
            }
            lastReport = report;
            if (lastSummaryNs < 0 || nowNs - lastSummaryNs >= SUMMARY_INTERVAL_NS) {
                lastSummaryNs = nowNs;
                summary = "Sunshine01 display pacing: " + report + "; reports sent " + reportsSent +
                        (reportsFailed > 0 ? ", failed " + reportsFailed : "");
            }
        }
        if (summary != null && logger != null) {
            logger.log(summary);
        }
        return report;
    }

    /** Last report sent, or null. */
    public synchronized Report getLastReport() {
        return lastReport;
    }

    /** Measured refresh period of the screen, in ns. */
    public synchronized double getPeriodNs() {
        return periodNs;
    }

    private Report buildReport(long nowNs) {
        // kind is what changed; skip is the human text (its numbers may change every time)
        String kind = null;
        String skip = null;
        int perRefresh = framesPerRefresh();
        if (intervalCount < MIN_PERIOD_REFRESHES) {
            kind = "warmup";
            skip = "waiting for on-screen timestamps (" + intervalCount + " so far)";
        }
        else if (nowNs - lastRenderNs > STALE_RENDER_NS) {
            kind = "stale";
            skip = "no on-screen timestamps in the last second";
        }
        else if (perRefresh <= 0) {
            kind = "ratio";
            skip = String.format(java.util.Locale.ROOT, "stream %.2f fps is not a whole multiple of the screen's %.3f Hz",
                    streamFps, 1e9 / periodNs);
        }
        else if (leadCount < MIN_LEAD_SAMPLES) {
            kind = "samples";
            skip = "only " + leadCount + " frames decoded";
        }
        if (kind != null) {
            if (logger != null && !kind.equals(lastSkipReason)) {
                logger.log("Sunshine01 display pacing: not reporting, " + skip);
            }
            lastSkipReason = kind;
            return null;
        }
        lastSkipReason = null;

        double tick = periodNs / perRefresh;
        double[] values = Arrays.copyOf(leads, leadCount);
        double[] unwrapped = unwrapAroundCircularMean(values, tick);
        Arrays.sort(unwrapped);
        double median = unwrapped[unwrapped.length / 2];
        double p10 = unwrapped[(int) Math.floor(0.1 * (unwrapped.length - 1))];
        double p90 = unwrapped[(int) Math.ceil(0.9 * (unwrapped.length - 1))];
        // Back into (0, tick]
        median = tick - floorMod(tick - median, tick);

        Report r = new Report();
        r.displayPeriodNs = Math.round(periodNs);
        r.tickPeriodNs = Math.round(tick);
        r.framesPerRefresh = perRefresh;
        r.leadMedianUs = (int) Math.round(median / 1000.0);
        r.leadSpreadUs = (int) Math.round((p90 - p10) / 1000.0);
        r.samples = leadCount;
        r.framesDecoded = Math.min(decodedSinceReport, 65535);
        r.framesRendered = Math.min(renderedSinceReport, 65535);
        return r;
    }

    /** Frames the stream sends per screen refresh (1 for 60 on 60, 2 for 120 on 60), or 0 if not whole. */
    int framesPerRefresh() {
        double ratio = streamFps * periodNs / 1e9;
        long n = Math.round(ratio);
        if (n < 1 || Math.abs(ratio - n) > 0.05 * n) {
            return 0;
        }
        return (int) n;
    }

    static double floorMod(double value, double period) {
        double r = value % period;
        return r < 0 ? r + period : r;
    }

    /**
     * Puts values that live on a circle of length {@code period} next to their circular mean, so a
     * cluster that straddles 0/period still has a meaningful median and spread.
     */
    static double[] unwrapAroundCircularMean(double[] values, double period) {
        double c = 0, s = 0;
        for (double v : values) {
            double a = 2 * Math.PI * v / period;
            c += Math.cos(a);
            s += Math.sin(a);
        }
        double mean = floorMod(Math.atan2(s, c) / (2 * Math.PI) * period, period);
        double[] out = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            double diff = floorMod(values[i] - mean + period / 2, period) - period / 2;
            out[i] = mean + diff;
        }
        return out;
    }
}
