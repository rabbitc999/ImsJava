package com.rabbitc.ims.server;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 服务端启动入口：装配三端路由、元数据驱动的通用数据访问与静态页面托管。
 *
 * <p>扫描范围为 com.rabbitc.ims 全包，通用 Mapper 由 {@link MapperScan} 注册，
 * 三套方言实现按运行配置择一执行。
 */
@SpringBootApplication(scanBasePackages = "com.rabbitc.ims")
@MapperScan("com.rabbitc.ims.db.mapper")
public class ImsApplication {

    /** 启动 Spring Boot 服务。 */
    public static void main(String[] args) {
        SpringApplication.run(ImsApplication.class, args);
    }
}
