package lt.vu.glamm.client;

import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.Objects;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.chart.CategoryAxis;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.XYChart;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import tools.jackson.databind.JsonNode;

final class ExchangeDashboard extends BorderPane {
    private static final String API = "/api/v1";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d HH:mm").withZone(ZoneId.systemDefault());
    private final ExchangeApi api;
    private final String token;
    private final Runnable signedOut;
    private final Label status = new Label();
    private final Label selectedName = new Label("Select an instrument");
    private final Label chartStatus = new Label();
    private final ListView<Instrument> catalog = new ListView<>();
    private final ListView<String> bids = new ListView<>();
    private final ListView<String> asks = new ListView<>();
    private final ListView<String> cash = new ListView<>();
    private final ListView<String> shares = new ListView<>();
    private final Button more = new Button("Load more");
    private final ComboBox<String> interval = new ComboBox<>();
    private final LineChart<String, Number> chart;
    private final OrderPane orders;
    private boolean loadingCatalog;
    private String cursor;
    private boolean closed;
    private long bookRequest;
    private long chartRequest;
    private long portfolioRequest;
    private long liveGeneration;
    private WebSocket live;
    private CompletableFuture<WebSocket> outgoing;
    private String subscribedInstrument;
    private final PauseTransition reconnect = new PauseTransition(javafx.util.Duration.seconds(3));

    ExchangeDashboard(ExchangeApi api, String token, String accountType, Runnable signedOut) {
        this.api = api;
        this.token = token;
        this.signedOut = signedOut;
        orders = new OrderPane(api, token, this::refreshMarket);
        reconnect.setOnFinished(event -> connectLive());

        var heading = new Label("GLAMMorous Exchange");
        heading.getStyleClass().add("heading");
        var space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        var refresh = new Button("Refresh data");
        refresh.setOnAction(event -> refreshDetails());
        var logout = new Button("Sign out");
        logout.setOnAction(event -> logout(logout));
        var header = new HBox(12, heading, space, refresh, logout);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("top-bar");
        setTop(header);

        catalog.setPlaceholder(new Label("No instruments available"));
        catalog.getSelectionModel().selectedItemProperty().addListener((observable, old, selected) -> loadInstrument(selected));
        more.setDisable(true);
        more.setOnAction(event -> loadCatalog(cursor));
        var actions = new AccountActions(api, token);
        var catalogPanel = section("Instruments", catalog, more);
        if ("COMPANY".equals(accountType)) {
            var issue = new Button("Issue shares");
            issue.setOnAction(event -> actions.issue(getScene().getWindow(), () -> {
                status.setText("Shares issued.");
                loadCatalog(null);
                loadPortfolio();
            }));
            catalogPanel.getChildren().add(issue);
        }
        catalogPanel.setMinWidth(190);

        bids.setPlaceholder(new Label("No bids"));
        asks.setPlaceholder(new Label("No asks"));
        var bookPanel = new HBox(12, section("Bids", bids), section("Asks", asks));
        bookPanel.getChildren().forEach(node -> HBox.setHgrow(node, Priority.ALWAYS));
        bookPanel.setPadding(new Insets(12));

        var x = new CategoryAxis();
        x.setLabel("Time (local)");
        var y = new NumberAxis();
        y.setForceZeroInRange(false);
        chart = new LineChart<>(x, y);
        chart.setAnimated(false);
        chart.setLegendVisible(false);
        interval.getItems().addAll("5m", "1h", "1d");
        interval.getSelectionModel().selectFirst();
        interval.setOnAction(event -> loadChart(catalog.getSelectionModel().getSelectedItem()));
        var chartPanel = new VBox(8, new HBox(10, new Label("VWAP interval"), interval), chartStatus, chart);
        VBox.setVgrow(chart, Priority.ALWAYS);
        chartPanel.setPadding(new Insets(12));

        cash.setPlaceholder(new Label("No cash balances"));
        shares.setPlaceholder(new Label("No share holdings"));
        var cashPanel = section("Cash balances", cash);
        if ("TRADER".equals(accountType)) {
            var transfer = new Button("Simulated cash transfer");
            transfer.setOnAction(event -> actions.transfer(getScene().getWindow(), () -> {
                status.setText("Transfer recorded.");
                loadPortfolio();
            }));
            cashPanel.getChildren().add(transfer);
        }
        var portfolio = new HBox(12, cashPanel, section("Share holdings", shares));
        portfolio.getChildren().forEach(node -> HBox.setHgrow(node, Priority.ALWAYS));
        portfolio.setPadding(new Insets(12));

        selectedName.getStyleClass().add("section-title");
        var marketTabs = new TabPane(new Tab("Order book", bookPanel), new Tab("VWAP chart", chartPanel), new Tab("Portfolio", portfolio), new Tab("Orders", orders));
        marketTabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        VBox.setVgrow(marketTabs, Priority.ALWAYS);
        var detail = new VBox(12, selectedName, marketTabs);
        detail.setPadding(new Insets(12));
        var split = new SplitPane(catalogPanel, detail);
        split.setDividerPositions(0.27);
        setCenter(split);

        status.getStyleClass().add("status");
        status.setWrapText(true);
        BorderPane.setMargin(status, new Insets(8, 16, 8, 16));
        setBottom(status);
    }

