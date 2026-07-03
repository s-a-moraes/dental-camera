package com.ortoviva.camera.dental.camera;

import com.ortoviva.camera.dental.util.ThrottledLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Saves JPEG frames to disk on a background thread so the USB spin loop is never
 * stalled by file I/O. A bounded queue drops the oldest pending save if the
 * writer falls behind (e.g. slow disk under a burst of button presses) rather
 * than blocking the producer.
 *
 * <p>Files are written as {@code <cameraName>_yyyyMMdd-HHmmss_SSS.jpg} under the
 * configured output directory (created on first save if absent). No third-party
 * dependencies.</p>
 */
public final class FrameSaver implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(FrameSaver.class.getName());
    private static final ThrottledLogger THROTTLE = ThrottledLogger.instance();
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss_SSS");
    private static final int QUEUE_CAPACITY = 8;

    private volatile Path outputDir;
    private final ExecutorService executor;
    private final LinkedBlockingQueue<Job> queue;

    public FrameSaver(Path outputDir) {
        this.outputDir = outputDir;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "frame-saver");
            t.setDaemon(true);
            return t;
        });
        this.queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
        this.executor.submit(this::runLoop);
    }

    /** Change the output directory. Subsequent saves go to this dir. */
    public void setOutputDir(Path dir) {
        this.outputDir = dir;
    }

    /** Submit a JPEG (already validated) for save. Never blocks the caller. */
    public void save(byte[] jpeg, String cameraName) {
        String filename = cameraName + "_" + LocalDateTime.now().format(TS) + ".jpg";
        Job job = new Job(jpeg, outputDir.resolve(filename));
        while (!queue.offer(job)) {
            // Queue full: drop the oldest pending save to make room.
            Job dropped = queue.poll();
            if (dropped != null) {
                THROTTLE.warn("saver-drop", 5.0,
                        "Frame save queue full; dropped %s", dropped.path.getFileName());
            }
        }
    }

    private void runLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Job job = queue.take();
                try {
                    Path parent = job.path.getParent();
                    if (parent != null) Files.createDirectories(parent);
                    Files.write(job.path, job.jpeg);
                    LOG.info("Saved frame -> " + job.path);
                } catch (IOException e) {
                    LOG.log(Level.WARNING, "Failed to write " + job.path + ": " + e.getMessage(), e);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private record Job(byte[] jpeg, Path path) { }

    @Override
    public void close() {
        executor.shutdownNow();
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
