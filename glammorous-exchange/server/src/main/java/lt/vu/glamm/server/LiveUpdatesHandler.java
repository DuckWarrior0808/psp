package lt.vu.glamm.server;

import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("postgres")
class LiveUpdatesHandler extends TextWebSocketHandler {
    private static final Logger LOG = LoggerFactory.getLogger(LiveUpdatesHandler.class);
    private final Map<String, SubscriptionState> clients = new ConcurrentHashMap<>();
    private final AuthService auth;
    private final OrderBookService books;
    private final CashService cash;
    private final ObjectMapper json;

    LiveUpdatesHandler(AuthService auth, OrderBookService books, CashService cash, ObjectMapper json) {
        this.auth = auth;
        this.books = books;
        this.cash = cash;
        this.json = json;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.setTextMessageSizeLimit(4096);
        clients.put(session.getId(), new SubscriptionState(session));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        var client = clients.get(session.getId());
        if (client == null) {
            return;
        }
        synchronized (client) {
            var account = authenticate(client);
            if (account == null) {
                return;
            }

            Subscription request;
            try {
                request = json.readValue(message.getPayload(), Subscription.class);
            } catch (JacksonException invalid) {
                send(client, Map.of("type", "error", "code", "INVALID_SUBSCRIPTION"));
                return;
            }
            if (request == null || !("subscribe".equals(request.action()) || "unsubscribe".equals(request.action()))
                    || !validTopic(request)) {
                send(client, Map.of("type", "error", "code", "INVALID_SUBSCRIPTION"));
                return;
            }

            UUID instrument = request.instrumentId();
            if ("unsubscribe".equals(request.action())) {
                if (instrument == null) {
                    client.portfolioSubscribed = false;
                    client.lastPortfolio = null;
                } else {
                    client.bookRevisions.remove(instrument);
                }
                send(client, acknowledgement("unsubscribed", request));
                return;
            }

            if (instrument != null) {
                if (!client.bookRevisions.containsKey(instrument) && client.bookRevisions.size() >= 16) {
                    send(client, Map.of("type", "error", "code", "SUBSCRIPTION_LIMIT"));
                    return;
                }
                var book = books.read(instrument);
                if (book.isEmpty()) {
                    send(client, Map.of("type", "error", "code", "INSTRUMENT_NOT_FOUND"));
                    return;
                }
                send(client, acknowledgement("subscribed", request));
                publishBook(client, instrument, book.orElseThrow());
                return;
            }

            send(client, acknowledgement("subscribed", request));
            client.portfolioSubscribed = true;
            publishPortfolio(client, cash.portfolio(account.id()));
        }
    }

    @Scheduled(fixedDelay = 1000)
    void publishChanges() {
        for (var client : clients.values()) {
            synchronized (client) {
                try {
                    var account = authenticate(client);
                    if (account == null) {
                        continue;
                    }
                    if (client.portfolioSubscribed) {
                        var portfolio = cash.portfolio(account.id());
                        if (!Objects.equals(portfolio, client.lastPortfolio)) {
                            publishPortfolio(client, portfolio);
                        }
                    }
                    for (var entry : client.bookRevisions.entrySet()) {
                        var snapshot = books.read(entry.getKey()).orElse(null);
                        if (snapshot != null && snapshot.revision() > entry.getValue()) {
                            publishBook(client, entry.getKey(), snapshot);
                        }
                    }
                } catch (IOException transportFailure) {
                    close(client, CloseStatus.SERVER_ERROR);
                } catch (RuntimeException updateFailure) {
                    LOG.warn("Live update failed for connection {}", client.session.getId(), updateFailure);
                }
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        clients.remove(session.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        var client = clients.get(session.getId());
        if (client != null) {
            synchronized (client) {
                close(client, CloseStatus.SERVER_ERROR);
            }
        }
    }

    private AuthController.Account authenticate(SubscriptionState client) {
        if (!client.session.isOpen()) {
            clients.remove(client.session.getId());
            return null;
        }
        var account = auth.authenticate((String) client.session.getAttributes().get(HttpHeaders.AUTHORIZATION));
        if (account == null) {
            close(client, CloseStatus.POLICY_VIOLATION);
        }
        return account;
    }

    private static boolean validTopic(Subscription request) {
        return ("portfolio".equals(request.topic()) && request.instrumentId() == null)
                || ("order-book".equals(request.topic()) && request.instrumentId() != null);
    }

    private static Map<String, ?> acknowledgement(String type, Subscription request) {
        if (request.instrumentId() == null) {
            return Map.of("type", type, "topic", request.topic());
        }
        return Map.of("type", type, "topic", request.topic(), "instrumentId", request.instrumentId());
    }

    private void publishBook(SubscriptionState client, UUID instrument, OrderBookService.Snapshot snapshot) throws IOException {
        send(client, Map.of("type", "order-book", "instrumentId", instrument, "revision", snapshot.revision(),
                "occurredAt", Instant.now().toString(), "data", snapshot));
        client.bookRevisions.put(instrument, snapshot.revision());
    }

    private void publishPortfolio(SubscriptionState client, CashController.Portfolio portfolio) throws IOException {
        send(client, Map.of("type", "portfolio", "revision", ++client.portfolioRevision,
                "occurredAt", Instant.now().toString(), "data", portfolio));
        client.lastPortfolio = portfolio;
    }

    private void send(SubscriptionState client, Map<String, ?> payload) throws IOException {
        client.session.sendMessage(new TextMessage(json.writeValueAsString(payload)));
    }

    private void close(SubscriptionState client, CloseStatus status) {
        clients.remove(client.session.getId());
        try {
            client.session.close(status);
        } catch (IOException failure) {
            LOG.debug("WebSocket close failed", failure);
        }
    }

    private record Subscription(String action, String topic, UUID instrumentId) {}

    private static class SubscriptionState {
        private final WebSocketSession session;
        private final Map<UUID, Long> bookRevisions = new HashMap<>();
        private boolean portfolioSubscribed;
        private CashController.Portfolio lastPortfolio;
        private long portfolioRevision;

        private SubscriptionState(WebSocketSession session) {
            this.session = session;
        }
    }
}

