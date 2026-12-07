package lt.vu.glamm.server;

import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("postgres")
class OrderExpiry {
    private final OrderService orders;

    OrderExpiry(OrderService orders) {
        this.orders = orders;
    }

    @Scheduled(fixedDelay = 1000)
    void expireDueOrders() {
        orders.expireDueOrders();
    }
}

