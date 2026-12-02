package lt.vu.glamm.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

public class ClientApplication extends Application {
    private final HttpClient http = HttpClient.newHttpClient();
    @Override public void start(Stage stage) {
        Label status = new Label("Server status: not checked");
        Button check = new Button("Check server connection");
        check.setOnAction(event -> {
            status.setText("Checking...");
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:8080/api/health")).GET().build();
            http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .whenComplete((response, error) -> Platform.runLater(() -> {
                    if (error != null) status.setText("Server unavailable: " + error.getClass().getSimpleName());
                    else status.setText("HTTP " + response.statusCode() + ": " + response.body());
                }));
        });
        VBox root = new VBox(16, new Label("GLAMMorous Exchange"), status, check);
        root.setPadding(new Insets(24));
        stage.setTitle("GLAMMorous Exchange");
        stage.setScene(new Scene(root, 520, 220));
        stage.show();
    }
    public static void main(String[] args) { launch(args); }
}
