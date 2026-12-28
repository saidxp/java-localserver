package httpserver.server;

/** A place to hand pending jobs so the event loop can poll them. */
public interface PendingJobs {

    /** Add a job. poll() then runs on the event-loop thread until it ends. */
    void schedule(PendingJob job);
}
