package com.twa.reservations.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.twa.reservations.support.PublishedMetrics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.yaml.snakeyaml.Yaml;

/**
 * The alerts live in the repository, and this checks that they are alerts.
 *
 * <h2>What is checked and why</h2>
 * Finding 21 of the audit: one of the six alerts in the design <b>could not be
 * written</b>. Its metric did not exist and its second condition ("20 times
 * the previous day's baseline") needed a <i>recording rule</i> that the design
 * never defined. An alert that cannot be evaluated is a panel shaped like an
 * alert, and nobody finds out until someone needs it.
 *
 * <p>What this test holds is the minimum contract of §6: every rule has a
 * metric, a threshold, a window, a severity and, what makes it useful, an
 * <b>expected action</b>. The design's criterion is that if the answer to
 * "what does whoever receives it do?" is "we need to investigate", it is not
 * an alert.
 *
 * <p>It does not replace {@code promtool}, which is what really validates the
 * PromQL syntax; the command is in the README and runs against the container
 * of the {@code observability} profile. This is what runs on every build and
 * what keeps a new rule from getting in without its action.
 */
@DisplayName("Alert rules")
class AlertRulesTest {

    private static final Path RULES = Path.of("docker/prometheus/rules/reservations.yml");

    /** The severities of §6: P1 wakes someone up, P2 opens a ticket. */
    private static final Set<String> SEVERITIES = Set.of("P1", "P2");

    private static List<Map<String, Object>> alerts;
    private static List<Map<String, Object>> recordings;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void parseTheRules() throws IOException {
        assertThat(RULES)
                .withFailMessage("The alerts must be versioned together with the code")
                .exists();
        Map<String, Object> document = new Yaml().load(Files.readString(RULES));
        List<Map<String, Object>> groups = (List<Map<String, Object>>) document.get("groups");

        alerts = new ArrayList<>();
        recordings = new ArrayList<>();
        for (Map<String, Object> group : groups) {
            for (Map<String, Object> rule : (List<Map<String, Object>>) group.get("rules")) {
                if (rule.containsKey("alert")) {
                    alerts.add(rule);
                } else {
                    recordings.add(rule);
                }
            }
        }
    }

    static Stream<Map<String, Object>> alerts() {
        return alerts.stream();
    }

    @Test
    @DisplayName("at least the six alerts of the design are there")
    void theDesignedAlertsAreThere() {
        assertThat(alerts).hasSizeGreaterThanOrEqualTo(6);
        assertThat(alerts)
                .extracting(rule -> rule.get("alert"))
                .contains(
                        "CatalogIntegrationBroken",
                        "WritesFailing",
                        "CreateReservationSlow",
                        "OutboxLagging",
                        "DeadNotifications",
                        "CredentialPressure",
                        // The three the design did not have and the audit asked
                        // for: the two ways to lose notifications silently
                        // (finding 19) and the blind metric (finding 15).
                        "DevelopmentSecretsInUse",
                        "MessagingPublisherDisabled",
                        "OutboxMetricsBlind");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("alerts")
    @DisplayName("every alert has a metric, threshold, window, severity and action")
    void everyAlertIsComplete(Map<String, Object> rule) {
        String name = String.valueOf(rule.get("alert"));

        assertThat(rule.get("expr"))
                .withFailMessage("The alert '%s' has no expression", name)
                .isNotNull();
        // A threshold: a comparison. Without it, it is a panel, not an alert.
        assertThat(String.valueOf(rule.get("expr")))
                .withFailMessage("The alert '%s' does not compare against any threshold", name)
                .containsPattern("[<>=]");
        assertThat(rule.get("for"))
                .withFailMessage(
                        "The alert '%s' declares no window: an alert without 'for' " + "fires on a one-scrape spike",
                        name)
                .isNotNull();

        @SuppressWarnings("unchecked")
        Map<String, Object> labels = (Map<String, Object>) rule.get("labels");
        assertThat(labels).withFailMessage("The alert '%s' has no labels", name).isNotNull();
        assertThat(String.valueOf(labels.get("severity")))
                .withFailMessage("The alert '%s' has a severity outside {P1, P2}: %s", name, labels.get("severity"))
                .isIn(SEVERITIES);

        @SuppressWarnings("unchecked")
        Map<String, Object> annotations = (Map<String, Object>) rule.get("annotations");
        assertThat(annotations)
                .withFailMessage("The alert '%s' has no annotations", name)
                .isNotNull();
        // The two questions §6 requires answering for an alert to exist: what
        // is broken for the user, and what does whoever receives it do.
        assertThat(annotations).containsKeys("summary", "impact", "action");
        assertThat(String.valueOf(annotations.get("action")))
                .withFailMessage("The action of '%s' is too short to be actionable", name)
                .hasSizeGreaterThan(40);
    }

    @Test
    @DisplayName("the credentials alert relies on a recording rule that exists")
    void theCredentialAlertHasItsBaseline() {
        // Finding 21, closed: the comparison against the previous day's
        // baseline needs a recorded series, because PromQL has no operator
        // that compares a series with itself shifted.
        String expression = alerts.stream()
                .filter(rule -> "CredentialPressure".equals(rule.get("alert")))
                .map(rule -> String.valueOf(rule.get("expr")))
                .findFirst()
                .orElseThrow();

        assertThat(expression).contains("offset 1d");
        List<String> recorded = recordings.stream()
                .map(rule -> String.valueOf(rule.get("record")))
                .toList();
        assertThat(recorded)
                .withFailMessage("The alert uses %s and no recording rule defines it", expression)
                .contains("reservations:auth_failures:rate10m");
        assertThat(expression).contains("reservations:auth_failures:rate10m");
    }

    @Test
    @DisplayName("the writes alert does not count the catalog 500 twice")
    void theWriteFailureAlertDoesNotDoublePage() {
        // Finding 20: the 500 with AIRPORT_CATALOG_ERROR enters the numerator of
        // this alert AND fires alert 1. Two P1s at once for the same cause is
        // the fastest way for people to start ignoring the second one.
        String expression = alerts.stream()
                .filter(rule -> "WritesFailing".equals(rule.get("alert")))
                .map(rule -> String.valueOf(rule.get("expr")))
                .findFirst()
                .orElseThrow();

        assertThat(expression)
                .withFailMessage("Alert 2 must rely on reservations_operations_total, "
                        + "which separates the causes, and not on the raw HTTP status")
                .contains("reservations_operations_total");
    }

    @Test
    @DisplayName("no expression uses a metric the code does not publish")
    void everyMetricInARuleExists() {
        // The other side of finding 17: a rule written against a name the code
        // does not publish returns empty and never fires, and you find out on
        // the day of the incident. It already happened once, with the unit
        // suffix of the outbox lag.
        //
        // The list of series lives in PublishedMetrics and is shared by this
        // test and the dashboards test: they are the two consumers of the same
        // names, and having it twice means having it out of sync.
        List<String> unknown = new ArrayList<>();
        for (Map<String, Object> rule : alerts) {
            java.util.regex.Matcher matcher = PublishedMetrics.REFERENCE.matcher(String.valueOf(rule.get("expr")));
            while (matcher.find()) {
                if (!PublishedMetrics.NAMES.contains(matcher.group())) {
                    unknown.add(rule.get("alert") + " → " + matcher.group());
                }
            }
        }
        assertThat(unknown)
                .withFailMessage("These rules use metrics the code does not publish: %s", unknown)
                .isEmpty();
    }
}
