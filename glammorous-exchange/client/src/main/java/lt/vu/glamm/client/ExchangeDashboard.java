package lt.vu.glamm.client;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
    private final boolean companyAccount;
    private final boolean adminAccount;
    private final java.util.prefs.Preferences preferences = java.util.prefs.Preferences.userNodeForPackage(ExchangeDashboard.class);
    private JsonNode latestPortfolio;
    private final ListView<String> listedStocks = new ListView<>();
    private final Label companyValue = new Label();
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
    private final MarketToolsPane marketTools;
    private long catalogRequest;
    private String query = "";
    private final Label marketPrice = new Label();
    private final Label valuation = new Label();
    private final ComboBox<String> primaryCurrency = new ComboBox<>();
    private String savedCurrency;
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
        this.companyAccount = "COMPANY".equals(accountType);
        this.adminAccount = "ADMIN".equals(accountType);
        orders = new OrderPane(api, token, this::refreshMarket, catalog.getItems(),
                chosen -> catalog.getSelectionModel().select(chosen));
        marketTools = new MarketToolsPane(api, token);
        reconnect.setOnFinished(event -> connectLive());

        var heading = new Label("◆ GLAMMorous Exchange");
        heading.getStyleClass().add("heading");
        var space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        var refresh = new Button("Refresh data");
        refresh.setOnAction(event -> refreshDetails());
        var logout = new Button("Sign out");
        logout.setOnAction(event -> logout(logout));
        var role = new Label(switch (accountType) {
            case "COMPANY" -> "Company";
            case "ADMIN" -> "Administrator";
            default -> "Trader";
        });
        role.getStyleClass().add("account-role");
        var header = new HBox(12, heading, role, space, refresh, logout);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("top-bar");
        setTop(header);

        catalog.setPlaceholder(new Label("No instruments available"));
        catalog.setCellFactory(list -> new OrderPane.StockCell());
        catalog.getSelectionModel().selectedItemProperty().addListener((observable, old, selected) -> loadInstrument(selected));
        more.setDisable(true);
        more.setOnAction(event -> loadCatalog(cursor));
        var actions = new AccountActions(api, token);
        var search = new javafx.scene.control.TextField();
        search.setPromptText("Symbol or company");
        var find = new Button("Search");
        Runnable searchCatalog = () -> {
            query = search.getText().strip();
            loadCatalog(null);
        };
        search.setOnAction(event -> searchCatalog.run());
        find.setOnAction(event -> searchCatalog.run());
        var catalogPanel = section("Instruments", catalog, more);
        HBox.setHgrow(search, Priority.ALWAYS);
        catalogPanel.getChildren().add(1, new HBox(6, search, find));
        if (companyAccount) {
            var issue = new Button("Issue shares");
            issue.setOnAction(event -> actions.issue(getScene().getWindow(), () -> {
                status.setText("Listing submitted.");
                loadCatalog(null);
                loadPortfolio();
                loadCompany();
            }));
            catalogPanel.getChildren().add(issue);
        }
        catalogPanel.setMinWidth(210);
        catalogPanel.getStyleClass().add("catalog-panel");

        bids.setPlaceholder(new Label("No bids"));
        bids.getStyleClass().add("bid-list");
        asks.getStyleClass().add("ask-list");
        asks.setPlaceholder(new Label("No asks"));
        var bidPanel = section("Bids", bids);
        bidPanel.getStyleClass().add("bid-panel");
        var askPanel = section("Asks", asks);
        askPanel.getStyleClass().add("ask-panel");
        var bookPanel = new HBox(12, bidPanel, askPanel);
        bookPanel.getChildren().forEach(node -> HBox.setHgrow(node, Priority.ALWAYS));
        bookPanel.setPadding(new Insets(12));

        var x = new CategoryAxis();
        x.setLabel("Time (local)");
        var y = new NumberAxis();
        y.setForceZeroInRange(false);
        chart = new LineChart<>(x, y);
        chart.setAnimated(false);
        chart.setLegendVisible(false);
        interval.getItems().addAll("1H", "1D", "1W", "1M");
        interval.getSelectionModel().selectFirst();
        interval.setOnAction(event -> loadChart(catalog.getSelectionModel().getSelectedItem()));
        var chartPanel = new VBox(8, new HBox(10, new Label("Price history range"), interval), chartStatus, chart);
        VBox.setVgrow(chart, Priority.ALWAYS);
        chartPanel.setPadding(new Insets(12));

        cash.setPlaceholder(new Label("No cash balances"));
        shares.setPlaceholder(new Label("No share holdings"));
        primaryCurrency.getItems().addAll("EUR", "USD");
        primaryCurrency.setDisable(true);
        var saveCurrency = new Button("Set primary currency");
        saveCurrency.disableProperty().bind(primaryCurrency.disabledProperty());
        saveCurrency.setOnAction(event -> fetch(api.post(API + "/portfolio/primary-currency",
                java.util.Map.of("currency", primaryCurrency.getValue()), token, null), response -> {
                    status.setText("Primary currency saved.");
                    loadPortfolio();
                }, this::showError));
        valuation.setWrapText(true);
        var cashPanel = section("Cash balances", cash, new HBox(6, primaryCurrency, saveCurrency), valuation);
        var export = new Button("Export portfolio CSV");
        export.setOnAction(event -> {
            if (latestPortfolio == null) {
                status.setText("Load the portfolio before exporting.");
                return;
            }
            try {
                if (PortfolioReport.save(getScene().getWindow(), latestPortfolio)) {
                    status.setText("Portfolio report saved.");
                }
            } catch (java.io.IOException error) {
                status.setText("The portfolio report could not be saved.");
            }
        });
        cashPanel.getChildren().add(export);
        if ("TRADER".equals(accountType)) {
            var transfer = new Button("Simulated cash transfer");
            transfer.disableProperty().bind(primaryCurrency.disabledProperty());
            transfer.setOnAction(event -> actions.transfer(getScene().getWindow(), savedCurrency, () -> {
                status.setText("Transfer recorded.");
                loadPortfolio();
            }));
            cashPanel.getChildren().add(transfer);
        }
        var portfolio = new HBox(12, cashPanel, section("Share holdings", shares));
        portfolio.getChildren().forEach(node -> HBox.setHgrow(node, Priority.ALWAYS));
        portfolio.setPadding(new Insets(12));

        selectedName.getStyleClass().add("instrument-title");
        marketPrice.getStyleClass().add("market-price");
        marketPrice.managedProperty().bind(marketPrice.textProperty().isNotEmpty());
        var marketTabs = new TabPane(new Tab("Trade", orders), new Tab("Order book", bookPanel), new Tab("VWAP chart", chartPanel), new Tab("Portfolio", portfolio));
        if (companyAccount) {
            listedStocks.setPlaceholder(new Label("No shares issued"));
            var overview = section("Listed stocks", listedStocks);
            overview.getChildren().add(1, companyValue);
            var companyTab = new Tab("Company", overview);
            companyTab.setOnSelectionChanged(event -> {
                if (companyTab.isSelected()) {
                    loadCompany();
                }
            });
            marketTabs.getTabs().add(companyTab);
        }
        var toolsTab = new Tab("Market tools", marketTools);
        toolsTab.setOnSelectionChanged(event -> marketTools.setForeground(toolsTab.isSelected()));
        if (!adminAccount) {
            marketTabs.getTabs().add(toolsTab);
        } else {
            marketTabs.getTabs().removeIf(tab -> "Trade".equals(tab.getText()));
        }
        if (adminAccount || companyAccount) {
            var review = new ListingReviewPane(api, token, adminAccount);
            var reviewTab = new Tab(adminAccount ? "Listing review" : "Listing requests", review);
            reviewTab.setOnSelectionChanged(event -> {
                if (reviewTab.isSelected()) {
                    review.refresh();
                }
            });
            marketTabs.getTabs().add(reviewTab);
        }
        marketTabs.getTabs().add(new Tab("Settings", settings()));
        applyPreferences();
        marketTabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        VBox.setVgrow(marketTabs, Priority.ALWAYS);
        var detail = new VBox(12, selectedName, marketPrice, marketTabs);
        detail.getStyleClass().add("instrument-panel");
        var split = new SplitPane(catalogPanel, detail);
        split.setDividerPositions(0.25);
        split.getStyleClass().add("market-workspace");
        setCenter(split);

        status.getStyleClass().add("status");
        status.setWrapText(true);
        BorderPane.setMargin(status, new Insets(8, 16, 8, 16));
        setBottom(status);
    }

    void load() {
        connectLive();
        if (!adminAccount) {
            marketTools.start();
        }
        orders.refresh();
        loadCatalog(null);
        loadPortfolio();
    }

    private void loadCatalog(String next) {
        long request = ++catalogRequest;
        more.setDisable(true);
        if (next == null) {
            cursor = null;
        }
        String suffix = "?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + (next == null ? "" : "&cursor=" + next);
        fetch(api.get(API + "/instruments" + suffix, token), response -> {
            if (request != catalogRequest) {
                return;
            }
            var selected = catalog.getSelectionModel().getSelectedItem();
            if (next == null) {
                catalog.getItems().clear();
            }
            for (var item : response.path("items")) {
                catalog.getItems().add(new Instrument(item.path("id").stringValue(), item.path("symbol").stringValue(),
                        item.path("companyName").stringValue(), item.path("currency").stringValue(),
                        item.path("referenceProduct").isString() ? item.path("referenceProduct").stringValue() : null));
            }
            catalog.setPlaceholder(new Label(query.isEmpty() ? "No instruments available" : "No matching instruments"));
            cursor = response.path("nextCursor").stringValue();
            more.setDisable(cursor == null);
            if (next == null && selected != null && catalog.getItems().contains(selected)) {
                catalog.getSelectionModel().select(selected);
            }
            if (catalog.getSelectionModel().isEmpty() && !catalog.getItems().isEmpty()) {
                catalog.getSelectionModel().selectFirst();
            }
        }, error -> {
            if (request == catalogRequest) {
                more.setDisable(cursor == null);
                showError(error);
            }
        });
    }

    private void refreshDetails() {
        status.setText("");
        loadCatalog(null);
        orders.refresh();
        refreshMarket();
        loadCompany();
    }

    private void refreshMarket() {
        loadInstrument(catalog.getSelectionModel().getSelectedItem());
        loadPortfolio();
    }

    private void loadInstrument(Instrument selected) {
        orders.selectInstrument(selected);
        marketTools.selectInstrument(selected == null ? null : selected.id());
        syncBookSubscription(selected);
        bids.getItems().clear();
        asks.getItems().clear();
        marketPrice.setText("");
        long request = ++bookRequest;
        if (selected == null) {
            selectedName.setText("Select an instrument");
        } else {
            selectedName.setText(selected.symbol() + "  ·  " + selected.name()
                    + (selected.reference() == null ? "" : "  ·  follows " + selected.reference()));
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
        String range = interval.getValue();
        String bucket = switch (range) {
            case "1H" -> "1m";
            case "1D" -> "5m";
            case "1W" -> "1h";
            default -> "1d";
        };
        Duration window = switch (range) {
            case "1H" -> Duration.ofHours(1);
            case "1D" -> Duration.ofDays(1);
            case "1W" -> Duration.ofDays(7);
            default -> Duration.ofDays(30);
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

    private VBox settings() {
        var dark = new javafx.scene.control.CheckBox("Dark theme");
        dark.setSelected(preferences.getBoolean("dark", false));
        var textSize = new ComboBox<Integer>();
        textSize.getItems().addAll(12, 13, 15, 17, 19);
        textSize.setValue(preferences.getInt("textSize", 13));
        dark.setOnAction(event -> {
            preferences.putBoolean("dark", dark.isSelected());
            applyPreferences();
        });
        textSize.setOnAction(event -> {
            preferences.putInt("textSize", textSize.getValue());
            applyPreferences();
        });
        var label = new Label("Text size");
        label.setLabelFor(textSize);
        var panel = new VBox(10, dark, new HBox(8, label, textSize));
        panel.setPadding(new Insets(16));
        return panel;
    }

    private void applyPreferences() {
        setStyle("-fx-font-size: " + preferences.getInt("textSize", 13) + "px;");
        getStyleClass().remove("dark");
        if (preferences.getBoolean("dark", false)) {
            getStyleClass().add("dark");
        }
    }


    private void loadCompany() {
        if (!companyAccount) {
            return;
        }
        fetch(api.get(API + "/instruments/company", token), response -> {
            String currency = response.path("currency").stringValue();
            companyValue.setText(response.path("sharesOutstanding").bigIntegerValue() + " shares issued  ·  Market value: "
                    + amount(response, "marketValue", currency));
            listedStocks.getItems().clear();
            for (var stock : response.path("stocks")) {
                String change = stock.path("change24h").stringValue();
                listedStocks.getItems().add(stock.path("symbol").stringValue() + "  ·  "
                        + stock.path("sharesOutstanding").asLong() + " shares  ·  "
                        + amount(stock, "price", stock.path("currency").stringValue())
                        + (change == null ? "" : "  ·  24h " + change + "%"));
            }
        }, this::showError);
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
        latestPortfolio = response;
        String code = response.path("primaryCurrency").stringValue();
        savedCurrency = code;
        if (code != null && primaryCurrency.isDisabled()) {
            primaryCurrency.setValue(code);
            primaryCurrency.setDisable(false);
        }
        var values = response.path("valuation");
        valuation.setText("Primary: " + code + "  ·  Total: " + amount(values, "total", code)
                + "\nInvested market value: " + amount(values, "investedValue", code)
                + "\nUnrealized P/L: " + amount(values, "profitLoss", code)
                + (values.path("returnPercentage").isString() ? " (" + values.path("returnPercentage").stringValue() + "%)" : ""));
        cash.getItems().clear();
        shares.getItems().clear();
        for (var balance : response.path("cash")) {
            cash.getItems().add(balance.path("currency").stringValue() + "  ·  "
                    + balance.path("available").stringValue() + " available  /  "
                    + balance.path("reserved").stringValue() + " reserved");
        }
        for (var holding : response.path("shares")) {
            shares.getItems().add(holding.path("symbol").stringValue() + "  ·  "
                    + holding.path("available").decimalValue().stripTrailingZeros().toPlainString() + " available  /  "
                    + holding.path("reserved").decimalValue().stripTrailingZeros().toPlainString() + " reserved  ·  "
                    + amount(holding, "marketValue", holding.path("currency").stringValue()));
        }
    }

    private static String amount(JsonNode node, String key, String currency) {
        String value = node.path(key).stringValue();
        return value == null ? "—" : value + " " + currency;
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
        marketTools.stop();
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
        String price = book.path("currentPrice").stringValue();
        orders.showLastPrice(price, selected.currency());
        marketPrice.setText((price == null ? "No trades yet" : "Last trade: " + price + " " + selected.currency())
                + "  ·  " + book.path("sharesOutstanding").asLong() + " shares issued");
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
                    + "  ·  " + level.path("quantity").decimalValue().stripTrailingZeros().toPlainString() + " shares");
        }
    }

    record Instrument(String id, String symbol, String name, String currency, String reference) {
        @Override public String toString() { return symbol + "  ·  " + name; }
    }
}

