package httpserver.server;

/** Work that runs across many event-loop turns, such as a CGI process. */
public interface PendingJob {

    /**
     * Poll without blocking. Check progress, drain ready data, and deliver the
     * response through the callback once when the job is done.
     *
     * @return true when the job is finished and must not be polled again
     */
    boolean poll();

    /** Stop the job early, for example when its connection closes. */
    void cancel();
}
