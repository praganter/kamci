package dev.batuhanyetgin.kamci.service;

import dev.batuhanyetgin.commonmodule.exception.BaseException;
import dev.batuhanyetgin.commonmodule.util.RequestContextUtil;
import dev.batuhanyetgin.kamci.document.CategoryDocument;
import dev.batuhanyetgin.kamci.document.DebtDocument;
import dev.batuhanyetgin.kamci.document.embedded.PaymentEmbedded;
import dev.batuhanyetgin.kamci.dto.request.PayDebtRequest;
import dev.batuhanyetgin.kamci.dto.request.SetPaidInstallmentsRequest;
import dev.batuhanyetgin.kamci.dto.request.SkipDebtRequest;
import dev.batuhanyetgin.kamci.dto.request.UpdateDebtRequest;
import dev.batuhanyetgin.kamci.enums.DebtStatus;
import dev.batuhanyetgin.kamci.enums.PaymentPeriodType;
import dev.batuhanyetgin.kamci.enums.PaymentStatus;
import dev.batuhanyetgin.kamci.mapper.DebtMapper;
import dev.batuhanyetgin.kamci.repositoryservice.CategoryRepositoryService;
import dev.batuhanyetgin.kamci.repositoryservice.DebtRepositoryService;
import dev.batuhanyetgin.kamci.util.PaymentPeriodUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** Runs several payment calls against the same debt, so the rules hold across a debt's whole life. */
class DebtPaymentRulesTest {

    private static final String USER = "user1";
    private static final String DEBT = "debt1";
    private static final String CATEGORY = "cat1";

    private final DebtRepositoryService debtRS = mock(DebtRepositoryService.class);
    private final CategoryRepositoryService categoryRS = mock(CategoryRepositoryService.class);
    private final DebtMapper debtMapper = mock(DebtMapper.class);
    private final DebtService service =
            new DebtService(debtRS, categoryRS, debtMapper, null, null, null, null, null);
    private final LocalDateTime now = LocalDateTime.now(PaymentPeriodUtil.APP_ZONE);
    private MockedStatic<RequestContextUtil> context;

    @BeforeEach
    void setUp() {
        context = mockStatic(RequestContextUtil.class);
        context.when(RequestContextUtil::getUserId).thenReturn(USER);
        when(categoryRS.findById(CATEGORY)).thenReturn(
                CategoryDocument.builder().id(CATEGORY).ownerId(USER).name("Home").build());
        when(debtRS.update(any())).thenAnswer(call -> call.getArgument(0));
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    @DisplayName("one-time debt stays open until the full amount is paid")
    void oneTimeDebt_closesOnlyWhenFullyPaid() {
        final DebtDocument debt = debt(PaymentPeriodType.ONE_TIME, null);

        pay("10", null);
        assertThat(debt.getStatus()).isEqualTo(DebtStatus.ACTIVE);
        assertThat(debt.getPaymentStatus()).isEqualTo(PaymentStatus.PARTIALLY_PAID);

        pay("990", null);
        assertThat(debt.getStatus()).isEqualTo(DebtStatus.COMPLETED);
        assertThat(debt.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
    }

    @Test
    @DisplayName("a payment without an amount pays what is left in the period")
    void paymentWithoutAmount_paysTheRemainder() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 12);

        pay("400", null);
        service.pay(DEBT, null);

        assertThat(debt.getPayments()).extracting(PaymentEmbedded::getAmountPaid)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("400"), new BigDecimal("600"));
        assertThat(debt.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
    }

    @Test
    @DisplayName("partial payments cannot add up to more than the amount due")
    void partialPayments_cannotExceedAmountDue() {
        debt(PaymentPeriodType.MONTHLY, 12);
        pay("400", null);

        assertRejected("error.debt.overpayment", () -> pay("601", null));
        pay("600", null);
        assertRejected("error.debt.already_paid_this_period", () -> pay("1", null));
    }

