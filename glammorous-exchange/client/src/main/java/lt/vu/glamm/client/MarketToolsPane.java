package lt.vu.glamm.client;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

final class MarketToolsPane extends VBox {
    private static final String STOP = "/api/v1/stop-orders";
    private static final String ALERT = "/api/v1/price-alerts";
    private final ExchangeApi api;
    private final String token;
    private final Label status = new Label();
    private final ListView<Entry> stops = new ListView<>();
    private final ListView<Entry> alerts = new ListView<>();
    private final Button addStop = new Button("Place stop-limit");
    private final Button addAlert = new Button("Create price alert");
    private final Timeline updates = new Timeline(new KeyFrame(Duration.seconds(3), event -> refresh()));
    private String instrument;
    private Map<String, ?> retryBody;
    private String retryKey;
    private boolean closed;
    private boolean foreground;
    private int triggeredCount;
    private boolean alertBaseline;

    MarketToolsPane(ExchangeApi api, String token) {
        super(10);
        this.api = api;
        this.token = token;
        setPadding(new Insets(12));
        status.setWrapText(true);
        var side = menu("BUY", "SELL");
        var trigger = field("Trigger price");
        var limit = field("Limit price");
        var quantity = field("Shares");
        var days = field("Expiry days");
        days.setText("90");
        addStop.setOnAction(event -> {
            try {
                var shares = new BigDecimal(quantity.getText().strip());
                int duration = Integer.parseInt(days.getText().strip());
                if (shares.signum() <= 0 || shares.stripTrailingZeros().scale() > 8 || duration < 1 || duration > 90) {
                    throw new NumberFormatException();
                }
                var body = Map.of("instrumentId", instrument, "side", side.getValue(), "quantity", shares,
                        "triggerPrice", trigger.getText().strip(), "limitPrice", limit.getText().strip(), "expirationDays", duration);
                if (!body.equals(retryBody)) {
                    retryBody = body;
                    retryKey = UUID.randomUUID().toString();
                }
                submit(STOP, body, retryKey, addStop);
            } catch (NumberFormatException invalid) {
                status.setText("Enter a positive share quantity and an expiry from 1 to 90 days.");
            }
        });

        var direction = menu("ABOVE", "BELOW");
        var target = field("Target price");
        addAlert.setOnAction(event -> submit(ALERT, Map.of("instrumentId", instrument,
                "direction", direction.getValue(), "targetPrice", target.getText().strip()), null, addAlert));
        var stopForm = new javafx.scene.layout.FlowPane(6, 6, side, trigger, limit, quantity, days, addStop);
        var alertForm = new HBox(6, direction, target, addAlert);
        var stopSection = section("Stop-limit orders", stopForm, stops, STOP);
        var alertSection = section("Price alerts", alertForm, alerts, ALERT);
        VBox.setVgrow(stopSection, Priority.ALWAYS);
        VBox.setVgrow(alertSection, Priority.ALWAYS);
        getChildren().addAll(status, stopSection, alertSection);
        updates.setCycleCount(Timeline.INDEFINITE);
        updateButtons();
    }

    void selectInstrument(String id) {
        instrument = id;
        updateButtons();
    }

    void setForeground(boolean visible) {
        foreground = visible;
        if (visible) {
            refresh();
        }
    }

    void start() {
        refresh();
        updates.play();
    }

    void stop() {
        closed = true;
        updates.stop();
    }

    private VBox section(String title, javafx.scene.Node form, ListView<Entry> list, String path) {
        var heading = new Label(title);
        heading.getStyleClass().add("section-title");
        list.setPlaceholder(new Label("No " + title.toLowerCase(java.util.Locale.ROOT)));
        var cancel = new Button("Cancel selected");
        cancel.setDisable(true);
        list.getSelectionModel().selectedItemProperty().addListener((observable, old, selected) ->
                cancel.setDisable(selected == null || !selected.cancellable()));
        cancel.setOnAction(event -> {
            var selected = list.getSelectionModel().getSelectedItem();
            if (selected == null || !selected.cancellable()) {
                return;
            }
            cancel.setDisable(true);
            ClientApplication.complete(api.delete(path + "/" + selected.id(), token), result -> refresh(), error -> {
                if (!closed) {
                    status.setText(ClientApplication.message(error));
                    cancel.setDisable(false);
                }
            });
        });
        VBox.setVgrow(list, Priority.ALWAYS);
        return new VBox(6, heading, form, list, cancel);
    }

