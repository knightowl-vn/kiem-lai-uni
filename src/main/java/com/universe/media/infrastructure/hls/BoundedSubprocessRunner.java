package com.universe.media.infrastructure.hls;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Bounded subprocess runner for FFmpeg/ffprobe execution.
 * Enforces explicit argument lists (no shell expansion), bounded stream capture,
 * strict timeouts, and descendant-inclusive forced termination on timeout or interruption.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.packaging", name = "enabled", havingValue = "true")
public class BoundedSubprocessRunner {

    private static final int COPY_BUFFER_SIZE = 8192;
    private static final long TERMINATION_GRACE_MILLIS = 2000L;
    private static final long CANCEL_POLL_INTERVAL_MILLIS = 100L;
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();

    public record ProcessResult(int exitCode, String output, long elapsedMillis) {
    }

    @FunctionalInterface
    interface ProcessStarter {
        Process start(List<String> command, Path workingDir) throws IOException;
    }

    private final ProcessStarter processStarter;
    private final ProcessStarter splitStreamProcessStarter;

    public BoundedSubprocessRunner() {
        this(
                (command, workingDir) -> new ProcessBuilder(command)
                        .directory(workingDir.toFile())
                        .redirectErrorStream(true)
                        .start(),
                (command, workingDir) -> new ProcessBuilder(command)
                        .directory(workingDir.toFile())
                        .redirectErrorStream(false)
                        .start()
        );
    }

    BoundedSubprocessRunner(ProcessStarter processStarter) {
        this(processStarter, processStarter);
    }

    BoundedSubprocessRunner(ProcessStarter processStarter, ProcessStarter splitStreamProcessStarter) {
        this.processStarter = Objects.requireNonNull(processStarter, "processStarter cannot be null.");
        this.splitStreamProcessStarter = Objects.requireNonNull(splitStreamProcessStarter, "splitStreamProcessStarter cannot be null.");
    }

