package com.web.flowershopping.common;

import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import com.web.flowershopping.Service.OrderCancellation;

@Component
public class OrderConsumer {
    private final OrderCancellation cancellation;

    public OrderConsumer(OrderCancellation cancellation) {
        this.cancellation = cancellation;
    }

    @RabbitListener(queues = "order.check.queue")
    public void receiveMessage(String orderNo) {
        cancellation.cancelUnpaid(orderNo, null);
    }
}
