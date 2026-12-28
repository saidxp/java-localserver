package httpserver.handler;

import httpserver.server.PendingJob;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One running CGI child process. The event loop calls {@link #poll()} until it
 * returns true. poll() checks the process and drains ready stdout and stderr
 * bytes without blocking. No reader thread is used. stdin comes from a temp
 * file, so a large request body cannot block the loop either.
 *
 * All methods run on the event-loop thread.
 */
final class CgiJob implements PendingJob {

    private static final int BUFFER_SIZE = 8192;
    private static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024;

    enum Failure { NONE, TIMED_OUT, READ_FAILED, OVERFLOW }

    /** Result of one run: failure kind, exit code, and captured output. */
    static final class Result {
        final Failure failure;
        final String detail;
        final int exitCode;
        final byte[] stdout;
        final byte[] stderr;

        private Result(Failure failure, String detail, int exitCode, byte[] stdout, byte[] stderr) {
            this.failure = failure;
            this.detail = detail;
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    private final Process process;
    private final InputStream stdoutPipe;
    private final InputStream stderrPipe;
    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private final Path stdinFile;
    private final long deadlineNanos;
    private final Consumer<Result> onDone;
    private boolean finished;

    /** Start the child process. Throws IOException when it cannot start. */
    static CgiJob start(List<String> command, File workingDir, Map<String, String> environment,
                        byte[] stdinBytes, long timeoutMs, Consumer<Result> onDone) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command);
        if (workingDir != null) pb.directory(workingDir);
        if (environment != null) pb.environment().putAll(environment);

        // Feed stdin from a temp file. A pipe write could block the loop on a
        // big body when the child never reads stdin.
        Path stdinFile = null;
        if (stdinBytes != null && stdinBytes.length > 0) {
            stdinFile = Files.createTempFile("localserver-cgi-", ".in");
            Files.write(stdinFile, stdinBytes);
            pb.redirectInput(stdinFile.toFile());
        }
        try {
            Process process = pb.start();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            return new CgiJob(process, stdinFile, deadline, onDone);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(stdinFile);
            throw e;
        }
    }

    private CgiJob(Process process, Path stdinFile, long deadlineNanos, Consumer<Result> onDone) {
        this.process = process;
        this.stdoutPipe = process.getInputStream();
        this.stderrPipe = process.getErrorStream();
        this.stdinFile = stdinFile;
        this.deadlineNanos = deadlineNanos;
        this.onDone = onDone;
    }

    /**
     * Check the child and drain ready output. Returns true when the job is
     * done and the response callback has run.
     */
    @Override
    public boolean poll() {
        if (finished) return true;

        int exitCode = -1;
        try {
            if (process.isAlive()) {
                if (System.nanoTime() >= deadlineNanos) {
                    finish(Failure.TIMED_OUT, "timed out", -1);
                    return true;
                }
                drain(stdoutPipe, stdout);
                drain(stderrPipe, stderr);
                if (overLimit()) {
                    finish(Failure.OVERFLOW, "output exceeds " + MAX_OUTPUT_BYTES + " bytes", -1);
                    return true;
                }
                return false;
            }
            exitCode = process.exitValue();
            // Child ended: collect the bytes still in the pipes, then finish.
            drain(stdoutPipe, stdout);
            drain(stderrPipe, stderr);
        } catch (IOException e) {
            finish(Failure.READ_FAILED, e.getMessage(), exitCode);
            return true;
        } catch (IllegalThreadStateException e) {
            return false; // exited between isAlive() and exitValue()
        }

        if (overLimit()) {
            finish(Failure.OVERFLOW, "output exceeds " + MAX_OUTPUT_BYTES + " bytes", exitCode);
            return true;
        }
        finish(Failure.NONE, null, exitCode);
        return true;
    }

    /** Stop the child and free its resources without calling the callback. */
    @Override
    public void cancel() {
        if (finished) return;
        finished = true;
        terminate(process);
        closeQuietly(stdoutPipe);
        closeQuietly(stderrPipe);
        deleteQuietly(stdinFile);
    }

    private boolean overLimit() {
        return stdout.size() + stderr.size() > MAX_OUTPUT_BYTES;
    }

    private void finish(Failure failure, String detail, int exitCode) {
        if (finished) return;
        finished = true;
        if (failure != Failure.NONE) terminate(process);
        closeQuietly(stdoutPipe);
        closeQuietly(stderrPipe);
        deleteQuietly(stdinFile);

        byte[] out = failure == Failure.NONE ? stdout.toByteArray() : new byte[0];
        byte[] err = stderr.toByteArray();
        onDone.accept(new Result(failure, detail, exitCode, out, err));
    }

    /**
     * Read only bytes that are already ready, so this never blocks. The cap
     * stops one poll from reading forever when a child writes non-stop.
     */
    private static void drain(InputStream in, ByteArrayOutputStream sink) throws IOException {
        while (sink.size() <= MAX_OUTPUT_BYTES) {
            int available = in.available();
            if (available <= 0) return;
            byte[] buf = new byte[Math.min(available, BUFFER_SIZE)];
            int n = in.read(buf, 0, buf.length);
            if (n < 0) return;
            sink.write(buf, 0, n);
        }
    }

    /** Kill the process and its children. Does not wait. */
    private static void terminate(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException e) {
            System.err.println("[cgi] could not list child processes: " + e.getMessage());
        }
        if (process.isAlive()) process.destroyForcibly();
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) { }
    }

    private static void deleteQuietly(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            System.err.println("[cgi] failed to delete temp file " + file + ": " + e.getMessage());
        }
    }
}
