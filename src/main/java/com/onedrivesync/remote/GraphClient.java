package com.onedrivesync.remote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onedrivesync.ProgressListener;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Minimal Microsoft Graph HTTP client: bearer auth, throttling-aware retries, JSON and range reads. */
public final class GraphClient {

    public static final String BASE = "https://graph.microsoft.com/v1.0";
    private static final int MAX_ATTEMPTS = 7;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Source of access tokens (normally {@link Auth}). */
    public interface TokenSource {
        String accessToken() throws IOException;
    }

    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    private final TokenSource tokens;
    private volatile ProgressListener listener = ProgressListener.NONE;

    public GraphClient(TokenSource tokens) {
        this.tokens = tokens;
    }

    /** Receives a debug line for every retry (throttling, server errors, network errors). */
    public void setListener(ProgressListener listener) {
        this.listener = listener == null ? ProgressListener.NONE : listener;
    }

    /** The URL without its query part: upload URLs are pre-authenticated and must not be logged. */
    private static String safe(String url) {
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q);
    }

    /** GET returning parsed JSON, or {@code null} on 404. */
    public JsonNode getJson(String url) throws IOException {
        HttpResponse<String> resp = send(() -> authorized(url).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 404) {
            return null;
        }
        if (resp.statusCode() / 100 != 2) {
            throw error(url, resp.statusCode(), resp.body());
        }
        return JSON.readTree(resp.body());
    }

    /** Status, body and Location header of a response. */
    public record Reply(int status, String body, String location) {

        public boolean ok() {
            return status / 100 == 2;
        }

        /** The body as JSON, or {@code null} if it is empty. */
        public JsonNode json() throws IOException {
            return body == null || body.isBlank() ? null : JSON.readTree(body);
        }

        public IOException error(String what) {
            String text = body == null ? "" : body;
            return new IOException(what + " failed: HTTP " + status
                    + (text.isBlank() ? "" : " - " + text.substring(0, Math.min(300, text.length()))));
        }
    }

    /** JSON body for a request. */
    public static byte[] jsonBytes(Object value) throws IOException {
        return JSON.writeValueAsBytes(value);
    }

    /**
     * Sends any request, with retries on throttling. Non-2xx answers are returned, not thrown, so
     * callers can treat 404 or 409 specially.
     *
     * @param authorize false for pre-authenticated URLs (upload sessions)
     */
    public Reply request(String method, String url, byte[] body, String contentType,
                         java.util.Map<String, String> headers, boolean authorize) throws IOException {
        HttpResponse<String> resp = send(() -> {
            HttpRequest.Builder b = authorize ? authorized(url) : HttpRequest.newBuilder(URI.create(url));
            if (contentType != null) {
                b.header("Content-Type", contentType);
            }
            headers.forEach(b::header);
            b.timeout(Duration.ofMinutes(10));
            return b.method(method, body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(body)).build();
        }, HttpResponse.BodyHandlers.ofString());
        return new Reply(resp.statusCode(), resp.body(), resp.headers().firstValue("Location").orElse(null));
    }

    /**
     * Reads a byte range of a file's content. Graph answers with a redirect to a pre-authenticated
     * download URL, which must be requested without the Authorization header.
     */
    public byte[] getRange(String contentUrl, long start, int length) throws IOException {
        try (InputStream in = openContent(contentUrl, "bytes=" + start + "-" + (start + length - 1))) {
            return in.readNBytes(length);
        }
    }

    /** Streams a file's whole content. The caller must close the stream. */
    public InputStream getStream(String contentUrl) throws IOException {
        return openContent(contentUrl, null);
    }

    /** Opens the content URL, following Graph's redirect to the pre-authenticated download URL. */
    private InputStream openContent(String contentUrl, String range) throws IOException {
        HttpResponse<InputStream> resp = send(() -> {
            HttpRequest.Builder b = authorized(contentUrl);
            if (range != null) {
                b.header("Range", range);
            }
            return b.GET().build();
        }, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() / 100 == 3) {
            String location = resp.headers().firstValue("Location")
                    .orElseThrow(() -> new IOException("Redirect without Location from " + contentUrl));
            closeQuietly(resp.body());
            resp = send(() -> {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(location));
                if (range != null) {
                    b.header("Range", range);
                }
                return b.GET().build();
            }, HttpResponse.BodyHandlers.ofInputStream());
        }
        InputStream in = resp.body();
        if (resp.statusCode() != 200 && resp.statusCode() != 206) {
            try (in) {
                throw error(contentUrl, resp.statusCode(), new String(in.readNBytes(2000)));
            }
        }
        return in;
    }

    /** A failed login: never retried, or the user would be sent to the browser again and again. */
    private static final class LoginFailure extends IOException {
        LoginFailure(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    private HttpRequest.Builder authorized(String url) throws IOException {
        String token;
        try {
            token = tokens.accessToken();
        } catch (IOException e) {
            throw new LoginFailure(e);
        }
        return HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token);
    }

    private <T> HttpResponse<T> send(RequestFactory request, HttpResponse.BodyHandler<T> handler) throws IOException {
        long backoffMs = 1000;
        for (int attempt = 1; ; attempt++) {
            HttpRequest current = null;
            try {
                current = request.create();
                HttpResponse<T> resp = http.send(current, handler);
                int code = resp.statusCode();
                boolean retryable = code == 429 || code == 503 || code == 502 || code == 504;
                if (!retryable || attempt == MAX_ATTEMPTS) {
                    return resp;
                }
                long wait = resp.headers().firstValue("Retry-After").map(GraphClient::parseSeconds)
                        .map(s -> s * 1000).orElse(backoffMs);
                listener.debug("HTTP " + code + " for " + current.method() + " " + safe(current.uri().toString())
                        + ": retry " + attempt + " in " + wait + " ms");
                if (resp.body() instanceof InputStream in) {
                    closeQuietly(in);
                }
                sleep(wait);
            } catch (IOException e) {
                if (e instanceof LoginFailure || attempt == MAX_ATTEMPTS || Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                listener.debug("Network error for " + (current == null ? "request" : current.method() + " "
                        + safe(current.uri().toString())) + ": " + e + "; retry " + attempt + " in " + backoffMs + " ms");
                sleep(backoffMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted", e);
            }
            backoffMs = Math.min(backoffMs * 2, 60_000);
        }
    }

    private static long parseSeconds(String s) {
        try {
            return Math.max(0, Math.min(Long.parseLong(s.trim()), 300));
        } catch (NumberFormatException e) {
            return 5;
        }
    }

    private static void sleep(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    private static IOException error(String url, int status, String body) {
        String text = body == null ? "" : body;
        return new IOException("Graph request failed: HTTP " + status + " for " + url
                + (text.isBlank() ? "" : " - " + text.substring(0, Math.min(300, text.length()))));
    }

    @FunctionalInterface
    private interface RequestFactory {
        HttpRequest create() throws IOException;
    }
}
