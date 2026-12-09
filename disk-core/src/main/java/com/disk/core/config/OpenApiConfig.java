package com.disk.core.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * SpringDoc OpenAPI (Swagger 3) 配置：
 * - 提供在线接口文档（/swagger-ui.html 与 /v3/api-docs）
 * - 注册全局 JWT Bearer 鉴权方案，在页面右上角点击 Authorize 填入登录获得的 access_token 即可调试 /api/** 接口
 */
@Configuration
public class OpenApiConfig {

    public static final String SECURITY_SCHEME_NAME = "bearerAuth";

    @Bean
    public OpenAPI diskOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("Disk 分布式网盘控制面 API")
                        .description("提供账号认证、目录管理、文件上传/秒传/下载、回收站生命周期及健康探活接口。")
                        .version("v0.1.0")
                        .contact(new Contact().name("Disk Team")))
                .addSecurityItem(new SecurityRequirement().addList(SECURITY_SCHEME_NAME))
                .components(new Components()
                        .addSecuritySchemes(SECURITY_SCHEME_NAME, new SecurityScheme()
                                .name(SECURITY_SCHEME_NAME)
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("先调用 POST /login 或 /register 获取 access_token，然后在此填入（无需加 Bearer 前缀）")));
    }
}
