package com.haloticket.marketplace_service.repository;

import com.haloticket.marketplace_service.entity.MarketplaceTransaction;
import com.haloticket.marketplace_service.enums.MarketplaceTransactionStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.Collection;

/** Repository giao dịch mua vé bán lại. */
public interface MarketplaceTransactionRepository extends JpaRepository<MarketplaceTransaction, String>,
        org.springframework.data.jpa.repository.JpaSpecificationExecutor<MarketplaceTransaction> {
    boolean existsByTicketListing_IdAndStatusIn(String listingId, java.util.Collection<MarketplaceTransactionStatus> statuses);
    List<MarketplaceTransaction> findByStatus(MarketplaceTransactionStatus status);

    @org.springframework.data.jpa.repository.Query("""
            select t from MarketplaceTransaction t, MarketplaceSaga saga
            where saga.id = t.sagaId and t.paymentId is not null and saga.retryCount > 0 and (
                (t.status = com.haloticket.marketplace_service.enums.MarketplaceTransactionStatus.TRANSFERRING
                    and saga.state = com.haloticket.marketplace_service.enums.SagaState.WAITING_TRANSFER
                    and saga.deadlineAt < :now)
                or (:includeCompleted = true
                    and t.status = com.haloticket.marketplace_service.enums.MarketplaceTransactionStatus.COMPLETED
                    and saga.deadlineAt < t.completedAt))
            """)
    List<MarketplaceTransaction> findAdminDelayedTransfers(
            @org.springframework.data.repository.query.Param("now") java.time.Instant now,
            @org.springframework.data.repository.query.Param("includeCompleted") boolean includeCompleted);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select t from MarketplaceTransaction t where t.id = :id")
    Optional<MarketplaceTransaction> findAdminIssueForUpdate(
            @org.springframework.data.repository.query.Param("id") String id);
    /**
     * Tìm giao dịch theo mã tham chiếu thanh toán.
     *
     * @param paymentReference mã tham chiếu thanh toán
     * @return giao dịch nếu có
     */
    Optional<MarketplaceTransaction> findByPaymentReference(String paymentReference);
    /**
     * Tìm giao dịch gắn với một saga.
     *
     * @param sagaId mã saga
     * @return giao dịch nếu có
     */
    Optional<MarketplaceTransaction> findBySagaId(String sagaId);
    /**
     * Tìm giao dịch của một tin bán lại ở trạng thái cho trước.
     *
     * @param listingId mã tin bán lại
     * @param status trạng thái giao dịch
     * @return giao dịch nếu có
     */
    Optional<MarketplaceTransaction> findByTicketListing_IdAndStatus(String listingId, MarketplaceTransactionStatus status);
    /**
     * Tìm giao dịch đầu tiên của một người mua trên một tin bán lại, có trạng thái nằm trong tập cho trước.
     *
     * @param listingId mã tin bán lại
     * @param buyerId mã người mua
     * @param statuses các trạng thái chấp nhận
     * @return giao dịch nếu có
     */
    Optional<MarketplaceTransaction> findFirstByTicketListing_IdAndBuyerIdAndStatusIn(
            String listingId, String buyerId, Collection<MarketplaceTransactionStatus> statuses);
}
