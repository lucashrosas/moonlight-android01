package com.limelight.binding.video;

import android.content.Context;
import android.os.Build;

import com.limelight.LimeLog;
import com.limelight.nvstream.jni.MoonBridge;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Sunshine01 lab extension: per-frame latency timeline on the client.
 *
 * Writes one folder per stream under getExternalFilesDir(null)/latency_logs:
 *   session.json         stream settings, device and the host session id (from clock sync)
 *   client_frames.csv    one row per frame, all times in the native clock (LiGetMicroseconds)
 *   client_events.jsonl  clock-sync samples, input packets sent, overflow notices
 *
 * The hot paths (decoder input, decoder output, frame rendered) only store a few longs.
 * File I/O, clock sync and the 10 second logcat summary run on a background thread.
 * Join the files with the host log using tools/latency/join_logs.py in the Sunshine01 repo.
 */
public class LatencyTimeline {
    private static final String TAG_DIR = "latency_logs";
    private static final int KEEP_SESSIONS = 20;
    private static final long WRITER_INTERVAL_MS = 250;
    private static final long SUMMARY_INTERVAL_MS = 10_000;
    private static final long FAST_SYNC_INTERVAL_MS = 200;
    private static final long SYNC_INTERVAL_MS = 1000;
    private static final int FAST_SYNC_COUNT = 20;
    private static final long ROW_TIMEOUT_US = 1_000_000; // write a row 1 s after decode submit at the latest

    private static final String CSV_HEADER = "frame,type,host_latency_ms,c_first_packet_us,c_complete_us," +
            "c_decode_submit_us,c_decode_end_us,c_render_us,reassembly_ms,queue_ms,decode_ms,render_wait_ms," +
            "first_packet_to_render_ms,rendered";

    private static final class FrameRecord {
        final int frame;
        final int type;
        final int hostLatencyTenthMs;
        final long firstPacketUs;
        final long completeUs;
        final long submitUs;
        volatile long decodeEndUs;
        volatile long renderUs;

        FrameRecord(int frame, int type, int hostLatencyTenthMs, long firstPacketUs, long completeUs, long submitUs) {
            this.frame = frame;
            this.type = type;
            this.hostLatencyTenthMs = hostLatencyTenthMs;
            this.firstPacketUs = firstPacketUs;
            this.completeUs = completeUs;
            this.submitUs = submitUs;
        }
    }

    private final Context context;
    private final JSONObject sessionInfo;
    private final ConcurrentHashMap<Long, FrameRecord> byPts = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<FrameRecord> pending = new ConcurrentLinkedQueue<>();
    private final float frameRate;

    private volatile boolean running;
    private volatile long monotonicToNativeOffsetUs;
    private Thread writerThread;
    private File folder;
    private BufferedWriter framesWriter;
    private BufferedWriter eventsWriter;
    private String hostSessionId;

    // Summary window (writer thread only)
    private final List<Double> winReassembly = new ArrayList<>();
    private final List<Double> winDecode = new ArrayList<>();
    private final List<Double> winRenderWait = new ArrayList<>();
    private final List<Double> winTotal = new ArrayList<>();
    private int winFrames;
    private int winRendered;
    private int winStutters;
    private long lastRenderUs;
    private long framesWritten;
    private long eventsWritten;
    private long timeSyncSamples;

    /**
     * @param context    any context, used for the app's external files folder
     * @param frameRate  stream frame rate, used to count stutters
     * @param sessionInfo stream settings to write in session.json (copied)
     */
    public LatencyTimeline(Context context, float frameRate, JSONObject sessionInfo) {
        this.context = context.getApplicationContext();
        this.frameRate = frameRate > 0 ? frameRate : 60;
        JSONObject copy;
        try {
            copy = new JSONObject(sessionInfo.toString());
        } catch (JSONException e) {
            copy = new JSONObject();
        }
        this.sessionInfo = copy;
    }

