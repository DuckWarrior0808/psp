package lt.vu.glamm.client;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

final class AccountActions {
    private final ExchangeApi api;
    private final String token;

    AccountActions(ExchangeApi api, String token) {
        this.api = api;
        this.token = token;
    }

    void transfer(Window owner, String primaryCurrency, Runnable complete) {
        var direction = new ComboBox<String>();
        direction.getItems().addAll("DEPOSIT", "WITHDRAWAL");
        direction.getSelectionModel().selectFirst();
        direction.setMaxWidth(Double.MAX_VALUE);
        var currency = new TextField(primaryCurrency);
        currency.setEditable(false);
        var amount = new TextField();
        amount.setPromptText("0.00");
        show(owner, "Simulated cash transfer", "Submit transfer", "/api/v1/cash-transfers", () -> {
            String code = currency.getText().strip();
            String value = amount.getText().strip();
            if (!code.matches("[A-Za-z]{3}") || !value.matches("[0-9]{1,12}(?:\\.[0-9]{1,8})?")
                    || new BigDecimal(value).signum() == 0) {
                throw new IllegalArgumentException("Enter a three-letter currency and a positive decimal amount.");
            }
            return Map.of("direction", direction.getValue(), "amount", value, "currency", code);
        }, complete, field("Direction", direction), field("Currency", currency), field("Amount", amount));
    }

    void issue(Window owner, Runnable complete) {
        var symbol = new TextField();
        var name = new TextField();
        var currency = new TextField("EUR");
        var quantity = new TextField();
        var price = new TextField();
        show(owner, "Issue shares", "Issue shares", "/api/v1/instruments", () -> {
            String ticker = symbol.getText().strip();
            String company = name.getText().strip();
            String code = currency.getText().strip();
            if (!ticker.matches("[A-Za-z]{1,5}") || company.isEmpty() || company.length() > 120
                    || !code.matches("[A-Za-z]{3}")) {
                throw new IllegalArgumentException("Enter a valid symbol, company name and three-letter currency.");
            }
            long shares;
            try {
                shares = Long.parseLong(quantity.getText().strip());
                if (shares <= 0) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("Enter a positive whole number of shares.");
            }
            String initial = price.getText().strip();
            if (!initial.matches("[0-9]{1,12}(?:\\.[0-9]{1,8})?") || new BigDecimal(initial).signum() == 0) {
                throw new IllegalArgumentException("Enter a positive initial offering price.");
            }
            return Map.of("symbol", ticker, "companyName", company, "currency", code,
                    "initialShareQuantity", shares, "initialPrice", initial);
        }, complete, field("Symbol", symbol), field("Company name", name), field("Currency", currency),
                field("Initial shares", quantity), field("Initial offering price", price));
    }

    private void show(Window owner, String title, String buttonText, String path, Supplier<Map<String, ?>> input,
                      Runnable complete, VBox... fields) {
        var dialog = new Dialog<Void>();
        dialog.initOwner(owner);
        dialog.setTitle(title);
        var action = new ButtonType(buttonText, ButtonBar.ButtonData.OK_DONE);
        var pane = dialog.getDialogPane();
        pane.getButtonTypes().addAll(action, ButtonType.CANCEL);
        var status = new Label();
        status.setWrapText(true);
        var form = new VBox(10);
        form.setPadding(new Insets(8));
        form.setPrefWidth(350);
        form.getChildren().addAll(fields);
        form.getChildren().add(status);
        pane.setContent(form);
        pane.getStylesheets().add(getClass().getResource("exchange.css").toExternalForm());

        var submit = (Button) pane.lookupButton(action);
        var cancel = pane.lookupButton(ButtonType.CANCEL);
        submit.getStyleClass().add("primary");
        var retry = new Retry();
        dialog.setOnCloseRequest(event -> {
            if (retry.sending) {
                event.consume();
            }
        });
        submit.addEventFilter(ActionEvent.ACTION, event -> {
            event.consume();
            Map<String, ?> body;
            try {
                body = input.get();
            } catch (IllegalArgumentException invalid) {
                status.setText(invalid.getMessage());
                return;
            }
            if (!body.equals(retry.body)) {
                retry.body = body;
                retry.key = UUID.randomUUID().toString();
            }

            retry.sending = true;
            submit.setDisable(true);
            cancel.setDisable(true);
            for (var field : fields) {
                field.setDisable(true);
            }
            status.setText("Submitting…");
            ClientApplication.complete(api.post(path, body, token, retry.key), result -> {
                retry.sending = false;
                dialog.close();
                complete.run();
            }, failure -> {
                retry.sending = false;
                submit.setDisable(false);
                cancel.setDisable(false);
                for (var field : fields) {
                    field.setDisable(false);
                }
                status.setText(ClientApplication.message(failure));
            });
        });
        dialog.show();
    }

    private static VBox field(String name, Node input) {
        var label = new Label(name);
        label.setLabelFor(input);
        return new VBox(4, label, input);
    }

    private static final class Retry {
        private Map<String, ?> body;
        private String key;
        private boolean sending;
    }
}

