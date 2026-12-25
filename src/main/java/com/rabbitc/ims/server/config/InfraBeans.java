package com.rabbitc.ims.server.config;

import com.rabbitc.ims.infra.Cache;
import com.rabbitc.ims.infra.InfraHealth;
import com.rabbitc.ims.infra.InMemoryBus;
import com.rabbitc.ims.infra.MemoryCache;
import com.rabbitc.ims.infra.MessageBus;
import com.rabbitc.ims.infra.RabbitMqBus;
import com.rabbitc.ims.infra.RedisCache;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisURI;
import io.lettuce.core.TimeoutOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.time.Duration;

/**
 * 可选缓存与消息通道装配：按配置构造 Redis 与 RabbitMQ 客户端，并在不可达时回退内存实现。
 *
 * <p>连接地址属于敏感信息，所有日志只输出后端名称与中文状态说明，不回显凭据。
 */
@Configuration
public class InfraBeans {

    /** 本地日志器，仅记录非敏感后端降级提示。 */
    private static final Logger LOG = LoggerFactory.getLogger(InfraBeans.class);

    /**
     * 按 Redis 配置构造惰性连接工厂；真正的连接只在首次访问时建立。
     *
     * @param config 全局配置
     * @return Lettuce Redis 连接工厂
     */
    @Bean
    public LettuceConnectionFactory redisConnectionFactory(AppConfig config) {
        AppConfig.RedisConfig redis = config.redis();
        // ---- 段落：解析地址与凭据，避免调用已过时的密码读取接口 ----
        RedisURI uri = RedisURI.create(redis.url());
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
        standalone.setDatabase(uri.getDatabase());
        try {
            String userInfo = new URI(redis.url()).getUserInfo();
            if (userInfo != null) {
                int colon = userInfo.indexOf(':');
                if (colon >= 0 && colon + 1 < userInfo.length()) {
                    standalone.setPassword(userInfo.substring(colon + 1));
                }
            }
        } catch (Exception ex) {
            LOG.warn("Redis 连接地址凭据解析失败，将使用无密码方式连接：{}", ex.getClass().getSimpleName());
        }
        Duration timeout = Duration.ofSeconds(Math.max(1, redis.connectTimeoutSecs()));
        ClientOptions options = ClientOptions.builder()
                .timeoutOptions(TimeoutOptions.enabled(timeout))
                .build();
        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .clientOptions(options)
                .commandTimeout(timeout)
                .build();
        return new LettuceConnectionFactory(standalone, clientConfig);
    }

    /**
     * 构造字符串 Redis 模板，供缓存实现使用。
     *
     * @param factory Redis 连接工厂
     * @return 字符串 Redis 模板
     */
    @Bean
    public StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    /**
     * 按 RabbitMQ 配置构造 AMQP 连接工厂；启用发布确认时保证消息投递可靠。
     *
     * @param config 全局配置
     * @return Spring AMQP 缓存连接工厂
     */
    @Bean
    public CachingConnectionFactory rabbitConnectionFactory(AppConfig config) {
        AppConfig.RabbitMqConfig rabbit = config.rabbitmq();
        try {
            com.rabbitmq.client.ConnectionFactory raw = new com.rabbitmq.client.ConnectionFactory();
            raw.setUri(new URI(rabbit.url()));
            int timeoutMs = 3000;
            raw.setConnectionTimeout(timeoutMs);
            raw.setHandshakeTimeout(timeoutMs);
            CachingConnectionFactory cached = new CachingConnectionFactory(raw);
            cached.setPublisherConfirmType(rabbit.publisherConfirms()
                    ? CachingConnectionFactory.ConfirmType.CORRELATED
                    : CachingConnectionFactory.ConfirmType.NONE);
            return cached;
        } catch (Exception ex) {
            LOG.warn("RabbitMQ 连接参数无效，已使用本地默认地址：{}", ex.getClass().getSimpleName());
            CachingConnectionFactory cached = new CachingConnectionFactory("127.0.0.1", 5672);
            cached.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
            return cached;
        }
    }

    /**
     * 构造 RabbitMQ 操作模板。
     *
     * @param factory AMQP 连接工厂
     * @return Rabbit 模板
     */
    @Bean
    public RabbitTemplate rabbitTemplate(CachingConnectionFactory factory) {
        RabbitTemplate template = new RabbitTemplate(factory);
        template.setReceiveTimeout(3000);
        return template;
    }

    /**
     * 构造交换机与队列声明入口。
     *
     * @param factory AMQP 连接工厂
     * @return Rabbit 管理入口
     */
    @Bean
    public RabbitAdmin rabbitAdmin(CachingConnectionFactory factory) {
        return new RabbitAdmin(factory);
    }

    /**
     * 按配置构造业务缓存；Redis 不可达时回退内存缓存。
     *
     * @param config 全局配置
     * @param template Redis 字符串模板
     * @return 缓存实现
     */
    @Bean
    public Cache cache(AppConfig config, StringRedisTemplate template) {
        AppConfig.CacheConfig cacheCfg = config.cache();
        if (cacheCfg.enabled() && "redis".equalsIgnoreCase(cacheCfg.backend()) && config.redis().enabled()) {
            RedisCache candidate = new RedisCache(template,
                    config.redis().keyPrefix(), cacheCfg.defaultTtlSecs());
            InfraHealth health = candidate.health();
            if (health.ready()) {
                return candidate;
            }
            LOG.warn("Redis 缓存初始化失败，已回退内存缓存：{}", health.detail());
        }
        return new MemoryCache(cacheCfg.maxEntries(), cacheCfg.defaultTtlSecs());
    }

    /**
     * 按配置构造事件总线；RabbitMQ 不可达时回退内存广播总线。
     *
     * @param config 全局配置
     * @param template Rabbit 模板
     * @param admin Rabbit 管理入口
     * @return 消息总线实现
     */
    @Bean
    public MessageBus messageBus(AppConfig config, RabbitTemplate template, RabbitAdmin admin) {
        AppConfig.RabbitMqConfig rabbit = config.rabbitmq();
        if (rabbit.enabled()) {
            RabbitMqBus candidate = new RabbitMqBus(template, admin,
                    rabbit.exchange(), rabbit.exchangeType(), rabbit.queue(), true);
            try {
                // ---- 段落：探测连通性并声明交换机与队列 ----
                candidate.connect();
                return candidate;
            } catch (RuntimeException ex) {
                LOG.warn("RabbitMQ 初始化失败，已回退内存消息总线：{}", ex.getClass().getSimpleName());
            }
        }
        return new InMemoryBus();
    }
}
