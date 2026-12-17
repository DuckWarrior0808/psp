package lt.vu.glamm.client;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

final class OrderPane extends VBox {
    private static final String PATH = "/api/v1/orders";
    private final ExchangeApi api;
    private final String token;
    private final Runnable changed;
    private final Consumer<ExchangeDashboard.Instrument> chooser;
    private final ComboBox<ExchangeDashboard.Instrument> stock = new ComboBox<>();
    private final ToggleGroup sideGroup = new ToggleGroup();
    private final ToggleButton buy = new ToggleButton("Buy");
    private final ToggleButton sell = new ToggleButton("Sell");
    private final ComboBox<String> type = new ComboBox<>();
    private final TextField quantity = new TextField();
    private final TextField price = new TextField();
    private final TextField expires = new TextField("90");
    private final Label lastPrice = new Label("Choose a stock to trade");
    private final Label estimate = new Label();
    private final Button submit = new Button();
    private final Button cancel = new Button("Cancel selected");
    private final Button more = new Button("Load more");
    private final Label status = new Label();
    private final ListView<Order> history = new ListView<>();
    private String instrument;
    private String lastPriceValue;
    private String lastCurrency;
    private boolean syncing;
    private String cursor;
    private Map<String, Object> pendingOrder;
    private String pendingKey;
    private boolean loading;
    private boolean mutating;
    private boolean closed;
    private long loadVersion;

    OrderPane(ExchangeApi api, String token, Runnable changed,
              ObservableList<ExchangeDashboard.Instrument> instruments,
              Consumer<ExchangeDashboard.Instrument> chooser) {
        super(14);
        this.api = api;
        this.token = token;
        this.changed = changed;
        this.chooser = chooser;
        setPadding(new Insets(14));
        getStyleClass().add("order-pane");

        stock.setItems(instruments);
        stock.setPromptText("Choose a stock");
        stock.setMaxWidth(Double.MAX_VALUE);
        stock.getStyleClass().add("stock-picker");
        stock.setCellFactory(list -> new StockCell());
        stock.setButtonCell(new StockCell());
        stock.setOnAction(event -> {
            var chosen = stock.getValue();
            if (!syncing && chosen != null && !chosen.id().equals(instrument)) {
                chooser.accept(chosen);
            }
        });

        buy.setToggleGroup(sideGroup);
        sell.setToggleGroup(sideGroup);
        buy.getStyleClass().add("side-buy");
        sell.getStyleClass().add("side-sell");
        for (var toggle : new ToggleButton[] {buy, sell}) {
            toggle.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(toggle, Priority.ALWAYS);
        }
        buy.setSelected(true);
        sideGroup.selectedToggleProperty().addListener((observable, old, selected) -> {
            if (selected == null && old != null) {
                old.setSelected(true);
            }
            updateSubmitLabel();
        });

        type.getItems().addAll("LIMIT", "MARKET");
        type.getSelectionModel().selectFirst();
        type.setMaxWidth(Double.MAX_VALUE);
        quantity.setPromptText("e.g. 10");
        price.setPromptText("Price per share");
        expires.setPromptText("1–90");
        expires.setAccessibleText("Days until expiry");
        type.setOnAction(event -> {
            boolean market = "MARKET".equals(type.getValue());
            price.setDisable(market);
            expires.setDisable(market);
            updateEstimate();
        });
        quantity.textProperty().addListener((observable, old, text) -> updateEstimate());
        price.textProperty().addListener((observable, old, text) -> updateEstimate());

        submit.getStyleClass().add("primary");
        submit.setMaxWidth(Double.MAX_VALUE);
        submit.setOnAction(event -> submitOrder());
        lastPrice.getStyleClass().add("ticket-price");
        estimate.getStyleClass().add("ticket-estimate");
        status.setWrapText(true);
        status.getStyleClass().add("status");

        var form = new GridPane();
        form.setHgap(12);
        form.setVgap(10);
        form.addRow(0, fieldLabel("Stock"), stock);
        form.addRow(1, fieldLabel("Side"), new HBox(buy, sell));
        form.addRow(2, fieldLabel("Order type"), type);
        form.addRow(3, fieldLabel("Shares"), quantity);
        form.addRow(4, fieldLabel("Limit price"), price);
        form.addRow(5, fieldLabel("Expires in (days)"), expires);
        var grow = new ColumnConstraints();
        grow.setHgrow(Priority.ALWAYS);
        form.getColumnConstraints().addAll(new ColumnConstraints(), grow);

        var ticketTitle = new Label("New order");
        ticketTitle.getStyleClass().add("section-title");
        var ticket = new VBox(12, ticketTitle, lastPrice, form, estimate, submit, status);
        ticket.getStyleClass().add("order-ticket");
        ticket.setMinWidth(300);
        ticket.setPrefWidth(350);
        ticket.setMaxWidth(400);

        history.setPlaceholder(new Label("No orders"));
        history.getSelectionModel().selectedItemProperty().addListener((observable, old, selected) -> updateButtons());
        history.setCellFactory(list -> new OrderCell());
        cancel.setOnAction(event -> cancelOrder());
        more.setOnAction(event -> load(cursor));
        var title = new Label("Your orders");
        title.getStyleClass().add("section-title");
        var historyBox = new VBox(10, title, history, new HBox(8, cancel, more));
        historyBox.getStyleClass().add("order-history");
        VBox.setVgrow(history, Priority.ALWAYS);
        HBox.setHgrow(historyBox, Priority.ALWAYS);

        var columns = new HBox(14, ticket, historyBox);
        columns.setAlignment(Pos.TOP_LEFT);
        VBox.setVgrow(columns, Priority.ALWAYS);
        getChildren().add(columns);
        updateSubmitLabel();
        updateEstimate();
        updateButtons();
    }

