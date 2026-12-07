package lt.vu.glamm.client;

import java.util.ArrayList;
import java.util.Map;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextInputDialog;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

final class ListingReviewPane extends VBox {
    private static final String PATH = "/api/v1/listing-requests";
    private final ExchangeApi api;
    private final String token;
    private final ListView<Listing> entries = new ListView<>();
    private final Label status = new Label();
    private final Button approve = new Button("Approve");
    private final Button reject = new Button("Reject");
    private boolean deciding;

    ListingReviewPane(ExchangeApi api, String token, boolean administrator) {
        super(10);
        this.api = api;
        this.token = token;
        setPadding(new Insets(12));
        entries.setPlaceholder(new Label("No listing requests"));
        VBox.setVgrow(entries, Priority.ALWAYS);
        status.setWrapText(true);
        var refresh = new Button("Refresh requests");
        refresh.setOnAction(event -> refresh());
        var actions = new HBox(8, refresh);
        if (administrator) {
            actions.getChildren().addAll(approve, reject);
            entries.getSelectionModel().selectedItemProperty().addListener((observable, old, selected) -> updateButtons());
            approve.setOnAction(event -> decide(true, ""));
            reject.setOnAction(event -> {
                var dialog = new TextInputDialog();
                dialog.initOwner(getScene().getWindow());
                dialog.setTitle("Reject listing");
                dialog.setHeaderText(null);
                dialog.setContentText("Reason");
                dialog.showAndWait().filter(reason -> !reason.isBlank()).ifPresent(reason -> decide(false, reason.strip()));
            });
        }
        getChildren().addAll(actions, entries, status);
        updateButtons();
    }

    void refresh() {
        ClientApplication.complete(api.get(PATH, token), result -> {
            var updated = new ArrayList<Listing>();
            for (var item : result) {
                var stock = item.path("issuance");
                String reason = item.path("reason").stringValue();
                updated.add(new Listing(item.path("id").stringValue(), item.path("status").stringValue(),
                        stock.path("symbol").stringValue() + "  ·  " + stock.path("companyName").stringValue()
                                + "  ·  " + stock.path("initialShareQuantity").asLong()
                                + " shares at " + stock.path("initialPrice").stringValue() + " "
                                + stock.path("currency").stringValue() + (reason == null ? "" : "  ·  " + reason)));
            }
            entries.getItems().setAll(updated);
            updateButtons();
        }, error -> status.setText(ClientApplication.message(error)));
    }

    private void decide(boolean accepted, String reason) {
        var selected = entries.getSelectionModel().getSelectedItem();
        if (selected == null || !"PENDING".equals(selected.status())) {
            return;
        }
        deciding = true;
        updateButtons();
        ClientApplication.complete(api.post(PATH + "/" + selected.id() + "/decision",
                Map.of("approved", accepted, "reason", reason), token, null), result -> {
                    deciding = false;
                    status.setText(accepted ? "Listing approved." : "Listing rejected.");
                    refresh();
                }, error -> {
                    deciding = false;
                    status.setText(ClientApplication.message(error));
                    updateButtons();
                });
    }

    private void updateButtons() {
        var selected = entries.getSelectionModel().getSelectedItem();
        boolean unavailable = deciding || selected == null || !"PENDING".equals(selected.status());
        approve.setDisable(unavailable);
        reject.setDisable(unavailable);
    }

    private record Listing(String id, String status, String description) {
        @Override public String toString() { return description + "  ·  " + status; }
    }
}

