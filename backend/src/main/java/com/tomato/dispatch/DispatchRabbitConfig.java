package com.tomato.dispatch;

import java.util.HashMap;
import java.util.Map;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableRabbit
public class DispatchRabbitConfig {
    public static final String READY = "tomato.dispatch.ready";
    public static final String TIMEOUT = "tomato.offer.timeout";
    public static final String DLQ = "tomato.dispatch.dlq";
    public static final String DLX = "tomato.dispatch.dlx";
    public static final String TIMEOUT_DELAY = "tomato.offer.timeout.delay";
    public static final String DELAY_5 = "tomato.dispatch.delay.5s";
    public static final String DELAY_10 = "tomato.dispatch.delay.10s";
    public static final String DELAY_20 = "tomato.dispatch.delay.20s";
    public static final String DELAY_30 = "tomato.dispatch.delay.30s";

    @Bean Jackson2JsonMessageConverter dispatchMessageConverter() { return new Jackson2JsonMessageConverter(); }
    @Bean RabbitAdmin rabbitAdmin(ConnectionFactory factory) { return new RabbitAdmin(factory); }

    @Bean Queue readyQueue() { return deadLettered(READY); }
    @Bean Queue timeoutQueue() { return deadLettered(TIMEOUT); }
    @Bean Queue deadLetterQueue() { return QueueBuilder.durable(DLQ).build(); }
    @Bean DirectExchange dispatchDlx() { return new DirectExchange(DLX, true, false); }
    @Bean Binding readyDlqBinding(Queue deadLetterQueue, DirectExchange dispatchDlx) {
        return BindingBuilder.bind(deadLetterQueue).to(dispatchDlx).with(DLQ);
    }
    @Bean Queue delay5() { return delayQueue(DELAY_5, 5_000, READY); }
    @Bean Queue delay10() { return delayQueue(DELAY_10, 10_000, READY); }
    @Bean Queue delay20() { return delayQueue(DELAY_20, 20_000, READY); }
    @Bean Queue delay30() { return delayQueue(DELAY_30, 30_000, READY); }
    @Bean Queue timeoutDelay(@Value("${app.dispatch.offer-timeout-seconds:30}") int seconds) {
        return delayQueue(TIMEOUT_DELAY, seconds * 1000, TIMEOUT);
    }

    @Bean SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory factory, Jackson2JsonMessageConverter converter) {
        var result = new SimpleRabbitListenerContainerFactory();
        result.setConnectionFactory(factory);
        result.setMessageConverter(converter);
        result.setDefaultRequeueRejected(false);
        result.setConcurrentConsumers(1);
        result.setMaxConcurrentConsumers(2);
        result.setPrefetchCount(1);
        return result;
    }

    private Queue deadLettered(String name) {
        Map<String, Object> args = new HashMap<>();
        args.put("x-dead-letter-exchange", DLX);
        args.put("x-dead-letter-routing-key", DLQ);
        return QueueBuilder.durable(name).withArguments(args).build();
    }

    private Queue delayQueue(String name, int millis, String destination) {
        return QueueBuilder.durable(name).ttl(millis)
                .deadLetterExchange("").deadLetterRoutingKey(destination).build();
    }
}
