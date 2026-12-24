package com.teamchat.platform;

import java.util.List;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/** A real Garage, as in production, for the tests that store files. One per test JVM. */
public final class ObjectStore {

    /** Same settings as infrastructure/compose.local.yaml. */
    private static final String CONFIG = """
            metadata_dir = "/var/lib/garage/meta"
            data_dir = "/var/lib/garage/data"
            db_engine = "sqlite"
            replication_factor = 1
            rpc_bind_addr = "127.0.0.1:3901"
            rpc_secret = "%s"
            [s3_api]
            s3_region = "garage"
            api_bind_addr = "0.0.0.0:3900"
            """.formatted("1".repeat(64));

    private static final GenericContainer<?> GARAGE =
            new GenericContainer<>(DockerImageName.parse("dxflrs/garage:v2.6.0"))
                    .withCopyToContainer(Transferable.of(CONFIG), "/etc/garage.toml")
                    .withEnv("GARAGE_DEFAULT_ACCESS_KEY", "GK" + "1".repeat(24))
                    .withEnv("GARAGE_DEFAULT_SECRET_KEY", "1".repeat(64))
                    .withEnv("GARAGE_DEFAULT_BUCKET", "files")
                    .withCommand("/garage", "server", "--single-node", "--default-bucket")
                    .withExposedPorts(3900)
                    // Answers 403 to an unsigned request once it is up.
                    .waitingFor(Wait.forHttp("/files").forStatusCode(403));

    private ObjectStore() {
    }

    /** Where it can be reached. The keys are the application's development defaults. */
    public static String endpoint() {
        GARAGE.start(); // does nothing if already running
        return "http://" + GARAGE.getHost() + ":" + GARAGE.getMappedPort(3900);
    }

    /** Command-line properties for an application a test starts by itself. */
    public static List<String> connection() {
        return List.of("--chat.files.endpoint=" + endpoint());
    }
}