    private void submit(String path, Map<String, ?> body, String key, Button button) {
        button.setDisable(true);
        ClientApplication.complete(api.post(path, body, token, key), result -> {
            if (!closed) {
                if (STOP.equals(path)) {
                    retryBody = null;
                    retryKey = null;
                }
                updateButtons();
                status.setText(STOP.equals(path) ? "Stop order recorded." : "Price alert recorded.");
                refresh();
            }
        }, error -> {
            if (!closed) {
                updateButtons();
                status.setText(ClientApplication.message(error));
            }
        });
    }

    private void refresh() {
        if (closed) {
            return;
        }
        if (foreground) {
            ClientApplication.complete(api.get(STOP, token), result -> {
                if (closed) {
                    return;
                }
                var entries = new java.util.ArrayList<Entry>();
                for (var item : result) {
                    String state = item.path("status").stringValue();
                    entries.add(new Entry(item.path("id").stringValue(),
                            item.path("symbol").stringValue() + "  ·  " + item.path("side").stringValue()
                                    + " " + item.path("quantity").decimalValue().stripTrailingZeros().toPlainString()
                                    + "  ·  trigger " + item.path("triggerPrice").stringValue()
                                    + "  ·  limit " + item.path("limitPrice").stringValue() + "  ·  " + state
                                    + (item.path("failureCode").isString() ? " (" + item.path("failureCode").stringValue() + ")" : ""),
                            "WAITING".equals(state)));
                }
                show(stops, entries);
            }, this::showFailure);
        }
        ClientApplication.complete(api.get(ALERT, token), result -> {
            if (closed) {
                return;
            }
            var entries = new java.util.ArrayList<Entry>();
            int triggered = 0;
            for (var item : result) {
                String at = item.path("triggeredPrice").stringValue();
                boolean cancelled = item.path("cancelled").asBoolean();
                if (at != null) {
                    triggered++;
                }
                entries.add(new Entry(item.path("id").stringValue(),
                        item.path("symbol").stringValue() + "  ·  " + item.path("direction").stringValue() + " "
                                + item.path("targetPrice").stringValue() + " " + item.path("currency").stringValue()
                                + (at != null ? "  ·  triggered at " + at : cancelled ? "  ·  cancelled" : "  ·  waiting"),
                        at == null && !cancelled));
            }
            show(alerts, entries);
            if (alertBaseline && triggered > triggeredCount) {
                status.setText("A price alert has triggered.");
                if (!foreground && getScene() != null) {
                    var notice = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.INFORMATION,
                            "One or more targets were reached. See Market tools for details.");
                    notice.initOwner(getScene().getWindow());
                    notice.setTitle("Price alert");
                    notice.setHeaderText(null);
                    notice.show();
                }
            }
            triggeredCount = triggered;
            alertBaseline = true;
        }, this::showFailure);
    }

    private void showFailure(Throwable error) {
        if (!closed && foreground) {
            status.setText(ClientApplication.message(error));
        }
    }

    private void updateButtons() {
        addStop.setDisable(instrument == null);
        addAlert.setDisable(instrument == null);
    }

    private static void show(ListView<Entry> list, java.util.List<Entry> items) {
        if (!list.getItems().equals(items)) {
            var selected = list.getSelectionModel().getSelectedItem();
            list.getItems().setAll(items);
            if (selected != null) {
                items.stream().filter(item -> item.id().equals(selected.id())).findFirst()
                        .ifPresent(list.getSelectionModel()::select);
            }
        }
    }

    private static TextField field(String prompt) {
        var field = new TextField();
        field.setPromptText(prompt);
        field.setPrefColumnCount(7);
        field.setAccessibleText(prompt);
        return field;
    }

    private static ComboBox<String> menu(String first, String second) {
        var menu = new ComboBox<String>();
        menu.getItems().addAll(first, second);
        menu.getSelectionModel().selectFirst();
        return menu;
    }

    private record Entry(String id, String label, boolean cancellable) {
        @Override public String toString() { return label; }
    }
}

