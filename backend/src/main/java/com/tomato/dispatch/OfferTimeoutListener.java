package com.tomato.dispatch;

import com.tomato.dispatch.DispatchMessages.OfferTimeout;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
public class OfferTimeoutListener {
    private final DispatchService dispatch;
    public OfferTimeoutListener(DispatchService dispatch) { this.dispatch = dispatch; }

    @RabbitListener(queues = DispatchRabbitConfig.TIMEOUT)
    public void onTimeout(OfferTimeout message) { dispatch.expire(message.orderId(), message.offerId()); }
}
