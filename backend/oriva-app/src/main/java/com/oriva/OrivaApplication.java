package com.oriva;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 知序 ORIVA Backend 入口。
 *
 * <p>单应用 + 业务域分包（common / account / plan / strategy / record / sync），
 * 模块只依赖 common，不互相调用。契约见 Obsidian/04-技术实现/接口设计.md。
 */
@SpringBootApplication
@EnableScheduling
@MapperScan(basePackages = "com.oriva", annotationClass = Mapper.class)
public class OrivaApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrivaApplication.class, args);
    }
}
