package com.portfolio.deployops.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

@Configuration
@MapperScan("com.portfolio.deployops.repository")
public class MyBatisConfig {
}
