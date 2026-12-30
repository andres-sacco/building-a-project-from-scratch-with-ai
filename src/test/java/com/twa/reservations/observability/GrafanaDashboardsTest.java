package com.twa.reservations.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.support.PublishedMetrics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.yaml.snakeyaml.Yaml;

/**
 * Dashboards are code too, and this is what keeps them from breaking
 * silently.
 *
 * <h2>The three ways a versioned dashboard fails without warning</h2>
 * <ol>
 *   <li><b>The datasource does not exist.</b> A panel points to a {@code uid}
 *       that is not in this installation and opens empty. It is what happens
 *       when datasources are provisioned without a fixed {@code uid}: Grafana
 *       generates a random one per installation.</li>
 *   <li><b>The metric does not exist.</b> The query is valid, gives no error,
 *       and returns empty forever. It is the same failure the outbox lag alert
 *       had, which was written against {@code reservations_outbox_lag} when
 *       the series is {@code reservations_outbox_lag_seconds}.</li>
 *   <li><b>The file does not load.</b> An invalid JSON, or a {@code uid}
 *       repeated across two dashboards, and the provisioner discards one
 *       without anything failing.</li>
 * </ol>
 *
 * <p>All three are discovered by looking at an empty panel and wondering
 * whether the panel is wrong or nothing really happened, which is exactly the
 * doubt a dashboard exists to avoid.
 *
 * <p>What this test does <b>not</b> cover: that the query returns data. That
 * needs the application running and traffic, and it is in the verification
 * commands of the implementation document.
 */
