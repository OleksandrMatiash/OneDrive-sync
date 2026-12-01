package com.onedrivesync.remote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * OAuth 2.0 authorization code flow with PKCE as a public client (no secret). The refresh token is
 * kept in memory only: the user logs in once per run.
 */
public final class Auth {

    public static final String SCOPE = "Files.ReadWrite offline_access";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String clientId;
    /** Only for app registrations of the "Web" platform; null for a public client (recommended). */
    private final String clientSecret;
    private final String tenantId;
    private final AuthPrompter prompter;
    private final HttpClient http = HttpClient.newHttpClient();

    private String accessToken;
    private String refreshToken;
    private Instant expiresAt = Instant.EPOCH;

    /** Default redirect URI: a loopback address on a free port, which Entra accepts for {@code http://localhost}. */
    public static final String DEFAULT_REDIRECT_URI = "http://localhost";

    private final URI redirectUri;

    /**
     * @param redirectUri must match the app registration exactly. It must point to localhost or
     *                    127.0.0.1; the local server listens on its port (a free port if none is given)
     *                    and answers on its path, e.g. {@code http://localhost:8080/callback}.
     *                    {@code null} means {@link #DEFAULT_REDIRECT_URI}.
     */
    public Auth(String clientId, String clientSecret, String tenantId, String redirectUri, AuthPrompter prompter) {
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.tenantId = tenantId;
        this.prompter = prompter;
        this.redirectUri = URI.create(redirectUri == null ? DEFAULT_REDIRECT_URI : redirectUri);
        String host = this.redirectUri.getHost();
        if (!"http".equals(this.redirectUri.getScheme())
                || host == null || !(host.equals("localhost") || host.equals("127.0.0.1"))) {
            throw new IllegalArgumentException(
                    "redirectUri must be an http://localhost or http://127.0.0.1 address: " + redirectUri);
        }
    }

    /** Returns a valid access token, logging in on first use and refreshing silently afterwards. */
    public synchronized String accessToken() throws IOException {
        if (accessToken == null) {
            login();
        } else if (Instant.now().isAfter(expiresAt.minusSeconds(120))) {
            refresh();
        }
        return accessToken;
    }

    private String authority() {
        return "https://login.microsoftonline.com/" + tenantId + "/oauth2/v2.0/";
    }

    private void login() throws IOException {
        String verifier = randomUrlSafe(48);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
        String state = randomUrlSafe(16);

        CompletableFuture<Map<String, String>> result = new CompletableFuture<>();
        int port = Math.max(redirectUri.getPort(), 0);
        String path = redirectUri.getPath() == null || redirectUri.getPath().isEmpty() ? "/" : redirectUri.getPath();
        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        } catch (java.net.BindException e) {
            throw new IOException("Cannot listen on port " + port + " for the login redirect (" + redirectUri
                    + "): " + e.getMessage(), e);
        }
        server.createContext(path, exchange -> {
            Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
            boolean relevant = params.containsKey("code") || params.containsKey("error");
            String body = relevant
                    ? "<html><body>You can close this tab and return to OneDriveSync.</body></html>"
                    : "<html><body>Not found.</body></html>";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(relevant ? 200 : 404, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
            if (relevant) {
                result.complete(params);
            }
        });
        server.start();
        try {
            String redirect = redirectUri.getPort() >= 0
                    ? redirectUri.toString()
                    : "http://" + redirectUri.getHost() + ":" + server.getAddress().getPort()
                            + (redirectUri.getPath() == null ? "" : redirectUri.getPath());
            URI url = URI.create(authority() + "authorize?" + form(Map.of(
                    "client_id", clientId,
                    "response_type", "code",
                    "redirect_uri", redirect,
                    "response_mode", "query",
                    "scope", SCOPE,
                    "state", state,
                    "code_challenge", challenge,
                    "code_challenge_method", "S256")));
            prompter.showLogin(url);
            // the callback may arrive at the local server, or be pasted by the user (login on another computer)
            Runnable stopListening = prompter.listenForPastedCallback(text -> {
                Map<String, String> pasted = parseCallback(text);
                if (pasted == null) {
                    return false;
                }
                result.complete(pasted);
                return true;
            });
            Map<String, String> params;
            try {
                params = result.get(10, TimeUnit.MINUTES);
            } catch (TimeoutException e) {
                throw new IOException("Login timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Login interrupted");
            } catch (java.util.concurrent.ExecutionException e) {
                throw new IOException("Login failed", e);
            } finally {
                stopListening.run();
            }
            if (params.containsKey("error")) {
                throw new IOException("Login failed: " + params.get("error") + " " + params.getOrDefault("error_description", ""));
            }
            if (!state.equals(params.get("state"))) {
                throw new IOException("Login failed: state mismatch");
            }
            requestToken(Map.of(
                    "client_id", clientId,
                    "grant_type", "authorization_code",
                    "code", params.get("code"),
                    "redirect_uri", redirect,
                    "code_verifier", verifier,
                    "scope", SCOPE));
        } finally {
            server.stop(0);
        }
    }

    private void refresh() throws IOException {
        requestToken(Map.of(
                "client_id", clientId,
                "grant_type", "refresh_token",
                "refresh_token", refreshToken,
                "scope", SCOPE));
    }

    private void requestToken(Map<String, String> params) throws IOException {
        Map<String, String> body = new HashMap<>(params);
        if (clientSecret != null) {
            body.put("client_secret", clientSecret);
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(authority() + "token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(body)))
                .build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode json = JSON.readTree(resp.body());
            if (resp.statusCode() != 200) {
                throw new IOException("Token request failed (" + resp.statusCode() + "): "
                        + json.path("error").asText() + " " + json.path("error_description").asText());
            }
            accessToken = json.get("access_token").asText();
            if (json.hasNonNull("refresh_token")) {
                refreshToken = json.get("refresh_token").asText();
            }
            expiresAt = Instant.now().plusSeconds(json.path("expires_in").asLong(3600));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    private static String form(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        params.forEach((k, v) -> {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        });
        return sb.toString();
    }

    /**
     * Reads the parameters of a pasted callback: the whole address ({@code http://localhost:1234/?code=...&state=...}),
     * or just its query part. Quotes and spaces around it are ignored.
     *
     * @return the parameters, or null if the text has neither a {@code code} nor an {@code error}
     */
    static Map<String, String> parseCallback(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        int hash = s.indexOf('#');
        if (hash >= 0) {
            s = s.substring(0, hash);
        }
        int q = s.indexOf('?');
        String query = q >= 0 ? s.substring(q + 1) : s;
        if (q < 0 && (s.contains("://") || !s.contains("="))) {
            return null;
        }
        Map<String, String> params = parseQuery(query);
        return params.containsKey("code") || params.containsKey("error") ? params : null;
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null) {
            return map;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    private static String randomUrlSafe(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
