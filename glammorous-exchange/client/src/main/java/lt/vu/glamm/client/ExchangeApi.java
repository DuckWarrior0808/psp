package lt.vu.glamm.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class ExchangeApi implements AutoCloseable {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final URI server;

    ExchangeApi(String serverUrl) {
        server = URI.create(serverUrl);
    }

    CompletableFuture<JsonNode> get(String path, String token) {
        return request("GET", path, token, null);
    }

    CompletableFuture<JsonNode> post(String path, Map<String, String> data) {
        return post(path, data, null, null);
    }

    CompletableFuture<JsonNode> post(String path, Map<String, ?> data, String token, String key) {
        return request("POST", path, token, json.writeValueAsString(data), key);
    }

    CompletableFuture<JsonNode> delete(String path, String token) {
        return request("DELETE", path, token, null);
    }

    CompletableFuture<JsonNode> logout(String token) {
        return request("DELETE", "/api/v1/sessions/current", token, null);
    }

    private CompletableFuture<JsonNode> request(String method, String path, String token, String payload) {
        return request(method, path, token, payload, null);
    }

    private CompletableFuture<JsonNode> request(String method, String path, String token, String payload, String key) {
        var request = HttpRequest.newBuilder(server.resolve(path))
                .timeout(Duration.ofSeconds(10)).header("Accept", "application/json, application/problem+json");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (payload != null) {
            request.header("Content-Type", "application/json");
        }
        request.method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(payload));
        return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return response.body().isBlank() ? json.nullNode() : json.readTree(response.body());
            }
            String detail = null;
            if (response.headers().firstValue("Content-Type").orElse("").contains("json")
                    && !response.body().isBlank()) {
                detail = json.readTree(response.body()).path("detail").stringValue();
            }
            if (status == 404 && (path.equals("/api/v1/accounts") || path.equals("/api/v1/sessions"))) {
                detail = "Start the server with the postgres profile to use accounts.";
            }
            throw new RequestFailure(status, detail == null ? "Server returned HTTP " + status + "." : detail);
        });
    }

    CompletableFuture<WebSocket> subscribe(String token, Consumer<JsonNode> events, Consumer<Integer> disconnected) {
        URI endpoint = server.resolve("/api/v1/events");
        URI websocket = URI.create((endpoint.getScheme().equalsIgnoreCase("https") ? "wss" : "ws")
                + "://" + endpoint.getRawAuthority() + endpoint.getRawPath());
        return http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token).buildAsync(websocket, new WebSocket.Listener() {
                    private final StringBuilder fragments = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(WebSocket socket, CharSequence text, boolean last) {
                        fragments.append(text);
                        if (last) {
                            events.accept(json.readTree(fragments.toString()));
                            fragments.setLength(0);
                        }
                        socket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
                        disconnected.accept(code);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket socket, Throwable error) {
                        disconnected.accept(1011);
                    }
                });
    }

    String subscription(String action, String topic, String instrument) {
        return json.writeValueAsString(instrument == null ? Map.of("action", action, "topic", topic)
                : Map.of("action", action, "topic", topic, "instrumentId", instrument));
    }


    @Override
    public void close() {
        http.shutdownNow();
    }

    static final class RequestFailure extends RuntimeException {
        private final int status;

        RequestFailure(int status, String message) {
            super(message);
            this.status = status;
        }

        int status() {
            return status;
        }
    }
}