    void selectInstrument(ExchangeDashboard.Instrument selected) {
        instrument = selected == null ? null : selected.id();
        syncing = true;
        try {
            stock.setValue(selected);
        } finally {
            syncing = false;
        }
        lastPriceValue = null;
        lastCurrency = selected == null ? null : selected.currency();
        lastPrice.setText(selected == null ? "Choose a stock to trade" : "Loading price…");
        updateEstimate();
        updateButtons();
    }

    void showLastPrice(String value, String currency) {
        lastPriceValue = value;
        lastCurrency = currency;
        lastPrice.setText(value == null ? "No trades yet" : "Last trade: " + value + " " + currency);
        updateEstimate();
    }

    void refresh() {
        cursor = null;
        load(null);
    }

    void deactivate() {
        closed = true;
    }

    private void load(String next) {
        long version = ++loadVersion;
        loading = true;
        updateButtons();
        ClientApplication.complete(api.get(PATH + (next == null ? "" : "?cursor=" + next), token), response -> {
            if (closed || version != loadVersion) {
                return;
            }
            if (next == null) {
                history.getItems().clear();
            }
            for (var item : response.path("items")) {
                history.getItems().add(new Order(item.path("id").stringValue(), item.path("symbol").stringValue(),
                        item.path("side").stringValue(), item.path("type").stringValue(), item.path("quantity").decimalValue(),
                        item.path("filledQuantity").decimalValue(), item.path("price").stringValue(), item.path("status").stringValue(),
                        item.path("filledValue").stringValue(), item.path("currency").stringValue(),
                        item.path("expiresAt").stringValue()));
            }
            cursor = response.path("nextCursor").stringValue();
            loading = false;
            updateButtons();
        }, failure -> {
            if (!closed && version == loadVersion) {
                loading = false;
                updateButtons();
                status.setText(ClientApplication.message(failure));
            }
        });
    }

