package com.rabbitc.ims.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * 基于 RabbitMQ 的事件总线脚手架：按事件类型作为路由键发布 JSON 文本，并可选声明交换机与队列。
 *
 * <p>交换机类型支持 topic / direct / fanout，未知取值按 topic 处理；
 * 声明与发布异常只落中文告警，不中断已提交的业务事务，连接串口令不进入日志与健康状态。
 */
public class RabbitMqBus implements MessageBus {

    /** 本地日志器，仅记录非敏感异常类名。 */
    private static final Logger LOG = LoggerFactory.getLogger(RabbitMqBus.class);

    /** Rabbit 操作模板。 */
    private final RabbitTemplate template;
    /** 交换机与队列声明入口。 */
    private final RabbitAdmin admin;
    /** 事件交换机名称。 */
    private final String exchange;
    /** 交换机类型。 */
    private final String exchangeType;
    /** 消费者队列名称。 */
    private final String queue;
    /** 是否由应用启动时声明交换机与队列。 */
    private final boolean declareOnStartup;
    /** 可选的消息监听容器，未注册消费者时为空。 */
    private SimpleMessageListenerContainer container;

    /**
     * 构造 RabbitMQ 事件总线。
     *
     * @param template Rabbit 操作模板
     * @param admin 交换机与队列声明入口
     * @param exchange 交换机名称
     * @param exchangeType 交换机类型，支持 topic、direct、fanout
     * @param queue 消费者队列名称
     * @param declareOnStartup 启动时是否声明交换机与队列
     */
    public RabbitMqBus(RabbitTemplate template, RabbitAdmin admin, String exchange,
                       String exchangeType, String queue, boolean declareOnStartup) {
        this.template = template;
        this.admin = admin;
        this.exchange = exchange == null || exchange.isBlank() ? "ims.events" : exchange.trim();
        this.exchangeType = normalizeType(exchangeType);
        this.queue = queue == null || queue.isBlank() ? "ims.events.worker" : queue.trim();
        this.declareOnStartup = declareOnStartup;
    }

    /**
     * 规范化交换机类型，未知取值按 topic 处理。
     *
     * @param raw 配置中的类型字符串
     * @return topic、direct 或 fanout
     */
    private static String normalizeType(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (value) {
            case "direct", "fanout" -> value;
            default -> "topic";
        };
    }

    /** 构造当前类型对应的交换机声明对象。 */
    private org.springframework.amqp.core.Exchange buildExchange() {
        return switch (exchangeType) {
            case "direct" -> new DirectExchange(exchange, true, false);
            case "fanout" -> new FanoutExchange(exchange, true, false);
            default -> new TopicExchange(exchange, true, false);
        };
    }

    /** 构造队列与交换机之间的绑定；topic 订阅全部事件类型。 */
    private Binding buildBinding() {
        Queue target = new Queue(queue, true);
        return switch (exchangeType) {
            case "direct" -> BindingBuilder.bind(target)
                    .to(new DirectExchange(exchange, true, false))
                    .with("");
            case "fanout" -> BindingBuilder.bind(target)
                    .to(new FanoutExchange(exchange, true, false));
            default -> BindingBuilder.bind(target)
                    .to(new TopicExchange(exchange, true, false))
                    .with("#");
        };
    }

    /** 探测通道连通性并按配置声明交换机、队列与绑定。 */
    public void connect() {
        // ---- 段落：只读探测通道连通性 ----
        template.execute(channel -> Boolean.TRUE);
        if (!declareOnStartup || admin == null) {
            return;
        }
        // ---- 段落：声明交换机、队列与绑定 ----
        admin.declareExchange(buildExchange());
        admin.declareQueue(new Queue(queue, true));
        admin.declareBinding(buildBinding());
    }

    /**
     * 注册消费者并从队列接收事件；仅调用一次，重复调用会先停止旧容器。
     *
     * @param handler 事件消费回调
     */
    public synchronized void consume(Consumer<EventEnvelope> handler) {
        if (handler == null) {
            return;
        }
        if (container != null) {
            container.stop();
        }
        ConnectionFactory factory = template.getConnectionFactory();
        SimpleMessageListenerContainer next = new SimpleMessageListenerContainer(factory);
        next.setQueueNames(queue);
        next.setMessageListener(message -> {
            try {
                String type = message.getMessageProperties().getHeader("eventType");
                String occurred = message.getMessageProperties().getHeader("occurredAt");
                String id = message.getMessageProperties().getMessageId();
                String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                handler.accept(new EventEnvelope(id, type, occurred, payload));
            } catch (RuntimeException ex) {
                LOG.warn("消息消费失败，已忽略：{}", ex.getClass().getSimpleName());
            }
        });
        next.start();
        container = next;
    }

    /** 发布事件；路由键为事件类型，失败时返回 false 并记录告警。 */
    @Override
    public boolean publish(EventEnvelope event) {
        if (event == null) {
            return false;
        }
        try {
            org.springframework.amqp.core.Message message = new org.springframework.amqp.core.Message(
                    event.payload().getBytes(StandardCharsets.UTF_8), new org.springframework.amqp.core.MessageProperties());
            message.getMessageProperties().setContentType("application/json;charset=UTF-8");
            message.getMessageProperties().setMessageId(event.eventId());
            message.getMessageProperties().setHeader("eventType", event.eventType());
            message.getMessageProperties().setHeader("occurredAt", event.occurredAt());
            template.convertAndSend(exchange, event.eventType(), message);
            return true;
        } catch (RuntimeException ex) {
            LOG.warn("异步事件发布失败，不影响业务结果：{}", ex.getClass().getSimpleName());
            return false;
        }
    }

    /** 只读探测 RabbitMQ 连通性；异常时返回连接异常提示。 */
    @Override
    public InfraHealth health() {
        try {
            template.execute(channel -> Boolean.TRUE);
            return new InfraHealth("rabbitmq", true, "运行正常");
        } catch (RuntimeException ex) {
            LOG.warn("RabbitMQ 健康检查失败：{}", ex.getClass().getSimpleName());
            return new InfraHealth("rabbitmq", false, "连接异常，请检查服务配置");
        }
    }

    /** 停止消费者容器，供应用关闭时释放连接。 */
    public synchronized void close() {
        if (container != null) {
            container.stop();
            container = null;
        }
    }
}
