package com.teamchat.platform;

import org.springframework.boot.SpringApplication;

/** Runs the app locally against Testcontainers instead of the Compose database. */
public class TestPlatformApplication {

    public static void main(String[] args) {
        SpringApplication.from(PlatformApplication::main).with(TestcontainersConfiguration.class).run(args);
    }
}