    private void submitOrder() {
        BigDecimal number;
        try {
            number = new BigDecimal(quantity.getText().strip());
            if (number.signum() <= 0 || number.stripTrailingZeros().scale() > 8
                    || number.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException invalid) {
            status.setText("Enter a positive quantity with at most eight decimal places.");
            return;
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("instrumentId", instrument);
        body.put("side", side());
        body.put("type", type.getValue());
        body.put("quantity", number);
        if ("LIMIT".equals(type.getValue())) {
            String limit = price.getText().strip();
            if (!limit.matches("[0-9]{1,12}(?:\\.[0-9]{1,8})?") || new BigDecimal(limit).signum() == 0) {
                status.setText("Enter a positive limit price, using a decimal point.");
                return;
            }
            body.put("price", limit);
            try {
                int days = Integer.parseInt(expires.getText().strip());
                if (days < 1 || days > 90) {
                    throw new NumberFormatException();
                }
                body.put("expirationDays", days);
            } catch (NumberFormatException invalid) {
                status.setText("Enter an expiry from 1 to 90 days.");
                return;
            }
        }
        if (!body.equals(pendingOrder)) {
            pendingOrder = Map.copyOf(body);
            pendingKey = UUID.randomUUID().toString();
        }

        mutating = true;
        updateButtons();
        status.setText("Placing order…");
        if ("MARKET".equals(body.get("type"))) {
            ClientApplication.complete(api.post(PATH + "/preview", body, token, null), quote -> {
                if (closed) {
                    return;
                }
                var fill = quote.path("filledQuantity").decimalValue();
                if (fill.signum() > 0 && fill.compareTo(number) < 0) {
                    String total = quote.path("total").stringValue();
                    var confirmation = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.CONFIRMATION,
                            display(fill) + " of " + display(number) + " shares can be filled for " + total + " "
                                    + quote.path("currency").stringValue() + ". Execute this partial order?",
                            javafx.scene.control.ButtonType.OK, javafx.scene.control.ButtonType.CANCEL);
                    confirmation.initOwner(getScene().getWindow());
                    confirmation.setTitle("Confirm partial execution");
                    confirmation.setHeaderText(null);
                    if (confirmation.showAndWait().orElse(javafx.scene.control.ButtonType.CANCEL)
                            != javafx.scene.control.ButtonType.OK) {
                        mutating = false;
                        updateButtons();
                        status.setText("Order was not submitted.");
                        return;
                    }
                    body.put("confirmedQuantity", fill);
                    body.put("confirmedTotal", total);
                }
                sendOrder(number, body);
            }, this::mutationFailed);
        } else {
            sendOrder(number, body);
        }
    }

    private void sendOrder(BigDecimal number, Map<String, Object> body) {
        ClientApplication.complete(api.post(PATH, body, token, pendingKey), response -> {
            if (closed) {
                return;
            }
            pendingOrder = null;
            pendingKey = null;
            mutationComplete(response.path("status").stringValue() + "  ·  "
                    + display(response.path("filledQuantity").decimalValue()) + " of " + display(number) + " shares filled");
        }, this::mutationFailed);
    }

    private void cancelOrder() {
        var order = history.getSelectionModel().getSelectedItem();
        if (order == null || !"OPEN".equals(order.status())) {
            return;
        }
        mutating = true;
        updateButtons();
        status.setText("Cancelling order…");
        ClientApplication.complete(api.delete(PATH + "/" + order.id(), token), response -> {
            if (!closed) {
                mutationComplete("Order cancelled.");
            }
        }, this::mutationFailed);
    }

    private void mutationComplete(String message) {
        mutating = false;
        status.setText(message);
        refresh();
        changed.run();
    }

    private void mutationFailed(Throwable failure) {
        if (!closed) {
            mutating = false;
            updateButtons();
            status.setText(ClientApplication.message(failure));
        }
    }

    private void updateButtons() {
        var order = history.getSelectionModel().getSelectedItem();
        submit.setDisable(mutating || instrument == null);
        cancel.setDisable(mutating || loading || order == null || !"OPEN".equals(order.status()));
        more.setDisable(loading || cursor == null);
    }

    private String side() {
        return sell.isSelected() ? "SELL" : "BUY";
    }

    private void updateSubmitLabel() {
        boolean selling = sell.isSelected();
        submit.setText(selling ? "Place sell order" : "Place buy order");
        submit.getStyleClass().removeAll("buy-action", "sell-action");
        submit.getStyleClass().add(selling ? "sell-action" : "buy-action");
    }

    private void updateEstimate() {
        String unit = "MARKET".equals(type.getValue()) ? lastPriceValue : price.getText().strip();
        try {
            var shares = new BigDecimal(quantity.getText().strip());
            var each = new BigDecimal(unit);
            if (shares.signum() > 0 && each.signum() > 0) {
                estimate.setText("Estimated total: " + shares.multiply(each).setScale(2, RoundingMode.HALF_UP).toPlainString()
                        + (lastCurrency == null ? "" : " " + lastCurrency));
                return;
            }
        } catch (NumberFormatException | NullPointerException invalid) {
            // no estimate until both values are valid
        }
        estimate.setText("Estimated total: —");
    }

    private static Label fieldLabel(String text) {
        var label = new Label(text);
        label.getStyleClass().add("field-label");
        return label;
    }

    private static String display(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    static final class StockCell extends ListCell<ExchangeDashboard.Instrument> {
        @Override protected void updateItem(ExchangeDashboard.Instrument item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setText(null);
                setGraphic(null);
                return;
            }
            var symbol = new Label(item.symbol());
            symbol.getStyleClass().add("stock-symbol");
            var name = new Label(item.name() + "  ·  " + item.currency());
            name.getStyleClass().add("stock-name");
            var row = new HBox(8, symbol, name);
            row.setAlignment(Pos.CENTER_LEFT);
            setText(null);
            setGraphic(row);
        }
    }

    private static final class OrderCell extends ListCell<Order> {
        @Override protected void updateItem(Order item, boolean empty) {
            super.updateItem(item, empty);
            getStyleClass().removeAll("order-buy", "order-sell");
            if (empty || item == null) {
                setText(null);
                return;
            }
            setText(item.toString());
            getStyleClass().add("SELL".equals(item.side()) ? "order-sell" : "order-buy");
        }
    }

    private record Order(String id, String symbol, String side, String type, BigDecimal quantity,
                         BigDecimal filled, String price, String status, String value, String currency, String expiresAt) {
        @Override public String toString() {
            return symbol + "  ·  " + side + " " + type + (price == null ? "" : " @ " + price)
                    + "  ·  " + display(filled) + "/" + display(quantity) + " filled  ·  " + status
                    + (filled.signum() == 0 ? "" : "  ·  " + value + " " + currency)
                    + ("OPEN".equals(status) && expiresAt != null
                            ? "  ·  expires " + java.time.OffsetDateTime.parse(expiresAt).toLocalDate() : "");
        }
    }
}