@DisplayName("Grafana dashboards")
class GrafanaDashboardsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Path DASHBOARDS = Path.of("docker/grafana/dashboards");
    private static final Path DATASOURCES = Path.of("docker/grafana/provisioning/datasources/datasources.yml");
    private static final Path PROVIDER = Path.of("docker/grafana/provisioning/dashboards/dashboards.yml");

    private static Map<String, JsonNode> dashboards;
    private static Set<String> datasourceUids;

    @BeforeAll
    static void load() throws IOException {
        assertThat(DASHBOARDS)
                .withFailMessage("The dashboards must be versioned together with the code")
                .isDirectory();

        dashboards = new LinkedHashMap<>();
        try (var files = Files.list(DASHBOARDS)) {
            for (Path file :
                    files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                dashboards.put(file.getFileName().toString(), JSON.readTree(Files.readString(file)));
            }
        }
        assertThat(dashboards).as("dashboards found").isNotEmpty();

        datasourceUids = declaredDatasourceUids();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> declaredDatasourceUids() throws IOException {
        Map<String, Object> document = new Yaml().load(Files.readString(DATASOURCES));
        List<Map<String, Object>> sources = (List<Map<String, Object>>) document.get("datasources");
        return sources.stream()
                .map(source -> String.valueOf(source.get("uid")))
                .collect(java.util.stream.Collectors.toSet());
    }

    static Stream<Map.Entry<String, JsonNode>> dashboards() {
        return dashboards.entrySet().stream();
    }

    @Test
    @DisplayName("datasources are provisioned with a fixed uid")
    void datasourcesHaveStableUids() {
        // Without an explicit uid, Grafana generates a random one on EVERY
        // installation and the panels end up pointing to a datasource that does
        // not exist: the dashboard opens empty on someone else's machine and
        // not on yours.
        assertThat(datasourceUids)
                .withFailMessage("Some datasource is provisioned without a uid: %s", datasourceUids)
                .doesNotContain("null")
                .contains("prometheus", "loki", "tempo");
    }

    @Test
    @DisplayName("the provisioner reads the same folder the compose file mounts")
    void theProviderPathMatchesTheComposeMount() throws IOException {
        // If the two paths drift apart, the provisioner finds nothing and the
        // 'Reservations' folder shows up empty, without any error.
        String provider = Files.readString(PROVIDER);
        String compose = Files.readString(Path.of("compose.yaml"));

        assertThat(provider).contains("path: /var/lib/grafana/dashboards");
        assertThat(compose)
                .withFailMessage(
                        "The compose file does not mount docker/grafana/dashboards where the provisioner looks for it")
                .contains("./docker/grafana/dashboards:/var/lib/grafana/dashboards");
    }

    @Test
    @DisplayName("the Grafana database is ephemeral: otherwise the admin password has no effect")
    void grafanaDatabaseIsEphemeral() throws IOException {
        // GF_SECURITY_ADMIN_PASSWORD only applies when Grafana INITIALIZES its
        // grafana.db. With a persistent volume, the admin is created with the
        // password of the first startup and changing the variable later does
        // nothing: the login fails without any message that explains it.
        String compose = Files.readString(Path.of("compose.yaml"));

        assertThat(compose)
                .withFailMessage("The persistent Grafana volume is back: the admin "
                        + "credential will stay frozen at the one from the first startup")
                .doesNotContain("grafana-data:/var/lib/grafana");
        assertThat(compose).contains("GF_SECURITY_ADMIN_PASSWORD");
        // And the login form must exist: with it turned off you get in to look
        // and there is no way to log in to explore or save anything.
        assertThat(compose).contains("GF_AUTH_DISABLE_LOGIN_FORM: \"false\"");
    }

    @Test
    @DisplayName("no dashboard uid is repeated")
    void dashboardUidsAreUnique() {
        // Two dashboards with the same uid: the provisioner loads one and
        // silently discards the other.
        List<String> uids = dashboards.values().stream()
                .map(dash -> dash.path("uid").asText())
                .toList();
        assertThat(uids).doesNotHaveDuplicates().doesNotContain("");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("dashboards")
    @DisplayName("every dashboard is identified and explained")
    void everyDashboardIsIdentified(Map.Entry<String, JsonNode> entry) {
        JsonNode dash = entry.getValue();
        assertThat(dash.path("uid").asText()).as("uid of %s", entry.getKey()).isNotBlank();
        assertThat(dash.path("title").asText())
                .as("title of %s", entry.getKey())
                .isNotBlank();
        // The description is what makes a panel useful to someone who did not
        // write it: without it, a number without context is just a number.
        assertThat(dash.path("description").asText())
                .as("description of %s", entry.getKey())
                .hasSizeGreaterThan(40);
        assertThat(dash.path("panels")).as("panels of %s", entry.getKey()).isNotEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("dashboards")
    @DisplayName("every panel points to a provisioned datasource and is explained")
    void everyPanelPointsAtAProvisionedDatasource(Map.Entry<String, JsonNode> entry) {
        for (JsonNode panel : entry.getValue().path("panels")) {
            String title = panel.path("title").asText();
            if ("row".equals(panel.path("type").asText())) {
                continue;
            }
            String uid = panel.path("datasource").path("uid").asText();
            assertThat(uid)
                    .withFailMessage(
                            "The panel '%s' of %s points to the datasource '%s', which is not "
                                    + "provisioned. Provisioned: %s",
                            title, entry.getKey(), uid, datasourceUids)
                    .isIn(datasourceUids);
            assertThat(panel.path("description").asText())
                    .withFailMessage(
                            "The panel '%s' of %s does not explain what decision it enables: a number "
                                    + "without context is useless to whoever did not write the panel",
                            title, entry.getKey())
                    .hasSizeGreaterThan(40);
            assertThat(panel.path("targets"))
                    .withFailMessage("The panel '%s' of %s has no query", title, entry.getKey())
                    .isNotEmpty();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("dashboards")
    @DisplayName("no query names a series the code does not publish")
    void everyMetricInAPanelExists(Map.Entry<String, JsonNode> entry) {
        List<String> unknown = new ArrayList<>();
        for (JsonNode panel : entry.getValue().path("panels")) {
            if ("row".equals(panel.path("type").asText())) {
                continue;
            }
            // Only the Prometheus queries: the Loki ones name labels of the log
            // schema, not series.
            if (!"prometheus".equals(panel.path("datasource").path("uid").asText())) {
                continue;
            }
            for (JsonNode target : panel.path("targets")) {
                Matcher matcher =
                        PublishedMetrics.REFERENCE.matcher(target.path("expr").asText());
                while (matcher.find()) {
                    if (!PublishedMetrics.NAMES.contains(matcher.group())) {
                        unknown.add(panel.path("title").asText() + " → " + matcher.group());
                    }
                }
            }
        }
        assertThat(unknown)
                .withFailMessage(
                        "In %s there are panels that query series the code does not publish: %s.%n"
                                + "Such a query is valid, gives no error and returns empty FOREVER. "
                                + "Watch the suffixes: counters carry _total, and timers and "
                                + "gauges with a baseUnit carry the unit suffix.",
                        entry.getKey(), unknown)
                .isEmpty();
    }

    @Test
    @DisplayName("the log panels query the service by its real name")
    void lokiPanelsQueryTheRightService() {
        // The value comes from the 'service' field of the schema, which in turn
        // comes from spring.application.name. If they drift apart, the log
        // panel stays empty and the metrics panel does not, which is the most
        // confusing symptom possible.
        List<String> lokiQueries = new ArrayList<>();
        for (JsonNode dash : dashboards.values()) {
            for (JsonNode panel : dash.path("panels")) {
                if (!"loki".equals(panel.path("datasource").path("uid").asText())) {
                    continue;
                }
                for (JsonNode target : panel.path("targets")) {
                    lokiQueries.add(target.path("expr").asText());
                }
            }
        }
        assertThat(lokiQueries).isNotEmpty();
        assertThat(lokiQueries).allSatisfy(query -> assertThat(query).contains("service=\"flight-reservations\""));
    }
}
