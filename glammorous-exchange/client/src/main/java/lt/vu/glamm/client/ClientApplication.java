package lt.vu.glamm.client;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import tools.jackson.databind.JsonNode;

public class ClientApplication extends Application {
    private ExchangeApi api;
    private Stage stage;

    @Override
    public void start(Stage window) {
        var server = getParameters().getNamed().getOrDefault("server",
                System.getenv().getOrDefault("GLAMM_SERVER_URL", "http://localhost:8080"));
        api = new ExchangeApi(server);
        stage = window;
        stage.setTitle("GLAMMorous Exchange");
        stage.setMinWidth(720);
        stage.setMinHeight(560);
        showSignIn();
        stage.show();
    }

    private void showSignIn() {
        var email = new TextField();
        email.setPromptText("Email address");
        var name = new TextField();
        name.setPromptText("Full name or company name");
        var password = new PasswordField();
        password.setPromptText("Password");
        var accountType = new ComboBox<String>();
        accountType.getItems().addAll("TRADER", "COMPANY");
        accountType.getSelectionModel().selectFirst();
        accountType.setMaxWidth(Double.MAX_VALUE);

        var signIn = new Button("Sign in");
        signIn.getStyleClass().add("primary");
        signIn.setDefaultButton(true);
        var register = new Button("Create account");
        var health = new Button("Check server connection");
        health.getStyleClass().add("text-button");
        var status = new Label();
        status.setWrapText(true);
        status.getStyleClass().add("status");

        signIn.setOnAction(event -> accountAction(email, password, signIn, register, status, false, accountType.getValue(), name.getText()));
        register.setOnAction(event -> accountAction(email, password, signIn, register, status, true, accountType.getValue(), name.getText()));
        health.setOnAction(event -> {
            health.setDisable(true);
            status.setText("Checking server connection…");
            complete(api.get("/api/health", null), response -> {
                health.setDisable(false);
                status.setText("Server status: " + response.path("status").stringValue());
            }, failure -> {
                health.setDisable(false);
                status.setText(message(failure));
            });
        });

        var heading = new Label("GLAMMorous Exchange");
        heading.getStyleClass().add("heading");
        var emailLabel = new Label("Email");
        emailLabel.setLabelFor(email);
        var passwordLabel = new Label("Password");
        passwordLabel.setLabelFor(password);
        var accountTypeLabel = new Label("Account type for registration");
        accountTypeLabel.setLabelFor(accountType);
        var card = new VBox(10, heading, emailLabel, email, passwordLabel, password,
                accountTypeLabel, accountType, name, new HBox(10, signIn, register), health, status);
        card.getStyleClass().add("card");
        card.setMaxWidth(420);
        card.setMaxHeight(VBox.USE_PREF_SIZE);
        var root = new VBox(card);
        root.setAlignment(Pos.CENTER);
        root.setPadding(new Insets(24));
        setScene(root, 920, 680);
        email.requestFocus();
    }

    private void accountAction(TextField email, PasswordField password, Button signIn, Button register,
                               Label status, boolean creating, String accountType, String displayName) {
        String address = email.getText().strip();
        String secret = password.getText();
        if (address.isEmpty() || secret.isEmpty()) {
            status.setText("Enter your email and password.");
            return;
        }
        if (creating && displayName.isBlank()) {
            status.setText("Enter your full name or company name.");
            return;
        }
        var body = creating ? Map.of("email", address, "password", secret, "accountType", accountType,
                "displayName", displayName.strip())
                : Map.of("email", address, "password", secret);
        signIn.setDisable(true);
        register.setDisable(true);
        password.clear();
        status.setText(creating ? "Creating account…" : "Signing in…");

        complete(api.post(creating ? "/api/v1/accounts" : "/api/v1/sessions", body), response -> {
            signIn.setDisable(false);
            register.setDisable(false);
            if (creating) {
                status.setText("Account created. Enter your password to sign in.");
                password.requestFocus();
                return;
            }
            var dashboard = new ExchangeDashboard(api, response.path("token").stringValue(),
                    response.path("accountType").stringValue(), this::showSignIn);
            setScene(dashboard, 1100, 760);
            dashboard.load();
        }, failure -> {
            signIn.setDisable(false);
            register.setDisable(false);
            status.setText(message(failure));
        });
    }

    private void setScene(Parent root, double width, double height) {
        var scene = new Scene(root, width, height);
        scene.getStylesheets().add(getClass().getResource("exchange.css").toExternalForm());
        stage.setScene(scene);
    }

    static void complete(CompletableFuture<JsonNode> request, Consumer<JsonNode> success, Consumer<Throwable> failure) {
        request.whenComplete((response, error) -> Platform.runLater(() -> {
            if (error == null) {
                success.accept(response);
            } else {
                failure.accept(error instanceof CompletionException && error.getCause() != null ? error.getCause() : error);
            }
        }));
    }

    static String message(Throwable error) {
        return error instanceof ExchangeApi.RequestFailure ? error.getMessage()
                : "Could not reach the server. Check that it is running and try again.";
    }

    @Override
    public void stop() {
        api.close();
    }

    public static void main(String[] args) {
        launch(args);
    }
}

