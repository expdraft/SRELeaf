package com.sreleaf.agent;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan("com.sreleaf.agent.mapper")
public class SreLeafApplication {

	public static void main(String[] args) {
		SpringApplication.run(SreLeafApplication.class, args);
	}

}
