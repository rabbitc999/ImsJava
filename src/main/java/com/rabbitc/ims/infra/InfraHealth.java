package com.rabbitc.ims.infra;

/**
 * 运行支撑组件的健康状态，供管理端状态页展示。
 *
 * @param backend 后端标识，如 memory、redis 或 rabbitmq
 * @param ready 后端是否就绪
 * @param detail 面向用户的中文状态说明，不包含连接凭据
 */
public record InfraHealth(String backend, boolean ready, String detail) {

    /**
     * 构造健康状态，空说明回退为默认文案。
     *
     * @param backend 后端标识
     * @param ready 是否就绪
     * @param detail 中文状态说明
     * @return 健康状态实例
     */
    public static InfraHealth of(String backend, boolean ready, String detail) {
        String text = detail == null || detail.isBlank()
                ? (ready ? "运行正常" : "连接异常，请检查服务配置")
                : detail;
        return new InfraHealth(backend == null ? "memory" : backend, ready, text);
    }
}