    /** Opens the files and turns the native timeline on. Call before the connection starts. */
    public synchronized boolean start() {
        if (running) {
            return true;
        }
        File base = context.getExternalFilesDir(null);
        if (base == null) {
            LimeLog.warning("Latency log: external files folder is not available, logging stays off");
            return false;
        }
        File root = new File(base, TAG_DIR);
        String name = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + "_client";
        folder = new File(root, name);
        if (!folder.mkdirs() && !folder.isDirectory()) {
            LimeLog.warning("Latency log: could not create " + folder);
            return false;
        }
        pruneOldSessions(root);

        try {
            framesWriter = openWriter(new File(folder, "client_frames.csv"));
            eventsWriter = openWriter(new File(folder, "client_events.jsonl"));
            framesWriter.write(CSV_HEADER);
            framesWriter.write('\n');
            writeSessionJson();
        } catch (IOException e) {
            LimeLog.warning("Latency log: could not open files in " + folder + ": " + e);
            closeQuietly();
            return false;
        }

        refreshClockOffset();
        MoonBridge.ss01SetTimelineEnabled(true);
        running = true;
        writerThread = new Thread(this::writerLoop, "LatencyTimeline");
        writerThread.setPriority(Thread.MIN_PRIORITY);
        writerThread.start();
        LimeLog.info("Latency log: writing to " + folder.getAbsolutePath());
        return true;
    }

