package com.disk.core;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class DiskCoreApplication {

    public static void main(String[] args) {
        SpringApplication.run(DiskCoreApplication.class, args);
    }
}
