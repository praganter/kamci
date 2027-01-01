package dev.batuhanyetgin.kamci.document;

import dev.batuhanyetgin.commonmodule.document.BaseDocument;
import dev.batuhanyetgin.kamci.document.embedded.AmountHistoryEmbedded;
import dev.batuhanyetgin.kamci.document.embedded.PaymentEmbedded;
import dev.batuhanyetgin.kamci.document.embedded.ReminderEmbedded;
import dev.batuhanyetgin.kamci.enums.CurrencyType;
import dev.batuhanyetgin.kamci.enums.DebtStatus;
import dev.batuhanyetgin.kamci.enums.PaymentStatus;
import dev.batuhanyetgin.kamci.enums.PaymentPeriodType;
import lombok.*;
import lombok.experimental.SuperBuilder;
import org.springframework.data.annotation.Version;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.Field;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@SuperBuilder
@Document(collection = "debt")
public class DebtDocument extends BaseDocument {

    /** Lets MongoDB reject a save that is based on stale data. */
    @Version
    @Field("version")
    private Long version;

    @Field("name")
    private String name;

    @Indexed
    @Field("owner_id")
    private String ownerId;

    @Indexed
    @Field("category_id")
    private String categoryId;

    @Field("description")
    private String description;

    @Field("first_payment_date")
    private LocalDateTime firstPaymentDate;

    @Field("installment_count")
    private Integer installmentCount;

    @Field("payment_period_type")
    private PaymentPeriodType paymentPeriodType;

    @Field("amount")
    private BigDecimal amount;

    @Field("currency")
    private CurrencyType currency;

    @Builder.Default
    @Field("status")
    private DebtStatus status = DebtStatus.ACTIVE;

    @Builder.Default
    @Field("payment_status")
    private PaymentStatus paymentStatus = PaymentStatus.UNPAID;

    @Builder.Default
    @Field("auto_payment")
    private boolean autoPayment = false;

    @Builder.Default
    @Field("payments")
    private List<PaymentEmbedded> payments = List.of();

    @Builder.Default
    @Field("amount_history")
    private List<AmountHistoryEmbedded> amountHistory = new ArrayList<>();

    @Field("reminder")
    private ReminderEmbedded reminder;

    @Indexed
    @Field("next_reminder_date")
    private LocalDateTime nextReminderDate;

    @Indexed
    @Field("next_auto_payment_date")
    private LocalDateTime nextAutoPaymentDate;

    public void addPayment(final LocalDateTime paidTime, final LocalDateTime periodStart,
                           final LocalDateTime periodEnd, final BigDecimal currentAmount) {
        final List<PaymentEmbedded> updated = new ArrayList<>(this.payments);
        updated.add(PaymentEmbedded.builder()
                .paid(true)
                .paidTime(paidTime)
                .periodStart(periodStart)
                .periodEnd(periodEnd)
                .amountPaid(currentAmount)
                .amountDue(this.amount)
                .build());
        this.payments = updated;
    }

    public void skipPayment(final LocalDateTime time, final LocalDateTime periodStart,
                            final LocalDateTime periodEnd) {
        final List<PaymentEmbedded> updated = new ArrayList<>(this.payments);
        updated.add(PaymentEmbedded.builder()
                .paid(false)
                .paidTime(time)
                .periodStart(periodStart)
                .periodEnd(periodEnd)
                .build());
        this.payments = updated;
    }

    /** Total paid in the period [periodStart, periodEnd). A null periodEnd means the period never ends. */
    public BigDecimal paidAmountIn(final LocalDateTime periodStart, final LocalDateTime periodEnd) {
        return sumPaid(paymentsIn(periodStart, periodEnd));
    }

    /** True when the payments of the period [periodStart, periodEnd) cover the amount that was due. */
    public boolean isSettledIn(final LocalDateTime periodStart, final LocalDateTime periodEnd) {
        return isSettled(paymentsIn(periodStart, periodEnd));
    }

    /** True when the period [periodStart, periodEnd) has any record, paid or skipped. */
    public boolean hasRecordIn(final LocalDateTime periodStart, final LocalDateTime periodEnd) {
        return !paymentsIn(periodStart, periodEnd).isEmpty();
    }

    /** Number of fully paid periods. Skipped and partly paid periods do not count. */
    public int paidInstallmentCount() {
        return (int) paymentsByPeriod().filter(DebtDocument::isSettled).count();
    }

    /** Total paid in periods that are not fully paid yet. */
    public BigDecimal partlyPaidAmount() {
        return paymentsByPeriod().filter(period -> !isSettled(period))
                .map(DebtDocument::sumPaid).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public boolean isFullyPaid() {
        final int required = this.paymentPeriodType == PaymentPeriodType.ONE_TIME
                ? 1 : Objects.requireNonNullElse(this.installmentCount, Integer.MAX_VALUE);
        return paidInstallmentCount() >= required;
    }

    private Stream<List<PaymentEmbedded>> paymentsByPeriod() {
        return payments().filter(p -> periodKey(p) != null)
                .collect(Collectors.groupingBy(DebtDocument::periodKey)).values().stream();
    }

    private List<PaymentEmbedded> paymentsIn(final LocalDateTime periodStart, final LocalDateTime periodEnd) {
        return payments().filter(p -> {
            final LocalDateTime key = periodKey(p);
            return key != null && !key.isBefore(periodStart) && (periodEnd == null || key.isBefore(periodEnd));
        }).toList();
    }

    private Stream<PaymentEmbedded> payments() {
        return this.payments == null ? Stream.empty() : this.payments.stream();
    }

    private static LocalDateTime periodKey(final PaymentEmbedded payment) {
        return payment.getPeriodStart() != null ? payment.getPeriodStart() : payment.getPaidTime();
    }

    private static boolean isSettled(final List<PaymentEmbedded> period) {
        final List<PaymentEmbedded> paid = period.stream().filter(PaymentEmbedded::isPaid).toList();
        if (paid.isEmpty()) {
            return false;
        }
        final BigDecimal due = paid.get(paid.size() - 1).getAmountDue();
        // Records without amountDue predate partial payment support and always counted as a full instalment.
        return due == null || sumPaid(paid).compareTo(due) >= 0;
    }

    private static BigDecimal sumPaid(final List<PaymentEmbedded> period) {
        return period.stream().filter(PaymentEmbedded::isPaid).map(PaymentEmbedded::getAmountPaid)
                .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public void updateAmount(final BigDecimal newAmount, final LocalDateTime effectiveFrom) {
        if (Objects.equals(this.amount, newAmount)) {
            return;
        }
        final List<AmountHistoryEmbedded> updated = new ArrayList<>(this.amountHistory);
        final int lastIdx = updated.size() - 1;
        if (lastIdx >= 0 && updated.get(lastIdx).getEffectiveTo() == null) {
            updated.get(lastIdx).setEffectiveTo(effectiveFrom);
        }
        updated.add(AmountHistoryEmbedded.builder()
                .amount(this.amount)
                .currency(this.currency)
                .effectiveFrom(effectiveFrom)
                .effectiveTo(null)
                .build());
        this.amountHistory = updated;
        this.amount = newAmount;
    }
}
