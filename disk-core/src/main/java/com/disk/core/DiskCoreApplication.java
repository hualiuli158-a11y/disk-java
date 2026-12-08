package com.disk.core;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan("com.disk.core.mapper")
public class DiskCoreApplication {

    public static void main(String[] args) {
        SpringApplication.run(DiskCoreApplication.class, args);
    }
}
