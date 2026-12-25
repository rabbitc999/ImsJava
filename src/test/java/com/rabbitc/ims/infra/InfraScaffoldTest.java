package com.rabbitc.ims.infra;

import com.rabbitc.ims.server.config.AppConfig;
import com.rabbitc.ims.server.controller.InfraController;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.TimeoutOptions;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证内存缓存、内存事件总线、外部后端降级与运行支撑状态接口。 */
class InfraScaffoldTest {

    /** 验证内存缓存的读写、删除、容量淘汰与递增原子性。 */
    @Test
    void memoryCacheHandlesReadWriteEvictionAndIncrement() {
        MemoryCache cache = new MemoryCache(2, 0);
        assertTrue(cache.get("missing").isEmpty());

        cache.set("a", "0", 0);
        cache.set("b", "2", 0);
        assertEquals("0", cache.get("a").orElse(null));
        assertEquals(1, cache.incr("a", 0));
        assertEquals("1", cache.get("a").orElse(null));
        assertEquals(2, cache.incr("a", 0));
        assertEquals("2", cache.get("a").orElse(null));

        cache.set("c", "3", 0);
        assertTrue(cache.get("b").isEmpty(), "超过容量时淘汰最旧条目");
        assertTrue(cache.get("a").isPresent());
        assertTrue(cache.get("c").isPresent());

        cache.delete("a");
        assertTrue(cache.get("a").isEmpty());
        assertEquals(new InfraHealth("memory", true, "运行正常"), cache.health());
    }

    /** 验证内存总线广播事件且单个订阅者异常不影响其余订阅者。 */
    @Test
    void inMemoryBusBroadcastsAndIsolatesListenerFailure() {
        InMemoryBus bus = new InMemoryBus();
        List<String> received = new ArrayList<>();
        bus.subscribe(event -> {
            throw new IllegalStateException("listener-failure");
        });
        bus.subscribe(event -> received.add(event.eventType() + ":" + event.payload()));

        EventEnvelope event = EventEnvelope.of("dissertation.stage.submitted", "{\"id\":\"s1\"}");
        assertNotNull(event.eventId());
        assertFalse(event.occurredAt().isBlank());
        assertTrue(bus.publish(event));
        assertEquals(List.of("dissertation.stage.submitted:{\"id\":\"s1\"}"), received);
        assertFalse(bus.publish(null));
        assertTrue(bus.health().ready());
    }

    /** 验证 Redis 与 RabbitMQ 在无服务时安全降级并返回中文健康说明。 */
    @Test
    void externalBackendsDegradeWithoutServers() {
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration("127.0.0.1", 16379);
        Duration timeout = Duration.ofMillis(200);
        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(timeout)
                .clientOptions(ClientOptions.builder()
                        .timeoutOptions(TimeoutOptions.enabled(timeout)).build())
                .build();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(standalone, clientConfig);
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        RedisCache cache = new RedisCache(redis, "test:", 60);
        assertFalse(cache.health().ready());
        assertTrue(cache.get("key").isEmpty());
        assertEquals("连接异常，请检查服务配置", cache.health().detail());
        assertDoesNotThrow(() -> cache.set("key", "value", 60));
        assertDoesNotThrow(() -> cache.delete("key"));
        assertEquals(1, cache.incr("counter", 60));

        CachingConnectionFactory amqp = new CachingConnectionFactory("127.0.0.1", 15672);
        RabbitTemplate template = new RabbitTemplate(amqp);
        template.setReceiveTimeout(200);
        RabbitMqBus bus = new RabbitMqBus(template, new RabbitAdmin(amqp),
                "ims.events", "topic", "ims.events.worker", false);
        assertFalse(bus.health().ready());
        assertFalse(bus.publish(EventEnvelope.of("test.event", "{}")));
        assertEquals("连接异常，请检查服务配置", bus.health().detail());
        amqp.destroy();
    }

    /** 验证运行支撑状态接口返回前端契约所需字段且不含连接凭据。 */
    @Test
    void infraStatusMatchesFrontendContract() throws Exception {
        MockMvc mvc = MockMvcBuilders
                .standaloneSetup(new InfraController(new MemoryCache(16, 60), new InMemoryBus(), AppConfig.defaults()))
                .build();
        String body = mvc.perform(get("/api/admin/infra/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cache.enabled").value(true))
                .andExpect(jsonPath("$.cache.backend").value("本地缓存"))
                .andExpect(jsonPath("$.cache.ready").value(true))
                .andExpect(jsonPath("$.bus.backend").value("本地消息"))
                .andExpect(jsonPath("$.bus.ready").value(true))
                .andExpect(jsonPath("$.database.dialect").value("postgres"))
                .andExpect(jsonPath("$.database.mode").value("标准运行"))
                .andExpect(jsonPath("$.config.paymentMode").value("MOCK"))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains("redis://"));
        assertFalse(body.contains("amqp://"));
    }
}
