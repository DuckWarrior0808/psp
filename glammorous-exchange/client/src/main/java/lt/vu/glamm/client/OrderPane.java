package lt.vu.glamm.client;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

final class OrderPane extends VBox {
    private static final String PATH = "/api/v1/orders";
    private final ExchangeApi api;
    private final String token;
    private final Runnable changed;
    private final ComboBox<String> side = new ComboBox<>();
    private final ComboBox<String> type = new ComboBox<>();
    private final TextField quantity = new TextField();
    private final TextField price = new TextField();
    private final TextField expires = new TextField("90");
    private final Button submit = new Button("Place order");
    private final Button cancel = new Button("Cancel selected");
    private final Button more = new Button("Load more");
    private final Label status = new Label();
    private final ListView<Order> history = new ListView<>();
    private String instrument;
    private String cursor;
    private Map<String, Object> pendingOrder;
    private String pendingKey;
    private boolean loading;
    private boolean mutating;
    private boolean closed;
    private long loadVersion;

    OrderPane(ExchangeApi api, String token, Runnable changed) {
        super(12);
        this.api = api;
        this.token = token;
        this.changed = changed;
        setPadding(new Insets(12));

        side.getItems().addAll("BUY", "SELL");
        side.getSelectionModel().selectFirst();
        type.getItems().addAll("LIMIT", "MARKET");
        type.getSelectionModel().selectFirst();
        quantity.setPromptText("Shares");
        quantity.setPrefColumnCount(8);
        price.setPromptText("Limit price");
        price.setPrefColumnCount(9);
        expires.setPromptText("Days until expiry");
        expires.setPrefColumnCount(5);
        expires.setAccessibleText("Days until expiry");
        type.setOnAction(event -> {
            boolean market = "MARKET".equals(type.getValue());
            price.setDisable(market);
            expires.setDisable(market);
        });
        submit.getStyleClass().add("primary");
        submit.setOnAction(event -> submitOrder());

        history.setPlaceholder(new Label("No orders"));
        history.getSelectionModel().selectedItemProperty().addListener((observable, old, selected) -> updateButtons());
        VBox.setVgrow(history, Priority.ALWAYS);
        cancel.setOnAction(event -> cancelOrder());
        more.setOnAction(event -> load(cursor));
        status.setWrapText(true);
        var title = new Label("Your orders");
        title.getStyleClass().add("section-title");
        getChildren().addAll(new javafx.scene.layout.FlowPane(8, 8, side, type, quantity, price, new HBox(4, new Label("Days"), expires), submit), status, title,
                history, new HBox(8, cancel, more));
        updateButtons();
    }

    void selectInstrument(String id) {
        instrument = id;
        updateButtons();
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
        body.put("side", side.getValue());
        body.put("type", type.getValue());
        body.put("quantity", number);
        if ("LIMIT".equals(type.getValue())) {
            String limit = price.getText().strip();
            if (!limit.matches("[0-9]{1,12}(?:\\.[0-9]{1,8})?") || new java.math.BigDecimal(limit).signum() == 0) {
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

    private static String display(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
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

