package com.twa.reservations.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.library.Architectures;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

/**
 * Verifies the dependency rules of the hexagonal architecture.
 *
 * <p>Without this, the layers are respected only through discipline: one
 * convenient import is enough for the domain to end up depending on an adapter
 * and the whole benefit is lost. These tests turn that discipline into
 * something that fails the build.
 */
@DisplayName("Hexagonal architecture")
class HexagonalArchitectureTest {

    private static final String BASE = "com.twa.reservations";

    private static JavaClasses productionClasses;

    @BeforeAll
    static void importClasses() {
        productionClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(BASE);
    }

    @Test
    @DisplayName("the layers only depend inward")
    void layersDependInwardsOnly() {
        Architectures.layeredArchitecture()
                .consideringOnlyDependenciesInLayers()
                .layer("Domain")
                .definedBy(BASE + ".domain..")
                .layer("Application")
                .definedBy(BASE + ".application..")
                .layer("Infrastructure")
                .definedBy(BASE + ".infrastructure..")
                .layer("Bootstrap")
                .definedBy(BASE)
                .whereLayer("Infrastructure")
                .mayOnlyBeAccessedByLayers("Bootstrap")
                .whereLayer("Application")
                .mayOnlyBeAccessedByLayers("Infrastructure", "Bootstrap")
                .whereLayer("Domain")
                .mayOnlyBeAccessedByLayers("Application", "Infrastructure", "Bootstrap")
                .check(productionClasses);
    }