    public ProcessResult execute(List<String> command, Path workingDir, Duration timeout, int maxOutputBytes)
            throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(command, "command cannot be null.");
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command cannot be empty.");
        }
        Objects.requireNonNull(workingDir, "workingDir cannot be null.");
        Objects.requireNonNull(timeout, "timeout cannot be null.");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be strictly positive.");
        }
        if (maxOutputBytes <= 0) {
            throw new IllegalArgumentException("maxOutputBytes must be positive.");
        }

        long startNanos = System.nanoTime();
        Process process = processStarter.start(List.copyOf(command), workingDir);

        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        AtomicReference<IOException> readerError = new AtomicReference<>();
        ExecutorService pump = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "media-hls-subproc-pump-" + THREAD_SEQ.incrementAndGet());
            t.setDaemon(true);
            return t;
        });

        Future<?> readerFuture = pump.submit(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[COPY_BUFFER_SIZE];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (read > 0 && captured.size() < maxOutputBytes) {
                        int writable = Math.min(read, maxOutputBytes - captured.size());
                        captured.write(buffer, 0, writable);
                    }
                }
            } catch (IOException e) {
                readerError.set(e);
            }
        });

        long timeoutNanos = timeout.toNanos();
        try {
            boolean finished = process.waitFor(timeoutNanos, TimeUnit.NANOSECONDS);
            if (!finished) {
                throw new TimeoutException("Process exceeded timeout of " + timeout.toMillis() + " ms: " + command.get(0));
            }

            long remainingNanos = Math.max(
                    TimeUnit.MILLISECONDS.toNanos(250),
                    timeoutNanos - (System.nanoTime() - startNanos)
            );
            try {
                readerFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (ExecutionException e) {
                throw new IOException("Failed draining subprocess output.", e.getCause());
            }

            if (readerError.get() != null) {
                throw new IOException("Subprocess output drain failed.", readerError.get());
            }

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new ProcessResult(process.exitValue(), captured.toString(StandardCharsets.UTF_8), elapsedMillis);
        } catch (Throwable failure) {
            try {
                terminateProcessTree(process);
            } catch (Throwable cleanupEx) {
                failure.addSuppressed(cleanupEx);
            }
            if (failure instanceof InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            }
            if (failure instanceof TimeoutException te) {
                throw te;
            }
            if (failure instanceof IOException ioe) {
                throw ioe;
            }
            if (failure instanceof RuntimeException re) {
                throw re;
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("Unexpected checked exception during subprocess execution.", failure);
        } finally {
            pump.shutdownNow();
        }
    }

    /**
     * Executes a subprocess with separated {@code stdout} (line-streamed to {@code stdoutLineConsumer},
     * e.g. FFmpeg {@code -progress pipe:1}) and {@code stderr} (bounded tail-preserving ring capture up to
     * {@code maxStderrBytes}), while cooperatively polling {@code cancelRequested} to terminate the full
     * process tree immediately on lease loss, hard spool cap breach, or upload failure (CP06-D / CP06-E1).
     */
    public ProcessResult executeStreaming(
            List<String> command,
            Path workingDir,
            Duration timeout,
            int maxStderrBytes,
            Consumer<String> stdoutLineConsumer,
            BooleanSupplier cancelRequested
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(command, "command cannot be null.");
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command cannot be empty.");
        }
        Objects.requireNonNull(workingDir, "workingDir cannot be null.");
        Objects.requireNonNull(timeout, "timeout cannot be null.");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be strictly positive.");
        }
        if (maxStderrBytes <= 0) {
            throw new IllegalArgumentException("maxStderrBytes must be positive.");
        }

        BooleanSupplier effectiveCancel = cancelRequested != null ? cancelRequested : () -> false;
        if (effectiveCancel.getAsBoolean()) {
            throw new CancellationException("Subprocess execution cancelled before start.");
        }

        long startNanos = System.nanoTime();
        Process process = splitStreamProcessStarter.start(List.copyOf(command), workingDir);

        BoundedTailByteBuffer stderrTail = new BoundedTailByteBuffer(maxStderrBytes);
        AtomicReference<IOException> stdoutError = new AtomicReference<>();
        AtomicReference<IOException> stderrError = new AtomicReference<>();

        ExecutorService pumps = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "media-hls-subproc-stream-" + THREAD_SEQ.incrementAndGet());
            t.setDaemon(true);
            return t;
        });

        Future<?> stdoutFuture = pumps.submit(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8), COPY_BUFFER_SIZE)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (stdoutLineConsumer != null) {
                        try {
                            stdoutLineConsumer.accept(line);
                        } catch (RuntimeException ignored) {
                            // Never let a progress listener bug break subprocess stream draining
                        }
                    }
                }
            } catch (IOException e) {
                stdoutError.set(e);
            }
        });

        Future<?> stderrFuture = pumps.submit(() -> {
            try (InputStream err = process.getErrorStream()) {
                byte[] buffer = new byte[COPY_BUFFER_SIZE];
                int read;
                while ((read = err.read(buffer)) >= 0) {
                    if (read > 0) {
                        stderrTail.append(buffer, 0, read);
                    }
                }
            } catch (IOException e) {
                stderrError.set(e);
            }
        });

        long timeoutNanos = timeout.toNanos();
        try {
            while (true) {
                if (effectiveCancel.getAsBoolean()) {
                    throw new CancellationException("Subprocess cancelled during execution: " + command.get(0));
                }
                long elapsedNanos = System.nanoTime() - startNanos;
                long remainingNanos = timeoutNanos - elapsedNanos;
                if (remainingNanos <= 0L) {
                    throw new TimeoutException("Process exceeded timeout of " + timeout.toMillis() + " ms: " + command.get(0));
                }
                long waitMillis = Math.min(CANCEL_POLL_INTERVAL_MILLIS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                if (process.waitFor(waitMillis, TimeUnit.MILLISECONDS)) {
                    break;
                }
            }

            long drainWaitNanos = Math.max(
                    TimeUnit.MILLISECONDS.toNanos(500),
                    timeoutNanos - (System.nanoTime() - startNanos)
            );
            try {
                stdoutFuture.get(drainWaitNanos, TimeUnit.NANOSECONDS);
                stderrFuture.get(drainWaitNanos, TimeUnit.NANOSECONDS);
            } catch (ExecutionException e) {
                throw new IOException("Failed draining streaming subprocess output.", e.getCause());
            }

            if (stdoutError.get() != null) {
                throw new IOException("Subprocess stdout drain failed.", stdoutError.get());
            }
            if (stderrError.get() != null) {
                throw new IOException("Subprocess stderr drain failed.", stderrError.get());
            }

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new ProcessResult(process.exitValue(), stderrTail.toUtf8String(), elapsedMillis);
        } catch (Throwable failure) {
            try {
                terminateProcessTree(process);
            } catch (Throwable cleanupEx) {
                failure.addSuppressed(cleanupEx);
            }
            if (failure instanceof InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            }
            if (failure instanceof TimeoutException te) {
                throw te;
            }
            if (failure instanceof IOException ioe) {
                throw ioe;
            }
            if (failure instanceof RuntimeException re) {
                throw re;
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("Unexpected checked exception during streaming subprocess execution.", failure);
        } finally {
            pumps.shutdownNow();
        }
    }

    /**
     * Fixed-capacity circular byte buffer retaining the most recent {@code capacity} bytes of stderr.
     */
    private static final class BoundedTailByteBuffer {
        private final byte[] ring;
        private int writePos = 0;
        private int count = 0;

        private BoundedTailByteBuffer(int capacity) {
            this.ring = new byte[capacity];
        }

        void append(byte[] src, int off, int len) {
            int cap = ring.length;
            if (len >= cap) {
                System.arraycopy(src, off + (len - cap), ring, 0, cap);
                writePos = 0;
                count = cap;
                return;
            }
            int firstPart = Math.min(len, cap - writePos);
            System.arraycopy(src, off, ring, writePos, firstPart);
            int remaining = len - firstPart;
            if (remaining > 0) {
                System.arraycopy(src, off + firstPart, ring, 0, remaining);
            }
            writePos = (writePos + len) % cap;
            count = Math.min(cap, count + len);
        }

        String toUtf8String() {
            if (count == 0) {
                return "";
            }
            byte[] out = new byte[count];
            if (count < ring.length) {
                System.arraycopy(ring, 0, out, 0, count);
            } else {
                int tailLen = ring.length - writePos;
                System.arraycopy(ring, writePos, out, 0, tailLen);
                System.arraycopy(ring, 0, out, tailLen, writePos);
            }
            return new String(out, StandardCharsets.UTF_8);
        }
    }

    private static void terminateProcessTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        process.destroyForcibly();
        try {
            process.waitFor(TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
