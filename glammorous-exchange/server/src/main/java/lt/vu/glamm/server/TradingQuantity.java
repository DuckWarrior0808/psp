package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("postgres")
class TradingQuantity {
    private static final BigDecimal MAX = BigDecimal.valueOf(Long.MAX_VALUE);
    private final int scale;

    TradingQuantity(@Value("${glamm.trading.fractional-enabled:false}") boolean fractionalEnabled) {
        scale = fractionalEnabled ? 8 : 0;
    }

    boolean valid(BigDecimal amount) {
        return amount != null && amount.signum() > 0 && amount.compareTo(MAX) <= 0
                && amount.stripTrailingZeros().scale() <= scale;
    }

    BigDecimal affordable(BigDecimal budget, BigDecimal price) {
        return budget.divide(price, scale, RoundingMode.DOWN);
    }
}