    @Test
    @DisplayName("the domain knows neither the application nor the infrastructure")
    void domainIsIndependent() {
        noClasses()
                .that()
                .resideInAPackage(BASE + ".domain..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(BASE + ".application..", BASE + ".infrastructure..")
                .because("the domain is the center of the hexagon: nothing from outside can get in")
                .check(productionClasses);
    }

    @Test
    @DisplayName("the domain does not depend on Spring or any framework")
    void domainHasNoFrameworkDependencies() {
        noClasses()
                .that()
                .resideInAPackage(BASE + ".domain..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("org.springframework..", "jakarta..", "com.fasterxml..")
                .because("the business model has to be testable and survive a framework change")
                .check(productionClasses);
    }

    @Test
    @DisplayName("the application does not depend on the infrastructure: dependency inversion goes through the ports")
    void applicationDoesNotDependOnInfrastructure() {
        noClasses()
                .that()
                .resideInAPackage(BASE + ".application..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage(BASE + ".infrastructure..")
                .because("the use cases depend on ports, not on adapters")
                .check(productionClasses);
    }

    @Test
    @DisplayName("the cache is an infrastructure detail and does not leak inward")
    void cacheStaysInInfrastructure() {
        // A cache is a deployment decision: what is stored, where and for how
        // long. As soon as the domain or a use case imports Redis (or our own
        // store that wraps it), that decision can no longer be revisited
        // without touching the business logic, and the ports start changing
        // their signatures to accommodate it.
        noClasses()
                .that()
                .resideInAnyPackage(BASE + ".domain..", BASE + ".application..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "org.springframework.data.redis..",
                        "org.springframework.cache..",
                        BASE + ".infrastructure.cache..")
                .because("the cache lives in infrastructure: the use cases do not know it exists")
                .check(productionClasses);
    }

    @Test
    @DisplayName("security is an infrastructure detail and does not leak inward")
    void securityStaysInInfrastructure() {
        // The easiest rule to break of all the ones here. Putting a
        // @PreAuthorize on an application service or reading the
        // SecurityContextHolder from a use case solves the problem of the day
        // and ties the business logic to the framework: from then on,
        // authorization only works if the request came in through HTTP, and the
        // next input adapter (a messaging consumer, a job) is left with none.
        //
        // The domain DOES decide who can see what: that is ReservationAccessPolicy,
        // which works on our own Actor and knows neither JWT nor Authentication.
        noClasses()
                .that()
                .resideInAnyPackage(BASE + ".domain..", BASE + ".application..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "org.springframework.security..",
                        "com.nimbusds..",
                        "jakarta.servlet..",
                        BASE + ".infrastructure.security..")
                .because("authentication belongs to the adapter; business authorization, to the domain")
                .check(productionClasses);
    }

    @Test
    @DisplayName("the domain actor does not depend on how it was authenticated")
    void domainActorIsFrameworkAgnostic() {
        // It complements the previous rule from the other side: if the Actor
        // ever wrapped a Jwt or an Authentication, the access policy could no
        // longer be tested without starting a context and the business rule
        // would depend on whatever issuer is in use.
        noClasses()
                .that()
                .resideInAPackage(BASE + ".domain.access..")
                .should()
                .dependOnClassesThat()
                .resideOutsideOfPackages(BASE + ".domain..", "java..")
                .because("the actor and the access policy are business model, not edge concerns")
                .check(productionClasses);
    }

    @Test
    @DisplayName("messaging is an infrastructure detail and does not leak inward")
    void messagingStaysInInfrastructure() {
        // The rule this step adds, and the easiest one to break when a broker
        // is implemented: a @RabbitListener annotation on an application
        // service, a Message that crosses a port, an envelope that sneaks into a
        // domain event. From then on the transport can no longer be changed
        // without touching the logic, the ports start changing their signatures
        // to accommodate it and the use case tests need a running broker.
        //
        // The outbox and the payload mapper also stay outside: the payload is
        // serialized in infrastructure because the domain does not know how to
        // serialize itself.
        noClasses()
                .that()
                .resideInAnyPackage(BASE + ".domain..", BASE + ".application..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "org.springframework.amqp..",
                        "com.rabbitmq..",
                        BASE + ".infrastructure.adapter.out.messaging..",
                        BASE + ".infrastructure.adapter.in.messaging..",
                        BASE + ".infrastructure.adapter.out.outbox..")
                .because("the broker is a deployment detail: the use cases do not know where the events go out")
                .check(productionClasses);
    }

    @Test
    @DisplayName("domain events are not polluted with the message envelope")
    void domainEventsAreTransportAgnostic() {
        // It complements the previous rule from the other side. The messageId,
        // the sequence, the schema version and the correlationId belong to the
        // transport: they are built in infrastructure from the outbox row. If
        // they lived in the event, the same fact would have a different shape
        // depending on where it goes out, and changing brokers would force
        // changes in the domain.
        noClasses()
                .that()
                .resideInAPackage(BASE + ".domain.event..")
                .should()
                .dependOnClassesThat()
                .resideOutsideOfPackages(BASE + ".domain..", "java..")
                .because("a business fact is the same fact whatever the transport")
                .check(productionClasses);
    }

    @Test
    @DisplayName("no transactional method reaches the airport catalog")
    void transactionsDoNotReachTheAirportCatalog() {
        // Airport validation is HTTP against an external service: up to three
        // attempts and ~6.5 s worst case per city. Inside a transaction, a
        // three-segment itinerary against a degraded catalog holds a pool
        // connection for ~26 s; with a maximum-pool-size of 20, twenty such
        // requests exhaust the pool and the whole API returns errors, including
        // the GETs that neither touch the catalog nor write anything.
        //
        // The rule is structural and not a convention: the classes that open a
        // transaction (*Transaction) cannot depend on the catalog port. The
        // validation happens before, in the use case.
        noClasses()
                .that()
                .haveSimpleNameEndingWith("Transaction")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName(BASE + ".application.port.out.AirportCatalogPort")
                .because("a network call inside a transaction turns the provider's slowness "
                        + "into connection pool exhaustion and an outage of the whole API")
                .check(productionClasses);
    }

    @Test
    @DisplayName("no class with a transactional method can reach the airport catalog")
    void noTransactionalClassReachesTheAirportCatalog() {
        // The other side of the same rule, and the one that really holds it up:
        // if CreateReservationService or ModifyReservationService had
        // @Transactional again, the catalog call would be inside the
        // transaction again and the rule above would still be green, because
        // the dependency would be in a class not named *Transaction.
        //
        // It is written by hand and not with the DSL because the condition
        // crosses two dimensions (an annotation on the methods and a dependency
        // of the class), and this way the failure message names the culprit.
        List<String> offenders = productionClasses.stream()
                .filter(HexagonalArchitectureTest::isTransactional)
                .filter(HexagonalArchitectureTest::reachesTheAirportCatalog)
                .map(JavaClass::getName)
                .sorted()
                .toList();

        assertThat(offenders).withFailMessage("""
                        These classes open a transaction and reach the airport master data: %s

                        Validation is HTTP against an external service, with up to 3 attempts and
                        ~6.5 s worst case per city. Inside the transaction, a three-segment
                        itinerary against a degraded catalog holds a pool connection for ~26 s;
                        with maximum-pool-size: 20, twenty such requests exhaust the pool and the
                        whole API returns errors, including the GETs that do not touch the catalog.

                        Validate first and open the transaction afterwards (see
                        CreateReservationService / CreateReservationTransaction).""", offenders).isEmpty();
    }

    private static boolean isTransactional(JavaClass javaClass) {
        return javaClass.isAnnotatedWith(Transactional.class)
                || javaClass.getMethods().stream().anyMatch(method -> method.isAnnotatedWith(Transactional.class));
    }

    private static boolean reachesTheAirportCatalog(JavaClass javaClass) {
        return javaClass.getDirectDependenciesFromSelf().stream()
                .map(dependency -> dependency.getTargetClass().getName())
                .anyMatch(name -> name.equals(BASE + ".application.port.out.AirportCatalogPort")
                        || name.equals(BASE + ".application.service.AirportExistenceValidator"));
    }

    @Test
    @DisplayName("resilience is an infrastructure detail and does not leak inward")
    void resilienceStaysInInfrastructure() {
        // The rule this step adds, and the one the requirements ask to turn
        // into a test. It is also the reason why 'resilience4j-spring-boot3' is
        // NOT in the pom: that module brings AOP and the @CircuitBreaker/@Retry
        // annotations, and the most convenient place to write them is exactly
        // an application service.
        //
        // With a resilience annotation inside, the threshold of a circuit would
        // become part of the business logic: it could not be changed without
        // touching the use case, it could not be tested without the library,
        // and the next output adapter would inherit the previous one's policy
        // by accident. Thresholds are deployment configuration.
        //
        // The vocabulary that DOES cross is the application's own:
        // AirportCatalogThrottledException and EventPublisherUnavailableException
        // are our own exceptions that the infrastructure classifier reads, not
        // library types.
        noClasses()
                .that()
                .resideInAnyPackage(BASE + ".domain..", BASE + ".application..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("io.github.resilience4j..", BASE + ".infrastructure.resilience..")
                .because("the thresholds of a circuit are deployment configuration, not business logic")
                .check(productionClasses);
    }

    @Test
    @DisplayName("every transactional method declares a time ceiling")
    void transactionalMethodsDeclareATimeout() {
        // The connection-timeout bounds the wait FOR a connection, not the use
        // of the one already taken. Without a ceiling for the whole, a slow
        // database holds the 20 pool connections and the whole API goes down,
        // including the GETs that do not touch the slow table. The driver's
        // statement_timeout bounds each statement; this bounds the whole
        // transaction, which is the gap left by a transaction with six
        // statements of 1.9 s each.
        //
        // The outbox REQUIRES_NEW is excluded: those are single-statement
        // operations on a unique index, and their ceiling is the
        // statement_timeout.
        List<String> offenders = productionClasses.stream()
                .flatMap(javaClass -> javaClass.getMethods().stream())
                .filter(method -> method.isAnnotatedWith(Transactional.class))
                .filter(method -> method.getOwner().getPackageName().startsWith(BASE + ".application"))
                .filter(method ->
                        method.getAnnotationOfType(Transactional.class).timeout() < 0)
                .map(method -> method.getOwner().getName() + "#" + method.getName())
                .sorted()
                .toList();

        assertThat(offenders)
                .withFailMessage(
                        "These transactional methods do not declare a timeout: %s. "
                                + "A transaction without a ceiling holds a pool connection while the database is "
                                + "slow; with maximum-pool-size 20, a few of them take the whole API down.",
                        offenders)
                .isEmpty();
    }

    @Test
    @DisplayName("only an idempotent read is retried")
    void onlyIdempotentReadsAreRetried() {
        // The constraint is "non-idempotent operations are not retried". An
        // in-process retry on a write without a key that protects it
        // duplicates reservations or notifications, and the symptom shows up
        // far from the retry that caused it.
        //
        // The rule is structural: the only class in this system that retries
        // in process decorates CityCatalogClient, whose only method is a
        // GET /city/{code}. Everything else is retried through a durable, keyed
        // mechanism: the outbox (by messageId, with release when there was no
        // attempt) and the consumer (deduplicated by messageId before the
        // effect).
        List<String> retriers = productionClasses.stream()
                .filter(javaClass -> javaClass.getSimpleName().startsWith("Retrying"))
                .map(JavaClass::getName)
                .sorted()
                .toList();

        assertThat(retriers)
                .withFailMessage(
                        "Classes that retry in process: %s. There can only be one, and on " + "an idempotent read.",
                        retriers)
                .containsExactly(BASE + ".infrastructure.adapter.out.airport.catalog.RetryingCityCatalogClient");

        List<String> implemented = productionClasses.stream()
                .filter(javaClass -> javaClass.getName().equals(retriers.get(0)))
                .flatMap(javaClass -> javaClass.getInterfaces().stream())
                .map(type -> type.toErasure().getName())
                .toList();

        assertThat(implemented)
                .withFailMessage("The retry decorator can only wrap the READ port " + "of the catalog: %s", implemented)
                .containsExactly(BASE + ".infrastructure.adapter.out.airport.catalog.CityCatalogClient");
    }

    @Test
    @DisplayName("the domain does not log: observability is infrastructure")
    void domainDoesNotLog() {
        // Today the domain does not have a single Logger, and this turns that
        // into something verified instead of an accidental property.
        //
        // It is not purism. A `log.warn` in a business rule does two bad
        // things at once: it ties the model to the existence of a logging
        // system (and to its configuration, and to its level) and, above all,
        // it puts the decision of WHAT is written in the only place in the
        // system where the full data lives. The domain exception messages were
        // already the channel of a PII leak (finding 6 of the audit): giving it
        // a logger as well opens the door next to it.
        noClasses()
                .that()
                .resideInAPackage(BASE + ".domain..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("org.slf4j..")
                .because("the domain does not even know that observability exists")
                .check(productionClasses);
    }

    @Test
    @DisplayName("the domain and the application know neither the log format nor the metrics backend")
    void observabilityBackendsStayInInfrastructure() {
        // The rule that makes the hexagonal constraint verifiable, and the one
        // that really breaks by itself: the MOST CONVENIENT way to write a
        // structured field from an application service is to import
        // `net.logstash.logback.argument.StructuredArguments.kv`, and from then
        // on the use case knows the log format.
        //
        // What `application` can use is the SLF4J 2 fluent API
        // (`log.atInfo().addKeyValue(...)`): `addKeyValue` is org.slf4j, not
        // net.logstash. The layer declares WHAT data goes with the fact;
        // whether that pair ends up being a JSON field, a field of a binary
        // format or nothing is decided by the encoder, which lives in
        // infrastructure and is configured in an XML file.
        noClasses()
                .that()
                .resideInAnyPackage(BASE + ".domain..", BASE + ".application..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "ch.qos.logback..",
                        "net.logstash..",
                        "io.micrometer..",
                        "io.opentelemetry..",
                        BASE + ".infrastructure.logging..",
                        BASE + ".infrastructure.observability..")
                .because("the log format and the metrics registry are deployment decisions")
                .check(productionClasses);
    }

    @Test
    @DisplayName("the ports are interfaces")
    void portsAreInterfaces() {
        classes()
                .that()
                .resideInAPackage(BASE + ".application.port.out..")
                .should()
                .beInterfaces()
                .check(productionClasses);
    }

    @Test
    @DisplayName("nobody depends directly on the application services except the Spring wiring")
    void adaptersDependOnUseCasePortsNotOnServices() {
        noClasses()
                .that()
                .resideInAPackage(BASE + ".infrastructure.adapter.in..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage(BASE + ".application.service..")
                .because("the input adapters have to talk to the input ports")
                .check(productionClasses);
    }
}
