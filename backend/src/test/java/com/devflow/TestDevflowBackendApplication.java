package com.devflow;

import org.springframework.boot.SpringApplication;

public class TestDevflowBackendApplication {

	public static void main(String[] args) {
		SpringApplication.from(DevflowBackendApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
