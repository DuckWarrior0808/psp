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
        stage.setMinHeight(630);
        showSignIn();
        stage.show();
    }

    private void showSignIn() {
        showAccountForm(false, "");
    }

    private void showAccountForm(boolean creating, String address) {
        showAccountForm(creating, address, "");
    }

    private void showAccountForm(boolean creating, String address, String feedback) {
        var email = new TextField(address);
        email.setPromptText("Email address");
        var name = new TextField();
        name.setPromptText("Full name or company name");
        var password = new PasswordField();
        password.setPromptText("Password");
        var accountType = new ComboBox<String>();
        accountType.getItems().addAll("TRADER", "COMPANY");
        accountType.getSelectionModel().selectFirst();
        accountType.setMaxWidth(Double.MAX_VALUE);

        var submit = new Button(creating ? "Create account" : "Sign in");
        submit.getStyleClass().add("primary");
        submit.setDefaultButton(true);
        var switchForm = new Button(creating ? "Back to sign in" : "Create account");
        switchForm.setOnAction(event -> showAccountForm(!creating, email.getText()));
        var health = new Button("Check server connection");
        health.getStyleClass().add("text-button");
        var status = new Label(feedback);
        status.setWrapText(true);
        status.getStyleClass().add("status");

        submit.setOnAction(event -> accountAction(email, password, submit, switchForm,
                status, creating, accountType.getValue(), name.getText()));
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
        var accountTypeLabel = new Label("Account type");
        accountTypeLabel.setLabelFor(accountType);
        var formTitle = new Label(creating ? "Create account" : "Sign in");
        formTitle.getStyleClass().add("section-title");
        var card = new VBox(10, heading, formTitle, emailLabel, email, passwordLabel, password);
        if (creating) {
            var nameLabel = new Label();
            nameLabel.setLabelFor(name);
            Runnable updateNameLabel = () -> {
                var label = "COMPANY".equals(accountType.getValue()) ? "Company name" : "Full name";
                nameLabel.setText(label);
                name.setPromptText(label);
            };
            accountType.setOnAction(event -> updateNameLabel.run());
            updateNameLabel.run();
            card.getChildren().addAll(accountTypeLabel, accountType, nameLabel, name);
        }
        card.getChildren().addAll(new HBox(10, submit, switchForm), health, status);
        card.getStyleClass().add("card");
        card.setMaxWidth(420);
        card.setMaxHeight(VBox.USE_PREF_SIZE);
        var root = new VBox(card);
        root.getStyleClass().add("sign-in-screen");
        root.setAlignment(Pos.CENTER);
        root.setPadding(new Insets(24));
        setScene(root, 920, 680);
        (address.isBlank() ? email : password).requestFocus();
    }

    private void accountAction(TextField email, PasswordField password, Button submit, Button switchForm,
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
        if (creating && displayName.strip().length() > 20) {
            status.setText("The name can be at most 20 characters.");
            return;
        }
        if (creating && secret.length() < 6) {
            status.setText("The password must be at least 6 characters.");
            return;
        }
        var body = creating ? Map.of("email", address, "password", secret, "accountType", accountType,
                "displayName", displayName.strip())
                : Map.of("email", address, "password", secret);
        submit.setDisable(true);
        switchForm.setDisable(true);
        password.clear();
        status.setText(creating ? "Creating account…" : "Signing in…");

        complete(api.post(creating ? "/api/v1/accounts" : "/api/v1/sessions", body), response -> {
            submit.setDisable(false);
            switchForm.setDisable(false);
            if (creating) {
                showAccountForm(false, address, "Account created. Enter your password to sign in.");
                return;
            }
            var dashboard = new ExchangeDashboard(api, response.path("token").stringValue(),
                    response.path("accountType").stringValue(), this::showSignIn);
            setScene(dashboard, 1100, 760);
            dashboard.load();
        }, failure -> {
            submit.setDisable(false);
            switchForm.setDisable(false);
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