    @Test
    @DisplayName("two partial payments in one period count as one instalment")
    void twoPartialsInOnePeriod_countAsOneInstalment() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 2);

        pay("400", null);
        pay("600", null);

        assertThat(debt.getStatus()).isEqualTo(DebtStatus.ACTIVE);
    }

    @Test
    @DisplayName("a skipped instalment is not a paid instalment")
    void skippedInstalment_doesNotCloseDebt() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 2);

        service.skip(DEBT, SkipDebtRequest.builder().skippedAt(now.minusMonths(1)).build());
        pay("1000", null);
        assertThat(debt.getStatus()).isEqualTo(DebtStatus.ACTIVE);

        pay("1000", now.minusMonths(2));
        assertThat(debt.getStatus()).isEqualTo(DebtStatus.COMPLETED);
    }

    @Test
    @DisplayName("an older month can be paid after the current one")
    void olderMonth_canBePaidAfterCurrentMonth() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 12);

        pay("1000", null);
        pay("1000", now.minusMonths(1));

        assertThat(debt.getPayments()).hasSize(2);
        assertRejected("error.debt.already_paid_this_period", () -> pay("1000", now.minusMonths(1)));
    }

    @Test
    @DisplayName("an older month can be skipped after the current one is paid")
    void olderMonth_canBeSkippedAfterCurrentMonth() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 12);

        pay("1000", null);
        service.skip(DEBT, SkipDebtRequest.builder().skippedAt(now.minusMonths(1)).build());

        assertThat(debt.getPayments()).hasSize(2);
    }

    @Test
    @DisplayName("bulk payment closes a one-time debt only when it is fully paid")
    void bulkPay_followsTheSameRules() {
        final DebtDocument debt = debt(PaymentPeriodType.ONE_TIME, null);

        service.bulkPay(DEBT, List.of(request("300", now.minusDays(2)), request("300", now.minusDays(1))));
        assertThat(debt.getStatus()).isEqualTo(DebtStatus.ACTIVE);

        service.bulkPay(DEBT, List.of(request("400", now)));
        assertThat(debt.getStatus()).isEqualTo(DebtStatus.COMPLETED);
    }

    @Test
    @DisplayName("bulk payment keeps a debt open when instalments are only partly paid")
    void bulkPay_partialInstalmentsDoNotCloseDebt() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 2);

        service.bulkPay(DEBT, List.of(request("1", now.minusMonths(1)), request("1", now)));

        assertThat(debt.getStatus()).isEqualTo(DebtStatus.ACTIVE);
    }

    @Test
    @DisplayName("setting paid instalments completes a partly paid one")
    void setPaidInstallments_topsUpPartialPayment() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 2);
        pay("400", debt.getFirstPaymentDate());

        service.setPaidInstallments(DEBT, SetPaidInstallmentsRequest.builder().count(2).build());

        assertThat(debt.getStatus()).isEqualTo(DebtStatus.COMPLETED);
        assertThat(debt.getPayments().stream().map(PaymentEmbedded::getAmountPaid)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("2000");
    }

    @Test
    @DisplayName("raising the amount does not reopen instalments paid at the old amount")
    void amountRaised_oldInstalmentsStayPaid() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 2);
        pay("1000", now.minusMonths(1));

        debt.updateAmount(new BigDecimal("1200"), now);
        pay("1200", null);

        assertThat(debt.getStatus()).isEqualTo(DebtStatus.COMPLETED);
    }

    @Test
    @DisplayName("editing a debt keeps its payment status, creation date and version")
    void update_keepsPaymentStatusAndCreationDate() {
        final DebtDocument debt = debt(PaymentPeriodType.MONTHLY, 12);
        debt.setCreatedDate(now.minusMonths(3));
        debt.setVersion(7L);
        pay("1000", null);
        final UpdateDebtRequest request = UpdateDebtRequest.builder()
                .id(DEBT).name("Renamed").categoryId(CATEGORY).amount(debt.getAmount()).build();
        final DebtDocument converted = DebtDocument.builder().id(DEBT).name("Renamed")
                .ownerId(USER).categoryId(CATEGORY).amount(debt.getAmount()).build();
        when(debtMapper.convert(request)).thenReturn(converted);

        service.update(request);

        assertThat(converted.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(converted.getCreatedDate()).isEqualTo(debt.getCreatedDate());
        assertThat(converted.getVersion()).isEqualTo(7L);
    }

    private DebtDocument debt(final PaymentPeriodType type, final Integer installments) {
        final DebtDocument debt = DebtDocument.builder()
                .id(DEBT).name("Loan").ownerId(USER).categoryId(CATEGORY)
                .amount(new BigDecimal("1000"))
                .paymentPeriodType(type).installmentCount(installments)
                .firstPaymentDate(now.minusMonths(2).minusDays(3))
                .build();
        when(debtRS.findById(DEBT)).thenReturn(debt);
        return debt;
    }

    private void pay(final String amount, final LocalDateTime time) {
        service.pay(DEBT, request(amount, time));
    }

    private static PayDebtRequest request(final String amount, final LocalDateTime time) {
        return PayDebtRequest.builder().amountPaid(new BigDecimal(amount)).paidTime(time).build();
    }

    private static void assertRejected(final String code, final Runnable action) {
        assertThatExceptionOfType(BaseException.class).isThrownBy(action::run)
                .matches(e -> code.equals(e.getCode()), code);
    }
}
