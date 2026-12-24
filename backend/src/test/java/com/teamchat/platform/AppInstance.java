package com.teamchat.platform;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

import java.util.List;

import jakarta.servlet.Filter;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** One running copy of the application on its own port, and an API client that talks to it. */
public record AppInstance(ConfigurableApplicationContext context, TestApi api, int port) implements AutoCloseable {

    /** Shares the test PostgreSQL and Redis with every other instance. */
    public static AppInstance start(String... extraProperties) {
        List<String> properties = TestcontainersConfiguration.connection();
        properties.add("--server.port=0");
        properties.addAll(List.of(extraProperties));
        var context = new SpringApplicationBuilder(PlatformApplication.class).run(properties.toArray(String[]::new));
        // The session filter must run before Spring Security, as it does in the real server.
        DefaultMockMvcBuilder mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                .addFilters(context.getBean("springSessionRepositoryFilter", Filter.class));
        return new AppInstance(context, new TestApi(mvc.apply(springSecurity()).build()),
                context.getEnvironment().getRequiredProperty("local.server.port", Integer.class));
    }

    @Override
    public void close() {
        context.close();
    }
}
