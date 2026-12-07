package lt.vu.glamm.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import tools.jackson.databind.JsonNode;

final class PortfolioReport {
    private PortfolioReport() {}

    static boolean save(Window owner, JsonNode portfolio) throws IOException {
        var chooser = new FileChooser();
        chooser.setTitle("Export portfolio");
        chooser.setInitialFileName("glamm-portfolio.csv");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV report", "*.csv"));
        var file = chooser.showSaveDialog(owner);
        if (file == null) {
            return false;
        }
        var csv = new StringBuilder("category,symbol,currency,available,reserved,market_value,profit_loss\r\n");
        for (var cash : portfolio.path("cash")) {
            row(csv, "CASH", "", text(cash, "currency"), text(cash, "available"), text(cash, "reserved"), "", "");
        }
        for (var holding : portfolio.path("shares")) {
            row(csv, "SHARE", text(holding, "symbol"), text(holding, "currency"), text(holding, "available"),
                    text(holding, "reserved"), text(holding, "marketValue"), text(holding, "profitLoss"));
        }
        var value = portfolio.path("valuation");
        row(csv, "PORTFOLIO", "", text(portfolio, "primaryCurrency"), "", "", text(value, "total"), text(value, "profitLoss"));
        Files.writeString(file.toPath(), csv, StandardCharsets.UTF_8);
        return true;
    }

    private static String text(JsonNode node, String key) {
        var value = node.path(key);
        return value.isString() ? value.stringValue() : value.isNumber() ? value.toString() : "";
    }

    private static void row(StringBuilder csv, String... columns) {
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) {
                csv.append(',');
            }
            csv.append('"').append(columns[i].replace("\"", "\"\"")).append('"');
        }
        csv.append("\r\n");
    }
}

