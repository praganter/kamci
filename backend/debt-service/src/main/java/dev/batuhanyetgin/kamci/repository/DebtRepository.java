package dev.batuhanyetgin.kamci.repository;

import dev.batuhanyetgin.kamci.document.DebtDocument;
import dev.batuhanyetgin.kamci.enums.DebtStatus;
import dev.batuhanyetgin.kamci.enums.PaymentStatus;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.Update;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface DebtRepository extends MongoRepository<DebtDocument, String> {

    List<DebtDocument> findByCategoryId(final String categoryId);

    boolean existsByCategoryId(final String categoryId);

    void deleteByCategoryId(final String categoryId);

    List<DebtDocument> findByCategoryIdIn(final List<String> categoryIds);

    long countByOwnerId(final String ownerId);

    long countByOwnerIdAndCategoryIdIn(final String ownerId, final List<String> categoryIds);

    List<DebtDocument> findByStatusAndPaymentStatusInAndReminderEnabledTrueAndNextReminderDateLessThanEqual(
            final DebtStatus status, final List<PaymentStatus> paymentStatuses, final LocalDateTime dateTime);

    List<DebtDocument> findByStatusAndAutoPaymentTrueAndNextAutoPaymentDateLessThanEqual(
            final DebtStatus status, final LocalDateTime dateTime);

    List<DebtDocument> findByStatusAndPaymentStatusInAndAutoPaymentFalseAndFirstPaymentDateLessThanEqual(
            final DebtStatus status, final List<PaymentStatus> paymentStatuses, final LocalDateTime dateTime);

    List<DebtDocument> findByStatus(final DebtStatus status);

    /** Gives a debt saved before versions existed its first version. Does nothing when it already has one. */
    @Query("{ '_id': ?0, 'version': null }")
    @Update("{ '$set': { 'version': 0 } }")
    void initVersion(final String id);
}