    void load() {
        connectLive();
        orders.refresh();
        loadCatalog(null);
        loadPortfolio();
    }

    private void loadCatalog(String next) {
        if (loadingCatalog) {
            return;
        }
        loadingCatalog = true;
        more.setDisable(true);
        String suffix = next == null ? "" : "?cursor=" + next;
        fetch(api.get(API + "/instruments" + suffix, token), response -> {
            var selected = catalog.getSelectionModel().getSelectedItem();
            if (next == null) {
                catalog.getItems().clear();
            }
            for (var item : response.path("items")) {
                catalog.getItems().add(new Instrument(item.path("id").stringValue(), item.path("symbol").stringValue(),
                        item.path("companyName").stringValue(), item.path("currency").stringValue()));
            }
            loadingCatalog = false;
            cursor = response.path("nextCursor").stringValue();
            more.setDisable(cursor == null);
            if (next == null && selected != null && catalog.getItems().contains(selected)) {
                catalog.getSelectionModel().select(selected);
            }
            if (catalog.getSelectionModel().isEmpty() && !catalog.getItems().isEmpty()) {
                catalog.getSelectionModel().selectFirst();
            }
        }, error -> {
            loadingCatalog = false;
            more.setDisable(cursor == null);
            showError(error);
        });
    }

    private void refreshDetails() {
        status.setText("");
        loadCatalog(null);
        orders.refresh();
        refreshMarket();
    }

    private void refreshMarket() {
        loadInstrument(catalog.getSelectionModel().getSelectedItem());
        loadPortfolio();
    }

    private void loadInstrument(Instrument selected) {
        orders.selectInstrument(selected == null ? null : selected.id());
        syncBookSubscription(selected);
        bids.getItems().clear();
        asks.getItems().clear();
        long request = ++bookRequest;
        if (selected == null) {
            selectedName.setText("Select an instrument");
        } else {
            selectedName.setText(selected.symbol() + "  ·  " + selected.name());
            fetch(api.get(instrumentPath(selected) + "/order-book", token), response -> {
                if (request == bookRequest) {
                    showBook(selected, response);
                }
            }, error -> {
                if (request == bookRequest) {
                    showError(error);
                }
            });
        }
        loadChart(selected);
    }

    private void loadChart(Instrument selected) {
        long request = ++chartRequest;
        chart.getData().clear();
        chartStatus.setText("");
        if (selected == null) {
            return;
        }
        String bucket = interval.getValue();
        Duration window = switch (bucket) {
            case "5m" -> Duration.ofHours(24);
            case "1h" -> Duration.ofDays(7);
            default -> Duration.ofDays(90);
        };
        Instant to = Instant.now();
        Instant from = to.minus(window);
        chart.getYAxis().setLabel(selected.currency());
        chartStatus.setText("Loading prices…");
        fetch(api.get(instrumentPath(selected) + "/vwap?from=" + from + "&to=" + to + "&interval=" + bucket, token),
                response -> {
                    if (request != chartRequest) {
                        return;
                    }
                    var series = new XYChart.Series<String, Number>();
                    for (var bar : response.path("buckets")) {
                        series.getData().add(new XYChart.Data<>(TIME.format(Instant.parse(bar.path("start").stringValue())),
                                Double.parseDouble(bar.path("vwap").stringValue())));
                    }
                    chart.getData().setAll(java.util.List.of(series));
                    chartStatus.setText(series.getData().isEmpty() ? "No trades in this time range." : "");
                }, error -> {
                    if (request == chartRequest) {
                        chartStatus.setText(ClientApplication.message(error));
                    }
                });
    }

    private void loadPortfolio() {
        long request = ++portfolioRequest;
        fetch(api.get(API + "/portfolio", token), response -> {
            if (request != portfolioRequest) {
                return;
            }
            showPortfolio(response);
        }, error -> {
            if (request == portfolioRequest) {
                showError(error);
            }
        });
    }

    private void showPortfolio(JsonNode response) {
        cash.getItems().clear();
        shares.getItems().clear();
        for (var balance : response.path("cash")) {
            cash.getItems().add(balance.path("currency").stringValue() + "  ·  "
                    + balance.path("available").stringValue() + " available  /  "
                    + balance.path("reserved").stringValue() + " reserved");
        }
        for (var holding : response.path("shares")) {
            shares.getItems().add(holding.path("symbol").stringValue() + "  ·  "
                    + holding.path("available").asLong() + " available  /  "
                    + holding.path("reserved").asLong() + " reserved");
        }
    }

