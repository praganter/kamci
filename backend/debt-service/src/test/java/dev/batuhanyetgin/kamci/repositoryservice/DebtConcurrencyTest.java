package dev.batuhanyetgin.kamci.repositoryservice;

import dev.batuhanyetgin.commonmodule.exception.BaseException;
import dev.batuhanyetgin.kamci.config.MongoConfig;
import dev.batuhanyetgin.kamci.document.DebtDocument;
import dev.batuhanyetgin.kamci.enums.PaymentPeriodType;
import dev.batuhanyetgin.kamci.repository.DebtRepository;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.config.EnableMongoRepositories;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** Needs a real MongoDB: the version check happens in the database, so a mock cannot prove it. */
@Testcontainers
class DebtConcurrencyTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 1, 1, 9, 0);

    @Container
    private static final MongoDBContainer MONGO = new MongoDBContainer("mongo:8.2.5");

    private static AnnotationConfigApplicationContext context;
    private static DebtRepositoryService debtRS;

    @BeforeAll
    static void startContext() {
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("mongo", Map.of(
                "spring.data.mongodb.uri", MONGO.getConnectionString(),
                "spring.data.mongodb.database", "kamci")));
        context.register(TestConfig.class);
        context.refresh();
        debtRS = context.getBean(DebtRepositoryService.class);
    }

    @AfterAll
    static void stopContext() {
        context.close();
    }

    @Test
    @DisplayName("payment based on stale data is rejected and the first payment survives")
    void stalePayment_isRejected() {
        final String id = debtRS.save(debt()).getId();
        final DebtDocument first = debtRS.findById(id);
        final DebtDocument second = debtRS.findById(id);

        pay(first, "400");
        debtRS.update(first);
        pay(second, "600");

        assertThatExceptionOfType(BaseException.class).isThrownBy(() -> debtRS.update(second))
                .matches(e -> "error.debt.concurrent_request".equals(e.getCode()));
        assertThat(debtRS.findById(id).getPayments()).hasSize(1);
    }

    @Test
    @DisplayName("every payment reported as saved is in the database")
    void parallelPayments_noneIsLostSilently() throws Exception {
        final int threads = 8;
        final String id = debtRS.save(debt()).getId();
        final CyclicBarrier allHaveRead = new CyclicBarrier(threads);
        final List<Future<Boolean>> results = new ArrayList<>();

        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                final DebtDocument debt = debtRS.findById(id);
                allHaveRead.await();
                pay(debt, "10");
                try {
                    debtRS.update(debt);
                    return true;
                } catch (BaseException e) {
                    return false;
                }
            }));
        }
        pool.shutdown();

        int saved = 0;
        for (final Future<Boolean> result : results) {
            saved += result.get() ? 1 : 0;
        }
        assertThat(saved).isPositive();
        assertThat(debtRS.findById(id).getPayments()).hasSize(saved);
    }

    @Test
    @DisplayName("a debt saved before versions existed can still be updated, and is then protected")
    void debtWithoutVersion_isUpgradedOnUpdate() {
        final String id = debtRS.save(debt()).getId();
        context.getBean(MongoTemplate.class).getCollection("debt")
                .updateOne(new Document("_id", new ObjectId(id)), new Document("$unset", new Document("version", "")));
        final DebtDocument first = debtRS.findById(id);
        final DebtDocument second = debtRS.findById(id);

        pay(first, "400");
        debtRS.update(first);
        pay(second, "600");

        assertThatExceptionOfType(BaseException.class).isThrownBy(() -> debtRS.update(second));
        assertThat(debtRS.findById(id).getPayments()).hasSize(1);
    }

    private static DebtDocument debt() {
        return DebtDocument.builder().name("Loan").ownerId("user1").categoryId("cat1")
                .amount(new BigDecimal("1000")).paymentPeriodType(PaymentPeriodType.ONE_TIME)
                .firstPaymentDate(START).build();
    }

    private static void pay(final DebtDocument debt, final String amount) {
        debt.addPayment(START, START, null, new BigDecimal(amount));
    }

    @Configuration
    @Import({MongoConfig.class, DebtRepositoryService.class})
    @EnableMongoRepositories(basePackageClasses = DebtRepository.class)
    static class TestConfig {
    }
}
