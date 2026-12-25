package com.rabbitc.ims.infra;

/**
 * 异步业务事件总线接口，支持进程内存广播与 RabbitMQ 两种后端。
 *
 * <p>发布失败只返回 false 并记录告警，不影响已经提交的业务事务。
 */
public interface MessageBus {

    /**
     * 发布一条业务事件。
     *
     * @param event 事件信封
     * @return 投递成功返回 true；后端不可用时返回 false
     */
    boolean publish(EventEnvelope event);

    /**
     * 返回后端健康状态与中文说明，供健康检查接口使用。
     *
     * @return 健康状态
     */
    InfraHealth health();
}