    /** Flushes what is left, closes the files and turns the native timeline off. */
    public void stop() {
        Thread thread;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            thread = writerThread;
            writerThread = null;
        }
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        MoonBridge.ss01SetTimelineEnabled(false);
    }

    /** Called right after a frame's picture data was queued to the decoder. */
    public void onFrameQueued(int frameNumber, int frameType, char hostLatencyTenthMs,
                              long receiveTimeUs, long enqueueTimeUs, long ptsUs) {
        if (!running) {
            return;
        }
        FrameRecord record = new FrameRecord(frameNumber, frameType, hostLatencyTenthMs,
                receiveTimeUs, enqueueTimeUs, MoonBridge.ss01GetMicroseconds());
        byPts.put(ptsUs, record);
        pending.add(record);
    }

    /** Called when the decoder hands back an output buffer. */
    public void onFrameDecoded(long ptsUs) {
        if (!running) {
            return;
        }
        FrameRecord record = byPts.get(ptsUs);
        if (record != null && record.decodeEndUs == 0) {
            record.decodeEndUs = MoonBridge.ss01GetMicroseconds();
        }
    }

    /** Called from MediaCodec's OnFrameRenderedListener (renderTimeNanos is System.nanoTime based). */
    public void onFrameRendered(long ptsUs, long renderTimeNanos) {
        if (!running) {
            return;
        }
        FrameRecord record = byPts.get(ptsUs);
        if (record != null) {
            record.renderUs = renderTimeNanos / 1000 + monotonicToNativeOffsetUs;
        }
    }

    private void writerLoop() {
        long nextSync = 0;
        long syncsSent = 0;
        long nextSummary = System.currentTimeMillis() + SUMMARY_INTERVAL_MS;
        long nextOffset = 0;
        try {
            while (running) {
                long nowMs = System.currentTimeMillis();
                if (nowMs >= nextOffset) {
                    refreshClockOffset();
                    nextOffset = nowMs + 1000;
                }
                if (nowMs >= nextSync) {
                    if (MoonBridge.ss01SendTimeSync()) {
                        syncsSent++;
                    }
                    nextSync = nowMs + (syncsSent < FAST_SYNC_COUNT ? FAST_SYNC_INTERVAL_MS : SYNC_INTERVAL_MS);
                }
                drainNativeEvents();
                writeReadyFrames(false);
                if (nowMs >= nextSummary) {
                    logSummary();
                    nextSummary = nowMs + SUMMARY_INTERVAL_MS;
                }
                flushQuietly();
                try {
                    Thread.sleep(syncsSent < FAST_SYNC_COUNT ? FAST_SYNC_INTERVAL_MS : WRITER_INTERVAL_MS);
                } catch (InterruptedException e) {
                    break;
                }
            }
        } catch (IOException e) {
            LimeLog.warning("Latency log: write failed, logging stops: " + e);
        } finally {
            try {
                drainNativeEvents();
                writeReadyFrames(true);
                logSummary();
                eventsWriter.write("{\"t_us\":" + MoonBridge.ss01GetMicroseconds() +
                        ",\"type\":\"closed\",\"frames\":" + framesWritten + ",\"events\":" + eventsWritten +
                        ",\"time_sync_samples\":" + timeSyncSamples + "}\n");
            } catch (IOException ignored) {
            }
            closeQuietly();
            LimeLog.info("Latency log: closed " + folder + " (" + framesWritten + " frames, " +
                    eventsWritten + " events, " + timeSyncSamples + " clock-sync samples)");
        }
    }

    private void refreshClockOffset() {
        // Take the tightest of a few back-to-back samples of both clocks
        long best = Long.MAX_VALUE;
        long bestOffset = monotonicToNativeOffsetUs;
        for (int i = 0; i < 3; i++) {
            long before = System.nanoTime();
            long nativeUs = MoonBridge.ss01GetMicroseconds();
            long after = System.nanoTime();
            long span = after - before;
            if (span < best) {
                best = span;
                bestOffset = nativeUs - (before + span / 2) / 1000;
            }
        }
        monotonicToNativeOffsetUs = bestOffset;
    }

    private void drainNativeEvents() throws IOException {
        String lines;
        while ((lines = MoonBridge.ss01PollTimelineEvents()) != null) {
            eventsWriter.write(lines);
            for (String line : lines.split("\n")) {
                if (line.isEmpty()) {
                    continue;
                }
                eventsWritten++;
                if (line.contains("\"type\":\"time_sync\"")) {
                    timeSyncSamples++;
                    if (hostSessionId == null) {
                        captureHostSessionId(line);
                    }
                }
            }
        }
    }

    private void captureHostSessionId(String line) {
        try {
            String id = new JSONObject(line).optString("host_session_id", "");
            if (!id.isEmpty()) {
                hostSessionId = id;
                sessionInfo.put("host_session_id", id);
                writeSessionJson();
                LimeLog.info("Latency log: host session " + id + ", clock sync working");
            }
        } catch (JSONException | IOException e) {
            LimeLog.warning("Latency log: could not read clock-sync reply: " + e);
        }
    }

    private void writeReadyFrames(boolean all) throws IOException {
        long now = MoonBridge.ss01GetMicroseconds();
        FrameRecord r;
        while ((r = pending.peek()) != null) {
            boolean ready = all || r.renderUs != 0 || now - r.submitUs > ROW_TIMEOUT_US;
            if (!ready) {
                break; // rows go out in order
            }
            pending.poll();
            writeRow(r);
        }
        if (pending.isEmpty()) {
            byPts.clear();
        } else if (byPts.size() > 2048) {
            // Keep the PTS map from growing if the decoder drops frames we never hear about again
            FrameRecord oldest = pending.peek();
            byPts.values().removeIf(rec -> oldest != null && rec.submitUs < oldest.submitUs);
        }
    }

    private void writeRow(FrameRecord r) throws IOException {
        StringBuilder sb = new StringBuilder(160);
        sb.append(r.frame).append(',')
                .append(frameTypeName(r.type)).append(',')
                .append(String.format(Locale.US, "%.1f", r.hostLatencyTenthMs / 10.0)).append(',')
                .append(r.firstPacketUs).append(',')
                .append(r.completeUs).append(',')
                .append(r.submitUs).append(',')
                .append(r.decodeEndUs == 0 ? "" : Long.toString(r.decodeEndUs)).append(',')
                .append(r.renderUs == 0 ? "" : Long.toString(r.renderUs)).append(',');
        appendMs(sb, r.firstPacketUs, r.completeUs, winReassembly);
        appendMs(sb, r.completeUs, r.submitUs, null);
        appendMs(sb, r.submitUs, r.decodeEndUs, winDecode);
        appendMs(sb, r.decodeEndUs, r.renderUs, winRenderWait);
        appendMs(sb, r.firstPacketUs, r.renderUs, winTotal);
        sb.append(r.renderUs != 0 ? '1' : '0').append('\n');
        framesWriter.write(sb.toString());
        framesWritten++;

        winFrames++;
        if (r.renderUs != 0) {
            winRendered++;
            if (lastRenderUs != 0 && (r.renderUs - lastRenderUs) > 1.5 * 1_000_000 / frameRate) {
                winStutters++;
            }
            lastRenderUs = r.renderUs;
        }
    }

    private static void appendMs(StringBuilder sb, long start, long end, List<Double> window) {
        if (start != 0 && end != 0) {
            double ms = (end - start) / 1000.0;
            sb.append(String.format(Locale.US, "%.3f", ms));
            if (window != null && ms >= 0 && ms < 1000) {
                window.add(ms);
            }
        }
        sb.append(',');
    }

    private void logSummary() {
        if (winFrames == 0) {
            return;
        }
        LimeLog.info(String.format(Locale.US,
                "Latency log: %d frames (%d rendered, %d stutters) | reassembly %s | decode %s | wait to show %s | first packet to screen %s",
                winFrames, winRendered, winStutters, stats(winReassembly), stats(winDecode),
                stats(winRenderWait), stats(winTotal)));
        winFrames = winRendered = winStutters = 0;
        winReassembly.clear();
        winDecode.clear();
        winRenderWait.clear();
        winTotal.clear();
    }

    static String stats(List<Double> values) {
        if (values.isEmpty()) {
            return "-";
        }
        Double[] sorted = values.toArray(new Double[0]);
        Arrays.sort(sorted);
        return String.format(Locale.US, "p50 %.1f p95 %.1f max %.1f ms",
                percentile(sorted, 50), percentile(sorted, 95), sorted[sorted.length - 1]);
    }

    /** Nearest-rank percentile of a sorted array (same rule as the host and join_logs.py). */
    static double percentile(Double[] sorted, double p) {
        int rank = (int) Math.ceil(p / 100.0 * sorted.length);
        rank = Math.max(1, Math.min(rank, sorted.length));
        return sorted[rank - 1];
    }

    static String frameTypeName(int type) {
        return type == MoonBridge.FRAME_TYPE_IDR ? "I" : "P";
    }

    private void writeSessionJson() throws IOException {
        try {
            sessionInfo.put("schema", 1);
            sessionInfo.put("side", "client");
            sessionInfo.put("clock", "LiGetMicroseconds (CLOCK_MONOTONIC_RAW since stream start)");
            sessionInfo.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            sessionInfo.put("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
            sessionInfo.put("started_local", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date()));
        } catch (JSONException e) {
            throw new IOException(e);
        }
        File tmp = new File(folder, "session.json.tmp");
        try (BufferedWriter w = openWriter(tmp)) {
            w.write(sessionInfo.toString(2));
            w.write('\n');
        } catch (JSONException e) {
            throw new IOException(e);
        }
        File target = new File(folder, "session.json");
        if (!tmp.renameTo(target)) {
            throw new IOException("could not rename " + tmp + " to " + target);
        }
    }

    private static BufferedWriter openWriter(File file) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8), 64 * 1024);
    }

    private void flushQuietly() {
        try {
            if (framesWriter != null) framesWriter.flush();
            if (eventsWriter != null) eventsWriter.flush();
        } catch (IOException e) {
            LimeLog.warning("Latency log: flush failed: " + e);
        }
    }

    private void closeQuietly() {
        try {
            if (framesWriter != null) framesWriter.close();
        } catch (IOException ignored) {
        }
        try {
            if (eventsWriter != null) eventsWriter.close();
        } catch (IOException ignored) {
        }
        framesWriter = null;
        eventsWriter = null;
    }

    /** Keeps the newest KEEP_SESSIONS folders. */
    static void pruneOldSessions(File root) {
        File[] dirs = root.listFiles(File::isDirectory);
        if (dirs == null || dirs.length <= KEEP_SESSIONS) {
            return;
        }
        List<File> list = new ArrayList<>(Arrays.asList(dirs));
        Collections.sort(list, (a, b) -> a.getName().compareTo(b.getName()));
        for (int i = 0; i < list.size() - KEEP_SESSIONS; i++) {
            deleteRecursively(list.get(i));
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (!file.delete()) {
            LimeLog.warning("Latency log: could not delete old " + file);
        }
    }
}
