package mcp.server.zap.addon;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import mcp.server.zap.addon.ScanCompletionTracker.Completion;

/**
 * Identity-bound handle to an accepted HTTP Spider, Client Spider, or Active Scan native scan object.
 * Re-verifies exact object identity and active controller provenance before every sample so
 * scan removal, controller reload, or numeric ID reuse never surfaces recycled-ID progress.
 */
interface NumericScanHandle {

    /** Only an exact active-scan binding supplies a report callback. */
    record Reportable(NumericScanHandle live, Consumer<ObservationSample> onCommittedFinish)
            implements NumericScanHandle {
        @Override
        public Snapshot poll() {
            return live.poll();
        }

        @Override
        public boolean requestStop() {
            return live.requestStop();
        }
    }

    record Snapshot(boolean valid, boolean stopped, int progressPercent, boolean confirmedCompleted) {
        static Snapshot invalid() {
            return new Snapshot(false, false, 0, false);
        }

        static Snapshot active(boolean stopped, int progressPercent) {
            return new Snapshot(true, stopped, progressPercent, false);
        }

        static Snapshot active(boolean stopped, int progressPercent, boolean confirmedCompleted) {
            return new Snapshot(true, stopped, progressPercent, stopped && confirmedCompleted);
        }
    }

    interface Binder {
        /** Capture the exact live native scan object for the accepted scanId, or return null to fail closed. */
        NumericScanHandle bind(String component, String nativeScanId);
    }

    /** Re-verify object/controller identity and read current native state; returns invalid() if replaced or missing. */
    Snapshot poll();

    /** Only handles that recheck the original live scan may issue a stop. */
    default boolean requestStop() {
        return false;
    }

    static NumericScanHandle httpSpider(BooleanSupplier stillBound, BooleanSupplier stopped, BooleanSupplier running,
                                        IntSupplier progress, Supplier<Completion> completion, BooleanSupplier stop) {
        return guarded(stillBound, stopped, running, stop, () -> {
            if (!stopped.getAsBoolean()) return Snapshot.active(false, progress.getAsInt());
            boolean stillRunning = running.getAsBoolean();
            int percent = progress.getAsInt();
            // A concurrent stop can invalidate a completion while the native flags are being read.
            if (!stillBound.getAsBoolean()) return Snapshot.invalid();
            Completion end = completion.get();
            // Spider 0.20.0 can finish synchronously inside startSpider() and then set
            // isRunning back to true. Only the bound early completion plus the stopped
            // flag and subsequent 100% prove this exit. They never prove success.
            boolean terminal = !stillRunning || (end == Completion.BEFORE_PROGRESS && percent == 100);
            return Snapshot.active(terminal, percent, end == Completion.COMPLETE);
        });
    }

    static NumericScanHandle crawl(BooleanSupplier stillBound, BooleanSupplier stopped, BooleanSupplier running,
                                    IntSupplier progress, BooleanSupplier completed, BooleanSupplier stop) {
        return guarded(stillBound, stopped, running, stop, () -> {
            // Client Spider sets stopped before its asynchronous shutdown has finished.
            boolean terminal = stopped.getAsBoolean() && !running.getAsBoolean();
            return Snapshot.active(terminal, progress.getAsInt(), terminal && completed.getAsBoolean());
        });
    }

    private static NumericScanHandle guarded(BooleanSupplier stillBound, BooleanSupplier stopped,
                                              BooleanSupplier running, BooleanSupplier stop, Supplier<Snapshot> sample) {
        return new NumericScanHandle() {
            @Override
            public Snapshot poll() {
                if (!stillBound.getAsBoolean()) {
                    return Snapshot.invalid();
                }
                return sample.get();
            }

            @Override
            public boolean requestStop() {
                return stillBound.getAsBoolean() && running.getAsBoolean() && !stopped.getAsBoolean()
                        && stop.getAsBoolean();
            }
        };
    }

    static NumericScanHandle activeScan(BooleanSupplier stillBound, BooleanSupplier finishedFlag,
                                        BooleanSupplier completionCallback, IntSupplier progress,
                                        BooleanSupplier uninterrupted, BooleanSupplier stop) {
        // ActiveScan reports FINISHED as soon as stop() sets its flag. Only scannerComplete()
        // supplies the finish time, after the normal worker shutdown path.
        return crawl(stillBound, finishedFlag, () -> !completionCallback.getAsBoolean(),
                progress, uninterrupted, stop);
    }

    static NumericScanHandle clientCrawl(BooleanSupplier stillBound, BooleanSupplier stopped,
                                         BooleanSupplier running, IntSupplier progress, Runnable stop) {
        return crawl(stillBound, stopped, running, progress, () -> false, () -> {
            // Delivery is all Client Spider can confirm. Natural shutdown may already own cleanup
            // even while isRunning() is true and isStopped() is still false.
            stop.run();
            return true;
        });
    }
}