    private void logout(Button button) {
        button.setDisable(true);
        fetch(api.logout(token), response -> closeDashboard(), error -> {
            if (error instanceof ExchangeApi.RequestFailure failure && failure.status() == 401) {
                closeDashboard();
            } else {
                button.setDisable(false);
                showError(error);
            }
        });
    }

    private void closeDashboard() {
        closed = true;
        orders.deactivate();
        reconnect.stop();
        if (live != null) {
            live.abort();
            live = null;
        }
        signedOut.run();
    }

    private void connectLive() {
        if (closed) {
            return;
        }
        long generation = ++liveGeneration;
        api.subscribe(token,
                event -> Platform.runLater(() -> {
                    if (!closed && generation == liveGeneration) {
                        applyLive(event);
                    }
                }),
                code -> Platform.runLater(() -> liveDisconnected(generation, code)))
                .whenComplete((socket, error) -> Platform.runLater(() -> {
                    if (closed || generation != liveGeneration) {
                        if (socket != null) {
                            socket.abort();
                        }
                        return;
                    }
                    if (error != null) {
                        var cause = error.getCause() == null ? error : error.getCause();
                        liveDisconnected(generation, cause instanceof WebSocketHandshakeException rejected
                                && rejected.getResponse().statusCode() == 401 ? 1008 : 1011);
                        return;
                    }
                    live = socket;
                    outgoing = CompletableFuture.completedFuture(socket);
                    sendSubscription("subscribe", "portfolio", null);
                    syncBookSubscription(catalog.getSelectionModel().getSelectedItem());
                }));
    }

    private void liveDisconnected(long generation, int code) {
        if (closed || generation != liveGeneration) {
            return;
        }
        ++liveGeneration;
        if (live != null) {
            live.abort();
            live = null;
        }
        subscribedInstrument = null;
        if (code == 1008) {
            closeDashboard();
        } else {
            reconnect.playFromStart();
        }
    }

    private void syncBookSubscription(Instrument selected) {
        String next = selected == null ? null : selected.id();
        if (live == null || Objects.equals(next, subscribedInstrument)) {
            return;
        }
        if (subscribedInstrument != null) {
            sendSubscription("unsubscribe", "order-book", subscribedInstrument);
        }
        subscribedInstrument = next;
        if (next != null) {
            sendSubscription("subscribe", "order-book", next);
        }
    }

    private void sendSubscription(String action, String topic, String instrument) {
        long generation = liveGeneration;
        String message = api.subscription(action, topic, instrument);
        outgoing = outgoing.thenCompose(socket -> socket.sendText(message, true));
        outgoing.exceptionally(error -> {
            Platform.runLater(() -> liveDisconnected(generation, 1011));
            return null;
        });
    }

    private void applyLive(JsonNode event) {
        String type = event.path("type").stringValue();
        var data = event.path("data");
        if ("portfolio".equals(type)) {
            ++portfolioRequest;
            showPortfolio(data);
        } else if ("order-book".equals(type)) {
            var selected = catalog.getSelectionModel().getSelectedItem();
            if (selected != null && selected.id().equals(event.path("instrumentId").stringValue())) {
                ++bookRequest;
                showBook(selected, data);
            }
        }
    }

    private void showBook(Instrument selected, JsonNode book) {
        bids.getItems().clear();
        asks.getItems().clear();
        showLevels(bids, book.path("bids"), selected.currency());
        showLevels(asks, book.path("asks"), selected.currency());
    }


    private void fetch(CompletableFuture<JsonNode> request, Consumer<JsonNode> success, Consumer<Throwable> failure) {
        ClientApplication.complete(request, response -> {
            if (!closed) {
                success.accept(response);
            }
        }, error -> {
            if (!closed) {
                failure.accept(error);
            }
        });
    }

    private void showError(Throwable error) {
        status.setText(ClientApplication.message(error));
    }

    private static VBox section(String title, ListView<?> data, javafx.scene.Node... actions) {
        var label = new Label(title);
        label.getStyleClass().add("section-title");
        var section = new VBox(8, label, data);
        section.getChildren().addAll(actions);
        VBox.setVgrow(data, Priority.ALWAYS);
        section.setPadding(new Insets(12));
        return section;
    }

    private static String instrumentPath(Instrument instrument) {
        return API + "/instruments/" + instrument.id();
    }

    private static void showLevels(ListView<String> target, JsonNode levels, String currency) {
        for (var level : levels) {
            target.getItems().add(level.path("price").stringValue() + " " + currency
                    + "  ·  " + level.path("quantity").bigIntegerValue() + " shares");
        }
    }

    private record Instrument(String id, String symbol, String name, String currency) {
        @Override public String toString() { return symbol + "  ·  " + name; }
    }
}

