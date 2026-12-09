package com.disk.core.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

@Configuration
@MapperScan("com.disk.core.mapper")
public class MyBatisConfig {
}
