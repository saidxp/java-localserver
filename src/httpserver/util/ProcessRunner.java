package httpserver.util;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs one child process with a hard deadline. stdout and stderr are drained
 * at the same time by two short-lived daemon reader threads, so neither pipe
 * can fill and block the child. Holds no HTTP knowledge, so any handler or
 * tool can reuse it.
 */
public final class ProcessRunner {

    private static final long KILL_WAIT_MS = 1_000;
    private static final long READER_JOIN_MS = 500;
    private static final int BUFFER_SIZE = 8192;

    private ProcessRunner() { }

    /** Why a run ended badly. {@code NONE} means the process finished in time. */
    public enum Failure { NONE, TIMED_OUT, READ_FAILED, EXEC_FAILED, INTERRUPTED }

    /** Result of one run: failure kind, exit code, and captured output. */
    public static final class Result {
        public final Failure failure;
        public final String detail;
        public final int exitCode;
        public final byte[] stdout;
        public final byte[] stderr;

        private Result(Failure failure, String detail, int exitCode, byte[] stdout, byte[] stderr) {
            this.failure = failure;
            this.detail = detail;
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    /**
     * Start the command and wait for it until the deadline.
     *
     * @param command     program and arguments (no shell)
     * @param workingDir  child working directory, or null for the current one
     * @param environment extra environment variables, or null
     * @param stdinBytes  bytes fed to the child's stdin, or null/empty for none
     * @param timeoutMs   total time limit for process run and pipe drain
     */
    public static Result run(List<String> command, File workingDir, Map<String, String> environment,
                             byte[] stdinBytes, long timeoutMs) {
        Process process = null;
        Path stdinFile = null;
        InputStream outStream = null;
        InputStream errStream = null;
        Thread outReader = null;
        Thread errReader = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (workingDir != null) pb.directory(workingDir);
            if (environment != null) pb.environment().putAll(environment);

            // Feed stdin from a temp file. A pipe write could block this thread
            // on a big body when the child never reads stdin.
            if (stdinBytes != null && stdinBytes.length > 0) {
                stdinFile = Files.createTempFile("localserver-cgi-", ".in");
                Files.write(stdinFile, stdinBytes);
                pb.redirectInput(stdinFile.toFile());
            }

            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            process = pb.start();

            outStream = process.getInputStream();
            errStream = process.getErrorStream();
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();
            AtomicReference<IOException> outError = new AtomicReference<>();
            AtomicReference<IOException> errError = new AtomicReference<>();
            outReader = startReader(outStream, stdout, "proc-stdout", outError);
            errReader = startReader(errStream, stderr, "proc-stderr", errError);

            // The deadline covers process run time only, not reader activity.
            boolean exited = waitUntil(process, deadline);
            if (!exited) {
                terminate(process);
                return new Result(Failure.TIMED_OUT, "timed out", -1, new byte[0], new byte[0]);
            }

            int exit = process.exitValue();

            // The process is gone, but a grandchild may still hold a pipe open.
            // Wait for both readers only until the same overall deadline.
            boolean readersDone = joinUntil(outReader, deadline);
            readersDone = joinUntil(errReader, deadline) && readersDone;
            if (!readersDone) {
                terminate(process);
                return new Result(Failure.TIMED_OUT, "timed out", exit, new byte[0], new byte[0]);
            }

            IOException readError = outError.get() != null ? outError.get() : errError.get();
            if (readError != null) {
                return new Result(Failure.READ_FAILED, readError.getMessage(), exit,
                        stdout.toByteArray(), stderr.toByteArray());
            }

            return new Result(Failure.NONE, null, exit, stdout.toByteArray(), stderr.toByteArray());

        } catch (IOException e) {
            if (process != null) terminate(process);
            return new Result(Failure.EXEC_FAILED, e.getMessage(), -1, new byte[0], new byte[0]);
        } catch (InterruptedException e) {
            if (process != null) terminate(process);
            Thread.currentThread().interrupt();
            return new Result(Failure.INTERRUPTED, null, -1, new byte[0], new byte[0]);
        } catch (RuntimeException e) {
            if (process != null) terminate(process);
            return new Result(Failure.EXEC_FAILED, e.getMessage(), -1, new byte[0], new byte[0]);
        } finally {
            if (outReader != null) outReader.interrupt();
            if (errReader != null) errReader.interrupt();
            closeStream(outStream, "stdout");
            closeStream(errStream, "stderr");
            joinReader(outReader, "stdout");
            joinReader(errReader, "stderr");
            deleteTempFile(stdinFile);
        }
    }

    /** Read one pipe until EOF into the sink on a short-lived daemon thread. */
    private static Thread startReader(InputStream in, ByteArrayOutputStream sink,
                                      String name, AtomicReference<IOException> error) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[BUFFER_SIZE];
            try {
                int n;
                while ((n = in.read(buf)) != -1) {
                    sink.write(buf, 0, n);
                }
            } catch (IOException e) {
                error.set(e);
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static boolean waitUntil(Process process, long deadlineNanos) throws InterruptedException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) return !process.isAlive();
        long ms = Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
        return process.waitFor(ms, TimeUnit.MILLISECONDS);
    }

    private static boolean joinUntil(Thread t, long deadlineNanos) throws InterruptedException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) return !t.isAlive();
        t.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
        return !t.isAlive();
    }

    /** Kill the process and its children, then wait briefly for it. */
    private static void terminate(Process process) {
        List<ProcessHandle> children = new ArrayList<>();
        try {
            process.descendants().forEach(children::add);
        } catch (RuntimeException e) {
            System.err.println("[proc] could not list child processes: " + e.getMessage());
        }
        for (ProcessHandle child : children) {
            if (child.isAlive() && !child.destroyForcibly()) {
                System.err.println("[proc] failed to kill child pid " + child.pid());
            }
        }
        if (process.isAlive()) {
            process.destroyForcibly();
        }
        try {
            if (!process.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS)) {
                System.err.println("[proc] process did not exit after kill");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeStream(InputStream in, String name) {
        if (in == null) return;
        try {
            in.close();
        } catch (IOException e) {
            System.err.println("[proc] failed to close " + name + " stream: " + e.getMessage());
        }
    }

    private static void joinReader(Thread t, String name) {
        if (t == null) return;
        boolean interrupted = Thread.interrupted();
        try {
            t.join(READER_JOIN_MS);
            if (t.isAlive()) {
                System.err.println("[proc] " + name + " reader thread did not stop");
            }
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void deleteTempFile(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            System.err.println("[proc] failed to delete temp stdin file " + file + ": " + e.getMessage());
        }
    }
}
