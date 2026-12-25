package com.rabbitc.ims.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 基于内存广播的事件总线：无订阅者时发布依然成功，单个订阅者失败不影响其他订阅者。
 */
public class InMemoryBus implements MessageBus {

    /** 本地日志器，仅记录非敏感订阅异常。 */
    private static final Logger LOG = LoggerFactory.getLogger(InMemoryBus.class);

    /** 线程安全的订阅者列表。 */
    private final List<Consumer<EventEnvelope>> listeners = new CopyOnWriteArrayList<>();

    /**
     * 注册一个事件订阅者；同一个订阅者可重复注册。
     *
     * @param listener 事件消费回调
     */
    public void subscribe(Consumer<EventEnvelope> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    /** 向所有订阅者广播事件；回调抛错时记录告警并继续分发。 */
    @Override
    public boolean publish(EventEnvelope event) {
        if (event == null) {
            return false;
        }
        for (Consumer<EventEnvelope> listener : listeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException ex) {
                LOG.warn("内存事件订阅者处理失败，不影响事件发布：{}", ex.getClass().getSimpleName());
            }
        }
        return true;
    }

    /** 返回本地消息总线健康状态。 */
    @Override
    public InfraHealth health() {
        return new InfraHealth("memory", true, "运行正常");
    }
}
