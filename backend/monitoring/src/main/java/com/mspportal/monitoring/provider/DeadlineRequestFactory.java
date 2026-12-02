package com.mspportal.monitoring.provider;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Requests that end at the caller's deadline (docs/THIET_KE_METRIC_1_PHUT.md §8, §11). Timeouts alone are not enough:
 * a read timeout only bounds the gap between two packets, so a response that trickles in could run forever, and
 * HttpURLConnection.disconnect() waits for a read in progress. So a request with a deadline runs on a virtual thread
 * that the caller waits for until the deadline and then interrupts, which makes the JDK close the blocked socket.
 */
class DeadlineRequestFactory extends SimpleClientHttpRequestFactory {

    Duration connectTimeout = Duration.ofSeconds(10); // tests shorten both
    Duration readTimeout = Duration.ofSeconds(30);
    private static final ExecutorService ATTEMPTS = Executors.newVirtualThreadPerTaskExecutor();

    private final ThreadLocal<Instant> deadline = new ThreadLocal<>();

    /** Runs one request under the deadline; null runs it on the calling thread with the default timeouts. */
    <T> T withDeadline(Instant until, Supplier<T> request) {
        if (until == null) {
            return request.get();
        }
        Future<T> attempt = ATTEMPTS.submit(() -> {
            deadline.set(until);
            return request.get();
        });
        try {
            return attempt.get(Math.max(0, Duration.between(Instant.now(), until).toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            attempt.cancel(true);
            throw new ResourceAccessException("Request stopped at the deadline");
        } catch (InterruptedException e) {
            attempt.cancel(true);
            Thread.currentThread().interrupt();
            throw new ResourceAccessException("Interrupted while waiting for the request");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    /** Each attempt waits at most min(default, time left). */
    @Override
    protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
        super.prepareConnection(connection, httpMethod);
        Instant until = deadline.get();
        long left = until == null ? Long.MAX_VALUE : Duration.between(Instant.now(), until).toMillis();
        if (left <= 0) {
            throw new SocketTimeoutException("deadline reached before the request started");
        }
        connection.setConnectTimeout((int) Math.min(connectTimeout.toMillis(), left));
        connection.setReadTimeout((int) Math.min(readTimeout.toMillis(), left));
    }
}
