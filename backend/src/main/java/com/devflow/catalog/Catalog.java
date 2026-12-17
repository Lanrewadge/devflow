package com.devflow.catalog;

import com.devflow.common.ApiException;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The golden paths DevFlow can provision; anything outside this list is rejected before a workflow starts. */
@Component
public class Catalog {

    public record Option(String id, String label) {
    }

    public record CloudOption(String id, String label, boolean available, List<String> regions) {
    }

    public record Limits(int minCpuMillicores, int maxCpuMillicores, int minMemoryMib, int maxMemoryMib) {
    }

    public record View(List<Option> runtimes, List<Option> databases, List<Option> environments,
                       List<CloudOption> clouds, Limits limits) {
    }

    public static final Limits LIMITS = new Limits(100, 8000, 128, 16384);

    private static final View VIEW = new View(
            List.of(new Option("spring-boot", "Java / Spring Boot"), new Option("nodejs", "Node.js"),
                    new Option("python", "Python"), new Option("go", "Go")),
            List.of(new Option("postgresql", "PostgreSQL"), new Option("redis", "Redis"),
                    new Option("mongodb", "MongoDB"), new Option("none", "No database")),
            List.of(new Option("development", "Development"), new Option("staging", "Staging"),
                    new Option("production", "Production (needs approval)")),
            List.of(new CloudOption("aws", "Amazon Web Services", true, List.of("eu-west-1", "eu-west-2", "us-east-1")),
                    new CloudOption("azure", "Microsoft Azure", false, List.of("uksouth", "westeurope"))),
            LIMITS);

    public View view() {
        return VIEW;
    }

    public void requireRuntime(String runtime) {
        if (VIEW.runtimes().stream().noneMatch(o -> o.id().equals(runtime))) {
            throw ApiException.badRequest("Unsupported runtime '" + runtime + "'");
        }
    }

    public void requireDatabase(String database) {
        if (VIEW.databases().stream().noneMatch(o -> o.id().equals(database))) {
            throw ApiException.badRequest("Unsupported database '" + database + "'");
        }
    }

    public void requireEnvironment(String environment) {
        if (VIEW.environments().stream().noneMatch(o -> o.id().equals(environment))) {
            throw ApiException.badRequest("Unsupported environment '" + environment + "'");
        }
    }

    public void requireCloudRegion(String cloud, String region) {
        CloudOption option = VIEW.clouds().stream().filter(c -> c.id().equals(cloud)).findFirst()
                .orElseThrow(() -> ApiException.badRequest("Unsupported cloud '" + cloud + "'"));
        if (!option.available()) {
            throw ApiException.rejected("Cloud not available yet", option.label() + " provisioning is on the roadmap but not available yet",
                    Map.of("cloud", cloud));
        }
        if (!option.regions().contains(region)) {
            throw ApiException.badRequest("Region '" + region + "' is not offered for " + cloud + "; choose one of " + option.regions());
        }
    }
}
